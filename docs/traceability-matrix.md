# 追溯矩阵（唯一权威源）

| 工单 | 类型/分级 | 源需求 | 验收标准 | 上下文 | 实现产出 |
| --- | --- | --- | --- | --- | --- |
| #2 | feature/standard | 模拟 PRD §3.2 | UJ-1 A1 | svc-comfort/看板 | !1 + room-card.{js,test.js} |
| #3 | feature/major | 模拟 PRD §3.3 | UJ-2 A1 | svc-comfort | !2 |
| #1 | feature/major | smart-livestock #22（工单①，D1=C/D2=B/D3=B/D4=A 裁决） | spec §9：M0 六条 + 模块六条 | HKT-DeviceHub/docs/features/device-commands/spec.md；roadmap-commands.md | !1 spec v1；!2 spec v2（评审修订+D4 落定） |
| #2 | fix/standard | l1#1 工单①合并后遗留必改项（ACK 识别永不命中，用户裁决方案 A：事件始终携带 raw hex） | dev 真机 ACK 帧→ACKED→期望间隔回写闭环（2026-11-23 设备 57 实证）；347 单测全绿；下游只读核查无数据写入 | HKT-DeviceHub/docs/telemetry-event-contract.md（契约增量 v1）；HKT-DeviceHub/docs/runbook-device-commands.md §12 缺陷记录 | !7 REST hex 附着 + WS 同 frameId 补全事件 |
| #7（MR !10，工单A） | feature/standard | 2026-11-23 提示词工单A「设备台账下发命令 + 操作者留痕」（l1#1 命令模块的运维入口）+ 2026-12-01 用户裁决的第二轮修订（间隔下限 1 分钟、确认按钮门控、按机型默认能力段）；设计正本 HKT-DeviceHub/docs/features/device-commands/console-command-send-design.md §2–§8 | 控制台 #/devices「下发命令」→ 提交 → 设备开窗后「已确认」；操作者名在下发记录卡片 / 命令监管列表 / 详情三处可见；收尾设备 runMode=0 idle=30 经回读帧证实。dev 验证 86 项 = 82 PASS / 1 FAIL（脚本期望值笔误，界面正确）/ 3 BLOCKED（设备 57 离线；1 分钟上报节奏室内无法证实——用户 12-02 确认已在室外验证；分时段检查的恢复回读因脚本缺陷未取到），另有 7 项因脚本缺陷未执行；371 单测全绿 | HKT-DeviceHub/docs/features/device-commands/{console-command-send-design,spec,command-api-contract,verification-report}.md（§七）；证据 verification/20261123-console-send/（含 migration-1202、smoke-1202、dualslot-1202）、20261201-ns-history-fb987/、20261202-reconcile-fix/ | !10（用户已 /approve，待 /tested）：Flyway V10 `device_commands.operator`（VARCHAR(64) NULL，写一次）+ 可选请求头 `X-Operator`（创建落库、取消只记日志）+ 列表/详情回显 `operator`；V11 存量能力段回填；控制台台账行与抽屉按钮、下发弹窗（设置上报间隔简单/高级模式 1–1440 分钟、时间同步）、校验不过时禁用「确认下发」、15s 在途跟踪、下发记录卡片、监管页操作者列；随行修复期望间隔对账（每台设备只与最新一条已确认命令对账，`fe008f05`）；真机设备 56 #283/#284、设备 74 #285–#288 均 ACKED；12-02：高级模式分时段经控制台真机下发（设备 56 #289 ACKED、回读 runMode=1，#290 恢复 runMode=0 / idle=30）；注册默认能力段 6 条单测（`93ead7b8`）；设计稿回写（`571210e3`）；越界文件单独提 !11；dev 假设备 58 已退役 |

| HKT-Device | 硬件通讯模块选型答复（瘤胃胶囊与通用传感） | docs/research/2026-11-瘤胃胶囊与通用传感产品硬件方案选型说明-V1.0.docx（待补）+ 03-device-planning 迁入 | 规划 | approved | 2026-11-30 |
