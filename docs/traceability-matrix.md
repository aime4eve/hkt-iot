# 追溯矩阵（唯一权威源）

| 工单 | 类型/分级 | 源需求 | 验收标准 | 上下文 | 实现产出 |
| --- | --- | --- | --- | --- | --- |
| #2 | feature/standard | 模拟 PRD §3.2 | UJ-1 A1 | svc-comfort/看板 | !1 + room-card.{js,test.js} |
| #3 | feature/major | 模拟 PRD §3.3 | UJ-2 A1 | svc-comfort | !2 |
| #1 | feature/major | smart-livestock #22（工单①，D1=C/D2=B/D3=B/D4=A 裁决） | spec §9：M0 六条 + 模块六条 | HKT-DeviceHub/docs/features/device-commands/spec.md；roadmap-commands.md | !1 spec v1；!2 spec v2（评审修订+D4 落定） |
| #2 | fix/standard | l1#1 工单①合并后遗留必改项（ACK 识别永不命中，用户裁决方案 A：事件始终携带 raw hex） | dev 真机 ACK 帧→ACKED→期望间隔回写闭环（2026-11-23 设备 57 实证）；347 单测全绿；下游只读核查无数据写入 | HKT-DeviceHub/docs/telemetry-event-contract.md（契约增量 v1）；HKT-DeviceHub/docs/runbook-device-commands.md §12 缺陷记录 | !7 REST hex 附着 + WS 同 frameId 补全事件 |

| HKT-Device | 硬件通讯模块选型答复（瘤胃胶囊与通用传感） | docs/research/2026-11-瘤胃胶囊与通用传感产品硬件方案选型说明-V1.0.docx（待补）+ 03-device-planning 迁入 | 规划 | approved | 2026-11-30 |
