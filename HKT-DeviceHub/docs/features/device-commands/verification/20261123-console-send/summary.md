# 工单A（台账下发命令 + 操作者留痕）dev 验证 — 2026-11-23 17:25

PASS=6 FAIL=0 BLOCKED=0

| 编号 | 期望 | 实际 | 结论 | 备注 |
|---|---|---|---|---|
| V-D0 | 部署前基线：V1–V9 已应用、无 V10；设备 56/57 期望间隔 1800 且无在途命令；当前分钟不在两台设备开窗 ±2 分钟内 | {'deviceCommands': '83\|278', 'history': ['8\|true', '9\|true'], 'device57': [1800, '2026-11-23T08:49:47.101Z'], 'device56': [1800, '2026-11-23T08:51:44.971Z'], 'inFlight57': 0, 'inFlight56': 0, 'minute' | PASS | 开窗时刻按 prompt §1：设备 56 ≈ :21/:51、设备 57 ≈ :03/:33（实测已漂移到 :19/:49），四个分钟数都避开 |
| V-D1 | dev 公共库：Flyway 历史含 V10 且 success，V1–V9 原样 | ['1\|true', '2\|true', '3\|true', '4\|true', '5\|true', '6\|true', '7\|true', '8\|true', '9\|true', '10\|true'] | PASS |  |
| V-D2 | dev 公共库：device_commands.operator VARCHAR(64) NULL | operator\|character varying\|64\|YES | PASS |  |
| V-D3 | dev 公共库：迁移只加列，存量行 operator 全为 NULL、行数与最大号未变 | {'total': '83', 'operatorNull': '83', 'maxId': '278'} | PASS | 部署前记录见 V-D0 |
| V-D4 | 启动后应用日志无 ERROR / 异常（Nacos 客户端噪声除外） | 0 | PASS |  |
| V-D5 | /actuator/health = UP | 200 {"status":"UP","groups":["liveness","readiness"]} | PASS |  |
