# 工单A（台账下发命令 + 操作者留痕）dev 验证 — 2026-12-02 09:03

PASS=35 FAIL=0 BLOCKED=0

| 编号 | 期望 | 实际 | 结论 | 备注 |
|---|---|---|---|---|
| V-A4.1a | 设备 57 行「下发命令」可用（唯一实心按钮） | {'disabled': False, 'title': '下发下行命令（设置上报间隔 / 时间同步）'} | PASS |  |
| V-A4.1b | 非 ACTIVE 行按钮置灰并提示「设备未处于正常状态」 | {'disabled': True, 'title': '设备未处于正常状态'} | PASS |  |
| V-A4.1c | ACTIVE 且未绑定 TB 的行：置灰并提示「设备未绑定 ThingsBoard，无法下行」；状态与未绑定同时成立时状态原因优先 | {'activeUnbound': {'disabled': True, 'title': '设备未绑定 ThingsBoard，无法下行'}, 'decommissionedUnbound': {'disabled': True, 'title': '设备未处于正常状态'}} | PASS | dev 台账真实数据无「ACTIVE 且未绑定」行（未绑定的行都是非 ACTIVE，见 V-A4.1b 同类原因）；此处两条假行只存在于拦截后的列表响应 |
| V-A4.2 | 弹窗标题 / 设备现状条 / Class A 等待说明 / 默认值（当前周期、替换在途、24h、高级模式收起） | {'title': '下发命令 · 00956906000fb9e3', 'ctx': '设备现状\n当前上报周期（期望间隔）30 分钟 · 最近一帧 11-27 10:37\n何时送达\nClass A 设备：命令在设备下一次上报后下发，最长约等一个上报周期', 'idle': '30', 'ttl': '86400', 'supersede': True, 'advOpen': False} | PASS |  |
| V-A4.3a | 0 / 1441 / 10.5 报错（与后端 1–1440 整数规则一致） | {'0': '上报间隔须为 1–1440 的整数分钟', '1441': '上报间隔须为 1–1440 的整数分钟', '10.5': '上报间隔须为 1–1440 的整数分钟'} | PASS |  |
| V-A4.3b | 30 分钟：预览「每天 48 帧」、无报错 | {'preview': '固定间隔：每天 48 帧', 'err': ''} | PASS |  |
| V-A4.3c | 15 分钟：预览 96 帧 + 电池警示 | {'preview': '固定间隔：每天 96 帧 · 比出厂默认（30 分钟）更密，将缩短电池寿命', 'err': ''} | PASS |  |
| V-A4.3g | 下限 1 分钟被接受：1 分钟预览「每天 1440 帧」+ 电池警示；5 分钟同样接受 | {'1': '固定间隔：每天 1440 帧 · 比出厂默认（30 分钟）更密，将缩短电池寿命', '5': '固定间隔：每天 288 帧 · 比出厂默认（30 分钟）更密，将缩短电池寿命', 'err1': '', 'err5': ''} | PASS |  |
| V-A4.3h | 校验不通过时「确认下发」禁用，改回合法值后恢复可用 | {'idle=0 (invalid)': True, 'idle=30 (valid)': False} | PASS |  |
| V-A4.3d | 快捷值 20 一键填入 | 20 | PASS |  |
| V-A4.3e | 底部 payload 预览（runMode=0 不带 slots） | {"command":"setReportConfig","payload":{"runMode":0,"idleReportIntervalMinutes":30},"supersede":true,"ttlSeconds":86400} | PASS |  |
| V-A4.3f | 有效期切换 7 天 → ttlSeconds 604800 | {"command":"setReportConfig","payload":{"runMode":0,"idleReportIntervalMinutes":30},"supersede":true,"ttlSeconds":604800} | PASS |  |
| V-A4.4a | 高级模式默认预览：08:00–18:00 每 10 分钟上报、其余时间每 30 分钟上报、每天约 88 帧（10h×6 + 14h×2） | {'preview': '08:00–18:00 每 10 分钟上报，其余时间每 30 分钟上报 · 每天约 88 帧 · 比出厂默认（30 分钟）更密，将缩短电池寿命', 'err': ''} | PASS | 设计稿示例手写为「约 84 帧」，按其原型的公式实算为 88；以公式为准 |
| V-A4.4b | 高级模式校验：start==end / 重叠 / 跨午夜重叠 / 跨午夜相邻通过 / 时段 2 半填 / 空闲间隔越界 | {'same': '时段 1 的开始与结束不能相同', 'overlap': '两个时段不能重叠', 'wrapOverlap': '两个时段不能重叠', 'wrapOk': '', 'partial': '请填写时段 2 的开始与结束时间', 'free': '空闲时段间隔须为 1–1440 的整数分钟'} | PASS |  |
| V-A4.4c | 高级模式 payload（runMode=1 + 两时段 + 空闲间隔；字段序同后端规范化回显） | {'command': 'setReportConfig', 'payload': {'runMode': 1, 'idleReportIntervalMinutes': 30, 'slots': [{'start': '22:00', 'end': '06:00', 'intervalMinutes': 10}, {'start': '06:00', 'end': '22:00', 'inter | PASS |  |
| V-A4.4d | 「实验性」标注文案 | {'badge': '实验性', 'note': '实验性（真机已验证调度生效，采用与否以回读为准）'} | PASS |  |
| V-A4.5 | 关闭「替换在途同类命令」时提示在途命令 | {'supersedeOn': '', 'supersedeOff': '该设备已有 1 条在途命令（#999001 排队中），新命令将排在其后'} | PASS |  |
| V-A4.6 | 时间同步只读 + 当前时间预览（UTC+8、逐秒走动）、payload 为 {} | {'now': '2026-12-02 08:58:30', 'later': '2026-12-02 08:58:31', 'skewSec': 0.0, 'payload': {}} | PASS |  |
| V-A4.7 | 弹窗与页面无横向溢出（1440 / 390 视口） | {'1440': {'doc': 0, 'modal': 0}, '390': {'doc': 0, 'modal': 0}} | PASS |  |
| V-A4.7b | 台账页 390 视口无页面级横向溢出（表格自身横向滚动） | 0 | PASS |  |
| V-A4.8a | 抽屉头部「下发命令」按钮可用 | {'count': 1, 'disabled': False} | PASS |  |
| V-A4.8b | 下发记录卡片：间隔标签已补全、状态徽标、操作者名（percent-encoded 值解码显示） | {'label': '上报间隔 30 分钟', 'badge': '排队中', 'operator': 'zcode验收甲'} | PASS |  |
| V-A4.8c | 记录行点击展开详情（payload 回显 / tbRpcId / 签发人） | PAYLOAD（校验后规范化 JSON 回显） \| { \|   "runMode": 0, \|   "idleReportIntervalMinutes": 30 \| } \| 标识与追踪 \| tbRpcId（TB persistent RPC） \| 00000000-0000-0000-0000-00000000aaaa \| correlationId（下行帧 seq 审计号） \| 0 \| ope | PASS |  |
| V-A4.8d | 非 ACTIVE 设备：抽屉头部按钮同样置灰并提示原因 | {'disabled': True, 'title': '设备未处于正常状态'} | PASS |  |
| V-A4.9 | 命令监管列表有「操作者」窄列（审计号之后、操作之前） | {'heads': ['命令号', '设备 EUI', '命令', '状态', '创建时间', '投递 / 确认', '审计号', '操作者', '操作'], 'operatorColumnSample': ['〈操作者名，已脱敏〉', '〈操作者名，已脱敏〉', '1251']} | PASS |  |
| V-A4.9b | 详情弹层含操作者行 | PAYLOAD（校验后规范化 JSON 回显） \| { \|   "slots": [], \|   "runMode": 0, \|   "idleReportIntervalMinutes": 30 \| } \| 标识与追踪 \| tbRpcId（TB persistent RPC） \| 151b603c-5728-40d4-b7ad-463c15dcdf53 \| correlationId（下行帧 s | PASS |  |
| V-A4.10a | 提交 202 → toast（命令号+状态）→ 行徽标「排队中」→ 请求头带 X-Operator | {'status': 202, 'toast': '已下发：命令 #999001 · 排队中', 'badge': ['排队中'], 'xOperator': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'requestBody': {'command': 'setReportConfig', 'payload': {'runMode': 0, 'idleReportI | PASS |  |
| V-A4.10b | 只为在途设备轮询：17s 内恰好 1 次命令详情请求（约 15s 一轮） | {'before': 1, 'after': 2} | PASS |  |
| V-A4.10c | 设备回执 → toast「已确认」+ 行徽标「已确认」 | {'toast': '命令 #999001（设置上报间隔） 已确认：设备已回执收到帧，是否采用以下一帧回读为准', 'badge': ['已确认']} | PASS | 「已确认」口径 = 设备回执收到帧；是否采用以下一帧回读为准 |
| V-A4.11a | 关抽屉即停 | {'pollsBeforeClose': 1, 'pollsIn33sAfter': 0, 'badge': []} | PASS |  |
| V-A4.11b | 切页即停（切到命令监管） | {'pollsBeforeSwitch': 1, 'pollsIn33sAfter': 0, 'badgeAfterReturn': []} | PASS |  |
| V-A4.11c | 标签页隐藏即停 | {'pollsBeforeHide': 1, 'pollsIn33sAfter': 0, 'badge': []} | PASS | 无头浏览器无法真实切后台：覆盖 document.hidden 并派发 visibilitychange 模拟 |
| V-A4.11d | 单设备 60 分钟上限 | {'pollsBeforeSkew': 1, 'pollsIn33sAfter': 0, 'badge': []} | PASS | 模拟时钟前移 61 分钟（真实 60 分钟不等待） |
| V-A4.12 | 全程浏览器控制台 0 报错、0 未捕获异常 | [] | PASS |  |
| V-A4.13 | 未登记操作者时点「下发命令」先登记，保存后进入弹窗并写入本机 | {'prompt': '登记操作者', 'stored': 'zcode验收甲', 'errors': []} | PASS |  |

> 注：监管页「操作者」列取到的是真实操作者名，文本证据与截图 `V-A4.9-commands-operator-column.png` 中已脱敏。
