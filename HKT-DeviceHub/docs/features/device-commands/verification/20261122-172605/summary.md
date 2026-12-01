# DeviceHub 命令模块 dev 端到端验证（run 20261122-172605）

| 层 | 编号 | 期望 | 实际 | 结论 |
|---|---|---|---|---|
| L1 | V-01.0 | dev image identified | devicehub-app | PASS |
| L1 | V-01.1 | e2e_fresh flyway history = V1..V9 all success | 1,2,3,4,5,6,7,8,9 | PASS |
| L1 | V-01.2 | one-shot container removed, public schema untouched | before=9 after=9 | PASS |
