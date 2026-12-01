# 追溯矩阵（唯一权威源）

| 工单 | 类型/分级 | 源需求 | 验收标准 | 上下文 | 实现产出 |
| --- | --- | --- | --- | --- | --- |
| #2 | feature/standard | 模拟 PRD §3.2 | UJ-1 A1 | svc-comfort/看板 | !1 + room-card.{js,test.js} |
| #3 | feature/major | 模拟 PRD §3.3 | UJ-2 A1 | svc-comfort | !2 |
| #1 | feature/major | smart-livestock #22（工单①，D1=C/D2=B/D3=B/D4=A 裁决） | spec §9：M0 六条 + 模块六条 | HKT-DeviceHub/docs/features/device-commands/spec.md；roadmap-commands.md | !1 spec v1；!2 spec v2（评审修订+D4 落定） |
| #2 | fix/standard | l1#1 工单①合并后遗留必改项（ACK 识别永不命中，用户裁决方案 A：事件始终携带 raw hex） | dev 真机 ACK 帧→ACKED→期望间隔回写闭环（2026-11-23 设备 57 实证）；347 单测全绿；下游只读核查无数据写入 | HKT-DeviceHub/docs/telemetry-event-contract.md（契约增量 v1）；HKT-DeviceHub/docs/runbook-device-commands.md §12 缺陷记录 | !7 REST hex 附着 + WS 同 frameId 补全事件 |
| !10（工单A，无独立 issue） | feature/standard | 2026-11-23 提示词工单A「设备台账下发命令 + 操作者留痕」（l1#1 命令模块的运维入口）；设计正本 HKT-DeviceHub/docs/features/device-commands/console-command-send-design.md §2–§8 | 控制台 #/devices「下发命令」→ 提交 → 设备开窗后「已确认」；操作者名在下发记录卡片 / 命令监管列表 / 详情三处可见；收尾设备 runMode=0 idle=30 经 TB 回读帧证实。dev 验证 69 项 = 68 PASS / 0 FAIL / 1 BLOCKED（提示词指定的设备 57 离线，真机项改在设备 56 完成）；361 单测全绿 | HKT-DeviceHub/docs/features/device-commands/{console-command-send-design,command-api-contract,verification-report}.md（§七）；证据 verification/20261123-console-send/ | !10（待用户 /approve + /tested）：Flyway V10 `device_commands.operator`（VARCHAR(64) NULL，写一次）+ 可选请求头 `X-Operator`（创建落库、取消只记日志）+ 列表/详情回显 `operator`；控制台台账行与抽屉按钮、下发弹窗（设置上报间隔简单/高级模式、时间同步）、15s 在途跟踪（切页/关抽屉/隐藏即停、单设备 60 分钟上限）、下发记录卡片、监管页操作者列；真机设备 56 命令 #283/#284 ACKED |

| HKT-Device | 硬件通讯模块选型答复（瘤胃胶囊与通用传感） | docs/research/2026-11-瘤胃胶囊与通用传感产品硬件方案选型说明-V1.0.docx（待补）+ 03-device-planning 迁入 | 规划 | approved | 2026-11-30 |
