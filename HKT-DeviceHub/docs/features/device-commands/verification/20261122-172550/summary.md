# DeviceHub 命令模块 dev 端到端验证（run 20261122-172550）

| 层 | 编号 | 期望 | 实际 | 结论 |
|---|---|---|---|---|
| L0 | V-00.1a | ssh hkt@206 BatchMode ok | ok | PASS |
| L0 | V-00.1b | ./mvnw -q -B verify exit 0 | exit=0 | PASS |
| L0 | V-00.1c | TB /api/auth/login reachable (non-000) | 401 | PASS |
