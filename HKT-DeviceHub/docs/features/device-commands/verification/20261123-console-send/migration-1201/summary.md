# 工单A（台账下发命令 + 操作者留痕）dev 验证 — 2026-12-01 09:50

PASS=4 FAIL=0 BLOCKED=0

| 编号 | 期望 | 实际 | 结论 | 备注 |
|---|---|---|---|---|
| V-F0 | dev 镜像已识别（一次性容器用它跑迁移） | devicehub-app | PASS |  |
| V-F1 | 全新 schema：Flyway V1→V10 共 10 个版本全部 success | {'applied': 10, 'versions': ['1', '2', '3', '4', '5', '6', '7', '8', '9', '10']} | PASS |  |
| V-F2 | V10：operator VARCHAR(64) NULL + 列注释（与提示词 A.1 逐字一致） | {'column': 'operator\|character varying\|64\|YES', 'comment': 'operator = X-Operator header at creation (auditable issuer); cancel operator not recorded this phase'} | PASS |  |
| V-F3 | 一次性容器与临时 schema 已清理；dev 公共 schema 的迁移历史未变 | {'publicHistoryBefore': '10', 'publicHistoryAfter': '10', 'schemaLeft': '0', 'containerLeft': ''} | PASS |  |
