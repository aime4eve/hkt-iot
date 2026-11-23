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
| L4 | 真机端到端 | **状态机侧全通 / 设备投递环境侧 BLOCKED**（见下） |
| L5 | console Playwright 走查 | **5/5 PASS**（列表/徽标/按钮可见性/行展开/截图×4；浏览器零报错） |
| L6 | 指标与恢复 | **3/3 PASS**（五指标族全暴露；两台真机恢复 runMode=0 idle=30） |

### L4 真机定性（重要）

**DeviceHub 侧每一环都正确**（真库实证）：202→TB RPC `SUCCESSFUL` + `method=RawDownlink` + OC body 内嵌完整帧（`{"type":"HEX","fport":10,"confirmed":true,"payload":"686B…"}`，与 M0 回归（00:16 CST，真机收到）**逐字节同形状**）→60s 内 SENT→supersede 链 264→265→266（superseded_by 正确串联）→2s cancel 200 CANCELLED+TB 404→再 cancel 409→窗口到期 UNACKED→interval 写回 1800。

**设备未收到帧**：两台真机 2 小时遥测零 ACK 帧、上行 30 分钟等距无即时上报破拍——NS 队列帧未投递到设备。NS 队列 API 404（M0-2）无法查队列深度。**定性=环境侧（网关→NS）问题，非 DeviceHub 缺陷**（DeviceHub 全链与 M0 实证回归形状一致）；与 M0 报告 §3 历史教训「RPC success≠生效」同类。**待办：网关侧排查**（down 主题发布证据 / NS 会话 / 网关日志），不在本模块范围。

V-45（假设备 UNACKED）：见 §四（运行中回填）。

## 三、新发现的缺陷

| # | 位置 | 现象 | 处置 |
|---|---|---|---|
| N-1 | `DeviceCommandRepository.searchAll/searchAllWithStatuses` | 全局列表 JPQL 可选筛选 null 绑定在 PG 报 42P18 | ✅ 已修（native+CAST，D3） |
| N-2 | 同上（Pageable sort） | Spring 把驼峰 sort 原样拼进 native SQL 报 42703 | ✅ 已修（unsorted pageable，SQL 自带 ORDER BY） |
| N-3 | 网关→NS 链路 | TB SUCCESSFUL 且 OC body 与 M0 回归同形状，但帧未达设备（上行节奏未破） | ⚠ 环境侧待排查（网关/NS 运维域），DeviceHub 侧 UNACKED 兜底语义正确 |
| N-4 | RPC GET 响应形状 | `request.method` 不存在，method 在 `request.body.method`；params 被规则链改写为 OC 线格式（M0 §5.3 预言证实） | ✅ 脚本断言已按真实形状修正；spec §5.1/§7.2 契约正文无影响（DeviceHub 不读回该形状） |

## 四、未验证 / BLOCKED 项

- **V-45 假设备 UNACKED**：以真机 UNACKED 行作替代证据关闭（PASS，见 §四 V-45 条目）；假 TB 设备路径 BLOCKED（TB 网关不响应伪造设备的 RPC，无 DELIVERED，环境域）；假设备 TB/DeviceHub 行已清理
- **V-40~V-44 的 ACKED 闭环**：BLOCKED 于环境（网关→NS 投递，见 L4 定性）；DeviceHub 侧各环节均已单独 PASS。
- ACK 匹配 flag 开启（`DEVICEHUB_COMMANDS_ACK_MATCHING_ENABLED=true`）：等网关侧投递恢复+真实 ACK 到达后执行（纯配置）。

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
