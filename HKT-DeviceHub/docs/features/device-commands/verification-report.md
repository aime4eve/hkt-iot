# DeviceHub 命令模块 dev 端到端验证报告

> run：`20261123-e2e`｜日期：2026-11-23｜执行：zcode（按 2026-11-23 修复指令）
> 证据目录：`docs/features/device-commands/verification/20261123-e2e/`（state.json / summary.md / RPC·帧·MQ·截图证据，无凭据）
> 分支：`feature/device-commands` @ `c95bae09`+（Phase 1 修复 8c09e6e6 / f483186c / 8f1754cb / 1efea4ee / 81ff03d5 / c95bae09）

## 一、修复（第一阶段，11 项全落地）

| # | 级别 | 修复内容 | commit |
|---|---|---|---|
| A1 | 联调阻塞 | 提交契约改 `RawDownlink` + `params={"payload":"<完整帧 hex>"}`；fPort/confirmed 不再传（规则链硬编码） | 8c09e6e6 |
| A2 | 部署 | compose 透传全部 `DEVICEHUB_COMMANDS_*` / `DEVICEHUB_ALARM_*`（12 键） | 8c09e6e6 |
| A3 | 顺手 | NS_BASE_URL 默认去 `:8080` | 8c09e6e6 |
| B1 | P0 | Reaper SENT→UNACKED 改 CAS（`WHERE status='SENT'`），matcher 先 ACKED 时 Reaper 退让，不再整实体盖回 | f483186c |
| B2 | P0 | 期望间隔回写改列级 `UPDATE RegisteredDevice SET expectedReportIntervalSeconds=…`；Reaper 增幂等对账（ACKED 0x39 行设备列≠idle×60→补写）；TbRestBackfillChannel 未动（另立工单） | f483186c |
| B3 | P1 | ACK 归属改 FIFO-最旧（`OrderBySentAtAsc` + `SentAtIsNotNull` 防 NULLS FIRST 堵死）；WS+REST 双投递按 frameId 去重（LRU 4096）；ACK 帧 `==7` 字节 | f483186c |
| B4 | P1 | AckMatcher javadoc / runbook §12 / spec §5.3 按修复后真实行为重写 | f483186c |
| C1 | P1 | project CRITICAL 去重加 `deviceId IS NULL` + 仅计 PUBLISHED/AGGREGATED；V8 补 (source,project,created_at) 索引（未应用过，原地改）；两轮扫描测试 | 8f1754cb |
| C2 | P1 | 命令事件 dedup-key `cmd:<rowId>`→`cmd:<deviceId>`；re-seed 排除当前行；11 条不同命令失败→10 发布+1 聚合（真库实证） | 8f1754cb |
| C3 | P1 | 去重只计 PUBLISHED/AGGREGATED；Reaper 每轮补发 PENDING（≤20 行/轮、≥60s 间隔、>1h→SUPPRESSED 记 detail）；`devicehub.alarm.pending` gauge | 8f1754cb |
| C4 | P1 | MQ 发布移独立有界线程池（单 worker+200 队列，满→留 PENDING）；REST 线程与 scheduling-1 不再承载 | 8f1754cb |
| D1 | P1 | 两个列表排序加 `id DESC` 兜底（同毫秒翻页不丢行重行） | 1efea4ee |
| D2 | P1 | console 五处：展开详情随刷新失效重拉 / in-flight+请求序号 / `document.hidden` 跳轮询 / deviceId 非数字行内提示 / 契约文档重发行 | 1efea4ee |
| D3 | P1 门禁 | **真库门禁抓到两个 mock 永远测不出的缺陷并修复**：①全局列表 JPQL 可选筛选 null 绑定在 PG 报 42P18 → 改 native + `CAST(:x AS type)`；②Pageable sort（驼峰 createdAt）被 Spring 原样拼进 native SQL 报 42703 → native 路径传 unsorted pageable、排序由 SQL 自带 ORDER BY 承担 | 81ff03d5 / c95bae09 |
| E | P2 | 追踪器期望间隔默认 60→1800（DeviceHubProperties + V9 种子）；AlarmEvent.createdAt 改注入 Clock；channelHints 空数组 | 8f1754cb/1efea4ee |

`./mvnw verify`：**342 用例 0 失败**（基线 333 + 新增，全程多次独立复跑）。

## 二、验证（第二阶段，dev 206 真实环境）

### 结论总表

| 层 | 内容 | 结果 |
|---|---|---|
| L0 | 门禁（ssh 206 / verify / TB 可达） | **3/3 PASS** |
| L1 | 全新 schema Flyway V1→V9（一次性容器，跑完即删） | **3/3 PASS**（V-01.1 九行全 success；V-01.2 public 未受影响） |
| L2 | dev 部署 + 迁移升级 + swagger + REST 契约 | **12/12 PASS**（V7/V8/V9 应用；五操作无 501；A2 透传 5 键；V-10~V-19 全过含反泄露同文 404/六例 422/翻页稳定 30 行无重丢） |
| L3 | 失败路径与告警 | **8/8 PASS**（503+FAILED 行；alarm_events 落库；重发新行+旧行不变；风暴聚合 **10 发布+1 聚合**（多次触发累计 pub=20/agg=20）；静默 WARN→RESOLVED；MQ 消息体经 mqadmin 消费组取证 119KB） |
| L4 | 真机端到端 | **状态机侧全通；设备实际已收帧并生效**——当时定性为"环境侧 BLOCKED"有误，UNACKED 真因是 ACK 识别缺陷（N-3，已修，见「N-3 修复与验证」节） |
| L5 | console Playwright 走查 | **5/5 PASS**（列表/徽标/按钮可见性/行展开/截图×4；浏览器零报错） |
| L6 | 指标与恢复 | **3/3 PASS**（五指标族全暴露；两台真机恢复 runMode=0 idle=30） |

### L4 真机定性（重要，2026-11-23 更正）

**DeviceHub 侧每一环都正确**（真库实证）：202→TB RPC `SUCCESSFUL` + `method=RawDownlink` + OC body 内嵌完整帧（`{"type":"HEX","fport":10,"confirmed":true,"payload":"686B…"}`，与 M0 回归（00:16 CST，真机收到）**逐字节同形状**）→60s 内 SENT→supersede 链 264→265→266（superseded_by 正确串联）→2s cancel 200 CANCELLED+TB 404→再 cancel 409→窗口到期 UNACKED→interval 写回 1800。

> **更正（2026-11-23 追查）**：本报告原判定"设备未收到帧、环境侧（网关→NS）BLOCKED"**不成立**。TB 遥测帧清单证明设备已收到并全部生效：02:18–04:02 与 09:50 两轮命令对应的设备均回 ACK 帧并即时上报（D2 收到 idle=20 命令后曾按 20 分钟节奏上报、随后按恢复命令回到 30 分钟节奏）。上行节奏与 ACK 帧都在——只是 DeviceHub 没识别出来。

**UNACKED 真因 = ACK 识别缺陷（N-3 重新定性，本报告 §三）**：`TbFrameNormalizer` 对带权威 `result` 的帧一律 `dataHex=null`，而 ACK 帧恰是"解码成功但 properties 为空"的帧 → 事件永远不带原始 hex → `AckMatcher` 无从匹配（flag 开启也不生效，开关只控制 matcher 运行、不解决输入缺 hex）。修复见「N-3 修复与验证」节；当时观察到的"上行 30 分钟等距无破拍"是因为遥测查询窗口与即时上报时点错位，非设备未收到帧。

V-45（假设备 UNACKED）：见 §四（运行中回填）。

## 三、新发现的缺陷

| # | 位置 | 现象 | 处置 |
|---|---|---|---|
| N-1 | `DeviceCommandRepository.searchAll/searchAllWithStatuses` | 全局列表 JPQL 可选筛选 null 绑定在 PG 报 42P18 | ✅ 已修（native+CAST，D3） |
| N-2 | 同上（Pageable sort） | Spring 把驼峰 sort 原样拼进 native SQL 报 42703 | ✅ 已修（unsorted pageable，SQL 自带 ORDER BY） |
| N-3 | `TbFrameNormalizer`（REST+WS 两通道） | ACK 帧"解码成功但 properties 为空"→ 事件 `dataHex=null` → `AckMatcher` 永不匹配，命令停在 SENT/UNACKED（2026-11-23 追查更正：设备实际已收帧并回 ACK，非环境侧投递问题） | ✅ 已修（方案 A：事件在 TB 存有原始 hex 时始终携带 `dataHex`；WS 补全事件，见「N-3 修复与验证」节） |
| N-4 | RPC GET 响应形状 | `request.method` 不存在，method 在 `request.body.method`；params 被规则链改写为 OC 线格式（M0 §5.3 预言证实） | ✅ 脚本断言已按真实形状修正；spec §5.1/§7.2 契约正文无影响（DeviceHub 不读回该形状） |

## 四、未验证 / BLOCKED 项

- **V-45 假设备 UNACKED**：以真机 UNACKED 行作替代证据关闭（PASS，见 §四 V-45 条目）；假 TB 设备路径 BLOCKED（TB 网关不响应伪造设备的 RPC，无 DELIVERED，环境域）；假设备 TB/DeviceHub 行已清理
- **V-40~V-44 的 ACKED 闭环**：当时因命令停在 SENT/UNACKED 而 BLOCKED，2026-11-23 追查定性为 N-3（ACK 识别缺陷，非环境投递问题）；修复与真机复验见「N-3 修复与验证」节。
- ACK 匹配 flag 开启（`DEVICEHUB_COMMANDS_ACK_MATCHING_ENABLED=true`）：dev `.env` 已含该键（勿删）。

## N-3 修复与验证（2026-11-23，分支 `fix/telemetry-frame-raw-hex`）

**根因**（逐行核实）：`TbFrameNormalizer.normalizePage`/`normalizeWsPoint` 对带权威 `result` 的帧建事件时 `dataHex=null`，2s 窗口内的 `dataHex` 点被当作"同一帧"跳过；ACK 帧是"解码成功但 `decodeData.properties` 为空"的帧 → 事件永远不带 hex → `AckMatcher.uplinkBytes` 为 null → 永不匹配。`DEVICEHUB_COMMANDS_ACK_MATCHING_ENABLED=true` 不生效——开关只控制 matcher 是否运行。

**修法（用户裁决方案 A，遥测契约增量变更，下游无需改动）**：TB 存有原始 hex 时事件始终携带 `dataHex`——REST 通道每个 result 帧就近附着窗口内未占用的 hex 点；WS 通道 result 先发时，晚到的 hex 点以**同 frameId** 发补全事件（消费方按 frameId 幂等去重，DeviceHub 内部 AckMatcher 以之为 ACK 输入）。`docs/telemetry-event-contract.md` 变更记录已登记（version 仍为 1）。

**下游兼容核查（只读）**：livestock `DeviceHubChannelConsumer`——ACK 帧（properties 空 + dataHex）会多走一次 `decodeDataHexFallback`，7 字节 ACK 解不出 readings → 仍按 "undecodable frame" WARN 丢弃，无数据写入（与修复前行为一致）；正常帧的补全事件按 `(device_id, report_time)` 去重。parking `DeviceHubChannelConsumer`——properties 优先，ACK 帧 fallback `ParkingTlvParser.parseHex` 返回 null → `recordParseFailure`+ACK 丢弃，无数据写入；补全事件由 `TelemetryDedupApplicationService` 按 frameId 去重。两下游均无重复写入、无新失败路径。

**验证（V-80~V-84，设备 57，2026-11-23 11:02 窗口）**：证据 `docs/features/device-commands/verification/20261123-ack/`。

| 项 | 结果 | 证据 |
|---|---|---|
| V-83 TB 三帧 | ✅ 周期帧 03:03:24 / **ACK 帧 `686b740061ffff`（7 字节，properties={}）03:03:39** / 即时上报 03:03:50；第 4 帧 03:04:09 = 0x80 生效触发的 GPS 上报 | `v83-tb-frames-window1102.json`、`v83-summary.md` |
| V-82 侧证（恢复 idle=30） | ✅ **`[AckMatcher] command 274 (device 57): ACKED at 03:03:39.117Z (elapsed 1213s)`** + `expected_report_interval_seconds ← 1800s`——ACK 帧识别→CAS→列级回写全链逐毫秒闭环，与 ACK 帧 ts 完全一致 | dev 容器日志（`chain.log`） |
| V-80 setTimeSync（#272） | ⚠ 命令生效（03:04:09 GPS 帧为证）但其 **ACK 帧未出现在 TB**（ACK 上行丢失，设备/无线层，非本修复范围）；因 sentAt 晚于 #274 23ms，FIFO-最旧归属把第一个 ACK 记到 #274（MR !4 B3 裁决的设计行为）；行按 Reaper 既有规则窗口到期转 UNACKED，不处理 | TB 帧清单 |
| V-81 idle=20（#275） | ⚠ 未闭环：#273 原行被 #274 按 spec §5.1 同命令在途 supersede 作废（设计行为）→ 补发 #275；但其 ACK 窗口按创建时 `expectedIntervalAtCreation=1800` 计 1 小时，12:05 到期时 NS 投递尚未发生（用户于 11:57 启动 F1 双时段判决实验接管设备 57，#275 的下发让位）→ Reaper 按既有规则判 UNACKED（终态不复活）。**该 UNACKED 属窗口语义正确工作，非本修复缺陷**（修复目标已由 #274 实证）；设备恢复 idle=30 由 F1 实验收尾代管（自带 restore+回读检查，watcher `/tmp/f1watch.log` 至 ~14:30） | `chain.log`、`resume.log`、`/tmp/f1watch.log` |
| V-84 旧行不回溯 | ✅ #261/#262/#266/#269（UNACKED）、#270（SUPERSEDED）等历史行状态未因本修复变化；#269 已由 Reaper 按既有规则转 UNACKED；设备 56 的 #271（非本会话创建，SENT 在途）一并观察 | `v84-commands-snapshot-device5*.json` |

执行注记：验证期间 macOS 系统卷满（ENOSPC）导致链式脚本 stdout 不可靠，stage 1 后改为手动接力轮询（脚本已提交为可复现资产）；#275 的 ACK 预计归给窗口内最旧 SENT 行 #272（弱归属声明精度损失，spec §5.3）——如实记录。

## 五、下行帧清单

| 设备 | 帧数（≤4 上限） | 明细 |
|---|---|---|
| D1 0095690600028590 | 2 | V-40 setTimeSync（UNACKED 收尾）、V-41 setReportConfig idle=30（UNACKED 收尾） |
| D2 00956906000fb9e3 | 1 | V-43 setReportConfig idle=20（UNACKED 收尾；V-44 X/Y 因 40min 无 ACK 未下发） |
| 假设备 | 1 | V-45 setTimeSync |
| 合计 | **4**（≤12 ✓） | 收尾：两台真机 interval=1800（runMode=0 idle=30）已就位 ✅ |

## 六、与 spec/指令的差异

1. RPC GET 响应形状：指令假设 `request.method/params`，实测为 `request.body.method` + params 被规则链改写为 OC 线格式（M0 §5.3 预言）——按真实形状修正脚本断言。
2. V-12 断言口径：列表端点跨项目 deviceId 的正确行为=200 空列表（SQL 过滤，非 404 泄露），404 同文断言作用于详情端点——按 spec §4 守卫语义修正脚本。
3. 其余全按指令执行；指令与代码冲突处以代码+spec 为准的判定未触发。


---

## 七、工单A：台账「下发命令」+ 操作者留痕（V10 / V11）dev 验证（MR !10，issue #7）

> 依据：2026-11-23 提示词「工单A」+ [`console-command-send-design.md`](console-command-send-design.md)（原型为视觉与交互保真正本）；2026-12-01 用户裁决的第二轮修订（见 7.9）。执行：zcode；第二轮修订的代码（`9c1937b0`）由另一会话实施。
> 分支 `feat/console-command-send`：`e45d1b87`（commit 0：对账 toast 既有改动）→ `7f84508d`（设计稿与原型入库）→ `6709587a`（后端：V10 + 实体 + 透传 + 单测 + 契约）→ `bf94ff45`（控制台）→ `97756d64` / `555d1f11`（验证脚本）→ `85ee78bb`（他人所作，见 7.8 第 12 条）→ `4eb3dd10`（并入 main）→ `acc8b610` / `e7db149e`（证据与文档）→ `9c1937b0`（第二轮修订，他人所作）→ `2a826605`（他人所作的证据说明）→ `fe008f05`（对账修复）→ `5b54371b`（拆出越界文件）及其后的文档提交。
> 时间线：2026-11-23 17:24 首次部署 dev；会话中断后 2026-12-01 09:24 续作，完成首轮验证；12-01 下午另一会话与用户继续推进（13:58 重新部署）；2026-12-02 08:45 部署对账修复并收尾。
> 证据目录 [`verification/20261123-console-send/`](verification/20261123-console-send/)：根目录 = 部署核对（11-23）；`migration-1201/`、`rest-1201/`、`smoke-1201/`、`realtime-1201/` = 12-01 上午各组；`smoke-1202/`、`migration-1202/`、`dualslot-1202/` = 12-02。另有 [`verification/20261201-ns-history-fb987/`](verification/20261201-ns-history-fb987/)（NS 导出核对）、[`verification/20261202-reconcile-fix/`](verification/20261202-reconcile-fix/)（对账修复的 dev 观察）。驱动脚本 [`scripts/verify/console_send_20261123.py`](../../scripts/verify/console_send_20261123.py)。

**结论：86 项检查 = 82 PASS / 1 FAIL / 3 BLOCKED，另有 7 项因验证脚本的缺陷没有执行**（12-02 傍晚更新，见 7.10）。

- **1 项 FAIL 是脚本期望值的笔误**（V-S1.3：期望文案少写一个空格，界面实际显示正确），人工复核判为正确；脚本已改正，证据未改写。
- **3 项 BLOCKED**：设备 57 离线（V-A1.0b，环境）；1 分钟上报节奏在室内无 GPS 定位的条件下观察不到（V-R4——用户 12-02 确认已在室外验证，本会话未实测）；分时段检查的恢复回读（V-S2.4，脚本缺陷的连带结果）。
- **7 项未执行**（V-S1.7、V-S2.0–V-S2.3、V-S2.5、V-S2.6）：分时段命令确认并回读成功之后，脚本因缺陷中断，恢复由安全网经接口完成。

真机下行共 8 帧：设备 56 上的 4 帧由本会话发出（12-01 两帧、12-02 两帧），设备 74 上的 4 帧由用户与另一会话发出；两台设备最后都回到 30 分钟并经设备回读证实。

### 7.1 构建与单测（实际执行）

`cd HKT-DeviceHub && ./mvnw -q -B verify`，对合并 main 后的分支尖端 `4eb3dd10`：退出码 0，**361 用例 / 0 失败 / 0 错误 / 0 跳过**（30 个测试类）。基线 347（提示词写的 342 是 ACK 修复 MR !7 之前的数），本工单新增 14：`CommandServiceTest` +7（缺头→null、去控制字符、截断到 64、不切代理对、落库时机、入队失败仍保留签发人、取消不覆盖签发人），新 `CommandControllerTest` 7（MockMvc：请求头原样透传给服务、列表/详情回显 `operator`、202 响应体不变）。合并前在 11-23 对同一份 Java 源码跑过两次全量，结果相同（均为 361 / 0）。

之后在分支的两个后续尖端上又各跑过一次全量（均退出码 0）：`2a826605`（含第二轮修订）**362 / 0**；`fe008f05`（含对账修复）**365 / 0**，新增的 3 条是对账修复的单测（见 7.5）。

12-02 傍晚补了「注册时填默认能力段」的单测（见 7.10）之后再跑一次：`./mvnw -q -B verify` 退出码 0，**371 用例 / 0 失败 / 0 错误 / 0 跳过**（30 个测试类；新增 6 条在 `DeviceProvisioningServiceTest`）。

### 7.2 结果总表

| 组 | 内容 | 结果 |
|---|---|---|
| 部署与迁移核对（11-23） | 部署前基线、V10 应用、列结构、存量行不受影响、启动日志、健康检查 | **6/6 PASS** |
| 全新库迁移（12-01） | 空 schema 上 V1→V10 共 10 个版本、列注释逐字一致、一次性容器与临时 schema 清理 | **4/4 PASS** |
| 全新库迁移在新镜像上重跑（12-02，含 V11） | V1→V11 共 11 个版本、V10 列注释、V11 应用且不改写能力段已齐全的种子设备、清理 | **5/5 PASS**（`migration-1202/`） |
| 接口契约（12-01） | swagger 字段与请求头、错误码表不变、越权 404 同文、设备 58 失败路径、规范化、取消不覆盖签发人 | **10/10 PASS** |
| 界面走查（12-01，Playwright） | 行按钮与置灰原因、弹窗默认值、简单/高级模式校验、时间同步预览、1440/390 无溢出、抽屉卡片、监管页操作者列、提交→徽标→轮询→已确认、四个停止条件、登记操作者路径 | **33/33 PASS** |
| 真机端到端（12-01） | 设备 57 可用性 → **BLOCKED**；设备 56 上 idle=20 → 已确认 → 回写 1200 → 恢复 30 → 已确认 → 回写 1800 → 回读 | **15 PASS / 1 BLOCKED** |
| 界面走查在新构建上重跑（12-02，构建 `fe008f05`） | 原 33 项全部重跑，另加 2 项：1 分钟下限被接受、校验不通过时「确认下发」禁用 | **35/35 PASS**（`smoke-1202/`） |
| 收尾复核（12-01 下午 — 12-02） | NS 导出核对（设备 74 的四条命令、1 分钟用例 → **BLOCKED**）、对账修复后的 dev 观察 | **3 PASS / 1 BLOCKED** |
| 高级模式（分时段）真机（12-02，设备 56） | 控制台填分时段 → 202 → 设备确认 → 期望间隔 → 回读 → 时段内上报 → 从控制台恢复 | **8 PASS / 1 FAIL（脚本笔误）/ 1 BLOCKED / 7 项未执行（脚本缺陷）**（`dualslot-1202/`，说明见其中的 `NOTES.md`；设备 57 离线那条 V-A1.0b 在这组里又记了一次，合计时不重复计） |

界面走查里的命令接口全部由浏览器端假响应接管（`page.route`），**没有一条命令进入真实队列**；只有「真机端到端」和「高级模式真机」两组发了真实下行。

### 7.3 真机时间线（设备 56，0095690600028590；全部经控制台操作）

| 时刻（CST） | 事件 | 证据 |
|---|---|---|
| 09:51:45 | 台账行「下发命令」→ 弹窗填 20 分钟 → 提交，命令 **#283** 获 202；toast「已下发：命令 #283 · 排队中」，行徽标「排队中」；请求头 `X-Operator` 带操作者 | `realtime-1201/V-A1.1-submitted.png`、`V-A1.3-command.json` |
| ≈09:51:47 | 抽屉「下发记录」卡片出现「上报间隔 20 分钟 · 排队中 · zcode验收甲」 | `V-A1.2-drawer-card.png` |
| 09:51:57 | DeviceHub 标记 SENT（帧已交给网关，设备尚未开窗） | `V-A1.3-command.json` |
| 09:53:17 | 设备按 30 分钟节奏在约 09:53:13 上行开窗，随后回 7 字节确认帧，AckMatcher 命中 → #283 **ACKED**；期望间隔回写 **1200s** | `V-A1.6-dev-ack-log.text` |
| 09:53:22 | 抽屉头部「下发命令」→ 30 分钟 → 提交，恢复命令 **#284** 获 202 | `V-A2.1-command.json`、`V-A1.5-drawer-restoring.png` |
| 09:53:43 | 设备即时上报，帧尾回读 runMode=0、**idle=20**——设备确实采用了新配置 | `V-A2.4-tb-readbacks.json` |
| 09:53:47 | #284 **ACKED**（创建后 25 秒即恢复完成）；期望间隔回写 **1800s**；控制台靠自己的 15 秒轮询跟到「已确认」（卡片 + 行徽标） | `V-A2.2-drawer-restored.png` |
| 09:54:01 | 命令监管页：操作者列两行均显示「zcode验收甲」，详情弹层有「operator（签发人…）」行 | `V-A2.3-commands-operator.png` |
| 09:54:13 | 设备再次上报，帧尾回读 runMode=0、双时段全零、**idle=30**——恢复得到设备侧证实 | `V-A2.7-restore-readback.json` |

**12-02：高级模式（分时段）**（`dualslot-1202/`；时段 18:25–19:25 每 10 分钟，空闲 30）

| 时刻（CST） | 事件 | 证据 |
|---|---|---|
| 18:13:51 | 台账行「下发命令」→ 展开「高级」→ 填时段 1 与空闲间隔 → 预览「18:25–19:25 每 10 分钟上报，其余时间每 30 分钟上报 · 每天约 52 帧 · 比出厂默认（30 分钟）更密…」→ 提交，命令 **#289** 获 202；请求体 payload 与表单一致 | `V-S1.1-advanced-form.png`、`V-S1.2-submitted.png` |
| 18:24:13 | 设备按 30 分钟节奏上行开窗；18:24:20 回确认帧，#289 **ACKED**；期望间隔保持 **1800s** | `V-S1.4-command.json` |
| 18:24:45 | 设备即时上报，帧尾回读 **runMode=1、时段 18:25–19:25 每 10 分钟、idle=30**——分时段配置已写入 | `V-S1.6-tb-readbacks.json` |
| 18:24:57 | 脚本在回读之后因缺陷中断（见 7.10）；安全网经接口发出恢复命令 **#290** | `NOTES.md` |
| 18:44:33 | 设备在时段内上报（距上一帧 19 分 48 秒，见 7.10 的观察）；#290 在它的接收窗口下发，18:44:40 **ACKED** | `V-S1.7-in-slot-frames-posthoc.json`、`V-A2.7-restore-readback.json` |
| 18:45:13 | 设备即时上报，帧尾回读 **runMode=0、idle=30**；期望间隔 1800——恢复得到设备侧证实 | 同上 |

### 7.4 检查项明细（由各组 `state.json` 生成）

**部署与迁移核对（2026-11-23）** — PASS=6 FAIL=0 BLOCKED=0（证据目录 `20261123-console-send/`）

| 编号 | 期望 | 实际（摘要） | 结论 |
|---|---|---|---|
| V-D0 | 部署前基线：V1–V9 已应用、无 V10；设备 56/57 期望间隔 1800 且无在途命令；当前分钟不在两台设备开窗 ±2 分钟内 | {'deviceCommands': '83\|278', 'history': ['8\|true', '9\|true'], 'device57': [1800, '2026-11-23T08:49:47.101Z'], 'device56': [1800, '2026-11-23T08:51:… | PASS |
| V-D1 | dev 公共库：Flyway 历史含 V10 且 success，V1–V9 原样 | ['1\|true', '2\|true', '3\|true', '4\|true', '5\|true', '6\|true', '7\|true', '8\|true', '9\|true', '10\|true'] | PASS |
| V-D2 | dev 公共库：device_commands.operator VARCHAR(64) NULL | operator\|character varying\|64\|YES | PASS |
| V-D3 | dev 公共库：迁移只加列，存量行 operator 全为 NULL、行数与最大号未变 | {'total': '83', 'operatorNull': '83', 'maxId': '278'} | PASS |
| V-D4 | 启动后应用日志无 ERROR / 异常（Nacos 客户端噪声除外） | 0 | PASS |
| V-D5 | /actuator/health = UP | 200 {"status":"UP","groups":["liveness","readiness"]} | PASS |


**全新库迁移（2026-12-01）** — PASS=4 FAIL=0 BLOCKED=0（证据目录 `20261123-console-send/migration-1201/`）

| 编号 | 期望 | 实际（摘要） | 结论 |
|---|---|---|---|
| V-F0 | dev 镜像已识别（一次性容器用它跑迁移） | devicehub-app | PASS |
| V-F1 | 全新 schema：Flyway V1→V10 共 10 个版本全部 success | {'applied': 10, 'versions': ['1', '2', '3', '4', '5', '6', '7', '8', '9', '10']} | PASS |
| V-F2 | V10：operator VARCHAR(64) NULL + 列注释（与提示词 A.1 逐字一致） | {'column': 'operator\|character varying\|64\|YES', 'comment': 'operator = X-Operator header at creation (auditable issuer); cancel operator not record… | PASS |
| V-F3 | 一次性容器与临时 schema 已清理；dev 公共 schema 的迁移历史未变 | {'publicHistoryBefore': '10', 'publicHistoryAfter': '10', 'schemaLeft': '0', 'containerLeft': ''} | PASS |


**接口契约（2026-12-01）** — PASS=10 FAIL=0 BLOCKED=0（证据目录 `20261123-console-send/rest-1201/`）

| 编号 | 期望 | 实际（摘要） | 结论 |
|---|---|---|---|
| V-A0a | swagger：列表/详情响应 schema 含 operator 字段 | {'CommandDetailResponse': True, 'CommandListItemResponse': True} | PASS |
| V-A0b | swagger：create 与 cancel 都声明可选请求头 X-Operator（in=header, required=false） | {'create': [{'name': 'X-Operator', 'in': 'header', 'required': False, 'schema': {'type': 'string'}}], 'cancel': [{'name': 'X-Operator', 'in': 'header'… | PASS |
| V-A0c | 错误码表不变（契约 §3）：拒绝类错误在携带 X-Operator 时仍返回原 code 与 HTTP 映射 | {'PAYLOAD_INVALID': (422, 'PAYLOAD_INVALID'), 'COMMAND_NOT_SUPPORTED': (422, 'COMMAND_NOT_SUPPORTED'), 'MISSING_PROJECT_HEADER': (400, 'MISSING_PROJEC… | PASS |
| V-A3.1 | 越权：PARKING 头打 LIVESTOCK 设备 → 与「设备不存在」逐字相同的 404 | {'parking': {'status': 404, 'body': {'error': 'Not Found', 'status': 404, 'code': 'DEVICE_NOT_FOUND', 'message': 'resource not found or not accessible… | PASS |
| V-A3.2 | 缺 X-Project → 400 MISSING_PROJECT_HEADER | {'status': 400, 'code': 'MISSING_PROJECT_HEADER'} | PASS |
| V-A3.3 | 设备 58 失败路径（TB 绑定为不存在的 UUID）：503 COMMAND_QUEUE_UNAVAILABLE + 行 FAILED + 操作者落库 | {'status': 503, 'code': 'COMMAND_QUEUE_UNAVAILABLE', 'rowStatus': 'FAILED', 'operator': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'failureReason': 'TbHttpEx… | PASS |
| V-A3.4 | 超长截断到 64；首尾空白与制表符被清理 | {'len': 64, 'head': 'xxxxxx', 'ctrl': 'ops-7f'} | PASS |
| V-A3.5 | 未带 X-Operator → 行 operator 为 null（不写空串） | {'hasField': True, 'operator': None} | PASS |
| V-A3.6 | 详情回显 operator；跨项目读详情 404；跨项目列表不泄露（200 空列表） | {'detailStatus': 200, 'detailOperator': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'crossStatus': 404, 'leakTotal': 0} | PASS |
| V-A3.7 | cancel 带 X-Operator 打终态行 → 409 COMMAND_TERMINAL；操作者列保持签发人（取消者不落库） | {'cancelStatus': 409, 'code': 'COMMAND_TERMINAL', 'operatorAfter': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2'} | PASS |


**界面走查（2026-12-01）** — PASS=33 FAIL=0 BLOCKED=0（证据目录 `20261123-console-send/smoke-1201/`）

| 编号 | 期望 | 实际（摘要） | 结论 |
|---|---|---|---|
| V-A4.1a | 设备 57 行「下发命令」可用（唯一实心按钮） | {'disabled': False, 'title': '下发下行命令（设置上报间隔 / 时间同步）'} | PASS |
| V-A4.1b | 非 ACTIVE 行按钮置灰并提示「设备未处于正常状态」 | {'disabled': True, 'title': '设备未处于正常状态'} | PASS |
| V-A4.1c | ACTIVE 且未绑定 TB 的行：置灰并提示「设备未绑定 ThingsBoard，无法下行」；状态与未绑定同时成立时状态原因优先 | {'activeUnbound': {'disabled': True, 'title': '设备未绑定 ThingsBoard，无法下行'}, 'decommissionedUnbound': {'disabled': True, 'title': '设备未处于正常状态'}} | PASS |
| V-A4.2 | 弹窗标题 / 设备现状条 / Class A 等待说明 / 默认值（当前周期、替换在途、24h、高级模式收起） | {'title': '下发命令 · 00956906000fb9e3', 'ctx': '设备现状\n当前上报周期（期望间隔）30 分钟 · 最近一帧 11-27 10:37\n何时送达\nClass A 设备：命令在设备下一次上报后下发，最长约等一个上报周期', 'idle': '30', 'tt… | PASS |
| V-A4.3a | 5 / 1441 / 10.5 报错（与后端 10–1440 整数规则一致） | {'5': '上报间隔须为 10–1440 的整数分钟', '1441': '上报间隔须为 10–1440 的整数分钟', '10.5': '上报间隔须为 10–1440 的整数分钟'} | PASS |
| V-A4.3b | 30 分钟：预览「每天 48 帧」、无报错 | {'preview': '固定间隔：每天 48 帧', 'err': ''} | PASS |
| V-A4.3c | 15 分钟：预览 96 帧 + 电池警示 | {'preview': '固定间隔：每天 96 帧 · 比出厂默认（30 分钟）更密，将缩短电池寿命', 'err': ''} | PASS |
| V-A4.3d | 快捷值 20 一键填入 | 20 | PASS |
| V-A4.3e | 底部 payload 预览（runMode=0 不带 slots） | {"command":"setReportConfig","payload":{"runMode":0,"idleReportIntervalMinutes":30},"supersede":true,"ttlSeconds":86400} | PASS |
| V-A4.3f | 有效期切换 7 天 → ttlSeconds 604800 | {"command":"setReportConfig","payload":{"runMode":0,"idleReportIntervalMinutes":30},"supersede":true,"ttlSeconds":604800} | PASS |
| V-A4.4a | 高级模式默认预览：08:00–18:00 每 10 分钟上报、其余时间每 30 分钟上报、每天约 88 帧（10h×6 + 14h×2） | {'preview': '08:00–18:00 每 10 分钟上报，其余时间每 30 分钟上报 · 每天约 88 帧 · 比出厂默认（30 分钟）更密，将缩短电池寿命', 'err': ''} | PASS |
| V-A4.4b | 高级模式校验：start==end / 重叠 / 跨午夜重叠 / 跨午夜相邻通过 / 时段 2 半填 / 空闲间隔越界 | {'same': '时段 1 的开始与结束不能相同', 'overlap': '两个时段不能重叠', 'wrapOverlap': '两个时段不能重叠', 'wrapOk': '', 'partial': '请填写时段 2 的开始与结束时间', 'free': '空闲时段间隔须为 10–1440 的… | PASS |
| V-A4.4c | 高级模式 payload（runMode=1 + 两时段 + 空闲间隔；字段序同后端规范化回显） | {'command': 'setReportConfig', 'payload': {'runMode': 1, 'idleReportIntervalMinutes': 30, 'slots': [{'start': '22:00', 'end': '06:00', 'intervalMinute… | PASS |
| V-A4.4d | 「实验性」标注文案 | {'badge': '实验性', 'note': '实验性（真机已验证调度生效，采用与否以回读为准）'} | PASS |
| V-A4.5 | 关闭「替换在途同类命令」时提示在途命令 | {'supersedeOn': '', 'supersedeOff': '该设备已有 1 条在途命令（#999001 排队中），新命令将排在其后'} | PASS |
| V-A4.6 | 时间同步只读 + 当前时间预览（UTC+8、逐秒走动）、payload 为 {} | {'now': '2026-12-01 09:51:18', 'later': '2026-12-01 09:51:19', 'skewSec': 0.0, 'payload': {}} | PASS |
| V-A4.7 | 弹窗与页面无横向溢出（1440 / 390 视口） | {'1440': {'doc': 0, 'modal': 0}, '390': {'doc': 0, 'modal': 0}} | PASS |
| V-A4.7b | 台账页 390 视口无页面级横向溢出（表格自身横向滚动） | 0 | PASS |
| V-A4.8a | 抽屉头部「下发命令」按钮可用 | {'count': 1, 'disabled': False} | PASS |
| V-A4.8b | 下发记录卡片：间隔标签已补全、状态徽标、操作者名（percent-encoded 值解码显示） | {'label': '上报间隔 30 分钟', 'badge': '排队中', 'operator': 'zcode验收甲'} | PASS |
| V-A4.8c | 记录行点击展开详情（payload 回显 / tbRpcId / 签发人） | PAYLOAD（校验后规范化 JSON 回显） \| { \|   "runMode": 0, \|   "idleReportIntervalMinutes": 30 \| } \| 标识与追踪 \| tbRpcId（TB persistent RPC） \| 00000000-0000-0000… | PASS |
| V-A4.8d | 非 ACTIVE 设备：抽屉头部按钮同样置灰并提示原因 | {'disabled': True, 'title': '设备未处于正常状态'} | PASS |
| V-A4.9 | 命令监管列表有「操作者」窄列（审计号之后、操作之前） | {'heads': ['命令号', '设备 EUI', '命令', '状态', '创建时间', '投递 / 确认', '审计号', '操作者', '操作'], 'operatorColumnSample': ['—', 'ops-7f', 'xxxxxxxxxxxxxxxxxxxxxxxxxxxxx… | PASS |
| V-A4.9b | 详情弹层含操作者行 | PAYLOAD（校验后规范化 JSON 回显） \| {} \| 标识与追踪 \| tbRpcId（TB persistent RPC） \| — \| correlationId（下行帧 seq 审计号） \| 3 \| operator（签发人，创建时的 X-Operator） \| — \| … | PASS |
| V-A4.10a | 提交 202 → toast（命令号+状态）→ 行徽标「排队中」→ 请求头带 X-Operator | {'status': 202, 'toast': '已下发：命令 #999001 · 排队中', 'badge': ['排队中'], 'xOperator': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'requestBody': {'command': 'setRep… | PASS |
| V-A4.10b | 只为在途设备轮询：17s 内恰好 1 次命令详情请求（约 15s 一轮） | {'before': 1, 'after': 2} | PASS |
| V-A4.10c | 设备回执 → toast「已确认」+ 行徽标「已确认」 | {'toast': '命令 #999001（设置上报间隔） 已确认：设备已回执收到帧，是否采用以下一帧回读为准', 'badge': ['已确认']} | PASS |
| V-A4.11a | 关抽屉即停 | {'pollsBeforeClose': 1, 'pollsIn33sAfter': 0, 'badge': []} | PASS |
| V-A4.11b | 切页即停（切到命令监管） | {'pollsBeforeSwitch': 1, 'pollsIn33sAfter': 0, 'badgeAfterReturn': []} | PASS |
| V-A4.11c | 标签页隐藏即停 | {'pollsBeforeHide': 1, 'pollsIn33sAfter': 0, 'badge': []} | PASS |
| V-A4.11d | 单设备 60 分钟上限 | {'pollsBeforeSkew': 1, 'pollsIn33sAfter': 0, 'badge': []} | PASS |
| V-A4.12 | 全程浏览器控制台 0 报错、0 未捕获异常 | [] | PASS |
| V-A4.13 | 未登记操作者时点「下发命令」先登记，保存后进入弹窗并写入本机 | {'prompt': '登记操作者', 'stored': 'zcode验收甲', 'errors': []} | PASS |


**真机端到端（2026-12-01，设备 56）** — PASS=15 FAIL=0 BLOCKED=1（证据目录 `20261123-console-send/realtime-1201/`）

| 编号 | 期望 | 实际（摘要） | 结论 |
|---|---|---|---|
| V-A1.0b | 提示词指定的设备 57 可用于真机验证（近 2 个周期内有上行、NS 在线） | {'expectedInterval': 1800, 'lastFrameAt': '2026-11-27T02:37:10.303Z', 'nsOnline': False, 'nsVerdict': 'PASS', 'checkedAt': '2026-12-01T09:51:42', 'sil… | BLOCKED |
| V-A1.0 | 前置：设备 56 期望间隔 1800s 且无在途命令 | {'expectedInterval': 1800, 'lastFrameAt': '2026-12-01T01:23:13.529Z', 'inFlight': []} | PASS |
| V-A1.1 | 控制台提交 idle=20 → 202 + toast + 行徽标「排队中」，请求头带 X-Operator | {'status': 202, 'commandId': 283, 'tbStatus': 'PENDING', 'toast': '已下发：命令 #283 · 排队中', 'badge': ['排队中'], 'xOperator': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B… | PASS |
| V-A1.2 | 抽屉「下发记录」卡片出现该条（命令标签 + 操作者名） | {'label': '上报间隔 20 分钟', 'operator': 'zcode验收甲', 'badge': '排队中'} | PASS |
| V-A1.3 | 窗口后命令 ACKED（dev 日志 [AckMatcher] … ACKED） | {'status': 'ACKED', 'sentAt': '2026-12-01T01:51:57.848894Z', 'ackedAt': '2026-12-01T01:53:17.385Z', 'failureReason': None} | PASS |
| V-A1.4 | ACKED 后设备期望间隔回写 1200s（= idle 20 分钟 × 60） | 1200 | PASS |
| V-A2.0 | 控制台（抽屉头部按钮）提交恢复 idle=30 → 202 | {'status': 202, 'commandId': 284, 'requestBody': {'command': 'setReportConfig', 'payload': {'runMode': 0, 'idleReportIntervalMinutes': 30}, 'supersede… | PASS |
| V-A1.5 | 卡片：恢复命令排队中，前一条已显示「已确认」 | {'restore': '排队中', 'previous': '已确认'} | PASS |
| V-A2.1 | 恢复命令 ACKED；GET /devices/56 expectedReportIntervalSeconds = 1800 | {'commandId': 284, 'status': 'ACKED', 'ackedAt': '2026-12-01T01:53:47.583Z', 'expectedInterval': 1800} | PASS |
| V-A2.2 | 控制台自行跟到「已确认」：下发记录卡片 + 台账行徽标 | {'card': '已确认', 'rowBadge': ['已确认']} | PASS |
| V-A2.3 | 操作者名三处可见：下发记录卡片（V-A1.2）+ 命令监管列表列 + 详情弹窗；REST 列表/详情回显 operator | {'listColumn': ['zcode验收甲', 'zcode验收甲'], 'detailHasOperator': True, 'restDetail': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'restList': ['zcode%E9%AA%8C%E6%… | PASS |
| V-A2.5 | 浏览器全程 0 报错、0 未捕获异常 | [] | PASS |
| V-A2.4 | TB 回读帧：V-A1 ACK 之后的上报帧尾 0x39 快照为 runMode=0 / idle=20（设备确实采用） | [(1796090023722, 0, 20)] | PASS |
| V-A2.7 | 收尾：设备 56 = runMode=0 / idle=30（期望间隔 1800 且最新 0x39 回读帧 idle=30） | {'expectedInterval': 1800, 'restoreCommandStatus': 'not needed', 'newestReadback': (1796090053550, {'runMode': 0, 'slot1': {'interval': 0, 'start': '0… | PASS |
| V-A2.8 | 另一台真机（设备 57，本轮未下发）期望间隔仍为 1800 | 1800 | PASS |
| V-A2.6 | 设备 56 下行帧数 ≤ 12（本轮） | 2 | PASS |

**收尾复核（2026-12-01 下午 — 12-02）** — PASS=4 FAIL=0 BLOCKED=1（这一组没有走驱动脚本，结论来自下表所列的原始观察文件）

| 编号 | 期望 | 实际（摘要） | 结论 |
|---|---|---|---|
| V-F4 | 带 V11 的镜像在空 schema 上应用成功，且不改写能力段已齐全的种子设备 | V1→V11 共 11 个版本全部 success；种子行能力段原样 | PASS（`migration-1202/`，同组 V-F0–F3 重跑 4/4） |
| V-R1 | NS 当天的上行帧与 DeviceHub 的记录一一对应 | 31 条对 31 条，时间差 ≤1 秒 | PASS（`20261201-ns-history-fb987/summary.md`） |
| V-R2 | 对账修复部署后，后台不再每轮来回改写设备「当前间隔」 | 容器启动后只出现 1 次改写（设备 74 → 1800 秒，依据命令 #288），其后每轮纠正计数为 0 | PASS（`20261202-reconcile-fix/dev-observation.txt`） |
| V-R3 | 设备 74 的「当前间隔」与设备实际一致 | 修复前持续停在 600 秒；修复后 600 → 1800，连续 16 次采样稳定 | PASS（同上） |
| V-R4 | 1 分钟间隔的命令让设备按 1 分钟上报 | 设备已写入（回读 1 分钟），但两帧相隔 176 秒；当天全部帧无 GPS 定位 | BLOCKED（环境：室内无定位，见 7.9）。用户 12-02 确认已在室外验证，本会话未实测、结论不改判 |

**高级模式（分时段）真机（12-02 傍晚，设备 56）** — PASS=8 FAIL=1 BLOCKED=2，另有 7 项未执行（`dualslot-1202/`；设备 57 离线的 V-A1.0b 在这组里又记了一次）

| 编号 | 期望 | 实际（摘要） | 结论 |
|---|---|---|---|
| V-A1.0b | 设备 57 可用于真机验证 | 静默 127.6 小时，NS 不在线 | BLOCKED（同上） |
| V-S1.0 | 前置：期望间隔 1800、无在途命令 | 1800；在途 0 | PASS |
| V-S1.1 | 高级模式表单：时段 1 每 10 分钟 / 18:25–19:25，空闲 30；预览与载荷预览一致；「确认下发」可点 | 预览「18:25–19:25 每 10 分钟上报，其余时间每 30 分钟上报 · 每天约 52 帧 · …」 | PASS |
| V-S1.2 | 提交 → 202；请求体 payload = runMode 1 / 空闲 30 / 一个时段；toast、行徽标、X-Operator | 202，命令 #289，payload 与表单一致 | PASS |
| V-S1.3 | 抽屉「下发记录」卡片标签「分时段上报 · 空闲30分钟」+ 操作者名 | 「分时段上报 · 空闲 30 分钟」· zcode验收甲 | **FAIL（脚本期望值少一个空格；界面正确，人工复核通过）** |
| V-S1.4 | 窗口后命令 ACKED | ACKED 18:24:20 | PASS |
| V-S1.5 | ACKED 后期望间隔 = 1800 | 1800 | PASS |
| V-S1.6 | 回读帧 = runMode=1 / idle=30 / 时段 18:25–19:25 每 10 分钟 | 18:24:45 的帧：runMode=1、slot1 = slot2 = 10 分钟 / 18:25–19:25、idle=30 | PASS |
| V-S1.7 | 时段内上报 | — | **未执行**（脚本缺陷） |
| V-S2.0–V-S2.3、V-S2.5、V-S2.6 | 从控制台恢复 → 已确认 → 回读；浏览器 0 报错；帧数 | — | **未执行**（脚本缺陷） |
| V-S2.4 | 恢复 ACK 后的回读 | 主流程没走到恢复步骤 | BLOCKED |
| V-A2.7 | 安全网收尾：设备 56 = runMode=0 / idle=30 | #290 ACKED 18:44:40；18:45:13 回读 runMode=0、idle=30；期望间隔 1800 | PASS |
| V-A2.8 | 设备 57 期望间隔仍为 1800 | 1800 | PASS |
### 7.5 新发现的缺陷 N-A1：期望间隔对账来回改写（已在 MR !10 修复：`fe008f05`）

**Reaper 期望间隔对账在同一设备有多条取值不同的已确认间隔命令时，每轮来回改写设备列。** 发现时的证据 `realtime-1201/N-A1-reconcile-thrash.json`、`V-A1.6-dev-ack-log.text`。

- **现象**：#283（20 分钟）与 #284（30 分钟）都确认后，dev 日志每 30 秒出现一对 `reconciled to 1200s (command 283)` → `reconciled to 1800s (command 284)`。36 秒内 650 次读 `GET /api/v1/devices/56`，有 1 次读到 1200，49 毫秒后恢复 1800。
- **位置与来源**：`application/command/CommandReaper.java` 的 `reconcileExpectedIntervals()`，由 !4 评审修复提交 `f483186c`（B2）引入；**本分支相对基线对该文件零改动**。
- **根因**：对账取出全部已确认的 `setReportConfig` 行（查询无排序），逐条与设备列比对、不同即改写。同一设备两条取值不同的已确认命令 ⇒ 每轮先写成 A 再写成 B。
- **为何现在才出现**：此前每台设备上的已确认间隔命令取值都相同（设备 57 历史行都是 30 分钟），缺陷处于潜伏状态；本次是第一次在同一设备上先后确认两个不同的值。
- **影响**：`registered_devices.expected_report_interval_seconds` 是「当前间隔」的权威源（spec §5.5）。每轮结束停在哪个值取决于数据库返回顺序，而这个顺序没有保证；若新行先返回，旧值会占据整轮。台账「下发命令」每改一次间隔就多一条已确认命令，即这项新功能是它的常规触发入口。对静默监控无影响（阈值有 6 小时下限）。
- **发现当天的升级（12-01 下午）**：设备 74 先后确认了四条取值不同的命令（1 / 10 / 10 / 30 分钟）。对账每轮按 1 → 10 → 30 → 10 分钟的顺序改写，最后写入的是最早那条，设备列**持续停在 600 秒**（36 秒内连读 12 次全是 600），而设备实际每 30 分钟上报（NS 回读为 30 分钟）。「最后停在哪个值没有保证」从可能变成了事实。
- **修复（`fe008f05`，用户裁决并入 MR !10）**：每台设备只与**最新一条**已确认的间隔命令对账（先比确认时间，再比命令号）。确认后崩溃、没来得及回写的那个用途不变。
- **单测**：`CommandReaperTest` 新增 3 条——两条取值不同且列已正确时不写（两种返回顺序都测）；列停在旧值时只写一次、写的是最新值；多台设备各算各的。假的列级改写会真的落到设备对象上，否则逐条对账看不到自己上一次的改写、用例抓不住缺陷。**红绿对照**：换回旧逻辑时恰好这 3 条失败、其余 48 条通过；修复后 51 条全过。
- **dev 复验（2026-12-02 08:45 部署）**：第一轮扫描只做 1 次纠正（设备 74 → 1800 秒），之后每轮纠正计数为 0；启动以来应用日志 0 条错误。证据 `20261202-reconcile-fix/dev-observation.txt`。

### 7.6 阻塞与未验证项

- **V-A1.0b BLOCKED — 设备 57 离线**：最后一帧 2026-11-27 10:37，静默 95.2 小时；接入预检显示 NS 侧 `nsOnline=false`（设备 56 为 `true`）。在它上面下发得不到接收窗口，只会变成「未确认」，因此 V-A1/V-A2 改在设备 56 上执行。证据 `realtime-1201/V-A1.0b-device57-state.json`。截至 2026-12-02 18:13 仍未恢复（静默 127.6 小时）。用户 12-02 裁决「另外找设备验证」：dev 上在线的追踪器只有设备 56（57、62、74 都没有帧），真机项都在 56 上完成。
- **V-R4 BLOCKED — 1 分钟上报节奏未证实**：见 7.9。**用户 12-02 确认已在室外验证**，本会话不再验证；本会话的检查结论不因此改判。
- **分时段真机检查没有跑完（12-02）**：命令经控制台下发、设备确认、回读正确这三步通过；其后脚本因缺陷中断，「时段内上报」「从控制台恢复」「浏览器 0 报错」「帧数」共 7 项未执行，恢复由安全网经接口完成。另有一项 FAIL 是脚本期望值笔误。详见 7.10。
- **默认能力段的真实注册没有在 dev 上走**：有 6 条单测覆盖（7.10）；在 dev 上注册一台新设备会在 ThingsBoard 建设备，不在本工单授权内。V11 在 dev 回填了多少行也没有留存。
- **设备 74（00956906000fb987）在 12-01 15:12 之后没有帧**：应已再次关机；它名下的命令都已确认，DeviceHub 的「当前间隔」在修复后为 1800 秒。
- **两项为模拟检查**：标签页隐藏（无头浏览器无法真实切后台，改为覆盖 `document.hidden` 并派发事件）、单设备 60 分钟上限（时钟前移 61 分钟，未真实等待）。
- **ThingsBoard 登录接口抖动**：同一组凭据成片地返回 200 与 401，原因未查明；DeviceHub 自己的 ThingsBoard 通道 24 小时内 0 次认证失败，不受影响。回读取证靠「本机 + dev 主机」两条通道轮流重试取得。
- **两枚错误码未在 dev 触发**：`COMMAND_ALREADY_DELIVERED`（需要已投递行）、`DEVICE_NOT_DOWNLINK_CAPABLE`（需要未绑定 TB 的设备），由单测覆盖；其余 6 枚在 dev 实测了 code 与 HTTP 映射。
- **接口契约那组没有在新构建上重跑**（见 7.8 第 18 条）。
- **用户验收尚未完成**：用户已于 12-01 15:28 `/approve`；`/tested` 未给。12-02 分支上又追加了提交（对账修复、拆分越界文件、文档、单测、分时段证据），如批准被重置需要重新 `/approve`；`/tested` 之后门禁作业要重跑一次（评论不触发流水线）。
- **「替换在途同类命令」勾选框文案**：另一会话 10:38 的评论把它标为已完成（并指向 `85ee78bb`），但那个提交没有改过 `src/`，分支尖端的勾选框文案仍是初版（标签 + 一句说明，见 7.10）。用户 12-02 要求从对话历史里找当时的文案原话：本机 ZCode 的全部会话记录（含已归档）、会话日志与数据库、其它工具的记录目录、知识库、合并请求评论都没有找到（做第二轮改动的会话不在这台机器的记录里）。文案没有改，等用户给出。

### 7.7 下行帧清单

| 设备 | 帧数 | 明细 |
|---|---|---|
| 56（0095690600028590） | 4 | 本会话：#283 setReportConfig idle=20（ACKED 12-01 09:53:17）；#284 setReportConfig idle=30（ACKED 09:53:47）；#289 setReportConfig 分时段 18:25–19:25 每 10 分钟 / 空闲 30（ACKED 12-02 18:24:20）；#290 setReportConfig idle=30（ACKED 18:44:40，安全网经接口发出） |
| 74（00956906000fb987） | 4 | 用户与另一会话：#285 idle=10（ACKED 11:27:15）；#286 idle=1（ACKED 14:00:14）；#287 idle=10（ACKED 14:06:10）；#288 idle=30（ACKED 14:39:10） |
| 57（00956906000fb9e3） | 0 | 离线，未下发；期望间隔列保持 1800 |
| 58（TESTTRACKER00000001，假设备） | 0 | 创建都在 TB 侧 404 失败（行记为 FAILED），不产生下行帧 |
| 合计 | **8**（每台上限 12 ✓） | 收尾：设备 56 的回读帧（12-01 09:54:13、12-02 18:45:13）与设备 74 的回读帧（12-01 15:12:05）都是 runMode=0、idle=30；无在途命令 |

假设备 58 名下的 70 条「失败」命令（66 条来自 11-23 的压力测试，4 条来自 12-01 的接口契约检查）已按用户要求在 2026-12-01 15:48 从 dev 库删除；删除前完整备份在 dev 主机 `~/devicehub/backups/manual/device_commands-device58-failed-20261201.jsonl`。12-02 傍晚按用户同意，假设备本身也已退役、名下 149 条告警已删除（见 7.10）。

### 7.8 与设计稿 / 提示词的偏离

1. **真机设备**：提示词指定设备 57；57 离线，改在设备 56 上执行（见 7.6）。
2. **轮询端点**：设计稿 §4 写 `GET /commands?deviceId=&status=PENDING,SENT&limit=1`；实现按**具体命令号**查详情。同设备有多条在途命令（例如业务侧下发）时，列表端点会把别人的命令当成自己的，详情端点精确到本条且少一次请求。
3. **轮询停止语义**：设计稿写「暂停」，提示词写「即停」；按提示词实现为停止并移除行徽标（冻结的徽标会误导）。终态徽标滞留 60 秒后移除——「短暂显示」的具体时长提示词未给，60 秒是实现取值。
4. **高级模式文案**：设计稿写「双时段调度尚未完成真机验证…」，按提示词用「实验性（真机已验证调度生效，采用与否以回读为准）」。设计稿的范围说明已随第二轮修订改为 1–1440。12-02 按用户指示把设计稿回写到当前事实：状态行改为「已实现，合并请求 !10 待用户验收」，高级模式警示文案注明 M0 判决实验（11-23，设备 57，双时段生效）与实现文案的来源，§8 三件待定事项补上落地结果。
5. **帧数示例**：设计稿 §3.1 示例「每天约 84 帧」；按其原型的公式实算是 88（10h×6 + 14h×2）。以公式为准。
6. **快捷值**：设计稿与原型为 10/15/30/60/120/240/480，按提示词改为 10/20/30/60。
7. **设备现状条**：提示词列「当前 idle、期望间隔、最近一帧」；DeviceHub 设备详情只有期望间隔一个值（不暴露 runMode 与时段），显示为「当前上报周期（期望间隔）」+ 最近一帧。
8. **操作者取值**：控制台沿用既有约定发 percent-encoded 的 `X-Operator`，后端按提示词原样存储、不解码；因此 64 的上限按编码后的字符计，中文名超过 7 个字会被截断。控制台显示时解码。其他客户端直接发原始 ASCII 则原样存取。
9. **置灰样本**：dev 台账里没有「正常且未绑定 TB」的真实行（未绑定的行都是非正常状态），这一置灰原因用拦截列表响应注入的假行验证，没有改 dev 数据。
10. **`cancel` 的请求头**：按提示词只读不落库；实现为写一条经过规范化的 INFO 日志（原始请求头直接进日志有伪造日志行的风险）。
11. **证据目录**：提示词指定 `verification/20261123-console-send/`；12-01 的各组放在它的子目录里，根目录保留 11-23 的部署核对。
12. **提交 `85ee78bb` 不是本会话所作**：12-01 09:09 由他人提交、推送并创建了 MR !10。它除了收录本次的证据和脚本修正，还带入了别的会话遗留的未跟踪证据文件（`20261122-172550/`、`20261122-172605/`、`20261123-e2e/V-*.json`）以及 `.gitignore`、`HKT-BLETools/.gitignore` 的忽略项，超出提示词「只改 `HKT-DeviceHub/` 下文件 + 根追溯矩阵」的范围。按用户裁决，12-02 用一个新提交 `5b54371b` 把这 22 个文件从本合并请求移除，内容原样保存在分支 `chore/land-leftover-evidence-20261122-23`（`3f7bd231`），12-02 傍晚按用户「需要处理」单独提成合并请求 !11。
13. **开窗时刻**：提示词给的是设备 56 ≈ :21/:51；12-01 实测设备 56 在 :23/:53，12-02 在 :24/:54。
14. **台账「上报周期」列的刷新时机**：该列随页面既有的 30 秒刷新更新（设计稿 §4 即如此）；控制台自己的 15 秒轮询只驱动命令徽标与下发记录卡片。
15. **上报间隔下限 10 → 1 分钟（第二轮修订，用户裁决）**：提示词与设计稿 §3.1 原本都是 10–1440，理由是电池寿命。12-01 用户裁决放开到固件范围，后端校验与控制台输入同步改为 1–1440；低于 30 分钟的电池警示文案保留。`spec.md` §4 / §8 相应改为 1~1440 并记修订。
16. **校验不通过时禁用「确认下发」（第二轮修订）**：提示词只要求提交中显示「下发中…」防重复；初版在校验不通过时按钮可点、点击无动作。第二轮修订改为校验不通过或设备不可用时直接禁用。
17. **新增迁移 V11（第二轮修订）**：给存量能力段为空的设备一次性回填默认能力（用户裁决「每台设备默认都支持下发」）。提示词为工单B 预留的迁移号是 V11，**工单B 必须改用 V12**。
18. **验证脚本的断言随下限调整**：`console_send_20261123.py` 的界面走查原按 10 分钟下限写断言，12-02 已改为 1 分钟下限并新增 2 项检查（下限 1 分钟被接受、校验不通过时「确认下发」禁用）。入库的 `smoke-1201/`（33/33）对应下限仍为 10 分钟的构建 `e7db149e`，`smoke-1202/`（35/35）对应含对账修复的构建 `fe008f05`。接口契约那组（`rest-1201/`）只把已失效的取值（5 分钟应报错）改成了 0 分钟，**没有在 dev 上重跑**——重跑会在假设备上再造一批失败命令，而这些测试数据已按用户要求删除。

### 7.9 第二轮修订与收尾（2026-12-01 下午 — 12-02）

**经过**：12-01 10:18 用户在 MR !10 写下控制命令下发的操作流程并指派评审；10:38 另一会话贴出与用户对齐的修改项清单，11:22 提交 `9c1937b0`；13:58 dev 重新部署并应用 V11；用户当天在设备 74（00956906000fb987）上用控制台做了测试；12:13 该会话追加 `2a826605`（证据说明）；15:28 用户 `/approve`。第二轮修订的代码不是本会话写的；下面是本会话逐文件读过改动、并在 dev 与 NS 记录上核对的结果。

**第二轮修订的内容（`9c1937b0`，10 个文件，+75 / −23）**

| 改动 | 位置 | 核对结果 |
|---|---|---|
| 上报间隔下限 10 → 1 分钟 | `ReportConfigPayload.MIN_INTERVAL_MINUTES`；控制台三处输入框下限与校验常量；契约 §4.1、设计稿 §3.1、`AckWindows` 注释 | 全量单测通过；新构建上的走查 V-A4.3a、V-A4.3g、V-A4.4b 通过 |
| 校验不通过或设备不可用时禁用「确认下发」 | 控制台 `csPaint()` 与提交收尾处 | 走查 V-A4.3h 通过 |
| 注册请求未带能力段时按机型填默认值 | `DeviceProvisioningService`、`DeviceHubProperties.defaultCapabilities`（TRACKER 带一期命令白名单，其余机型只有 `downlink:true` 与 `deviceClass`；可由 Nacos 覆盖） | 全量单测通过；dev 已部署。第二轮修订时这条路径没有任何测试；12-02 补了 6 条单测，覆盖新注册与重新注册、调用方自带优先、已有段不覆盖，并把 V11 的两段字面量与代码默认值逐字段比对（见 7.10）。**在 dev 上走一次真实注册仍未做**：注册新设备会在 ThingsBoard 建设备，不在本工单的授权内 |
| 存量能力段回填 | `V11__backfill_default_capabilities.sql`：能力为 NULL 或 `{}` 的设备一次性回填，已有段不覆盖 | dev 13:58 部署时应用成功；应用后 dev 库里没有能力段为空的设备。带 V11 的镜像在空 schema 上 V1→V11 全部成功（`migration-1202/`，V-F4）。**dev 上回填了多少行没有留存**（应用前未记录） |

**真机：设备 74 的四条命令（以 NS 导出为准）**

| 命令 | 间隔 | 设备确认 | 首帧回读为新值 | 之后的实际节奏 |
|---|---|---|---|---|
| #285 | 10 分钟 | 12-01 11:27:15 | 11:30:10 | 600 秒，连续 15 帧 |
| #286 | 1 分钟 | 14:00:14 | 14:03:09 | 下一帧 14:06:06，相隔 176 秒 |
| #287 | 10 分钟 | 14:06:10 | 14:09:05 | 600 秒 |
| #288 | 30 分钟 | 14:39:10 | 14:42:05 | 1800 秒（15:12:05） |

来源与逐帧表见 [`20261201-ns-history-fb987/summary.md`](verification/20261201-ns-history-fb987/summary.md)（用户提供的两次 NS 导出）。NS 当天的 31 条上行与 DeviceHub 的记录逐条对应（V-R1）。

**对另一会话证据说明的更正**（[`20261201-10min-interval-realdevice/summary.md`](verification/20261201-10min-interval-realdevice/summary.md)，原文未改）：

- 「出厂 5 分钟节拍」不准确：设备在 11-24、11-25 每 30 分钟一帧；11-26 14:31:02 有一条下发的 5 分钟配置（不经 DeviceHub），此后才是 5 分钟节奏。
- 「ACK 回执（0x80）」标注有误：这是 `setReportConfig` 的确认帧——通用的 7 字节确认帧，与 0x80 无关。
- 结论本身成立：10 分钟配置投递、确认、生效。

**1 分钟用例（V-R4 BLOCKED）**：设备接受了设置（14:03:09 起回读为 1 分钟），但没有按 1 分钟上报——确认后 175 秒才来第一帧，再过 176 秒来第二帧。当天全部上报帧都没有 GPS 定位，而每次确认后的第一帧都固定在约 175 秒后，与间隔取值无关。推断：没有定位时每个上报周期至少要等约 3 分钟。要证实 1 分钟节奏，需要设备有 GPS 定位。

**本会话 12-01 下午 — 12-02 的收尾**

| 事项 | 结果 |
|---|---|
| 期望间隔对账缺陷（7.5） | 修复 `fe008f05`；12-02 08:45 部署 dev，只纠正一次，之后每轮纠正计数为 0（V-R2、V-R3） |
| 删除测试数据 | 用户要求删除命令监管页上的失败测试命令：dev 库假设备 58 名下 70 条「失败」命令，12-01 15:48 删除，删前备份 |
| 拆出越界文件 | `5b54371b`；内容保存在分支 `chore/land-leftover-evidence-20261122-23`（7.8 第 12 条），12-02 傍晚单独提成合并请求 !11 |
| 补立议题 | l1/hkt-iot #7，合并请求写 `Closes #7` |
| NS 导出核对 | `20261201-ns-history-fb987/summary.md` |
| 规格文档同步下限 | `spec.md` v3.6 修订记录 + §4 / §8 三处 |
| 界面在新构建上复核 | `smoke-1202/`：35 / 35 PASS，浏览器控制台 0 报错 |
| 带 V11 的全新库迁移 | `migration-1202/`：5 / 5 PASS（空 schema 上 V1→V11 共 11 个版本） |
| 合并请求描述 | 12-02 重写为当前状态 |

### 7.10 按用户批注的收尾与高级模式真机补验（2026-12-02 傍晚）

用户 12-02 对「还剩哪些未完成」的清单给了七条批注，处理结果：

| 批注 | 用户的话 | 处理 |
|---|---|---|
| 假设备的告警还在涨（149 条，每 6 小时新增 2 条） | 同意，删除 | 假设备 58 走产品自带的处置流程退役：处置工单 9（11-23 自动创建，一直在「待指派」）经 `submit-approval → approve-callback → mark-handled → decommission` 四步关闭，设备状态改为 DECOMMISSIONED（18:07:53）；dev 上的审批适配器是 mock，只写日志。名下 149 条告警（124 条已发布 + 25 条聚合）删前备份到 dev 主机 `~/devicehub/backups/manual/alarm_events-device58-20261202T100740Z.jsonl`（149 行），18:08 删除。复核：退役后两个完整的轮询周期（每 5 分钟一次）应用日志里 0 次出现该设备，其它设备照常被查询；失败计数停在 2776 |
| 「替换在途同类命令」勾选框文案 | 找一下对话历史或记忆库 | 没有找到原话（7.6）。现文案：标签「替换在途同类命令」，说明「勾选：设备还有同类型、未送达的旧命令时，提交后旧命令自动作废，只执行最新这条（推荐）；取消勾选：新旧命令都保留，设备按顺序逐条执行」。设计稿示意图写的是「替换该设备在途的同类命令（推荐）」，原型与实现是「替换在途同类命令」。未改，等用户给文案 |
| 拆出去的 22 个越界文件 | 需要处理 | 单独提成合并请求 **!11**（`type::chore`，纯文档类，等用户 `/approve`）。入库前扫过口令、令牌、个人联系方式，0 命中 |
| 设计稿的状态行与高级模式警示文案是旧的 | 顺手改 | `571210e3`：状态行改「已实现，合并请求 !10 待用户验收」并写明后端涉及的两批改动；高级模式警示文案注明 11-23 M0 判决实验的结论（双时段生效）与实现文案的来源；§8 三件待定事项补上落地结果 |
| 1 分钟上报节奏 | 不用验证了，我在室外验证过 | 记为用户确认；V-R4 的结论不改判（本会话未实测） |
| 设备 57 离线 | 另外找设备验证 | dev 上在线的追踪器只有设备 56；在它上面补验此前没在真机下发过的高级模式（下表） |
| 注册时自动填默认能力段：test 环境验证了吗？ | （提问） | 没有。DeviceHub 只有 dev 一套环境（仓库里只有 `deploy-dev.sh`，没有 test 部署）。这条路径是第二轮加的，此前没有任何测试，dev 上也没有走真实注册。12-02 补 6 条单测（`93ead7b8`），全量 371 / 0 |

**注册默认能力段的新单测**（`DeviceProvisioningServiceTest`，6 条）：新注册不带能力段 → TRACKER 得到带一期命令白名单的默认段；其它机型得到只有 `downlink` 与 `deviceClass` 的默认段；调用方自带的段优先；重新注册时空段 `{}` 被默认段替换、已有段原样保留；迁移 V11 里的两段 JSON 字面量与代码默认值逐字段一致（防止迁移与代码日后各改各的）。

**高级模式（分时段）真机补验（设备 56）** — 结果见 7.3 的时间线与 7.4 的明细；证据目录 [`verification/20261123-console-send/dualslot-1202/`](verification/20261123-console-send/dualslot-1202/)，其中的 `NOTES.md` 是这组证据的完整说明。

- 脚本新增 `dualslot` 子命令（控制台填高级模式 → 提交 → 等确认 → 期望间隔 → 回读 → 等一次时段内上报 → 从控制台恢复）。
- **通过的三段**：表单与请求体（V-S1.1、V-S1.2，命令 #289）；设备确认且期望间隔保持 1800 秒（V-S1.4、V-S1.5）；回读 runMode=1、时段与空闲值与下发一致（V-S1.6）。
- **脚本的两处缺陷**（都出在本会话新写的子命令上，已改正并提交；证据未改写）：① V-S1.3 的期望文案少写一个空格，记为 FAIL，界面实际正确；② V-S1.6 之后查询遥测时少传一个参数，脚本中断，其后的 7 项（时段内上报、从控制台恢复的四个检查、浏览器 0 报错、帧数）没有执行，恢复由 `finally` 里的安全网经接口完成（#290，18:44:40 ACKED，18:45:13 回读 runMode=0 / idle=30）。
- **事后补看的时段内上报**（只读遥测，不是脚本的检查项）：18:24:45 设备写入分时段配置；下一帧在 **18:44:33**，相隔 19 分 48 秒；配置是每 10 分钟一报、时段 18:25 开始，18:35 前后没有帧。观察窗只有 20 分钟，原因没有查明（固件在时段内的计时方式、设备时钟、当时的定位状态都可能影响）；11-23 的 M0 判决实验在设备 57 上测到过时段内 10 分钟节奏，所以这里不下结论。
- 帧数：设备 56 本轮 2 帧，整个工单累计 4 帧。
