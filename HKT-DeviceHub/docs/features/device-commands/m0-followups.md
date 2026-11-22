# M0 真机探测后的回写与增补清单（给实现线）

> 依据：[m0-real-device-probe.md](m0-real-device-probe.md)（实测结论）、用户 2026-11-22 23:43 裁决（下行架构 = **TB 为主 + NS 直发备用，自动降级**；规则链加直通条目并修 bug，已执行，见 `thingsboard/rule-chains/oc-shared-ab4b7b50/`）。
> 本清单按"代码必改 → 增补范围 → 文档回写 → 无需再改"排列。行号会漂移，一律按章节名/符号名定位。

## A. 代码必改（不做则 dev 联调必失败）

| # | 位置 | 现状 | 改为 | 依据 |
|---|---|---|---|---|
| A1 | `infrastructure/thingsboard/TbDownlinkQueueAdapter`、`application/command/CommandService`（`DOWNLINK_METHOD`、`DEFAULT_F_PORT` 的用法） | 提交 `method="downlink"`，`params={"fPort","dataHex","confirmed"}` | **`method="RawDownlink"`，`params={"payload":"<完整帧 hex>"}`**（仅此一个键）。fPort/confirmed 不再传：规则链 #7 硬编码 `fport=10, confirmed=true`。`persistent=true`、`expirationTime` 照旧（实测对 Class A 无实际作用，保留作审计字段） | M0-3；规则链直通条目契约（README） |
| A1' | 同上，`parseRpcId` 三形状容错 | 兼容 string / bare UUID / object | 定案为 **`200 {"rpcId":"<UUID>"}`**；容错可保留，但单测以对象形为准，注释改"已实测" | M0-1 |
| A1'' | `command-api-contract.md`、runbook §2、spec §2/§7.2 | 写的是通用 downlink params | 同步改为 `RawDownlink` 契约 | 同上 |
| A2 | `infrastructure/ns/NsProperties` 默认 `baseUrl` | `http://172.17.201.15:8080` | **`:80`**（或去掉端口）；8080 是 NS 前端，API 返回 404 page not found | 实测 |
| A3 | `CommandReaper` TB 状态映射的文档与注释 | 把 SENT/TIMEOUT/EXPIRED 当作可观测状态 | 语义改写：网关常在线时 TB **秒级** `SUCCESSFUL`（=已交给网关，对应本地 `SENT` 观察态）；`TIMEOUT/EXPIRED/DELETED` 实际观测不到，映射保留作防御。runbook §4/§6 的"等 TTL 到期变 EXPIRED"全部删除 | M0-5 |
| A4 | `CommandProperties.AckMatching` 开关 | 默认 false，待 M0-4 | **M0-4 已定案可达**：ACK 帧 `68 6B 74 00 <seq> FF FF` 会以 `dataHex` 进入遥测通道。dev 联调通过后置 `DEVICEHUB_COMMANDS_ACK_MATCHING_ENABLED=true` | M0-4 |
| A5 | ACK 判窗的实测数（注释即可） | — | 设备开窗后 6.7~8.2 s 回 ACK，21~33 s 后发带回读的即时上报；等待主要来自"下一开窗"，公式不变 | 实测 |

## B. 增补范围：Task 12 — NS 直发备用通道与自动降级

**目标**：TB、网关进程、规则链任一环节故障时命令仍能下发；降级与恢复全程可见。NS 本身是唯一汇聚点，不在本任务范围。

### B1 配置（全部带环境变量默认值，沿用 `CommandProperties` 风格）

| 键 | 默认 | 说明 |
|---|---|---|
| `devicehub.commands.queue` | `TB` | 主通道选择：`TB` / `NS`（运维强制开关） |
| `devicehub.commands.queue-fallback-enabled` | `false` | 自动降级总开关；NS 凭据配置好后打开 |
| `devicehub.commands.queue-fallback-after-seconds` | `120` | 触发器 2 的等待阈值 |
| `devicehub.ns.downlink.enabled` | `false` | NS 直发适配器是否装配 |
| `devicehub.ns.downlink.broker-host` / `broker-port` / `username` / `password` / `client-id-prefix` | 空 / `1883` / 空 / 空 / `devicehub-downlink` | 凭据只走环境变量；**client-id 必须唯一**（复用网关 clientId 会把网关踢下线） |

### B2 适配器

- `infrastructure/ns/NsDownlinkQueueAdapter implements DownlinkQueuePort`（与 `TbDownlinkQueueAdapter` 并列，由 `devicehub.commands.queue` 选择主实现）。
- 发布：topic `org/1/device/{devEui}/down`，body `{"type":"HEX","fport":10,"confirmed":true,"payload":"<完整帧 hex>"}`（本次真机验证过的形状，实测两台设备均 ACK）。
- `submit()` 成功（PUBACK）即返回"已发出"；无句柄、无状态可查、无取消。`status()` 返回空/不适用，`cancel()` 返回 `NOT_FOUND`（NS 无队列 API，三路径实测 404）。
- MQTT 客户端只封装一层很薄的 `NsDownlinkPublisher` 接口（paho 实现类不含业务逻辑），适配器逻辑用假 publisher 做单测（仓内无 Testcontainers 的既定做法）。

### B3 降级策略（`CommandService` 受理路径 + `CommandReaper`）

| 触发器 | 判定 | 动作 |
|---|---|---|
| 1 同步失败 | 主通道 `submit()` 抛"通道不可用"（连接失败/超时/5xx） | 若 fallback 开启：改走 NS 直发 → 行 `SENT`，`queue_channel=NS`。**4xx 不降级**（401/404/契约错误属配置问题，照旧 `FAILED`，避免把配置错误伪装成通道故障） |
| 2 网关离线 | 行 `PENDING`、`queue_channel=TB`、TB 状态持续 `QUEUED` 超过阈值 | 先尽力 `DELETE` 该 TB RPC（防恢复后重复投递），再 NS 直发 → 行 `SENT`，`queue_channel=NS`。DELETE 失败不阻断；TB 恢复后可能重复投递一帧（0x39 幂等；0x80 会再设一次较旧时间，已知并接受） |
| 手动 | `devicehub.commands.queue=NS` | 全量走 NS（跳过触发器 1/2） |

两条通道都失败：行 `FAILED`，接口 `503 COMMAND_QUEUE_UNAVAILABLE`（既有契约）。

### B4 数据模型

新增迁移 `V10__device_commands_queue_channel.sql`（V8=alarm_events、V9=seed 之后）：

```sql
ALTER TABLE device_commands ADD COLUMN queue_channel VARCHAR(8) NOT NULL DEFAULT 'TB';
ALTER TABLE device_commands ADD CONSTRAINT ck_device_commands_queue_channel CHECK (queue_channel IN ('TB', 'NS'));
```

`tb_rpc_id` 保持可空（NS 通道恒为 NULL）。实体与状态 pin 测试同步。

### B5 状态机语义（NS 通道）

- `PENDING → SENT` 在发布成功的同一事务内完成；`sent_at` = 发布时刻。
- `Reaper` 的 TB 状态同步与"僵尸 PENDING（`tb_rpc_id` 为空）重投"**只作用于 `queue_channel='TB'` 的行**，否则 NS 行会被误判为僵尸。
- ACK/UNACKED 判窗与 TB 通道完全一致。

### B6 可观测性

- 每次自动降级写一条 `alarm_events`：`source=INTEGRATION`、`severity=WARN`、`dedup-key=devicehub.commands.queue.fallback`（同命令去重），标题含设备、命令、触发器。
- 计数器 `devicehub.commands.queue.fallback`（按触发器打标签），随既有 actuator/prometheus 端点暴露。
- 列表与详情接口、console 监管页显示 `queueChannel` 徽标。

### B7 测试（单测，假 TB port + 假 NS publisher）

1. 触发器 1：TB 不可用 → NS 发布一次，行 `SENT/NS`，告警一条，计数 +1。
2. 触发器 2：TB 持续 `QUEUED` 超阈值 → 先 DELETE 后 NS 发布；未超阈值不动。
3. 4xx 不降级 → `FAILED`，NS 发布 0 次。
4. fallback 关闭 → `FAILED` + 503。
5. NS 发布失败 → `FAILED`。
6. `queue=NS` 时 Reaper 不把 NS 行当僵尸。
7. 迁移：`queue_channel` 默认 `TB`、CHECK 生效（真库用例，沿用 dev compose 冒烟）。

### B8 验收

- dev 环境：停掉 TB 可达性（改 `tb.base-url` 指向不可达地址）后下发 0x80，命令经 NS 到达真机并收到 ACK 帧；恢复 TB 后新建命令回到主通道。
- console 与接口能看到每条命令实际走的通道；降级发生时有一条告警事件。

## C. 文档回写（spec v3.3 / plan / runbook / 固件需求）

| 文档 | 改动 |
|---|---|
| `spec.md` §1 目标 | 补一句：下行双通道，TB 为主、NS 直发备用（自动降级），消除 TB/网关/规则链单点 |
| `spec.md` §2 链路 | 下行链路改为实测真身：TB RPC → 规则链 #10 编码器（`RawDownlink` 直通）→ #7 → 网关 OC connector → NS；NS 才是真正的队列 |
| `spec.md` §3 M0 | 六步骤标注定案结果（见 m0 报告 §1） |
| `spec.md` §4 契约 | 提交载荷改 `RawDownlink`；新增 `queueChannel` 字段（列表/详情） |
| `spec.md` §5 状态机/DDL | 加 `queue_channel` 列；NS 通道的 `PENDING→SENT` 即时语义；Reaper 作用域 |
| `spec.md` §7.2/§7.3 | TB 状态语义按 M0-5 改写；取消的真实边界（撤不回 NS 队列帧） |
| `spec.md` §7.4 | "NS 直连备选"升级为"备用通道（自动降级）"，指向 Task 12 |
| `spec.md` §9 验收 | 新增：降级三条（触发器 1/2、手动）、通道徽标可见、降级告警 |
| `spec.md` §10.1 风险 | 新增：时间同步帧为绝对时刻，投递延迟 ≤ 设备当前上报间隔（默认 30 min，最长 24 h），RTC 就慢多久；双时段边界随之偏移。缓解：设备端 F8；平台侧发同步前先确认设备刚上报过不可行，暂记录 |
| `spec.md` §10.2 偏离清单 | D4=A 的说明补注："TB persistent RPC 提供审计记录；队列语义实际由 NS 承担（M0 实测）" |
| `plan.md` | Task 3/4 补 A1/A1'/A2；Task 6/7 补 A3/A4/A5；新增 **Task 12**（B 节全文）；§6 端到端验收补 B8；Flyway 序列 V1→V10 |
| `runbook-device-commands.md` | §2 契约改 `RawDownlink`；§6 M0 清单逐条标定案；§12 六步骤标完成；新增"备用通道启用与回切"一节；更正"TB 只存最新值"（带 `startTs/endTs` 可查历史）；补探测坑：123/NS 主机均为 UTC、paho v2 须传 `CallbackAPIVersion`、手工 0x80 用 UTC+8 墙钟 |
| `command-api-contract.md` | 提交契约、`queueChannel` 字段 |
| `firmware-optimization-requirements.md` | 新增 **F8（P1）**：0x80 绝对时间在 Class A 排队下必有时延误差，建议固件支持相对校时或使用 LoRaWAN `DeviceTimeReq` |

## D. 已定案，无需再议

- **D2 fPort**：端口 10 端到端可用（历史 0x39 + 本次 0x80），固件不校验 fPort，规则链固定 10 → capabilities 默认 `fPort=10` 结案；端口 2 不再探测。
- M0-1/M0-2/M0-4/M0-5 见 m0 报告 §1。
- 规则链修复已完成并入库（version 31），实现线无需改动 TB。
