# 工单A（台账下发命令 + 操作者留痕）dev 验证 — 2026-12-02 09:10

PASS=5 FAIL=0 BLOCKED=0

| 编号 | 期望 | 实际 | 结论 | 备注 |
|---|---|---|---|---|
| V-F0 | dev 镜像已识别（一次性容器用它跑迁移） | devicehub-app | PASS |  |
| V-F1 | 全新 schema：Flyway V1→V11 共 11 个版本全部 success | {'applied': 11, 'versions': ['1', '2', '3', '4', '5', '6', '7', '8', '9', '10', '11']} | PASS |  |
| V-F2 | V10：operator VARCHAR(64) NULL + 列注释（与提示词 A.1 逐字一致） | {'column': 'operator\|character varying\|64\|YES', 'comment': 'operator = X-Operator header at creation (auditable issuer); cancel operator not recorded this phase'} | PASS |  |
| V-F4 | V11：全新库上应用成功；V9 种子设备（能力段已齐全）不被改写 | {'v11': 'backfill default capabilities\|true', 'seedRow': 'TESTTRACKER00000001\|TRACKER\|{"fPort": 10, "commands": ["setTimeSync", "setReportConfig"], "downlink": true, "deviceClass": "A"}'} | PASS |  |
| V-F3 | 一次性容器与临时 schema 已清理；dev 公共 schema 的迁移历史未变 | {'publicHistoryBefore': '11', 'publicHistoryAfter': '11', 'schemaLeft': '0', 'containerLeft': ''} | PASS |  |
