Closes #2

## 根因（l1/hkt-iot#2：ACK 识别在 dev 与生产都到不了「已确认」）

`TbFrameNormalizer` 对带权威 `result` 的帧建事件时一律 `dataHex=null`（REST `normalizePage` 与 WS `normalizeWsPoint` 两处），2s 窗口内的 `dataHex` 点被当作"同一帧"跳过；`AckMatcher.uplinkBytes` 只认 `frame.dataHex()`，为 null 直接不匹配。ACK 帧恰是"解码成功但 `decodeData.properties` 为空"的帧 → 事件永远不带 hex → 永远匹配不到，命令停在「已投递」。实证：设备 56 命令 #269 于 09:50:38 已回 ACK 帧、09:51:15 即时上报（TB 可查），仍停在 SENT；`DEVICEHUB_COMMANDS_ACK_MATCHING_ENABLED=true` 不生效——开关只控制 matcher 是否运行，不解决输入缺 hex。

同时更正 `verification-report.md` L4 的错误定性：**设备实际已收到帧并全部生效**（TB 帧清单证明 02:18–04:02 与 09:50 两轮命令均回 ACK 并即时上报，D2 曾按 idle=20 节奏上报后恢复 30），"环境侧（网关→NS）BLOCKED"不成立，UNACKED 真因即本缺陷。

## 修复范围（用户裁决 2026-11-23 方案 A：遥测事件在 TB 存有原始 hex 时始终携带 dataHex）

- `TbFrameNormalizer.normalizePage`（REST 回补通道）：每个 result 帧按 ts 升序就近附着窗口内（2s）尚未被附着的 hex 点（先 floor 后 ceiling，一个 hex 点最多附着一个 result）；窗口外 hex 点仍出 `properties={}` 的 hex-only 帧。
- `TbFrameNormalizer.normalizeWsPoint`（WS 主通道）：新增 per-device `recentHex` 缓存（30s 保留、synchronized、prune 与既有缓存同款）；result 帧发出时先取缓存 hex 附着、并登记 PendingResult；晚到的 dataHex 点若命中窗口内已发出的 result 帧，以**同 frameId**（同 ts/properties/transport + 本次 hex）发一个补全事件——消费方按 frameId 幂等去重，DeviceHub 内部 AckMatcher 以之为 ACK 输入；同一帧最多补全一次。
- 契约增量变更：`TelemetryFrame` javadoc、`docs/telemetry-event-contract.md`（dataHex 语义 + 补全事件说明 + 变更记录，`version` 仍为 1）、`AckMatcher` javadoc、runbook §12 缺陷记录。下游消费者无需改动。

## 下游兼容核查（只读，无数据写入）

- livestock `DeviceHubChannelConsumer`：ACK 帧（properties 空 + dataHex）多走一次 `decodeDataHexFallback`，7 字节 ACK 解不出 readings → 仍按 "undecodable frame" WARN 丢弃（与修复前行为一致）；正常帧补全事件按 `(device_id, report_time)` 去重。
- parking `DeviceHubChannelConsumer`：properties 优先，ACK 帧 fallback `ParkingTlvParser.parseHex` 返回 null → `recordParseFailure` + ACK 丢弃；补全事件由 `TelemetryDedupApplicationService` 按 frameId 去重。

## 测试

`./mvnw verify`：**347 用例 0 失败**（基线 342 + 新增 5）。`TbFrameNormalizerTest` 6→10（REST ACK 帧附着无重复 / 2s 窗口边界 / 正常帧原样 + hex / WS 补全事件一次性 / WS hex 先到缓存附着 / WS 窗口外 + 30s 缓存清理）；`AckMatcherTest` +1（**用 normalizePage 真实输出**喂 onFrame，断言 CAS 调用与 ACKED 日志——不再用手搓 TelemetryFrame 桩）。

## dev 真机验证（设备 57，V-80~V-84，证据 `docs/features/device-commands/verification/20261123-ack/`）

<!-- V-80~V-83 结果与 TB 三帧证据验证后回填 -->

## 风险与残余

- WS 补全事件对下游是一次"同 frameId 重复"，两边下游均已核查去重；若未来新增下游消费者，契约文档「乱序与重复语义」已写明按 frameId 幂等。
- REST 回补游标语义未变（补全不存在于 REST——附着发生在同一页内）。
- 旧行（#261/#262/#266/#269/#270 等已过窗口的 UNACKED/SENT）不被本修复回溯改写；Reaper 按既有规则处理。
