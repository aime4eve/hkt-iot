# V-83 TB 三帧证据（设备 57，2026-11-23 11:02 窗口，UTC 时间）

| UTC ts | 帧类型 | dataHex（前缀） | result.properties |
|---|---|---|---|
| 03:03:24.024 | 周期上报 | 686b740061 0104…（TLV 帧尾含 0x39 回读） | 非空 {hardware,software,battery,…} |
| 03:03:39.117 | **ACK 帧** | **686b740061ffff（恰好 7 字节）** | **{}（空对象）** |
| 03:03:50.519 | 即时上报 | 686b740062 0104… | 非空（含回读） |
| 03:04:09.953 | 即时上报（第二次开窗链） | 686b740063 0104… | 非空 |

原始数据：v83-tb-frames-window1102.json（GET /api/plugins/telemetry/DEVICE/3ccca750-c875-11f1-8ac2-9b57e1be74c1/values/timeseries?keys=dataHex,result&startTs=03:01Z&limit=100）

判定链（dev 容器日志同步取证）：
- `[AckMatcher] command 274 (device 57): ACKED at 2026-11-23T03:03:39.117Z (elapsed 1213s)` ——与 ACK 帧 ts 逐毫秒一致
- `[AckMatcher] device 57: expected_report_interval_seconds ← 1800s (command 274)` ——回写成功
- 根因复核：ACK 帧 decodeStatus=true 且 properties={}——修复前此类帧事件 dataHex=null → matcher 无从匹配；修复后事件携带 686b740061ffff → isAckPattern 命中 → FIFO 归属（#274 sentAt 早 #272 23ms）→ CAS ACKED → 列级回写

注：#274（idle=30）先于 #272（setTimeSync）ACK 属 FIFO-最旧归属设计行为（sentAt 274=…25.379653 < 272=…25.403227）。
