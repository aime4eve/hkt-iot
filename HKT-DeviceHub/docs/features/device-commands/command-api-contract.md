# DeviceHub 命令 API 契约（工单② 消费正本）

> **定位**：工单②（livestock server `DeviceHubClient` 扩展与业务编排，issue #22）调用 DeviceHub 下行命令 REST 的**单一入口文档**——错误码、payload schema、取消/排队语义、状态机可见口径全部以本文为准。
> 上游正本：`spec.md` §4（REST 契约）/ §5.1（状态机与取消竞态裁判）/ §5.4（职责边界）/ §7.2（提交与取消）；本文不与 spec 冲突，仅补齐消费侧需要的信息与两处增补规则（见 §4.1、§5.3，均标注）。
> 基线：plan Task 4（2026-11-22）。DeviceHub 侧实现：`application/command/CommandService`。
> **V10 增量（2026-11-23，控制台台账下发命令随行）**：新增可选请求头 `X-Operator`（§1.1）+ 列表/详情响应字段 `operator`（§8）。端点、payload schema、错误码表、202 响应体形状均不变——对②为纯增量，既有调用无需改动。
> ⚠ 错误载体已定形（plan Task 5，2026-11-22）：`CommandException` 映射为四字段 `{status,error,message,code}`（§3）；**查询参数类 400**（`status=` 未知值 / `limit`、`offset` 非数字）走既有旧三字段载体 `{status,error,message}`，无 `code`（见 §8）。

---

## 1. 端点与资源

资源路径（spec §4 冻结）：`/api/v1/devices/{deviceId}/commands`（deviceId = `registered_devices.id`）与 `/api/v1/commands/{commandId}`。所有端点要求 `X-Project: LIVESTOCK|PARKING` 头。

| 方法 | 路径 | 语义 | 成功响应 |
|---|---|---|---|
| POST | `/api/v1/devices/{deviceId}/commands` | 创建并排队命令 | `202 {"commandId":123,"status":"PENDING","tbRpcId":"uuid"}` |
| GET | `/api/v1/devices/{deviceId}/commands?status=&limit=&offset=` | 该设备命令列表（created_at 倒序） | `200 {"items":[…],"total":n}` |
| GET | `/api/v1/commands/{commandId}` | 单条详情（含 payload 回显） | `200` 单对象 |
| POST | `/api/v1/commands/{commandId}/cancel` | 取消 | PENDING 且删除成功 → `200` 状态 `CANCELLED` |

创建请求体：

```json
{"command":"setReportConfig","payload":{…},"supersede":true,"ttlSeconds":86400}
```

- `command` 一期枚举：`setTimeSync` / `setReportConfig`（精确匹配，大小写敏感）。
- `payload` 按命令传结构化字段（§4），**不传裸 hex**。
- `supersede` 缺省视为 `true`。
- `ttlSeconds` 缺省 86400（见 §5.3）。

### 1.1 请求头：`X-Project` 与 `X-Operator`

| 头 | 必填 | 语义 |
|---|---|---|
| `X-Project` | 是（缺失 400，§2） | 项目视野与越权守卫 |
| `X-Operator` | **否** | **签发人留痕**（V10，2026-11-23）：`POST /api/v1/devices/{deviceId}/commands` 把它落到 `device_commands.operator`，列表/详情回显为 `operator`（§8）；`POST /api/v1/commands/{commandId}/cancel` 本期**只写应用日志、不落库**（取消者不记） |

`X-Operator` 取值规则（DeviceHub 侧 `CommandService.normalizeOperator`，对两个写端点一致）：

- 缺省或全空白 → `NULL`（不写空串审计行）；
- `trim` → 去掉 ISO 控制字符 → 超过 64 个码点截断到 64（按码点截，不切断代理对）；
- **不校验格式**：值是调用方自报的审计线索，不是身份凭证（REST 面无鉴权，spec §10.1）；
- 编码约定：运维控制台沿用既有约定发 **percent-encoded** 值（如 `%E5%BC%A0%E4%B8%89`——裸中文会让浏览器 fetch 挂起），展示时自行解码；其他客户端可直接发原始 ASCII。**后端原样存储、不解码**，因此 64 上限按编码后的字符计（一个中文字 = 9 个字符，超过 7 个汉字会被截断）。

本次增量**不新增错误码**（§3 八枚不变）：`X-Operator` 任何取值都不会导致请求被拒。

---

## 2. X-Project 守卫（404 统一口径）

- 头缺失或空白 → `400 MISSING_PROJECT_HEADER`。
- **头值不是 `LIVESTOCK|PARKING`、设备不存在、设备 project 与头不符、命令不存在、命令所属设备 project 与头不符——一律同一个 404**（code=`DEVICE_NOT_FOUND`，message 恒定不区分原因）。这是刻意的反泄露设计：调用方无法通过响应差异探测跨项目资源的存在性。
- 404 的 message 不含资源细节；排障以 DeviceHub 服务端日志为准。

---

## 3. 八错误码表（对②的正本）

统一载体（plan Task 5 定形，保留既有 `{status,error,message}` 三字段并增列 `code`）：`{"status":<http>,"error":"<Reason Phrase>","message":"<english>","code":"<MACHINE_CODE>"}`（DeviceHub 一期无 i18n，message 英文；由 `GlobalExceptionHandler` 的 `@ExceptionHandler(CommandException)` 映射）。

| code | HTTP | 触发点 | ②侧处置建议 |
|---|---|---|---|
| `DEVICE_NOT_FOUND` | 404 | §2 守卫全部分支（设备/命令不存在、跨项目、未知 project 头值） | 停止重试；检查设备号与 X-Project |
| `COMMAND_NOT_SUPPORTED` | 422 | `command` 字符串未知，或已知但 ∉ 该设备 `capabilities.commands` 白名单 | 停止重试；检查命令名与设备能力 |
| `DEVICE_NOT_DOWNLINK_CAPABLE` | 422 | capabilities JSON 不可解析 / `downlink` 非 true / 设备未绑定 TB 设备（无从提交） | 停止重试；走 reconcile 补能力段后再试 |
| `PAYLOAD_INVALID` | 422 | payload 违反 schema（§4.1/§4.2）；**runMode=0 携带 slots**（§4.1 增补）；`setTimeSync` payload 非空对象；`ttlSeconds` 越界（§5.3） | 停止重试；修正请求体 |
| `COMMAND_ALREADY_DELIVERED` | 409 | 取消 **SENT** 行（本地判定，不调 TB——帧已出撤不回）；或 **PENDING** 行 TB 防御性报已投递/不可删 | 视为"命令已出，结果待回读" |
| `COMMAND_TERMINAL` | 409 | 取消目标是终态命令（ACKED/UNACKED/FAILED/EXPIRED/CANCELLED/SUPERSEDED）；终态不复活 | 重试=POST 新命令 |
| `MISSING_PROJECT_HEADER` | 400 | `X-Project` 头缺失或空白 | 补头重试 |
| `COMMAND_QUEUE_UNAVAILABLE` | 503 | **创建**：TB 入队调用失败（网络/5xx）——命令行已置 `FAILED(failure_reason)`，重试=新命令；**取消**：TB DELETE 判定不可得（网络/5xx）——命令保持原状态，稍后重试取消是安全的 | 幂等重试（见 §5.4/§6.4） |

---

## 4. payload schema（正本）

### 4.1 `setReportConfig`（0x39）

```json
{"runMode": 1,
 "idleReportIntervalMinutes": 30,
 "slots": [
   {"start":"06:00","end":"20:00","intervalMinutes":30},
   {"start":"20:00","end":"06:00","intervalMinutes":60}
 ]}
```

| 字段 | 规则 |
|---|---|
| `runMode` | 0=常发（idle）或 1=按时段 |
| `idleReportIntervalMinutes` | 1–1440 分钟（2026-12-01 裁决：下限放开到固件全范围，硬件已确认支持 1 分钟上报） |
| `slots` | runMode=1 必填 1–2 项；runMode=0 **必须缺省或空数组**（见下方增补规则） |
| `slot.start/end` | 严格 `HH:mm`（两位小时:两位分，`6:00`/`06:00:30` 均拒绝）；`start != end` |
| `slot.intervalMinutes` | 1–1440；两时段跨午夜展开后不得重叠（端点相接合法：06:00-20:00 与 20:00-06:00 相邻合法） |
| 单槽省略 | 平台自动复制到槽 2（同值槽固件 else-if 分支不会重复触发） |

**增补规则（超出 spec §4 字面，DeviceHub 侧 fail-fast）**：`runMode=0` 且携带非空 `slots` → `422 PAYLOAD_INVALID`。理由：固件 runMode=0 分支完全忽略 slots，平台若静默吞掉该字段，用户会拿到"半生效假成功"；宁可拒绝也不无声丢弃。

**payload 回显口径**：详情端点回显的 `payload` 是**校验通过的规范化 JSON**（未知字段被剔除、字段名固定为上表），非原始入参。

### 4.2 `setTimeSync`（0x80）

payload 必须是**空对象 `{}`**（或缺省）。时间值由 DeviceHub 在编码时生成（UTC+8），不接受业务传值。

---

## 5. 创建语义

### 5.1 排队语义：没有 409 COMMAND_IN_FLIGHT

Class A 排队是常态：同设备可并发提交多条命令，按设备 FIFO 顺序投递（TB device actor 保证，spec §7.1）。**不要假设"同设备同时只能有一条在途"**——二期不引入该约束；同命令在途多条交给 `supersede` 处理。

### 5.2 supersede（默认 true）

创建时若同设备同 `command` 存在非终态（PENDING/SENT）旧命令：旧命令处置后**再**提交新命令（spec §7.2——可删项的 DELETE 先于新提交，保证过期配置不会排在新配置之后投递）。处置矩阵：

| 旧命令状态 | 队列侧动作 | 旧命令处置 | 新命令 |
|---|---|---|---|
| PENDING | TB `DELETE`，按原子结果裁决 | 删除成功（含 TB 404，目标已不在队列）→ `SUPERSEDED`，`superseded_by` = 新命令号 | 正常提交 |
| PENDING | TB `DELETE` 报已投递/不可删（ALREADY_DELIVERED） | **保持原状**（继续投递），不写 SUPERSEDED | **照常提交，不阻断** |
| PENDING | 队列侧失败（FAILED） | 保持原状，交由 Reaper 对账 | **照常提交，不阻断** |
| SENT | **不调 TB（本地判定）** | → `SUPERSEDED`，`superseded_by` = 新命令号（帧已出撤不回，TB DELETE 只删记录无意义） | **照常提交**：FIFO 下新配置排后最终生效 |

**SENT 行与 ALREADY_DELIVERED 的业务后果**（消费方需要理解）：旧命令帧已出站无法撤回，阻断新命令既不能撤回投递也不符合调用意图。TB 按设备 FIFO，旧配置先到、新配置紧随其后；0x39/0x80 设备端为幂等写，设备最终收敛到**最新配置**——这正是 supersede"最新设置生效"的业务语义。PENDING 行保持原状者之后由 Reaper 按队列事实同步到其自然终态。

### 5.3 ttlSeconds

默认 `86400`（24h），范围 1–604800（7d 上限）。**越界直接 422 PAYLOAD_INVALID，不做静默截断**（防止单位错误 ms/s 被无声吞掉）。过期未投递的命令由 TB 判 EXPIRED，Reaper 同步为 `EXPIRED`（终态）。

### 5.4 入队失败（503）

落库与入队是两个阶段：命令行**先落库为 PENDING**（含创建时间点的设备期望间隔快照列），再调 TB 提交；TB 调用失败（网络/5xx）时该行置 `FAILED(failure_reason)` 并返回 `503 COMMAND_QUEUE_UNAVAILABLE`。

- `FAILED` 终态不复活，**重试=POST 新命令**（审计链完整）。
- 此时已被 supersede 作废的旧命令**不回滚**（SUPERSEDED 同为终态）；其 TB 队列项已被删除，设备不会收到旧配置。
- 极小概率窗口：落库后、入队前进程崩溃 → 残留 `tb_rpc_id` 为空的 PENDING 行，由 DeviceHub Reaper（Task 6）在创建 2 分钟后重投一次，再败转 FAILED。**②侧对 PENDING 行不要自行超时判定**，以查询端点返回的状态为准。

### 5.5 correlation_id（审计号）

下行帧 seq（0–255 循环）记入 `correlation_id`。设备 ACK **不回显**下行 seq（固件实据 communicate.c:302-320，ACK 第 5 字节是设备自己的上行计数）——该号**仅作事后审计对账，不是匹配键**（spec §5.3）。②侧不要尝试用 ACK 帧 / correlation_id 做命令级配对。

---

## 6. 取消语义

| 目标状态 | TB DELETE 结果 | 响应 |
|---|---|---|
| PENDING | 删除成功 | `200`，状态 → `CANCELLED` |
| PENDING | TB 404（rpc 已不存在：过期被清理等） | `200`，状态 → `CANCELLED`（**幂等取消**：目标已不在队列，取消语义达成——spec §5.1/plan Task 4 裁决） |
| PENDING（尚未入队，`tb_rpc_id` 空） | 无队列项可删 | `200`，状态 → `CANCELLED`（本地直接取消） |
| SENT | **不调 TB（本地判定：帧已出，TB DELETE 撤不回投递）** | `409 COMMAND_ALREADY_DELIVERED` |
| 终态（任意） | 不调 TB | `409 COMMAND_TERMINAL` |
| 任意非终态 | TB 网络/5xx | `503 COMMAND_QUEUE_UNAVAILABLE`，命令**保持原状态**，重试取消安全 |

**⚠ M0-2 残余风险（spec §5.1 已标注，范围已收窄）**：SENT 行取消已在本地判定（409，不调 TB），M0-2 对它不再构成语义改写。残余风险只剩 **PENDING 行的竞态假 CANCELLED**：行记 PENDING 但 TB 侧实际已 DELIVERED，而 TB 3.8.0 deleteRpc 无状态检查、DELETE 返回 200 → 该行被标 CANCELLED 而帧实际已投递（设备仍会执行该配置）。post-M0 可在 DELETE 前加一次 GET 状态预检消除该窗口；**当前接受此残余风险**。②侧消费取消响应时以响应里的状态字段为准。

---

## 7. 状态机对②可见口径

八态（spec §5.1）：`PENDING`、`SENT` 为非终态；`ACKED`、`UNACKED`、`FAILED`、`EXPIRED`、`CANCELLED`、`SUPERSEDED` 为终态（不复活，重试=新命令）。

| 状态 | 对②的含义 |
|---|---|
| `PENDING` | 已受理在 TB 队列（含 TB QUEUED；尚未投递到模块） |
| `SENT` | TB DELIVERED：模块已收到帧，空口窗口已占用 |
| `ACKED` | 设备回了 ACK 帧（帧已收≠配置通过——固件 TLV 校验失败会静默丢弃） |
| `UNACKED` | **结果未知，不是失败**。确认窗口耗尽无 ACK 即入此终态；固件校验失败静默丢弃也表现为 UNACKED。②侧不得按失败告警（spec §5.6：UNACKED 仅信息级提示，按命令粒度去重） |
| `FAILED` | 投递耗尽/提交失败；`failure_reason` 有摘要 |
| `EXPIRED` | TTL 到期未投递 |
| `CANCELLED` | 用户取消成功（含幂等取消） |
| `SUPERSEDED` | 被同设备同类新命令作废（`superseded_by` 指向新命令） |

**"已生效"（APPLIED）不设状态——永远不要等这个状态**（spec §5.4）：0x39 回读值与下发值的比对属业务语义，由②消费遥测自行判定。注意假阳性：回读的是 FLASH 配置快照，runMode=1 双时段场景"回读=下发值"≠"已生效"（时段未到）——②的展示口径建议"已写入，时段 hh:mm 生效"（终裁依 M0 双时段实验）。

**当前间隔权威源**：`GET /api/v1/devices/{id}`（既有设备查询端点）回显 `expected_report_interval_seconds`；命令 ACKED 时 DeviceHub 回写该列（§5.5 纠偏）。②展示"每台设备当前间隔"以此为准，不解析遥测流。

---

## 8. 查询与分页

- 列表：`limit` 缺省 20；**`<1` 视为缺省 20**、`>100` 按 100 封顶处理（可预期收敛，不报错）；`offset` 为行偏移（不必是 limit 的倍数）；固定 `created_at` 倒序；`status` 可选多值过滤（逗号分隔，已落地）。
- **`status=` 解析口径（Task 5 落地）**：逗号分隔多值（如 `status=PENDING,SENT`），精确匹配大小写敏感；未知枚举值 → `400`（`IllegalArgumentException` 走既有 handler）；`limit`/`offset` 非数字 → 同口径 `400`。**查询参数类错误载体无 `code`**（不经 `CommandException` 映射，维持旧三字段 `{status,error,message}`）。
- 响应 `total` 为过滤后总数；分页遍历用 `offset += limit`。
- 详情含 `payload` 回显（§4.1 规范化口径）与 `tbRpcId`、`correlationId`、`operator`、`failureReason`、`supersededBy`、`expectedIntervalAtCreation`、各时间戳（实体字段驼峰映射，Task 5 定形）。
- **`operator`**（V10，2026-11-23）：列表行与详情都带，字符串或 `null`（签发时未带 `X-Operator` 头，或历史行）。② 侧只作展示/审计用途，不要拿它做授权判断。

---

## 9. 与 spec 的映射及 M0 待定项

- 本文 = spec §4 的消费侧展开 + §5.1/§5.4/§5.5/§7.2 的口径摘录；字段与语义冲突时以 `spec.md` 为最终正本并回修本文。
- **本文所列端点即 ② 的全部消费面（冻结）**：DeviceHub swagger 中另有一个 `GET /api/v1/commands`（跨设备全局列表，2026-11-22 Task 9 A 案裁决）——那是 DeviceHub console/运维的**专用只读端点，不在 ② 消费面内，② 不要调用**（spec §4 表已标注 console/ops only）。
- M0 待定项对本文的潜在影响：
  1. **M0-2**（§6 取消语义）：SENT 取消已本地判定（409），M0-2 的残余影响收窄为 PENDING 行竞态假 CANCELLED（post-M0 可加 GET 状态预检消除，当前接受）；
  2. **M0-1**（对②无感知）：提交响应体形状由 DeviceHub 适配器内部兼容，`tbRpcId` 字段对②恒定可用。
- fPort 当前取设备 `capabilities.fPort`，缺省 10（D2=B）；M0 后若有定案仅影响种子值，②无感知。
