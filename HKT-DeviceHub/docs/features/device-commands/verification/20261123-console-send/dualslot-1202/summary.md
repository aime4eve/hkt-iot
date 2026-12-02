# 工单A（台账下发命令 + 操作者留痕）dev 验证 — 2026-12-02 18:47

PASS=8 FAIL=1 BLOCKED=2

| 编号 | 期望 | 实际 | 结论 | 备注 |
|---|---|---|---|---|
| V-A1.0b | 提示词指定的设备 57 可用于真机验证（近 2 个周期内有上行、NS 在线） | {'expectedInterval': 1800, 'lastFrameAt': '2026-11-27T02:37:10.303Z', 'nsOnline': False, 'nsVerdict': 'PASS', 'checkedAt': '2026-12-02T18:13:07', 'silenceHours': 127.6} | BLOCKED | BLOCKED = 设备 57 离线：在它上面执行 V-A1/V-A2 的命令得不到接收窗口，只会变成「未确认」。同一条链路改在设备 56 上执行，结果记在 V-A1.x / V-A2.x |
| V-S1.0 | 前置：设备 56 期望间隔 1800s 且无在途命令（不满足则不发，避免与在途命令互相替换） | {'expectedInterval': 1800, 'lastFrameAt': '2026-12-02T09:54:13.897Z', 'now': '2026-12-02T18:13:07+08:00', 'slot': {'start': '18:25', 'end': '19:25', 'intervalMinutes': 10}, 'inFlight': []} | PASS |  |
| V-S1.1 | 高级模式表单：时段 1 = 每 10 分钟 / 18:25–19:25，空闲 30 → 预览与载荷预览一致、「确认下发」可点 | {'preview': '18:25–19:25 每 10 分钟上报，其余时间每 30 分钟上报 · 每天约 52 帧 · 比出厂默认（30 分钟）更密，将缩短电池寿命', 'payloadPreview': '{"command":"setReportConfig","payload":{"runMode":1,"idleReportIntervalMinutes":30,"slots":[{" | PASS |  |
| V-S1.2 | 控制台提交分时段命令 → 202；请求体 payload = runMode 1 / 空闲 30 / 一个时段；toast + 行徽标「排队中」；请求头带 X-Operator | {'status': 202, 'commandId': 289, 'requestBody': {'command': 'setReportConfig', 'payload': {'runMode': 1, 'idleReportIntervalMinutes': 30, 'slots': [{'start': '18:25', 'end': '19:25', 'intervalMinutes | PASS |  |
| V-S1.3 | 抽屉「下发记录」卡片：标签「分时段上报 · 空闲30分钟」+ 操作者名 | {'label': '分时段上报 · 空闲 30 分钟', 'operator': 'zcode验收甲', 'badge': '排队中'} | FAIL |  |
| V-S1.4 | 窗口后命令 ACKED | {'status': 'ACKED', 'sentAt': '2026-12-02T10:14:20.453599Z', 'ackedAt': '2026-12-02T10:24:20.052Z', 'failureReason': None} | PASS |  |
| V-S1.5 | ACKED 后期望间隔 = 空闲间隔 × 60 = 1800s（runMode=1 沿用 idle 值） | 1800 | PASS |  |
| V-S1.6 | TB 回读帧：ACK 后上报帧尾 0x39 快照 = runMode=1 / idle=30 / 时段 18:25–19:25 每 10 分钟（设备已写入） | {'ts': 1796207085580, 'readback': {'runMode': 1, 'slot1': {'interval': 10, 'start': '18:25', 'end': '19:25'}, 'slot2': {'interval': 10, 'start': '18:25', 'end': '19:25'}, 'idleMinutes': 30}} | PASS | 编码器把单时段复制进时段 2 填满帧，回读里两个时段相同属正常；回读 = 已写入，是否按点执行看 V-S1.7 |
| V-S2.4 | TB 回读帧：恢复 ACK 后最新 0x39 快照 = runMode=0 / idle=30 | 恢复命令未 ACKED，无回读窗口（收尾安全网见 V-A2.7） | BLOCKED |  |
| V-A2.7 | 收尾：设备 56 = runMode=0 / idle=30（期望间隔 1800 且最新 0x39 回读帧 idle=30） | {'expectedInterval': 1800, 'restoreCommandStatus': 'ACKED', 'newestReadback': (1796208313471, {'runMode': 0, 'slot1': {'interval': 0, 'start': '00:00', 'end': '00:00'}, 'slot2': {'interval': 0, 'start | PASS | 判定同时看 DeviceHub 期望间隔列与 TB 回读帧：ACK 丢失时列可能仍是 1800 而设备实际不是 30 分钟 |
| V-A2.8 | 另一台真机（设备 57，本轮未下发）期望间隔仍为 1800 | 1800 | PASS |  |
