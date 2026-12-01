# 工单A（台账下发命令 + 操作者留痕）dev 验证 — 2026-12-01 09:54

PASS=15 FAIL=0 BLOCKED=1

| 编号 | 期望 | 实际 | 结论 | 备注 |
|---|---|---|---|---|
| V-A1.0b | 提示词指定的设备 57 可用于真机验证（近 2 个周期内有上行、NS 在线） | {'expectedInterval': 1800, 'lastFrameAt': '2026-11-27T02:37:10.303Z', 'nsOnline': False, 'nsVerdict': 'PASS', 'checkedAt': '2026-12-01T09:51:42', 'silenceHours': 95.2} | BLOCKED | BLOCKED = 设备 57 离线：在它上面执行 V-A1/V-A2 的命令得不到接收窗口，只会变成「未确认」。同一条链路改在设备 56 上执行，结果记在 V-A1.x / V-A2.x |
| V-A1.0 | 前置：设备 56 期望间隔 1800s 且无在途命令 | {'expectedInterval': 1800, 'lastFrameAt': '2026-12-01T01:23:13.529Z', 'inFlight': []} | PASS | 不满足则不发命令：避免与在途命令互相 supersede |
| V-A1.1 | 控制台提交 idle=20 → 202 + toast + 行徽标「排队中」，请求头带 X-Operator | {'status': 202, 'commandId': 283, 'tbStatus': 'PENDING', 'toast': '已下发：命令 #283 · 排队中', 'badge': ['排队中'], 'xOperator': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'requestBody': {'command': 'setReportConfig',  | PASS |  |
| V-A1.2 | 抽屉「下发记录」卡片出现该条（命令标签 + 操作者名） | {'label': '上报间隔 20 分钟', 'operator': 'zcode验收甲', 'badge': '排队中'} | PASS |  |
| V-A1.3 | 窗口后命令 ACKED（dev 日志 [AckMatcher] … ACKED） | {'status': 'ACKED', 'sentAt': '2026-12-01T01:51:57.848894Z', 'ackedAt': '2026-12-01T01:53:17.385Z', 'failureReason': None} | PASS |  |
| V-A1.4 | ACKED 后设备期望间隔回写 1200s（= idle 20 分钟 × 60） | 1200 | PASS |  |
| V-A2.0 | 控制台（抽屉头部按钮）提交恢复 idle=30 → 202 | {'status': 202, 'commandId': 284, 'requestBody': {'command': 'setReportConfig', 'payload': {'runMode': 0, 'idleReportIntervalMinutes': 30}, 'supersede': True, 'ttlSeconds': 86400}, 'xOperator': 'zcode | PASS |  |
| V-A1.5 | 卡片：恢复命令排队中，前一条已显示「已确认」 | {'restore': '排队中', 'previous': '已确认'} | PASS |  |
| V-A2.1 | 恢复命令 ACKED；GET /devices/56 expectedReportIntervalSeconds = 1800 | {'commandId': 284, 'status': 'ACKED', 'ackedAt': '2026-12-01T01:53:47.583Z', 'expectedInterval': 1800} | PASS |  |
| V-A2.2 | 控制台自行跟到「已确认」：下发记录卡片 + 台账行徽标 | {'card': '已确认', 'rowBadge': ['已确认']} | PASS |  |
| V-A2.3 | 操作者名三处可见：下发记录卡片（V-A1.2）+ 命令监管列表列 + 详情弹窗；REST 列表/详情回显 operator | {'listColumn': ['zcode验收甲', 'zcode验收甲'], 'detailHasOperator': True, 'restDetail': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'restList': ['zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2 | PASS | 控制台发的是 percent-encoded 值，后端原样存储，控制台解码显示 |
| V-A2.5 | 浏览器全程 0 报错、0 未捕获异常 | [] | PASS |  |
| V-A2.4 | TB 回读帧：V-A1 ACK 之后的上报帧尾 0x39 快照为 runMode=0 / idle=20（设备确实采用） | [(1796090023722, 0, 20)] | PASS | 回读 = 上报帧尾 16 字节的 0x39 配置快照（设备当前生效配置的权威来源） |
| V-A2.7 | 收尾：设备 56 = runMode=0 / idle=30（期望间隔 1800 且最新 0x39 回读帧 idle=30） | {'expectedInterval': 1800, 'restoreCommandStatus': 'not needed', 'newestReadback': (1796090053550, {'runMode': 0, 'slot1': {'interval': 0, 'start': '00:00', 'end': '00:00'}, 'slot2': {'interval': 0, ' | PASS | 判定同时看 DeviceHub 期望间隔列与 TB 回读帧：ACK 丢失时列可能仍是 1800 而设备实际不是 30 分钟 |
| V-A2.8 | 另一台真机（设备 57，本轮未下发）期望间隔仍为 1800 | 1800 | PASS |  |
| V-A2.6 | 设备 56 下行帧数 ≤ 12（本轮） | 2 | PASS | 真机只动了设备 56；设备 58 只走失败路径，不产生下行帧 |
