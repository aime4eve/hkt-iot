Closes #2

## 根因（l1/hkt-iot#2：ACK 识别在 dev 与生产都到不了「已确认」）

`TbFrameNormalizer` 对带权威 `result` 的帧建事件时一律 `dataHex=null`（REST `normalizePage` 与 WS `normalizeWsPoint` 两处），2s 窗口内的 `dataHex` 点被当作"同一帧"跳过；`AckMatcher.uplinkBytes` 只认 `frame.dataHex()`，为 null 直接不匹配。ACK 帧恰是"解码成功但 `decodeData.properties` 为空"的帧 → 事件永远不带 hex → 永远匹配不到，命令停在「已投递」。实证：设备 56 命令 #269 于 09:50:38 已回 ACK 帧、09:51:15 即时上报（TB 可查），仍停在 SENT；`DEVICEHUB_COMMANDS_ACK_MATCHING_ENABLED=true` 不生效——开关只控制 matcher 是否运行，不解决输入缺 hex。

同时更正 `verification-report.md` L4 的错误定性：**设备实际已收到帧并全部生效**（TB 帧清单证明 02:18–04:02 与 09:50 两轮命令均回 ACK 并即时上报），"环境侧（网关→NS）BLOCKED"不成立，UNACKED 真因即本缺陷。

## 修复范围（用户裁决 2026-11-23 方案 A：遥测事件在 TB 存有原始 hex 时始终携带 dataHex）

- `TbFrameNormalizer.normalizePage`（REST 回补通道）：每个 result 帧按 ts 升序就近附着窗口内（2s）尚未被附着的 hex 点（先 floor 后 ceiling，一个 hex 点最多附着一个 result）；窗口外 hex 点仍出 `properties={}` 的 hex-only 帧。
- `TbFrameNormalizer.normalizeWsPoint`（WS 主通道）：新增 per-device `recentHex` 缓存（30s 保留、synchronized、prune 与既有缓存同款）；result 帧发出时先取缓存 hex 附着、并登记 PendingResult；晚到的 dataHex 点若命中窗口内已发出的 result 帧，以**同 frameId**（同 ts/properties/transport + 本次 hex）发一个补全事件——消费方按 frameId 幂等去重，DeviceHub 内部 AckMatcher 以之为 ACK 输入；同一帧最多补全一次。
- 契约增量变更：`TelemetryFrame` javadoc、`docs/telemetry-event-contract.md`（dataHex 语义 + 补全事件说明 + 变更记录，`version` 仍为 1）、`AckMatcher` javadoc、runbook §12 缺陷记录。下游消费者无需改动。

## 下游兼容核查（只读，无数据写入）

- livestock `DeviceHubChannelConsumer`：ACK 帧（properties 空 + dataHex）多走一次 `decodeDataHexFallback`，7 字节 ACK 解不出 readings → 仍按 "undecodable frame" WARN 丢弃（与修复前行为一致）；正常帧补全事件按 `(device_id, report_time)` 去重。
- parking `DeviceHubChannelConsumer`：properties 优先，ACK 帧 fallback `ParkingTlvParser.parseHex` 返回 null → `recordParseFailure` + ACK 丢弃；补全事件由 `TelemetryDedupApplicationService` 按 frameId 去重。

## 测试

`./mvnw verify`：**347 用例 0 失败**（基线 342 + 新增 5）。`TbFrameNormalizerTest` 6→10（REST ACK 帧附着无重复 / 2s 窗口边界 / 正常帧原样 + hex / WS 补全事件一次性 / WS hex 先到缓存附着 / WS 窗口外 + 30s 缓存清理）；`AckMatcherTest` +1（**用 normalizePage 真实输出**喂 onFrame，断言 CAS 调用与 ACKED 日志——不再用手搓 TelemetryFrame 桩）。

## dev 真机验证（设备 57，11:02 窗口，证据 `docs/features/device-commands/verification/20261123-ack/`）

**修复目标已实证**（dev 容器日志逐毫秒对齐 TB 帧清单）：

| UTC ts | 帧 | dataHex | 判定 |
|---|---|---|---|
| 03:03:24.024 | 周期上报 | 686b740061 0104…（TLV） | 开窗 1 → NS 投 #274（sentAt 早 23ms） |
| 03:03:39.117 | **ACK 帧** | **686b740061ffff（7 字节）**，result.properties={} | **`[AckMatcher] command 274 (device 57): ACKED at 03:03:39.117Z (elapsed 1213s)`** |
| 03:03:50.519 | 即时上报 | 686b740062 0104… | 再开窗 → NS 投 #272（setTimeSync） |
| 03:04:09.953 | 即时上报 | 686b740063 0104… | 0x80 生效触发的 GPS 上报（设备已执行时间同步） |

- `[AckMatcher] device 57: expected_report_interval_seconds ← 1800s (command 274)` ——列级回写成功。
- **V-80**：#272（setTimeSync）设备已执行（03:04:09 GPS 帧为证），11:33 窗口的 ACK 按 FIFO-最旧归属记到 #272（`ACKED at 03:34:25Z`）——弱归属的声明精度损失（spec §5.3）。
- **V-81**：#273（idle=20）被 #274 按 spec §5.1 同命令在途 supersede 作废（创建相隔 3s，设计行为）；补发的 #275 其 1 小时 ACK 窗口（按创建时 expectedIntervalAtCreation=1800 计）于 12:05 到期时下发让位给了用户 11:57 启动的 **F1 双时段判决实验**（接管设备 57）→ Reaper 按既有规则判 UNACKED（窗口语义正确工作，非本修复缺陷）。设备恢复 idle=30 由 F1 实验收尾代管（自带 restore+回读检查）。
- **V-82**：#274（idle=30）已 ACKED 且 `expectedReportIntervalSeconds=1800` 回写验证通过。
- FIFO-最旧归属真机表现：#274 与 #272 的 sentAt 相差 23ms，第一个 ACK 归 #274——与 MR !4 B3 裁决一致。

## 风险与残余

- WS 补全事件对下游是一次"同 frameId 重复"，两边下游均已核查去重；未来新增消费者按契约「乱序与重复语义」以 frameId 幂等即可。
- REST 回补游标语义未变（补全不存在于 REST——附着发生在同一页内）。
- 旧行（#261/#262/#266/#269/#270 等已过窗口的 UNACKED/SENT）不被本修复回溯改写；Reaper 按既有规则处理（V-84 快照已存证）。
