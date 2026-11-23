# 工单① 实施计划 — DeviceHub 命令模块（plan）

> 对应 spec：`docs/features/device-commands/spec.md`（v2.1，MR !2 合并后经本 MR 修订 3 处）
> 议题：l1/hkt-iot #1（Closes）← l3/smart-livestock #22（需求源）
> 状态：**待用户批准** —— 批准后进入编码（工作区改码契约：agent 设计的流程未经用户批准不得写码，2026-09-05 裁决）
> 分级：grade::major / type::feature
> 修订记录：v2（2026-11-22）吸收外部评审（2 P1 + 4 P2 + 4 P3），处置表见 §2b；v3（2026-11-22）用户裁决"补齐命令监管界面缺口，不拖延"——增 Task 9 console 监管页，DDL 口径与 spec §5.2 golden 对齐（预留 scheduled_at 保留、failure_reason VARCHAR(256)、spec 删除 P-1 残留 ALTER）；**v3.1（2026-11-22 m01019 分层裁决）通知中心整体下沉 L2 svc-base（独立工单 l2/svc-suite#2）**——Task 10 收缩为告警事件+`NOTIFY_REQUEST` 发布，原 Task 11/12（插件矩阵）随迁 L2，原 Task 13 改号 11；**v3.4（2026-11-22 用户追裁决：Task 9 选 A 案）**——推翻 v3 Task 9 原文「纯消费 §4 既有 REST 不新建端点」条款（与其"全局命令列表"目标互斥：跨设备视野既有 per-device 端点做不到），新增运维只读端点 `GET /api/v1/commands`，Task 9 改写为「新端点 + console 消费它」，spec §4 表同步加行（标注 console/ops only，工单②不消费）

---

## 1. 目标与范围

**做**：DeviceHub 命令模块一期落地——`setReportConfig`（0x39）与 `setTimeSync`（0x80）两条下行命令的受理、排队（TB persistent RPC）、状态跟踪、回读确认；`expected_report_interval_seconds` 权威化；**命令监管视图（console `#/commands`，v3 用户裁决增补）**；**告警事件产生与 `NOTIFY_REQUEST` MQ 发布（v3.1 分层裁决：通知中心本体在 L2 svc-base，DeviceHub 只产事件）**。对应 spec §2 链路、§4 契约、§5 状态机、§7 排队架构（D4=A）、§1 范围内末行。

**不做**（工单②③及后续）：
- livestock server 的 DeviceHubClient 扩展与业务编排（工单②）
- Flutter 牧工 UI（工单③）
- 固件任何改动（D5 裁决：零固件改动，优化项见 `firmware-optimization-requirements.md`）
- TB 全局配置调整（submit strategy 等维持默认，spec §7）
- ACK 匹配**上线启用**（Task 7 以 flag=off 交付，启用等 M0 结论）
- **通知中心与插件矩阵（v3.1 迁 L2 svc-base 工单 l2/svc-suite#2：SPI/Registry/六插件/notification_logs/MQ 消费 `NOTIFY_REQUEST`/L3 REST）**

## 2. 对 spec 的三处落地修正（写码前核实的既有事实）

| # | spec 原文 | 实际 | 落地处置 |
|---|---|---|---|
| P-1 | §5 "registered_devices **加** expected_report_interval_seconds 列，存量 NULL 显示 —" | 列已存在（`V3__device_type_and_report_interval.sql`）：`INT NOT NULL DEFAULT 3600`，注册时按 deviceType 覆写（capsule 14400 / tracker **60**） | V7 **不再加列**；ACKED 回写即纠偏机制（tracker 现存 60s 是错值，回读确认后自然修正）；UI 侧无需 "—" 分支 |
| P-2 | 验收含 Testcontainers | pom 无 testcontainers（现有 18 测试类 / 约 140 用例，纯 mock 先例） | 验证策略=单测（mock）+ `./mvnw verify` + dev 部署冒烟；**不引入**新测试依赖（保持仓库风格）；spec §9.9 已出 errata（v2.1） |
| P-3 | Reaper 30s 同步 | pom 无 ShedLock | `@Scheduled` + 单实例部署假设（当前 DeviceHub 单实例）；`devicehub.commands.reaper.enabled` 开关；HA 需求出现时再引 ShedLock（记录在代码注释与 runbook） |

## 2b. 评审处置表（2026-11-22 评审意见 → 决定）

| 发现 | 级别 | 处置 |
|---|---|---|
| ACK 窗口公式 spec/plan 两版打架（60min vs 30min 地板） | P1 | **定案 `2×max(命令前设备期望间隔, 本次设定间隔, 1800s)`**（spec 结构胜出并补旧间隔项）：投递时延由设备**当前（旧）**上报节奏决定——把 60min 设备改密为 10min 时，下一次可投递窗口最远在旧周期之后，仅按新值判窗必然提前误判 UNACKED。UNACKED=结果未知非失败，宁晚勿早。spec §5.1 与本 plan Task 6 已同步 |
| "runMode=0 双时段 16 字节置零" 与固件冲突 | P1 | **事实修正：置零范围=双时段槽 12 字节**（i1/s1/e1/i2/s2/e2）；type=0x39、runMode=0、idle=真实有效值保留——固件 runMode=0 分支仍校验 idle∈[1,1440]，idle 置零必 `__config_fail` 静默丢弃且 P-1 回写纠偏对 runMode=0 永失效。spec §8 与 Task 1 已同步；golden vectors 增补非法用例 |
| TB API 路径/字段名（`/api/v2/rpc/*`、`ttlMs`）按文档编码可能 404 | P2 | Task 3 **首步=对 3.105 实测**：探测 v2 RPC API 可用性 + 从实例 swagger/openapi 抓请求体字段正本（`ttlMs`/`expirationTime` 争议由 swagger 定案）；若实例版本无 v2 persistent → 记录版本门槛，升级 TB 或走 NS 备选（Port 接口不变）。M0 定案标注保留 |
| Task 3 探测定案（2026-11-22，b06e44b1 / runbook §2–§5） | — | 路径前缀与字段正本已实测钉死：前缀=`/api/rpc`（**`/api/v2/rpc` 不存在**）、persistent 为 body 布尔字段、**无 `ttlMs`**（TTL=expirationTime epoch ms）、错误体两种形状（JSON errorCode 32 / 纯文本 device-not-found）、TB 3.8.0 无需升级；spec §2/§3/§5.1/§7 已同步回写。仅 **M0-2 剩余**（已投递 RPC 的 DELETE 行为待真机，spec §5.1 ⚠M0-2 标注） |
| spec §9.9 Testcontainers 验收 vs plan P-2 | P2 | spec §9.9 已出 errata（v2.1）：dev compose 全新库冒烟替代 |
| 入队失败契约缺口（202 返回值 / NULL 僵尸 PENDING） | P2 | **定案**：① TB 入队调用失败（网络/5xx）→ 落库行置 `FAILED(failure_reason)`，HTTP 返回 `503 COMMAND_QUEUE_UNAVAILABLE`，客户端重试即新命令（FAILED 终态不复活）；② 落库后入队前 crash 留 `tb_rpc_id IS NULL` 的 PENDING → Reaper 对创建超过 2min 且 tb_rpc_id 为 NULL 的行**重投一次**（0x39/0x80 设备端均为幂等写，重投安全），再败→FAILED。写入 Task 4/6 |
| plan Task 2 列清单 vs spec §5.2 DDL 漂移 | P2 | **DDL golden source = spec §5.2 原样**（含预留 `scheduled_at` NULL 列、`failure_reason VARCHAR(256)`，v3 对齐：不再"追加/删除"任何列）；spec §5.2 中 v1 残留的 `ALTER TABLE … ADD expected_report_interval_seconds` 已删（v2.2，P-1） |
| "既有 15 测试" 数字不准 | P3 | 已改 18 类/约 140 用例（§2 P-2） |
| 0x39 有效写入同样立即触发一次上报（gps_stamp=Timestamp） | P3 | 写入 runbook/M0 观测要点（对验证反而利好：改完很快看到回读帧） |
| cancel 遇 TB 404（rpc 已 EXPIRED/DELETED）未定义 | P3 | **定案：404→CANCELLED（幂等取消）**——目标已不在队列，取消语义达成；写入 Task 4 |
| "AGENTS.md §3" 引用在 hkt-iot 仓指向不明 | P3 | 改引"工作区改码契约（2026-09-05 用户裁决）"（本文件头） |
| MR 描述应附工单完成结果清单（11-21 裁决） | P3 | 本 MR 描述已补；后续实现 MR 沿用 |
| Task 9 两条款互斥（v3 原文：全局命令列表 vs 纯消费既有 REST 不新建端点）——**2026-11-22 用户追裁决：A 案** | — | **定案：推翻「不新建端点」约束，新增运维只读端点 `GET /api/v1/commands`**（console/ops only，工单②不消费，contract 不动）——X-Project 头必填（缺失 400 MISSING_PROJECT_HEADER，同 §4 守卫）；列表视野=X-Project 对应 project 的设备（JPQL join registered_devices）；deviceId 可选筛选（不属于该 project→空结果不泄露，列表类筛选不 404）；status 逗号多值同既有口径；command 筛选（setTimeSync\|setReportConfig，非法值 400 旧载体）；from/to ISO-8601 createdAt 窗口含头含尾；limit 默认 20 上限 100、offset 行偏移（复用 OffsetPageRequest）；createdAt 倒序；响应=既有 ListResponse\<CommandListItemResponse\> 同款投影。spec §4 表加行 + 本表本行 + Task 9 行改写（v3.4） |

## 3. 任务拆解（Task 0–11，串行推进）

> 执行模式（用户裁决 2026-09-29）：子智能体逐 Task 串行实施 → 每个 Task 过本 Task 验证步骤 → 主智能体评审（对照 spec/plan/lessons-learned）→ 评审意见先评估再修复 → 复核通过才进下一 Task。全部完成后主智能体做端到端验证（§6）。

| Task | 目标与产出 | 新增/改动文件（真实路径，`src/…/com/hkt/devicehub/` 下） | 验证步骤 |
|---|---|---|---|
| **0 基线** | 分支 `feature/device-commands`；本地 `./mvnw verify` 基线绿；读 V1–V6 确认无表名/列名冲突 | 无代码 | `./mvnw verify` exit 0 |
| **1 编码器与 payload 校验** | 0x39/0x80 下行帧编码（spec §8 v2.1：0x80=12B、MM 0-based 0~11；0x39=21B、**runMode=0 时双时段槽 12 字节置零、type/runMode/idle 保留真实值**）+ payload JSON schema 校验（§4：runMode 0/1、idle 10–1440、slots ≤2、start≠end、不重叠、单槽复制到槽2） | `application/command/CommandType.java`、`ReportConfigPayload.java`（record+校验）、`DownlinkEncoder.java` | 新增 `DownlinkEncoderTest`（字节级 golden vectors：合法全矩阵 + **非法用例**（idle=0/>1440、runMode=0 置零后帧快照、0-based 月、跨午夜槽））+ `ReportConfigPayloadTest`；`./mvnw verify` |
| **2 持久层** | V7 迁移：**DDL 以 spec §5.2 为 golden source 原样落地**（tb_rpc_id UUID / correlation_id 审计号 / 预留 scheduled_at NULL / failure_reason VARCHAR(256) / superseded_by 自引用 / status 八态 CHECK），**不改 registered_devices**（间隔列 V3 已建，P-1） | `db/migration/V7__device_commands.sql`、`domain/model/DeviceCommand.java`、`domain/model/DeviceCommandStatus.java`（八态）、`domain/repository/DeviceCommandRepository.java` | 编译过 + repository 行为 mock 单测；**JSONB 列实体必带 `columnDefinition="jsonb"`**（CI 守护协议 §4 静态对账） |
| **3 TB 队列适配** | **首步=对 3.105 实测**：探测 `/api/v2/rpc/*` persistent 可用性 + 从实例 swagger 抓请求体字段正本（定 `ttlMs` vs `expirationTime` 等）；随后实现三操作（提交 persistent oneway / 查状态 / DELETE 取消）；Port/Adapter 隔离 NS 备选位 | `application/command/DownlinkQueuePort.java`、`infrastructure/thingsboard/TbDownlinkQueueAdapter.java`（复用 TbClient 的 RestTemplate/认证） | 探测记录（实例版本+可用端点+字段名）写入 `docs/runbook-device-commands.md`；`TbDownlinkQueueAdapterTest`（对齐 `TbClientWriteTelemetryTest` mock HTTP 风格：提交/查询/取消/**404**/超时分类） |
| **4 编排服务** | CommandService：X-Project 守卫（不符→404 DEVICE_NOT_FOUND）→ 设备存在+capabilities.downlink 校验 → payload 校验 → supersede（在途 PENDING/SENT 作废，默认开）→ **先落库 PENDING 再入队**（落库时写 `expected_interval_at_creation` 快照=当时设备期望间隔，v3.2）；入队失败→行置 FAILED(failure_reason)+返回 503 COMMAND_QUEUE_UNAVAILABLE；取消（TB DELETE 原子结果裁决：删成功→CANCELLED；**TB 404→CANCELLED（幂等）**；已投递不可删→409 COMMAND_ALREADY_DELIVERED）；查询（详情/列表，limit 默认 20 上限 100） | `application/command/CommandService.java`、`application/command/CommandException.java`（code 八枚，v3.2 补 `COMMAND_QUEUE_UNAVAILABLE`） | `CommandServiceTest`（守卫/校验拒绝/supersede/**入队失败 503+FAILED**/取消三分支含 404 幂等/分页上限 mock 全路径） |
| **5 REST 层** | CommandController 实装替换 501：POST 创建 / GET 列表 / GET 详情 / POST 取消；错误载体统一 `{code,message}`（GlobalExceptionHandler 扩展，保持既有 {status,error,message} 字段并**增列 code**） | `interfaces/CommandController.java`（改）、`interfaces/dto/`（CommandResponse/ListResponse/CancelResponse）、`interfaces/GlobalExceptionHandler.java`（改） | `./mvnw verify` + springdoc 端点快照人工核对（/swagger-ui） |
| **6 Reaper** | 30s 轮询：PENDING→TB 查询（QUEUED 保持/DELIVERED→SENT）/ TTL 到期→EXPIRED / SENT 超过 ACK 窗口（**v2.1/v3.2：`2×max(快照列 expected_interval_at_creation, 新设定, 1800s)`**——不读设备当前列，避免 ACKED 回写后漂移）→UNACKED；**僵尸清扫：tb_rpc_id NULL 且创建>2min → 重投一次，再败→FAILED**；ACKED 时回写 expected_report_interval_seconds | `application/command/CommandReaper.java` + `infrastructure/config/` 开关属性 | `CommandReaperTest`（时钟注入 mock：状态迁移矩阵八态 + 僵尸重投 + 窗口公式边界用例全覆盖） |
| **7 ACK 识别（flag off）** | TelemetryFrameDispatcher 挂点：时间窗内匹配 ACK 图案（`68 6B 74 00 ?? FF FF`）→置 ACKED；**默认关闭** `devicehub.commands.ack-matching.enabled=false`（M0 未定）；off 时窗口到期一律 UNACKED | `application/command/AckMatcher.java`、`application/TelemetryFrameDispatcher.java`（挂点） | `AckMatcherTest`（图案/时间窗边界；dispatcher 挂点的单测） |
| **8 种子+文档** | dev 种子：1 台测试 TRACKER capabilities downlink 段（`{"downlink":true,"deviceClass":"A","fPort":10,"commands":["setReportConfig","setTimeSync"]}`，fPort=10 为 D2 默认，M0 后定案）；runbook：M0 六步骤操作+**0x39 写入即触发一次上报（观测利好）**+备选 MQTT 抓帧+回滚；README 命令节 | `db/migration/V9__seed_command_caps.sql`（**v2.6 定死**：V8 已被 alarm_events 占用，不并入）、`docs/runbook-device-commands.md`、`README.md`（改） | `./mvnw verify`；本地起 dev compose 冒烟（flyway 迁移通过=V7/V8/V9 应用成功） |
| **9 命令监管页（v3 用户裁决增补；v3.4 A 案改写：新端点 + console 消费它）** | **后端（v3.4 A 案）**：新增运维只读端点 `GET /api/v1/commands`（跨设备全局列表，规格见 §2b 定案行：X-Project 守卫/project 视野 join registered_devices/deviceId·status·command·from-to 筛选/OffsetPageRequest 分页/createdAt 倒序/ListResponse 同款投影）+ CommandService.listAll；**console**：SPA 增 `#/commands` 视图消费该端点：全局命令列表（分页页脚）+筛选栏（X-Project 选择器 LIVESTOCK\|PARKING 默认 LIVESTOCK、设备号、状态多选、命令类型、时间窗）+行展开详情（payload JSON 美化、tb_rpc_id、correlation_id、failure_reason、supersededBy、expectedIntervalAtCreation、全时间戳）+八态徽标（复用既有设计令牌：ACKED=--ok / UNACKED·EXPIRED=--warn / FAILED=--danger / PENDING·SENT=--accent / CANCELLED·SUPERSEDED=--text-dim）+**失败通知横幅（v2.3）：存在 FAILED/EXPIRED 行时页顶显示统计横幅（N 条失败，含跳筛选链接）——ops 侧兜底观测，业务侧告警归 ②（spec §5.6）**+在途命令取消（确认弹层→POST cancel）+**终态行（FAILED/EXPIRED/UNACKED）"重发"按钮（POST 同 payload 新命令；在途旧命令由 supersede 作废；0x39/0x80 设备端幂等写，重复下发无副作用）**+30s 自动刷新（筛选变化即刷）；所有命令请求必带 X-Project 头；**不做终态后自动补发**（ACK 匹配未启用期间窗口到期≠失败，自动补发会把每条命令放大成 N 次空口下发，Class A 空口/电池/duty 不允许；M0 后如需可作配置项另议） | `application/command/CommandService.java`（listAll）、`domain/repository/DeviceCommandRepository.java`（@Query JPQL 两条：可选筛选 `(:x IS NULL OR …)` 形态、参数名避开保留字、状态筛选成对双方法）、`interfaces/CommandController.java`（listAll+参数解析，springdoc 对齐）、`src/main/resources/static/console/index.html`（改，单文件 SPA 内加视图+hash 路由；ConsoleWebConfig 无需动） | CommandServiceTest 增 listAll 守卫/筛选收敛/分页上限用例（mock）；Controller 无测试先例照旧不造；`./mvnw verify`；**JPQL 语义正确性 mock 无法验证——部署后首查验证（runbook §10 2b curl）**；console 浏览器走查（列表渲染/筛选组合/行展开/取消流/**重发流**/自动刷新）对照 spec §9 第 13 条——本机无 docker 起不了服，**部署后执行**；内网暴露面记入 runbook |
| **10 告警事件与 `NOTIFY_REQUEST` 发布（v3.0→v3.1 收缩：通知中心本体迁 L2 svc-base 工单 l2/svc-suite#2）** | alarm_events **V8 单表**（source/severity/device_id 可空/project/title/detail JSONB/status(PENDING,PUBLISHED,AGGREGATED,SUPPRESSED)——PUBLISHED=NOTIFY_REQUEST 发布成功（v3.2），spec §5.6）+ `AlarmEventPublisher`（RocketMQ `NOTIFY_REQUEST` 发布器：载荷 source/severity/recipient/channel-hints/title/body/dedup-key，信封对齐 kernel M6 eventId）+ 命令终态/静默事件产生接线（异步：失败仅 WARN，MQ 不可用降级仅落库）+ 风暴聚合（dedup-key+max-per-minute=10） | `domain/alarm/AlarmEvent.java`+repository、`application/alarm/AlarmEventPublisher.java`、`infrastructure/mq/NotifyRequestProducer.java`（复用既有 RocketMQ 生产配置）、V8 迁移（单表）、application.yml（topic+开关） | `AlarmEventPublisherTest`（落库后发布/降级仅落库/聚合 11→10+1）+ V8 真库插入用例（lessons #19）+ `./mvnw verify` |
| **11 设备静默与健康监控（v2.5 增补，v3.0 改号，v3.1 再改号）** | 挂 Reaper 同一调度：单设备静默扫描（last_event_at > max(3×期望间隔, 6h)，同设备 6h 去重）→WARN；project 分组全体静默→CRITICAL（@全体由 L2 投递侧执行，本侧标 severity）；consecutive_failures≥10→CRITICAL；曾告警设备恢复上行→RESOLVED(INFO)；**告警产出接 Task 10（alarm_events 落库+`NOTIFY_REQUEST` 发布）**；指标暴露（actuator+prometheus 已在 pom 仅配 yml：命令状态计数/告警发布成败/Reaper 时延/静默计数） | `application/alarm/DeviceSilenceMonitor.java`（并入 Reaper 调度或独立 @Scheduled）+ application.yml 指标暴露配置 | `DeviceSilenceMonitorTest`（时钟注入：单设备/全体/恢复/去重窗/阈值边界）+ `./mvnw verify` + 指标端点本地抓取验证（curl /actuator/prometheus grep 指标名）；**Reaper 停摆拨测复用 sp-monitoring Alertmanager 链（v2.6：123 加 scrape 配置即可，⚠待核实是否已在抓 DeviceHub；runbook 记录接入步骤）**；v3.2 过渡期 IM 桥接（可选）：Alertmanager 规则亦可消费本 Task 命令/告警指标临时触达飞书（L2#2 上线后拆除，runbook 记拆除条件；代价=告警口径临时分裂为已知项） |

## 4. M0 并行轨（不阻塞编码，阻塞上线启用）

M0 清单见 spec §3（六步骤：persistent RPC 真机走通 / ACK dataHex 可达性 / 双时段判决实验 / backup MQTT 备用源 / 0x80 副作用观察 / fPort {10,2} 探测）。**等用户排期设备后执行**；产出回写：
- ACK 可达 → Task 7 flag 打开（配置即可，无代码改动）
- 不可达 → UNACKED 为常态终态（语义已兼容：结果未知≠失败）
- fPort 定案 → 种子值更新（一行 SQL）
- 双时段结论 → 回写 `firmware-optimization-requirements.md` F1 终裁
- TB API/字段实测结论（Task 3 首步）→ **已回写**（2026-11-22，§2b 探测定案行 + runbook §2–§5 + spec §2/§3/§5.1/§7 路径与字段正本）；M0-2（已投递 RPC 的 DELETE 行为）真机复核后回写 spec §5.1

## 5. 风险与回滚

| 风险 | 缓解 |
|---|---|
| TB 3.105 实例 persistent RPC 行为与源码/文档不一致（版本差异、`ttlMs`/`expirationTime` 字段名） | **Task 3 首步即实测探测**（v2 API 可用性+swagger 字段正本），不一致则 Port 层换 NsQueue 适配器（spec §7.4 备选，接口不变） |
| 单实例 Reaper 重启丢窗 | 状态全部落库，重启后 Reaper 从 DB 恢复扫描（无内存态） |
| 0x39 非法值静默丢弃（固件 __config_fail） | payload 前置校验已按固件规则收窄（10–1440/整分/时段不重叠/idle 恒有效），发送前即拦截 |
| V7 与既有库冲突 | 全新库 dev compose 验证 Flyway 全序列 V1→V9 通过（lessons #20：存量库过≠通过） |

回滚：命令模块无侵入既有遥测链路（Dispatcher 挂点 flag 隔离）；数据库表新增不改动既有列（P-1 后 V7 纯新增）；服务回滚=回退镜像即可。

## 6. 端到端验收（全部 Task 后，主智能体执行）

1. `./mvnw verify` 全绿（既有 18 类测试 + 新增全部）
2. dev compose 起服务：Flyway V7/V8/V9 应用成功（v3.2 补 V9，对齐 Task 8 与风险表），swagger 四端点可见
3. 冒烟 curl（dev 种子设备）：POST setReportConfig → 202/命令号；GET 列表/详情；POST 取消；越权 X-Project → 404
4. console `#/commands` 监管页浏览器走查（spec §9 第 13 条：列表/筛选/详情/取消/重发/自动刷新/失败横幅）
4b. 告警事件链（spec §9 第 15/17 条）：命令转 FAILED/EXPIRED → alarm_events 落库 + `NOTIFY_REQUEST` 消息经测试消费者验证载荷字段
5. MR：分支→MR（Closes #1，描述附完成结果清单）→ 非作者 /approve → mr-gates 绿 → merge
6. M0 排期提醒用户（上线启用 ACK 匹配与 fPort 定案依赖它）

## 7. 提交规范

- 分支 `feature/device-commands`；每 Task 1–2 个 conventional commit（`feat(command): …`），monorepo 根 .githooks/commit-msg 强制
- monorepo git 操作慢：只 add 指定文件，status/diff 限定路径（既有教训）
- push 显式 `git push gitlab feature/device-commands`（origin=GitHub 镜像勿推错）
- MR 描述附工单完成结果清单（2026-11-21 裁决）
