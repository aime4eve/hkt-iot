# 工单① 实施计划 — DeviceHub 命令模块（plan）

> 对应 spec：`docs/features/device-commands/spec.md`（v2，MR !2，merge commit `e476ca99`）
> 议题：l1/hkt-iot #1（Closes）← l3/smart-livestock #22（需求源）
> 状态：**待用户批准** —— 批准后进入编码（AGENTS.md §3 硬性规则）
> 分级：grade::major / type::feature

---

## 1. 目标与范围

**做**：DeviceHub 命令模块一期落地——`setReportConfig`（0x39）与 `setTimeSync`（0x80）两条下行命令的受理、排队（TB persistent RPC）、状态跟踪、回读确认；`expected_report_interval_seconds` 权威化。对应 spec §2 链路、§4 契约、§5 状态机、§7 排队架构（D4=A）。

**不做**（工单②③及后续）：
- livestock server 的 DeviceHubClient 扩展与业务编排（工单②）
- Flutter 牧工 UI（工单③）
- 固件任何改动（D5 裁决：零固件改动，优化项见 `firmware-optimization-requirements.md`）
- TB 全局配置调整（submit strategy 等维持默认，spec §7）
- ACK 匹配**上线启用**（Task 7 以 flag=off 交付，启用等 M0 结论）

## 2. 对 spec 的三处落地修正（写码前发现的既有事实）

| # | spec 原文 | 实际 | 落地处置 |
|---|---|---|---|
| P-1 | §5 "registered_devices **加** expected_report_interval_seconds 列，存量 NULL 显示 —" | 列已存在（`V3__device_type_and_report_interval.sql`）：`INT NOT NULL DEFAULT 3600`，注册时按 deviceType 覆写（capsule 14400 / tracker **60**） | V7 **不再加列**；ACKED 回写即纠偏机制（tracker 现存 60s 是错值，回读确认后自然修正）；UI 侧无需 "—" 分支 |
| P-2 | 验证含 Testcontainers | pom 无 testcontainers（15 个纯 mock 单测先例） | 验证策略=单测（mock）+ `./mvnw verify` + dev 部署冒烟；**不引入**新测试依赖（保持仓库风格） |
| P-3 | Reaper 30s 同步 | pom 无 ShedLock | `@Scheduled` + 单实例部署假设（当前 DeviceHub 单实例）；`devicehub.commands.reaper.enabled` 开关；HA 需求出现时再引 ShedLock（记录在代码注释与 runbook） |

其余按 spec v2 执行，无偏离。

## 3. 任务拆解（Task 0–8，串行推进）

> 执行模式（用户裁决 2026-09-29）：子智能体逐 Task 串行实施 → 每个 Task 过本 Task 验证步骤 → 主智能体评审（对照 spec/plan/lessons-learned）→ 评审意见先评估再修复 → 复核通过才进下一 Task。全部完成后主智能体做端到端验证（§6）。

| Task | 目标与产出 | 新增/改动文件（真实路径，`src/…/com/hkt/devicehub/` 下） | 验证步骤 |
|---|---|---|---|
| **0 基线** | 分支 `feature/device-commands`；本地 `./mvnw verify` 基线绿；读 V1–V6 确认无表名/列名冲突 | 无代码 | `./mvnw verify` exit 0 |
| **1 编码器与 payload 校验** | 0x39/0x80 下行帧编码（spec §8：0x80=12B、MM 0-based 0~11；0x39=21B、runMode=0 双时段 16 字节置零）+ payload JSON schema 校验（§4：runMode 0/1、idle 10–1440、slots ≤2、start≠end、不重叠、单槽复制到槽2） | `application/command/CommandType.java`、`ReportConfigPayload.java`（record+校验）、`DownlinkEncoder.java` | 新增 `DownlinkEncoderTest`（字节级 golden vectors，含边界：10/1440/跨午夜/置零/0-based 月）+ `ReportConfigPayloadTest`（合法/非法用例矩阵）；`./mvnw verify` |
| **2 持久层** | V7 迁移（**仅 device_commands 表**，spec §5 DDL：id/dev_eui→改存 device_id+project/tb_rpc_id UUID/correlation_id 审计号/type/payload JSONB/status/superseded_by 自引用/created_at/updated_at/sent_at/acked_at/expired_at，列类型与实体静态对账）+ 实体/枚举/仓储 | `db/migration/V7__device_commands.sql`、`domain/model/DeviceCommand.java`、`domain/model/DeviceCommandStatus.java`（八态）、`domain/repository/DeviceCommandRepository.java` | 编译过 + `@DataJpaTest` 风格对齐仓内先例（若无先例则 mock repository 单测）；**JSONB 列实体必带 `columnDefinition="jsonb"`**（CI 守护协议 §4） |
| **3 TB 队列适配** | persistent RPC 三操作：提交（POST `/api/v2/rpc/oneway/{tbDeviceId}` body `{persistent:true, ttlMs, params:{fPort, dataHex}}`）、查状态（GET `/api/v2/rpc/persistent/{rpcId}`）、取消（DELETE 同路径）；Port/Adapter 隔离备选实现位 | `application/command/DownlinkQueuePort.java`、`infrastructure/thingsboard/TbDownlinkQueueAdapter.java`（复用 TbClient 的 RestTemplate/认证） | `TbDownlinkQueueAdapterTest`（对齐 `TbClientWriteTelemetryTest` 的 mock HTTP 风格：提交/查询/取消/404/超时分类） |
| **4 编排服务** | CommandService：X-Project 守卫（不符→404 DEVICE_NOT_FOUND）→ 设备存在+capabilities.downlink 校验 → payload 校验 → supersede（在途 PENDING/SENT 作废，默认开）→ 入队+落库 PENDING（同事务边界：先落库后入队，入队失败→FAILED）→ 返回命令号；取消（TB DELETE 原子结果裁决竞态：删成功→CANCELLED，删失败且已 DELIVERED→不可取消 409）；查询（详情/列表，limit 默认 20 上限 100） | `application/command/CommandService.java`、`application/command/CommandException.java`（code 七枚） | `CommandServiceTest`（守卫/校验拒绝/supersede/取消竞态三分支/分页上限 mock 全路径） |
| **5 REST 层** | CommandController 实装替换 501：POST 创建 / GET 列表 / GET 详情 / POST 取消；错误载体统一 `{code,message}`（GlobalExceptionHandler 扩展，保持既有 {status,error,message} 字段并**增列 code**） | `interfaces/CommandController.java`（改）、`interfaces/dto/`（CommandResponse/ListResponse/CancelResponse）、`interfaces/GlobalExceptionHandler.java`（改） | `./mvnw verify` + springdoc 端点快照人工核对（/swagger-ui） |
| **6 Reaper** | 30s 轮询：PENDING→TB 查询（QUEUED 保持/DELIVERED→SENT）/ TTL 到期→EXPIRED / SENT 超过 ACK 窗口（=max(2×当前间隔, 30min)）→UNACKED；ACKED 时回写 expected_report_interval_seconds | `application/command/CommandReaper.java` + `infrastructure/config/` 开关属性 | `CommandReaperTest`（时钟注入 mock：状态迁移矩阵八态全覆盖） |
| **7 ACK 识别（flag off）** | TelemetryFrameDispatcher 挂点：时间窗内匹配 ACK 图案（`68 6B 74 00 ?? FF FF`）→置 ACKED；**默认关闭** `devicehub.commands.ack-matching.enabled=false`（M0 未定）；off 时窗口到期一律 UNACKED | `application/command/AckMatcher.java`、`application/TelemetryFrameDispatcher.java`（挂点） | `AckMatcherTest`（图案/时间窗边界；dispatcher 挂点的单测） |
| **8 种子+文档** | dev 种子：1 台测试 TRACKER capabilities downlink 段（`{"downlink":true,"deviceClass":"A","fPort":10,"commands":["setReportConfig","setTimeSync"]}`，fPort=10 为 D2 默认，M0 后定案）；runbook：M0 六步骤操作+备选 MQTT 抓帧+回滚；README 命令节 | `db/migration/V8__seed_command_caps.sql`（或并入 V7，实现时定）、`docs/runbook-device-commands.md`、`README.md`（改） | `./mvnw verify`；本地起 dev compose 冒烟（flyway 迁移通过=V7/V8 应用成功） |

## 4. M0 并行轨（不阻塞编码，阻塞上线启用）

M0 清单见 spec §3（六步骤：persistent RPC 真机走通 / ACK dataHex 可达性 / 双时段判决实验 / backup MQTT 备用源 / 0x80 副作用观察 / fPort {10,2} 探测）。**等用户排期设备后执行**；产出回写：
- ACK 可达 → Task 7 flag 打开（配置即可，无代码改动）
- 不可达 → UNACKED 为常态终态（语义已兼容：结果未知≠失败）
- fPort 定案 → 种子值更新（一行 SQL）
- 双时段结论 → 回写 `firmware-optimization-requirements.md` F1 终裁

## 5. 风险与回滚

| 风险 | 缓解 |
|---|---|
| TB 3.105 实例 persistent RPC 行为与源码阅读不一致（版本差异） | Task 3 先写**只读探测单测**（对 dev TB 实发一条 persistent 到测试设备，人工确认）；不一致则 Port 层换 NsQueue 适配器（spec §7.4 备选，接口不变） |
| 单实例 Reaper 重启丢窗 | 状态全部落库，重启后 Reaper 从 DB 恢复扫描（无内存态） |
| 0x39 非法值静默丢弃（固件 __config_fail） | payload 前置校验已按固件规则收窄（10–1440/整分/时段不重叠），发送前即拦截 |
| V7 与既有库冲突 | 全新库 dev compose 验证 Flyway 全序列 V1→V7/V8 通过（lessons #20：存量库过≠通过） |

回滚：命令模块无侵入既有遥测链路（Dispatcher 挂点 flag 隔离）；数据库表新增不改动既有列（P-1 后 V7 纯新增）；服务回滚=回退镜像即可。

## 6. 端到端验收（全部 Task 后，主智能体执行）

1. `./mvnw verify` 全绿（既有 15 测试 + 新增全部）
2. dev compose 起服务：Flyway V7/V8 应用成功，swagger 四端点可见
3. 冒烟 curl（dev 种子设备）：POST setReportConfig → 202/命令号；GET 列表/详情；POST 取消；越权 X-Project → 404
4. MR：分支→MR（Closes #1）→ 非作者 /approve → mr-gates 绿 → merge
5. M0 排期提醒用户（上线启用 ACK 匹配与 fPort 定案依赖它）

## 7. 提交规范

- 分支 `feature/device-commands`；每 Task 1–2 个 conventional commit（`feat(command): …`），monorepo 根 .githooks/commit-msg 强制
- monorepo git 操作慢：只 add 指定文件，status/diff 限定路径（既有教训）
- push 显式 `git push gitlab feature/device-commands`（origin=GitHub 镜像勿推错）
