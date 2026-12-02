# 设备下行命令模块（phase 2）设计规格

> **追溯** | [traceability-matrix.md](../../../docs/traceability-matrix.md)
> - **源需求**：smart-livestock 仓 issue [#22「下发指令设置追踪器上报数据时间间隔」](http://172.22.1.123/hkt-smart-agentic/l3/smart-livestock/-/issues/22)（工单 ①，2026-11-21 用户裁决 D1=C：DeviceHub 难点先行；D2=B：FPort 可配+真机探测定案；D3=B：一期含双时段；D4=A：TB persistent RPC 作线上主队列）。
> - **验收标准**：见本文 §9。
> - **上下文**：`docs/roadmap-commands.md`（二期设计骨架）；固件实据 `02-firmware/4.LORAWAN牛羊追踪器/LoRaWAN_Animals_Track`，经全源码复核（[firmware-scheduling-deep-analysis.md](firmware-scheduling-deep-analysis.md)）。
> - **实现产出**（关闭时补）：
>
> **v2 修订记录**（2026-11-21）：依两个独立评审子智能体（协议/固件面 + 系统设计面）共 15+ 项事实修正重写；D4 裁决落定排队架构=方案A；与 roadmap-commands.md 的偏离清单见 §10.2。v1 见 MR !1。
> **v2.1 修订记录**（2026-11-22）：吸收外部评审 10 项（ACK 窗口公式补旧间隔项、runMode=0 置零范围=双时段槽 12B、§9.9 Testcontainers→dev 冒烟）。
**v3.5 修订记录**（2026-11-23）：M0 真机定案回写——§7.2 提交契约改 `RawDownlink`+`params.payload`（规则链 v31 直通，fPort/confirmed 硬编码不再传）；§6 fPort 降为信息性字段；§5.3 ACK 归属改 FIFO-最旧（见 §5.3 修订注）。
> **v2.2 修订记录**（2026-11-22）：用户裁决补齐命令监管缺口——§1 范围内新增 console `#/commands` 监管视图；§5.2 删除 v1 残留 ALTER（间隔列 V3 已建）；§9 增验收第 13 条。
> **v3.4 修订记录**（2026-11-22）：用户追裁决 Task 9 选 A 案——推翻「console 不新建后端端点」约束（与"全局命令列表"目标互斥），§4 表新增运维只读端点 `GET /api/v1/commands` 一行（**标注 console/ops only，工单②不消费，command-api-contract 不动**）；§1 监管视图描述同步改写。
> **v3.6 修订记录**（2026-12-01）：用户裁决上报间隔下限由平台收窄的 10 分钟放开到固件范围 **1 分钟**（硬件已确认支持）——§4 payload 注释与 §8 编码表同步；控制台对低于 30 分钟的取值保留电池警示文案。同批（MR !10）：`device_commands.operator` 签发人留痕（V10，可选请求头 `X-Operator`，见 command-api-contract.md §1.1）与按机型默认能力段（V11）。

## 1. 目标与范围

**目标**：DeviceHub 开放通用下行命令通道，使业务项目（首个消费方 smart-livestock）可对 LoRaWAN Class A 设备异步下发配置命令并追踪其状态至设备 ACK。

**里程碑 M0（先行，本模块第一个交付物）**：下行链路真机可行性验证——TB persistent RPC → OC connector → NS → 设备 RX 窗口 全链路从未实测，OC connector 的 RPC 下行映射是否可用是整个工单的最大不确定性（D1=C 裁决的直接原因）。M0 结果决定走主路径（TB persistent RPC）还是备选路径（DeviceHub 直连 NS enqueue）。

**范围内**：
- M0 探测（§3）：FPort 定案（D2=B）、OC connector RPC 映射实测、persistent RPC 状态流转实测、双时段生效性判决实验；
- 命令 REST API（§4，对 ② 冻结的契约，含 project 越权守卫）；
- `device_commands` 持久化与业务状态机（§5）；
- capabilities 下行能力校验（§6）；
- 队列与投递=ThingsBoard persistent RPC（§7，D4=A 裁决：排队作为 DeviceHub 通用能力下沉，不自建调度队列）；
- 命令编码器：`setTimeSync`(0x80)、`setReportConfig`(0x39)（帧格式 §8）；
- 命令监管视图（v2.2 增补；v3.4 A 案改写）：DeviceHub console `#/commands`——全局命令列表/筛选/详情/取消/**终态一键重发（POST 同 payload 新命令，§5.1"重试=新建命令"语义）**，消费 §4 既有 REST + **v3.4 新增运维只读端点 `GET /api/v1/commands`**（跨设备全局列表，console/ops only，工单②不消费）；不做终态后自动补发（v2.2 定案：ACK 匹配未启用期间窗口到期≠失败，自动补发放大空口下发，Class A 空口/电池/duty 不允许）。

**范围外**：
- 设备端固件改动（D5 裁决：本期零固件改动；固件侧问题另立 [firmware-optimization-requirements.md](firmware-optimization-requirements.md)）；
- "已生效"判定（0x39 回读比对）——属 livestock 侧职责（§5.4 边界声明）；
- 业务语义（谁、对哪台牲畜、为什么改间隔）——业务项目自己的领域；
- 批量命令编排（错峰策略仅预留 `scheduled_at`，不建批量 API）。

## 2. 链路总览

```
livestock-server ──POST /api/v1/devices/{id}/commands（X-Project 头）──▶ DeviceHub CommandController
    → application/command 编排：project 越权守卫(不符→404) → capabilities 校验 → 帧编码
      → device_commands 入库(PENDING, 记 tb_rpc_id)
    → TbClient 提交 persistent oneway RPC（POST /api/rpc/oneway/{tbDeviceId}，persistent 为 body 布尔字段，TTL=expirationTime——Task 3 探测正本 2026-11-22，runbook §3）
    → ThingsBoard persistent RPC 队列（DB 持久化，进程重启自动恢复；每设备由 device actor 顺序投递）
    → 设备下次上行后的 RX1/RX2 窗口接收 →（TB: QUEUED→DELIVERED）
    → 设备回 ACK 上行帧 68 6B 74 00 ?? FF FF → DeviceHub 遥测通道（MQ TELEMETRY_FRAME）时间窗识别 → ACKED
    → livestock 消费同一遥测流比对 0x39 回读值 → 业务侧"已生效"（不在本模块）
状态同步：Reaper（§7.3）轮询非终态命令的 TB persistent RPC 状态 + ACK 确认窗口判定
备选路径（M0 若 TB 路径不通）：NsClient 直连 ChirpStack enqueue（POST /api/devices/{dev_eui}/queue），§7 契约不变
```

## 3. 里程碑 M0：下行链路真机探测（先行交付物）

**目的**：一次性回答四个黑盒问题——
1. OC connector 的 RPC→NS 下行映射是否真实可用（历史教训：RPC success≠生效，`runbook-gateway-mapping.md:100-110` 假重启两例）；
2. TB persistent RPC 在 172.22.3.105 实例上完整可用（提交/查询状态/TTL 过期/DELETE 取消）——D4=A 的直接前提；
3. 模组 LSD4WN 对下行 FPort 是否过滤（固件 MCU 层只认同步头 `68 6B 74` 不校验端口）；
4. **ACK 帧（`68 6B 74 00 ?? FF FF`）是否以 dataHex 进入遥测通道**——决定 ACKED 状态可达性（TB 侧不可解码的帧是否被 OC connector/TB 丢弃是既有疑点，`telemetry-event-contract.md` 自述有丢弃路径）。

**前置**：
- dev 环境（TB=172.22.3.105 / NS=172.17.201.15:8080 / DeviceHub=172.17.10.206:8080）就绪；
- 一台 GAT-100 真机已注册（`registered_devices` 有行、`tb_device_id` 已关联、project=LIVESTOCK），台架供电 + 串口日志可读（`main.c:55-61` 每 10s 打印当前间隔与系统时间）；
- 探测命令用 **0x80 时间同步**：无持久副作用（只重设 RTC），header 置需应答位后设备回 ACK，是理想的链路探针。注意其即期副作用：设备收到后 `gps_stamp=Timestamp` 触发**立即 GPS 定位+额外上报**（`communicate.c:412`）——对 M0 是利好：每次成功投递后 RX 窗口快速重开，可分钟级连发多轮探测，无需每轮等 30min 周期。

**步骤**（预计 1 小时内完成）：
1. `capabilities` 写入 `{"downlink":true,"deviceClass":"A","fPort":10,"commands":["setTimeSync","setReportConfig"]}`；
2. 经 DeviceHub 内部冒烟通道（`@SpringBootTest` 集成测试或 dev 临时运维端点）提交 persistent oneway RPC：`POST /api/rpc/oneway/{tbDeviceId}`，body `{"method":"RawDownlink","params":{"payload":"<完整帧 hex>"},"persistent":true,"expirationTime":<now+TTL 的 epoch 毫秒>}`（**v3.5 M0 定案**：探测期 `method:"downlink"` 各形状全部被规则链编码器丢 payload——M0-3 实证；现行契约见 §7.2）；
3. 0x80 下行帧（**12 字节**，v2 修正：原 13B 有误）：`68 6B 74 01 <seq> 80 YY MM DD HH MM SS`（bit0=1 请求 ACK；**MM 为 0-based 0~11**，`communicate.c:402 tm_mon` 直入——按日历月编码设备日期会快一个月）；
4. 等设备下次上行（默认周期 30min，首次投递后利用 0x80 即时上报特性连发）观察证据点：
   - a. TB persistent RPC 状态流转（QUEUED→…；`GET /api/rpc/persistent/{rpcId}`——Task 3 探测正本 2026-11-22，runbook §3）；
   - b. NS 侧下行证据：`NsClient.fetchDeviceDetail` 的 `n_f_cnt_down/a_f_cnt_down` **是已发射计数而非队列深度，仅作趋势参考**；确证用 NS 设备 queue API 或 backup MQTT 通道（topic `org/1/project/#`，可直接从 NS broker 抓原始帧，含 ACK）；
   - c. **ACK 帧是否以 dataHex 出现在遥测通道**（问题 4，本里程碑最关键判定）；
   - d. 串口日志确认 0x80 生效（`main.c:55` 的 `Systime Now` 变为下发时间；上行帧无时间字段，"RTC 已同步"**不可从遥测观测**——v2 修正）；
5. fPort=10 无 ACK → 改 `fPort=2` 重复一轮（无副作用命令，不消耗配置语义）；
6. **双时段判决实验**（并入 M0，~30min，终裁 F1 条件性争议，详见 [firmware-scheduling-deep-analysis.md](firmware-scheduling-deep-analysis.md) §5）：0x80 同步后下发 0x39 `runMode=1、idle=60min、时段起点=当前+10min、时段间隔=5min`，盯串口日志——边界 ±1s 内 `Current GPS Report Interval` 从 60 翻转为 5 → 已入网设备常驻运行、双时段生效（分支A）；不翻 → 报间隙睡眠、双时段失效（分支B，恢复 F1 P0）。旁证：电流表稳态 mA 级=常驻 / μA 级+尖峰=睡眠；
7. 结论写入 `docs/runbook-downlink.md`（新建）：可用路径、生效 FPort、method/params 契约、时延实测、ACK 可观测性结论、双时段终裁结果；FPort 定案同步进 capabilities 种子数据。

**失败分支决策点**：TB persistent RPC 路径不通（OC connector 无 RPC 映射、持续假成功、或 3.105 TB 版本不支持 persistent RPC）→ 启用备选路径：`NsClient` 补 enqueue 方法直连 ChirpStack 设备队列（`POST /api/devices/{dev_eui}/queue`，含 flush_queue 语义）。此分支改变 §2 链路中部但**不影响 §4 API 契约**（对 ② 透明）。

## 4. REST API 契约（对 ② 冻结）

资源路径沿用既有占位：`/api/v1/devices/{deviceId}/commands`（deviceId = `registered_devices.id`）。

**project 越权守卫**（v2 新增，评审 P0 修复）：所有端点要求 `X-Project: LIVESTOCK|PARKING` 头；目标设备不存在**或** `registered_devices.project != X-Project` → 一律 `404 DEVICE_NOT_FOUND`（不泄露跨项目设备存在性）。

| 方法 | 路径 | 语义 | 请求 | 响应 |
| --- | --- | --- | --- | --- |
| POST | `/api/v1/devices/{deviceId}/commands` | 创建并排队命令 | 头 `X-Project`；体 `{"command":"setReportConfig","payload":{…},"supersede":true,"ttlSeconds":86400}` | `202 {"commandId":123,"status":"PENDING","tbRpcId":"uuid"}` |
| GET | `/api/v1/devices/{deviceId}/commands?status=&limit=&offset=` | 该设备命令列表（倒序） | 头 `X-Project`；`limit` 默认 20 上限 100，`offset` 分页 | `200 {"items":[…],"total":n}` |
| GET | `/api/v1/commands/{commandId}` | 单条详情 | 头 `X-Project` | `200` 单对象 + `payload` 回显 |
| POST | `/api/v1/commands/{commandId}/cancel` | 取消 | 头 `X-Project` | PENDING→`200 CANCELLED`；已 SENT（TB 已 DELIVERED，窗口已占用不可撤）→ `409 COMMAND_ALREADY_DELIVERED`；已终态→`409 COMMAND_TERMINAL` |
| GET | `/api/v1/commands?deviceId=&status=&command=&from=&to=&limit=&offset=` | **跨设备全局命令列表（v3.4 A 案增补，console/ops only——工单②不消费，不进 contract）**：视野=X-Project 对应 project 的全部设备 | 头 `X-Project`（缺失 400 MISSING_PROJECT_HEADER）；`deviceId` 可选（**列表类筛选：不属于该 project→空列表，不 404 不泄露**）；`status` 逗号多值同既有口径；`command` ∈ {setTimeSync,setReportConfig}（非法值→400 旧载体）；`from`/`to` ISO-8601，createdAt 窗口含头含尾；`limit` 默认 20 上限 100、`offset` 行偏移（同既有口径） | `200 {"items":[…],"total":n}` 既有 ListResponse\<CommandListItemResponse\> 同款投影，createdAt 倒序 |

**约束**：
- `command` 一期枚举：`setTimeSync` / `setReportConfig`；必须 ∈ 该设备 `capabilities.commands` 白名单，否则 `422 COMMAND_NOT_SUPPORTED`。
- `payload` 按 command 由 DeviceHub 校验并编码为下行帧（§8）——**业务侧传结构化字段，不传裸 hex**。`setReportConfig` 的 payload schema（字段名/单位为契约的一部分）：
  ```json
  {"runMode": 1,
   "idleReportIntervalMinutes": 30,          // 1~1440（v3.6；v3.5 及之前为 10~1440）
   "slots": [                                 // runMode=1 时必填，1~2 项
     {"start":"06:00","end":"20:00","intervalMinutes":30},  // interval 1~1440（v3.6）；start!=end；两时段（跨午夜展开后）不得重叠
     {"start":"20:00","end":"06:00","intervalMinutes":60}   // 可省略：单时段时平台复制到槽2（同值槽不重复触发，固件 else-if 实据）
   ]}
  ```
  `setTimeSync` 的 payload 为空对象（时间由服务器生成，不接受业务传值）。
- **排队语义（v2 修订，D4=A）**：不做 `409 COMMAND_IN_FLIGHT`——Class A 排队是常态，多命令可并发提交，由 TB persistent RPC 队列按设备顺序投递（业界实践：TB device actor / Azure C2D 每设备 FIFO / ChirpStack 设备队列，三源一致，见 [research-class-a-queuing.md](research-class-a-queuing.md)）。
- `supersede`（默认 true）：同设备存在同 command 非终态命令时，先作废旧命令（DELETE 其 persistent RPC + 旧记录→`SUPERSEDED`）再提交新的——间隔设置业务语义=最新设置生效，避免过期配置排在后面仍被投递。传 false 则纯排队。
- `ttlSeconds`（默认 86400=24h，上限 7d）：透传 TB persistent RPC 的 TTL；过期未投递 → `EXPIRED`（终态）。
- 错误响应统一载体：`{"code":"<MACHINE_CODE>","message":"<english>"}`（v2 新增 code 字段；DeviceHub 无 i18n 框架，一期英文 message）。错误码枚举：`DEVICE_NOT_FOUND`(404) / `COMMAND_NOT_SUPPORTED`(422) / `DEVICE_NOT_DOWNLINK_CAPABLE`(422) / `PAYLOAD_INVALID`(422) / `COMMAND_ALREADY_DELIVERED`(409) / `COMMAND_TERMINAL`(409) / `MISSING_PROJECT_HEADER`(400) / `COMMAND_QUEUE_UNAVAILABLE`(503, v3.2 补录——入队失败的既有定案处置，见 plan 处置表)。契约详情随 plan 落 `command-api-contract.md`。

## 5. 命令状态机与持久化

### 5.1 业务状态机（v2 修订：映射 TB persistent RPC + ACK 观测）

```
PENDING ──TB DELIVERED──▶ SENT ──ACK帧时间窗内──▶ ACKED（终态）
   │                        └──确认窗口耗尽无ACK──▶ UNACKED（终态，语义=结果未知，以回读为准）
   ├──TB FAILED（重试耗尽）/提交错误──▶ FAILED（终态）
   ├──TTL 到期未投递（TB EXPIRED）───▶ EXPIRED（终态）
   ├──用户取消（TB DELETE 成功）─────▶ CANCELLED（终态）
   └──被同设备同类新命令作废─────────▶ SUPERSEDED（终态）
```
- 终态不复活；重试 = 新建命令（审计链完整）。
- 状态映射：PENDING ⊇ TB `QUEUED`；SENT = TB `DELIVERED`（persistent 专有，=模块已收到）；TB `SENT`（gateway 已发未确认）归入 PENDING 观察态不单独建态。**UNACKED 不是失败**（v2 修正，评审⑧）：固件 ACK 只代表"帧已收"，校验失败静默丢弃（F2）也会表现为 UNACKED，业务侧应以 0x39 回读为准（§5.4）。
- ACK 确认窗口 = `sent_at + 2×max(命令前设备期望间隔, 本次 payload 设定间隔, 1800s)`，可配置。（v2.1 评审修订：基值取**新旧间隔较大者**——投递时延由设备当前（旧）上报节奏决定，仅用新值会在“改密间隔”场景提前误判 UNACKED；下限维持 60min 实际地板。v3.2：第一项“命令前设备期望间隔”取**命令创建时快照列** `expected_interval_at_creation`（§5.2），不读设备当前列——ACKED 回写会改当前列，并发下窗口会漂移）
- 取消竞态裁判（v2 新增；路径正本 Task 3 探测 2026-11-22，runbook §3）：cancel 的权威判定 = TB `DELETE /api/rpc/persistent/{rpcId}` 的原子结果——删除成功→CANCELLED；TB 报已投递/不可删→COMMAND_ALREADY_DELIVERED。DeviceHub 不自行判断时序。**⚠M0-2（runbook §6）：TB 3.8.0 源码 `RpcV2Controller.deleteRpc` 无状态检查——DELIVERED 也可删（返回 200），"已投递不可撤"前提待真机定案；若成立，"SENT 不可取消"语义与 COMMAND_ALREADY_DELIVERED 映射需改写（Task 3 实现 400/409→ALREADY_DELIVERED 为防御性预留）**。

### 5.2 DDL（`V7__device_commands.sql`，v2 修正：V1~V6 已占用）

```sql
CREATE TABLE device_commands (
    id             BIGSERIAL PRIMARY KEY,
    device_id      BIGINT NOT NULL REFERENCES registered_devices(id),
    command        VARCHAR(64) NOT NULL,
    payload        JSONB NOT NULL DEFAULT '{}',
    status         VARCHAR(16) NOT NULL DEFAULT 'PENDING'
                   CHECK (status IN ('PENDING','SENT','ACKED','UNACKED','FAILED','EXPIRED','CANCELLED','SUPERSEDED')),
    tb_rpc_id      UUID,                -- ThingsBoard persistent RPC id（线上队列的事实源）
    correlation_id VARCHAR(64),         -- 审计号：下行帧 seq，供事后核对（不作匹配键，见 5.3）
    scheduled_at   TIMESTAMPTZ,         -- NULL=立即（一期预留）
    expected_interval_at_creation BIGINT NOT NULL,  -- 命令创建时设备期望间隔快照（秒）：ACK 窗口公式第一项取值来源（v3.2）
    sent_at        TIMESTAMPTZ,         -- TB DELIVERED 时刻
    acked_at       TIMESTAMPTZ,
    failure_reason VARCHAR(256),
    superseded_by  BIGINT REFERENCES device_commands(id),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_device_commands_device ON device_commands (device_id, created_at DESC);
CREATE INDEX idx_device_commands_tbrpc  ON device_commands (tb_rpc_id);
```
无每设备唯一活跃索引（v2 删除：排队语义下同设备可多条在途，串行投递由 TB actor 保证）。

"当前上报间隔"权威源=registered_devices.expected_report_interval_seconds，**该列 V3 已建**（`INT NOT NULL DEFAULT 3600`，v2.2 删除本节 v1 残留的 ALTER 语句——见 plan P-1）；ACKED 时由 Reaper 回写纠偏（§5.5）。

### 5.3 ACK 识别（弱关联，固件实据限定）

固件 ACK 帧 `68 6B 74 00 <packSyncNumber++> FF FF` **不携带命令标识**（`communicate.c:302-320`，第 5 字节是设备自己的上行计数，非下行 seq；且 ACK 在 TLV 校验**之前**发送——ACK=帧已收≠配置通过校验）。因此：
- DeviceHub 的 SENT→ACKED = **设备维度 + 时间窗 + 帧图案** `68 6B 74 00 ?? FF FF` 匹配该设备遥测流中的 0xFF 帧。`correlation_id`（下行 seq）仅作审计留痕，不作匹配键（v2 修正：原"下行 seq 弱关联"按固件实据不成立）；
- 归属规则（**v3.5 修订，MR-4 评审 B3 裁决 2026-11-23**）：窗口内多条 SENT 命令时，ACK 归属 **sent_at 最早**的一条（FIFO-最旧——TB device actor 与 NS 队列均按设备 FIFO，开窗后首个 ACK 属于更早的帧；"最近 DELIVERED" 会把旧帧的 ACK 错归给新行=假 ACKED+误回写）；同一 ACK 帧 WS+REST 双投递按 frameId 去重只处理一次；ACK 帧固定 7 字节（M0 实证 `686B7400F4FFFF`），非 7 字节不匹配；`supersede` 默认 true 使同 command 同时至多一条在途，弱关联退化为可靠；跨 command 并发在途（setTimeSync+setReportConfig）是已知精度损失，固件 F3（ACK 回显命令标识）修复后升级为精确关联；
- ACK 帧可达性前提 = M0 证据点 c（§3）：ACK 以 dataHex 进遥测通道。若 M0 判定不可达：ACKED/UNACKED 状态降级为"仅 PENDING/SENT + TB DELIVERED"，生效确认完全依赖回读（业务侧），并在 runbook-downlink.md 记录。

### 5.4 职责边界（不变，重申）

**"已生效"（APPLIED）不设状态**：0x39 回读值 = 下发值的比对属业务语义，由 livestock 侧消费遥测自行判定（#22 验收标准 2 的三态第三态）。此边界写进 API 契约文档，防止 ② 误等一个永不出现的 DeviceHub 状态。**注意**：回读的是 FLASH 配置快照（含尚未到生效时刻的时段配置），"回读=已生效"在双时段场景是假阳性——livestock 侧对 runMode=1 的展示口径：`已写入，时段 hh:mm 生效`（终裁依 M0 双时段实验）。

### 5.5 "当前间隔"数据流（v2 新增）

`registered_devices.expected_report_interval_seconds` 是唯一权威源：

- 读：`GET /api/v1/devices/{id}`（既有设备查询端点）回显该列 + `capabilities`；livestock 的"每台设备当前间隔"展示以此为准，**不解析遥测流**；
- 写：DeviceHub 在 `setReportConfig` 达到 ACKED（或 supersede 链末端命令 ACKED）时回写 `idleReportIntervalMinutes×60`；UNACKED 时不回写（结果未知，旧值更可信）；
- 存量设备：注册/ reconcile 时不动该列（NULL=未知，前端显示"—"）；首个成功命令后自然填充。

### 5.6 通知与运维告警（v2.3→v2.5→v3.0→**v3.1 分层重构**：m00902/m00936/m01000/m01019 四轮裁决）

**视角定调（m00936）**：DeviceHub 是物联网通讯层平台、运维管理工具、研发团队对平台的维护窗口——告警监控按"平台运维窗口"标准系统化，不止服务命令模块。

**分层定位（v3.1，2026-11-22 m01019 用户裁决：L2 svc-base / 路径 A 本期直建 / `NOTIFY_REQUEST` 批准）**：通知中心是**全项目群横切能力**，落位 **L2 svc-base（基础服务域）**，作为其首个真实领域能力（衔接 L2 仓 PLAN-GRP-003 切片 2 svc-base 样板服务）。项目群依赖铁律 L3→L2→L1→L0 禁止反向——DeviceHub（L1）不能 REST 调 L2，唯一干净通道=**MQ topic `NOTIFY_REQUEST`**：

| 层 | 职责 | 载体 |
|---|---|---|
| ① DeviceHub（本工单） | **告警事件产生方**：alarm_events 落库（V8 单表）+ MQ 发布 `NOTIFY_REQUEST` + console `#/commands` 失败徽标/横幅（Task 9） | RocketMQ 既有生产设施 + V8 |
| ② 通知中心（**L2 独立工单** l2/svc-suite#2） | **触达方**：消费 `NOTIFY_REQUEST` → severity 路由 → 插件矩阵投递；notification_logs 投递审计；对 L3 提供 REST 直发入口 | L2 svc-base（kernel M6 RocketMQEventPublisher 同栈） |
| ③ livestock/Flutter | 业务告警语义方：② 轮询命令终态写既有告警模块（UNACKED=信息级提示不告警，按命令粒度去重），经 `NOTIFY_REQUEST` 或 L2 REST 触达牧工；告警中心条目+跳转一键重发 | 工单②③（issue #22） |

**`NOTIFY_REQUEST` topic 契约（2026-11-22 用户批准）**：载荷 = `source`（devicehub/livestock/…）/`severity`（INFO/WARN/CRITICAL）/`recipient`/`channel-hints`（slot 列表，空=severity 默认路由）/`title`/`body`/`dedup-key`（业务去重键）；信封对齐 kernel M6 标准信封（eventId 唯一/occurredAt/serviceKey，ADR-001）。L1 DeviceHub 与 L3 各业务均可发布；L2 通知中心统一消费。

**DeviceHub 侧保留（Task 10 收缩版）**：
- `alarm_events` **V8 单表**（v3.0 的 notification_logs 归 L2）：id/source(COMMAND_TERMINAL,DEVICE_SILENT,DEVICE_SILENT_RESOLVED,INTEGRATION)/severity(INFO,WARN,CRITICAL)/device_id 可空/project/title/detail JSONB/status(PENDING,PUBLISHED,AGGREGATED,SUPPRESSED)/created_at——所有告警先落库再发布（落库=审计底线+去重锚点）；
- `AlarmEventPublisher`：RocketMQ `NOTIFY_REQUEST` 发布器，异步隔离（失败仅 WARN，永不影响命令状态机）；MQ 不可用→降级仅落库；**L2 上线前 DeviceHub 告警=落库+console 观测，无 IM 触达（可接受的过渡态，工单①主线不受阻）**。status 语义（v3.2）：`PENDING`=落库未发布（含 MQ 降级态）、`PUBLISHED`=`NOTIFY_REQUEST` 发布成功（IM 是否触达归 L2，本侧不知晓）、`AGGREGATED`=风暴聚合归并、`SUPPRESSED`=限频压制。过渡期如需 IM 触达：123 Alertmanager 规则消费 §9 验收 18 指标→sp-monitoring 飞书链临时桥接（L2#2 上线后拆除，runbook 记拆除条件；前提=123 prometheus 已抓 DeviceHub，M0 并行核实）；
- 设备静默监控（Task 11，原 Task 13 改号）。

**通知中心与插件矩阵（v3.0 设计成果整体移交 L2 工单）**——parking 通知模块已整读核实（`platform/notification/` 18 文件约 1610 行）：`NotificationChannelProvider` SPI（channel()/enabled()/order()/deliver() 自门控）+ `NotificationChannelRegistry`（同 slot 择一+order+**失败不回退**防重复投递）+ severity→多 slot 广播（CRITICAL→全部含 @全体/WARN→IM/INFO→默认）+ notification_logs 1:N 投递审计。插件矩阵六通道（FEISHU_ROBOT/DINGTALK_ROBOT 新建；FEISHU_APP=adapter.py 能力 Java 重构；DINGTALK_WORK=parking 153 行移植含 NIX-413 坑；EMAIL=SMTP；SMS 占位）、签名 golden vector（**飞书** robot `sign=base64(HMAC_SHA256(key=timestamp+"\n"+secret, data=""))` ts **秒**；**钉钉** robot `sign=URLEncode(base64(HMAC_SHA256(key=secret, data=timestamp+"\n"+secret)))` ts **毫秒**——key/data 相反互抄必错）、限频事实（飞书 100/min code 19021、钉钉 20/min，本地聚合 10 两端安全）、`com.sun.net.httpserver` 假服务三分支测试法——**全部转入 L2 工单作设计输入，本 spec 不再重复**；下表存量地图保留作 L2 的移植素材索引：

**存量对接成果地图（v2.6 增补，2026-11-22 交叉调研核实）**——初判"无既有集成"不完整：停车仓与本机存在三条**应用级**通道链，均已源码核实：

| 存量链路 | 形态 | 载体（已核实） | 状态 |
|---|---|---|---|
| 飞书 sp-monitoring 告警链（NIX-126） | 企业自建应用 im/v1/messages 交互卡片，Alertmanager→adapter.py，token 缓存至过期前 60s | `L3-smart-parking/smart-parking-server/infrastructure/monitoring/feishu-webhook/adapter.py`；123 容器 `sp-monitoring-feishu-webhook-1` | 生产运行中；**SERVICE_NAMES 已含 devicehub→"DeviceHub"**（:28-30）；含 Watchdog 心跳（:25）与 severity 颜色映射（:104） |
| 飞书 feishu-notify 发送器 | 同一应用 text p2p | `~/.local/bin/feishu-notify`（2026-11-21 实测 code 0） | 可用 |
| 钉钉停车统一通知（NIX-409/413/414） | 工作通知直达个人：gettoken（缓存+凭据指纹失效）→ asyncsend_v2，3s×2 超时，errcode≠0 抛出降级 | `platform/notification/provider/DingTalkWorkNotificationProvider.java`（:24 注释、:73 sendUrl、:80 NIX-413 msg.text.content 反写实测 400002） | 假服务单测全覆盖，真实凭据待注入 |


**事件源矩阵（v2.5 系统化——DeviceHub 运维窗口能看到什么；产出=alarm_events 落库+`NOTIFY_REQUEST` 发布）**：

| 事件源 | 触发条件 | 级别 | 复用设施 |
|---|---|---|---|
| 命令终态 | FAILED / EXPIRED（转换即触发，天然一次） | WARN | 状态机（Task 6） |
| 单设备静默 | `last_event_at` 距今 > max(3×expected_report_interval_seconds, 6h)；同设备 6h 去重窗 | WARN | V1 既有列 telemetry_cursor_ms/last_event_at |
| 全体设备静默 | 某网关/project 下全部在线设备同时超窗（平台/网关侧故障特征） | **CRITICAL（@all）** | 同上 + project 分组 |
| 南向集成连续失败 | consecutive_failures ≥ N（默认 10） | **CRITICAL（@all）** | V1 既有列，语义升级复用 |
| 调度心跳 | Reaper 停摆走 **sp-monitoring 现成 Alertmanager→飞书链**（DeviceHub 暴露 /actuator/prometheus 后在 123 加 scrape 配置即可；⚠待核实 123 prometheus 当前是否已在抓 DeviceHub） | — | adapter.py 既有设施 |
| 设备静默恢复 | 曾告警设备重新收到上行 → RESOLVED 通知（INFO） | INFO | alarm_events 状态机 |

**治理边界（v3.1 收缩后）**：DeviceHub 只管事件产生与落库（先落库再发布；风暴聚合在发布侧按 dedup-key + max-per-minute=10 做，低于两平台官方限频）；severity 路由/@全体/插件投递/notification_logs 审计全部归 L2。

**指标暴露（研发团队维护窗口，DeviceHub 侧保留）**：pom 已含 spring-boot-starter-actuator + micrometer-registry-prometheus（pom.xml:67,:103-104），**零依赖改动**，仅 application.yml 暴露 `/actuator/prometheus`；自埋计数器：命令按状态计数/告警发布成败/Reaper 轮次时延/设备静默当前计数。

**明确不做（v3.1 更新，防膨胀）**：DeviceHub 内建通知中心与插件矩阵（**已迁 L2 svc-base 工单 l2/svc-suite#2**）；自建告警中心 UI；短信实现（L2 侧 Channel 枚举占位，供应商未定）与电话；存量 adapter.py/feishu-notify 的退役切换（后续独立工单，涉停车生产链+运维窗口）；外部拨测服务（复用 sp-monitoring Alertmanager 链）；告警规则配置化（阈值/静默窗硬编码配置文件，M0 后按需另议）。

## 6. capabilities 下行能力校验

`registered_devices.capabilities`（JSONB，`V1__init.sql:7`）下发前校验：
```json
{"downlink": true, "deviceClass": "A", "fPort": 10, "commands": ["setTimeSync", "setReportConfig"]}
```
- `downlink` 缺失或 false → 422 `DEVICE_NOT_DOWNLINK_CAPABLE`；
- `command` ∉ `commands` → 422 `COMMAND_NOT_SUPPORTED`；
- `fPort` 为**信息性字段**（v3.5 M0 定案：规则链「构建OC请求参数」硬编码 fPort 10，DeviceHub 不再读取/下发；D2=B 的 10 与硬编码一致）；
- `deviceClass` 仅信息性（当前全系 Class A），为未来 Class C 预留调度语义；
- 存量设备 capabilities 多为 `'{}'`：reconcile 流程（既有）按设备类型模板补全 downlink 段，不手工刷库（v2 补充）。

## 7. 队列与投递（v2 重写：TB persistent RPC 承担，D4=A）

### 7.1 依据

业界三源一致的"每设备队列 + TTL + 重试 + 恢复"模式（详见 [research-class-a-queuing.md](research-class-a-queuing.md)）：ThingsBoard persistent RPC（RpcStatus QUEUED/SENT/DELIVERED/SUCCESSFUL/TIMEOUT/EXPIRED/FAILED/DELETED；DB 持久化；进程重启 loadInFlightRpcs 恢复；设备离线保持 QUEUED 重连补发）、ChirpStack v4 设备队列（flush_queue/is_pending/expires_at）、Azure IoT Hub C2D（50 条 FIFO/Invisible 锁/dead-letter）。选择 TB persistent RPC 作主队列的附加理由：它就在现有链路上（无需新直连）、重启恢复与离线补发开箱即用、REST v2 管理面完整。

### 7.2 DeviceHub 提交与取消

- 提交：`TbClient` 补 `POST /api/rpc/oneway/{tbDeviceId}`，body `{"method":"RawDownlink","params":{"payload":"<完整帧 hex>"},"persistent":true,"expirationTime":<创建时刻+TTL 的 epoch 毫秒>}`（**v3.5 M0 定案 2026-11-23**：共用规则链编码器只认 `CmdCodecEnum` 枚举内 method，`downlink` 的 payload 被静默丢弃（TB 秒级 SUCCESSFUL 但 NS 不入队）；v31 已加 `RawDownlink` 直通条目，fPort/confirmed 由规则链「构建OC请求参数」节点硬编码 10/true，**不再经 RPC 传**；persistent 为 body 布尔字段，**无 ttlMs 字段**，TTL 用 expirationTime 表达）。**用 oneway 而非 twoway**：设备 ACK 是原始上行帧，OC connector 是否将其回填为 RPC response 是黑盒；ACK 识别走 DeviceHub 遥测通道（§5.3）。M0 顺带实测 twoway 行为，若 connector 能回填 response，未来可升级精确关联；
- 取消：`DELETE /api/rpc/persistent/{rpcId}`（§5.1 竞态裁判；Task 3 探测正本 2026-11-22，runbook §3）；
- supersede：对每条被作废命令执行上述 DELETE + 状态转移，再提交新命令；
- 投递失败重试由 TB 侧承担（`ACTORS_RPC_MAX_RETRIES` 默认 5，超时 30s——TB 全局配置**不改**，避免影响同实例其他业务）；耗尽→FAILED；
- 每设备串行：TB device actor 单设备顺序投递（源码实据 toDeviceRpcPendingMap + sequential deferring）；跨设备并行。

### 7.3 Reaper（状态同步与窗口判定，`application/command/`）

单定时任务（30s 可配，ShedLock 留开关）扫 `device_commands` 非终态命令：
1. 查 TB persistent RPC 状态（`GET /api/rpc/persistent/{rpcId}`——Task 3 探测正本 2026-11-22，runbook §3）→ 同步 PENDING/SENT/FAILED/EXPIRED；
2. SENT 且超 ACK 确认窗口（§5.1）→ UNACKED；
3. 不自建发送重试（TB 负责）；不存在"SENT 无主"问题（TB 重启自恢复，v2 消除了 roadmap 的 reaper 缺口）。

**时钟基准（v3.3 修订，2026-11-22 Task 6 实施裁决）**：device_commands 全列 TIMESTAMPTZ；窗口计算统一用**应用注入 Clock（systemClock 单 bean）**单基准，不读数据库 now()——仓内全部时间列由应用侧 `@PrePersist Instant.now()` 写入，读 DB now() 反而制造双时钟源（v2 防 NsClient 两端点两时区的诉求由"单一 Clock 注入"同样达成），测试以固定 Clock 注入满足可测性；单实例部署假设（plan P-3），跨实例时钟偏差随 HA/ShedLock 另议。

### 7.4 备选路径（仅 M0 失败分支启用）

`NsClient` 补 `enqueue(devEui, fPort, dataHex, confirmed, flushQueue)`：`POST /api/devices/{dev_eui}/queue`（ChirpStack org API）。此模式下 §7.2/7.3 的提交/取消/Reaper 逻辑切换实现类，**§4 契约与 §5 状态机不变**。已知限制：CS is_pending 项不可删 → supersede 退化为"只作废本地记录 + 依赖回读兜底"。

## 8. 命令编码（帧格式，固件实据，v2 修正两处）

同步头 `68 6B 74` + special_type（bit0=需应答）+ packSyncNumber(seq)，随后 TLV（type + 定长 value，大端）。

| command | 帧结构 | DeviceHub 侧前置校验（早于固件的 1~1440 丢弃保护） |
| --- | --- | --- |
| `setTimeSync` | `68 6B 74 01 <seq> 80 YY MM DD HH MM SS`（**12B**，v2 修正；**MM=0~11 0-based**，v2 修正） | 时间由服务器生成（UTC+8 墙钟，与固件 `systime` 语义一致），不接受业务传值；副作用：触发立即 GPS 定位+上报 |
| `setReportConfig` | `68 6B 74 01 <seq> 39 <runMode> <i1:u16> <s1h> <s1m> <e1h> <e1m> <i2:u16> <s2h> <s2m> <e2h> <e2m> <idle:u16>`（21B） | runMode∈{0,1}；间隔统一 **1~1440**（v3.6，2026-12-01 用户裁决：与固件范围一致，硬件已确认支持 1 分钟上报；v3.5 及之前平台收窄为 10~1440，理由是 <10min 严重折损电池寿命承诺——控制台对低于 30 分钟的取值仍显示电池警示）；runMode=1 时 HH<24、MM<60，**start≠end**（固件 start==end 语义=永不回落 idle 的永久切换，平台拒绝），两时段跨午夜展开后不得重叠；**runMode=0 时平台将双时段槽 12 字节（i1/s1/e1/i2/s2/e2）置零，type/runMode/idle 保留真实值**（v2.1 评审修订：固件对 runMode=0 仍校验 idle∈[1,1440]，idle 置零必触发 `__config_fail` 静默丢弃；置零槽位防占位值在切回 runMode=1 时复活，固件 F4） |

双时段（runMode=1）为一期范围（D3=B 裁决）；其设备端生效性为条件性结论，以 M0 双时段判决实验终裁（§3 步骤 6）——**UI 侧无论终裁结果先全量实现**（分支B 成立时 livestock 展示口径降级为"已写入，设备端按固件优化进度生效"，不撤功能）。

## 9. 验收标准

**M0（先行单独验收）**：
1. 真机经全链路收到 0x80（串口日志时间翻转证实），或明确记录 TB 路径不可用并给出 NS 直连备选实测结论；
2. persistent RPC 状态流转在 3.105 实例实测通过（提交→QUEUED→投递；TTL 过期→EXPIRED；DELETE 取消）；
3. 生效 FPort 定案并写入 capabilities 种子与 `runbook-downlink.md`；
4. method/params 契约（OC connector 映射的真实要求）成文；
5. ACK 帧可观测性结论（遥测通道 dataHex 可达/不可达 + backup MQTT 备用源实测）；
6. 双时段判决实验结论（分支A/B + 电流旁证），回写 firmware-optimization-requirements.md F1 终态。

**模块**：
7. §4 端点行为与契约一致（含 X-Project 守卫 404、supersede、排队无 409、终态 cancel 409、错误载体含 code）；
8. 状态机全路径单测覆盖（含 UNACKED 窗口、EXPIRED、SUPERSEDED、cancel 竞态以 TB DELETE 结果为准）；
9. `V7__device_commands.sql` 经 dev compose 全新库冒烟跑通（Flyway V1→V7 全序列应用成功；v2.1 评审修订：仓内无 Testcontainers 依赖，验收口径以 plan P-2 为准——单测 mock + dev 冒烟）；
10. 编码器对 §8 两命令的组包有字节级断言单测（含 12B/0-based 月/runMode=0 置零三处 v2 修正点）；
11. Reaper 状态同步与窗口判定单测（含 TB API 故障时的降级：不同步不误判）；
12. `./mvnw verify` 通过；MR 经 /approve 合并，CI 绿；
13. console `#/commands` 监管页走查通过（v2.2）：列表分页/筛选（设备、project、状态、命令类型、时间窗）/行展开详情（payload、tb_rpc_id、correlation_id、failure_reason、时间戳）/在途命令可取消/**终态（FAILED/EXPIRED/UNACKED）一键重发**/30s 自动刷新；内网暴露面记录进 runbook。
14. 失败通知链路走查通过（v2.3→v3.1）：② 轮询观测终态 FAILED/EXPIRED 产生告警一条（同命令去重）、UNACKED 仅提示不告警；console `#/commands` 存在失败行时页顶横幅可见（spec §5.6）。
15. 告警事件发布（v3.1 收缩：IM 触达归 L2）：命令转 FAILED/EXPIRED 各产生一条 alarm_events 落库行 + 一条 `NOTIFY_REQUEST` MQ 消息（载荷含 source/severity/title/body/dedup-key）；MQ 不可用时降级仅落库（日志 WARN，行保持 PENDING），状态机不受影响；风暴聚合：构造 11+ 条/min 终态只产生 10 条+1 条聚合（被归并行 AGGREGATED）；发布成功行 PUBLISHED（v3.2）。
16. `NOTIFY_REQUEST` 载荷契约验收（v3.2，替代 v2.5 钉钉对等验证——通道触达随第 19 条迁 l2/svc-suite#2，DeviceHub 侧无 Notifier）：测试消费者断言消息 JSON——业务字段 source/severity/title/body/dedup-key 齐全（severity ∈ INFO/WARN/CRITICAL）+ 信封字段 eventId/occurredAt/serviceKey（对齐 kernel M6/ADR-001）；同命令多次终态不重复发布同 dedup-key；markdown 卡片/签名/@全体等通道行为由 L2#2 验收覆盖。
17. 运维告警链路（v2.5→v3.1）：模拟单设备静默→WARN 告警+alarm_events 落库+`NOTIFY_REQUEST` 发布；恢复上行→RESOLVED；模拟全体静默/consecutive_failures≥N→CRITICAL（severity 标注，@全体由 L2 投递侧执行）；同设备 6h 内静默告警仅一条。
18. 指标端点（v2.5）：`/actuator/prometheus` 可抓取，命令状态计数/告警发布成败/Reaper 时延指标存在且随操作递增。
19. ~~通知中心插件架构（v3.0）~~ **已迁 L2 svc-base 工单（l2/svc-suite#2，v3.1 分层裁决）**——Registry 择一/插件矩阵/notification_logs/token 缓存/NIX-413 回归等验收条款随迁；DeviceHub 侧仅保留 alarm_events 落库+`NOTIFY_REQUEST` 发布的可观测性（见第 15/17 条）。

## 10. 风险与开放点

### 10.1 风险

| 风险 | 缓解 |
| --- | --- |
| OC connector RPC 映射不可用/假成功（历史教训） | M0 先行（D1=C 核心）；证据五点判定不只看 RPC success；备选 NS 直连（§7.4） |
| 3.105 TB 版本不支持 persistent RPC（REST v2 / DELIVERED 状态为 3.x 后期特性） | M0 证据点 2 先验；失败即触发备选路径决策 |
| ACK 帧不进遥测通道（TB 丢弃不可解码帧） | M0 证据点 c 钉死；不可达则 ACKED 降级、回读兜底（§5.3）；backup MQTT 可作未来旁路 |
| ACK 弱关联在多命令在途时精度损失 | supersede 默认 true（同类单在途）；固件 F3 修复后精确化 |
| TB persistent RPC 无 dead-letter 回收视图 | FAILED/EXPIRED 审计以 device_commands 为准（TB 行留档不清理） |
| 双时段设备端生效性未终裁 | M0 判决实验；UI 先全量、口径随终裁调整（§8） |
| DeviceHub REST 无鉴权（现状，内网部署） | X-Project 守卫挡跨项目误用；一期沿用内网边界（206 端口仅内网可达），二期随管理控制台补内部令牌——**需在 ② 接入时确认网络面** |
| 下行风暴/duty cycle | 一期无批量；`scheduled_at` 预留 |

### 10.2 与 roadmap-commands.md 的偏离清单（v2 声明）

1. 排队语义替代 409 COMMAND_IN_FLIGHT（roadmap:61"后续命令排队"本意，v1 误写 409；D4=A 裁决坐实）；
2. `CANCELLED`→扩展为 CANCELLED+SUPERSEDED 两终态（supersede 是排队语义的必要配套）；
3. `V2__device_commands.sql`→`V7`（迁移序号事实）；
4. ACK 关联：roadmap 的 properties 回执方向按固件实据不成立，改为时间窗+图案匹配（弱关联）；
5. fPort 2→10 默认（D2=B 裁决，合规口径）；
6. 调度模块（application/scheduling/ + 每设备唯一索引）整体取消，由 TB persistent RPC 承担（D4=A）。

## 11. 支撑产物索引

- [research-class-a-queuing.md](research-class-a-queuing.md)：D4 调研（TB/ChirpStack/Azure 三源排队语义，源码级证据）；
- [firmware-scheduling-deep-analysis.md](firmware-scheduling-deep-analysis.md)：F1 条件性复核（睡眠门极性两分支推演+判决实验）；
- [firmware-optimization-requirements.md](firmware-optimization-requirements.md)：D5 固件优化需求（F1~F7，独立立项）；
- [command-dispatch-sequence.html](command-dispatch-sequence.html) / [command-confirm-fallback-sequence.html](command-confirm-fallback-sequence.html)：命令受理→投递→确认/兜底时序图（D6 交付物，4 视口 containment 验证通过）。
