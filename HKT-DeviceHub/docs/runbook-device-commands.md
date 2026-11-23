# 下行命令队列运行手册（TB persistent RPC 实测正本）

> 工单① plan Task 3 首步产出（2026-11-22 实测探测）。正本来源：172.22.3.105 实例 swagger
> `/v3/api-docs` + TB v3.8 源码交叉核对 + 实例 curl 存在性探测。**与 spec §7.2 正文不一致处
> 以本文为准**（差异清单见 §3）。探测全程只用随机 UUID（不存在设备/rpc id），零副作用，
> 未对任何真实设备提交 RPC；凭据经 ssh stdin→远端临时文件→即用即删，未落盘未入报告。
>
> **Task 8 增补（2026-11-22）**：§9–§15 为运维章节——种子设备关联、部署后冒烟（plan §6
> 第 3 条）、springdoc 快照核对、M0 六步骤操作指引、Reaper 停摆拨测接入、过渡期 IM 桥接
> （P3-2）、回滚。§10/§11 标注"部署后执行"的检查在本 Task 编码期**尚未实际执行**（本机无
> docker CLI），不得提前标记通过。

## 1. 实例与认证

| 项 | 实测值 |
|---|---|
| 实例 | `http://172.22.3.105`（80 端口；8080 拒连） |
| 版本 | **3.8.0**（`GET /api/system/info` → `{"version":"3.8.0"}`，swagger info 同） |
| 登录 | `POST /api/auth/login` body `{"username","password"}` → `{"token","refreshToken"}`（token 长度实测 586） |
| 调用头 | `X-Authorization: Bearer <token>`（不是 `Authorization`，与 TbClient 既有约定一致） |
| token TTL | ~1h；TbClient 按 50min 主动刷新 + 401 重登重放一次 |
| 凭据来源 | 部署侧环境变量注入（dev 容器 env），application.yml 中默认值为空（"必须注入"），本手册不记录密码 |

认证失败错误体（实测，errorCode=10）：

```json
{"status":401,"message":"Authentication failed","errorCode":10,"timestamp":1795349187362}
```

## 2. RPC 端点路径正本（TB 3.8.0）

swagger `/v3/api-docs` RpcController 段全量 RPC 路径：

| 操作 | 路径正本 | 说明 |
|---|---|---|
| 提交（oneway） | `POST /api/rpc/oneway/{deviceId}` | **persistent 由 body `persistent:true` 表达**，与 oneway/twoway 路径正交 |
| 提交（twoway） | `POST /api/rpc/twoway/{deviceId}` | 本模块不用（ACK 走遥测通道，spec §7.2） |
| 查状态 | `GET /api/rpc/persistent/{rpcId}` | 返回 Rpc 对象（§4） |
| 按设备查 | `GET /api/rpc/persistent/device/{deviceId}?pageSize&page&rpcStatus&textSearch&sortProperty&sortOrder` | 分页列表，rpcStatus 可过滤（不接受 DELETED） |
| 取消 | `DELETE /api/rpc/persistent/{rpcId}` | 成功=200 空体；404=rpc 不存在（§5） |
| V1 旧路径 | `POST /api/plugins/rpc/oneway|twoway/{deviceId}` | 遗留（TbUrlConstants.RPC_V1_URL_PREFIX），不用 |

**`/api/v2/rpc/*` 在 TB 3.8.0 上不存在**（实测 404，错误体 `No static resource api/v2/rpc/...`）。
TB 源码定案：`TbUrlConstants.RPC_V2_URL_PREFIX = "/api/rpc"`（所谓 "v2" 语义就是裸 `/api/rpc`，
V1 才带 `/api/plugins` 前缀）。

## 3. 与 spec 正文差异清单（spec 修订待办）

| # | spec 原文（§2 链路图 / §7.2） | 实测正本 | 影响 |
|---|---|---|---|
| 1 | `POST /api/v2/rpc/oneway/{tbDeviceId}` | `POST /api/rpc/oneway/{tbDeviceId}` | 提交/取消/查状态全部换前缀；spec §2/§3/§5.1/§7.2/§7.3 已按本正本修订（2026-11-22 docs commit） |
| 2 | body `{"persistent":true,"ttlMs":<ttlSeconds×1000>}`，暗示独立 persistent 路径 | persistent 是 **body 布尔字段**；**无 `ttlMs` 字段**——TTL 用 `expirationTime`（epoch 毫秒，绝对时刻，覆盖 `timeout`）表达 | Task 3 适配器已按正本实现；spec §7.2 修订 |
| 3 | （核对无差异）| spec §7.1 原文 RpcStatus 已列全八态（QUEUED/SENT/DELIVERED/SUCCESSFUL/TIMEOUT/EXPIRED/FAILED/DELETED），与 swagger Rpc schema 枚举一致 | 无需修订；Port 的 QueueStatus 按八态 + NOT_FOUND 建模 |
| 4 | （未提及） | 提交响应体=**rpcId UUID**（persistent 专用；lightweight 则是 200/504）。rpcId 字段名：响应解析按 `id.id`（Rpc schema `id` 为 `{id,entityType:"RPC"}` 对象），提交响应体具体形状见 §6 M0-1 | tb_rpc_id 列来源 |

请求体字段正本（TB 3.8 `AbstractRpcController.handleDeviceRPCRequest` + swagger javadoc 双重确认）：

| 字段 | 必填 | 正本语义 |
|---|---|---|
| `method` | 是 | RPC 方法名（本模块固定 **`RawDownlink`**——规则链 v31 直通条目；`downlink` 不在编码器 `CmdCodecEnum` 内，payload 会被静默丢弃，M0-3 实证） |
| `params` | 是 | JSON 参数（本模块固定 `{"payload":"<完整帧 hex>"}`——完整下行帧由 DeviceHub 编码；fPort=10/confirmed=true 由规则链「构建OC请求参数」节点硬编码，**不经 RPC 传**） |
| `persistent` | 否（默认 false） | **true = persistent RPC（入 DB 队列、离线补发）** |
| `timeout` | 否（默认 10000，最小 5000） | lightweight 处理超时 ms；persistent 提交路径基本无感 |
| `expirationTime` | 否 | **epoch 毫秒绝对时刻，覆盖 timeout**——TTL 的正本载体 |
| `retries` | 否 | persistent 投递失败重试次数（null=TB 默认，ACTORS_RPC_MAX_RETRIES=5） |
| `additionalInfo` | 否 | 元数据（建议放 correlationId 供审计关联） |
| `requestUUID` | 否（源码可读，勿用） | 请求 id 覆盖，外部调用方不应设置 |

## 4. 查状态响应 schema（GET /api/rpc/persistent/{rpcId} → Rpc 对象）

```json
{
  "id": {"id": "<rpcId-uuid>", "entityType": "RPC"},
  "createdTime": 1609459200000,
  "tenantId": {"id": "...", "entityType": "TENANT"},
  "deviceId": {"id": "...", "entityType": "DEVICE"},
  "expirationTime": 1609462800000,
  "request": {"method": "...", "params": {}},
  "response": {},
  "status": "QUEUED | SENT | DELIVERED | SUCCESSFUL | TIMEOUT | EXPIRED | FAILED | DELETED",
  "additionalInfo": {}
}
```

状态映射到本模块（spec §5.1 已定，Task 6 Reaper 已落地 1fb064e5）：TB `QUEUED`→PENDING；
TB `DELIVERED`→SENT（sent_at=观测时刻——Rpc schema 无投递时间戳）；TB `SENT`（gateway 已发未确认）→ 归入 PENDING 观察态；
TB `FAILED`/`TIMEOUT`/`DELETED`/`NOT_FOUND`→FAILED（failure_reason 区分原因：tb rpc failed / tb rpc timeout / tb rpc deleted / tb rpc not found；NOT_FOUND=GET 404，已清除或 supersede 崩溃窗）；
TB `EXPIRED`→EXPIRED（Task 6 裁决 1fb064e5：TIMEOUT=投递重试耗尽属真失败，取代本节 Task 3 时代预裁定）；
TB `SUCCESSFUL`→（本模块 oneway 不产生，出现时按 SENT 处理并在 runbook 记录）。

## 5. 错误体形状（实测两种，解析必须两者兼容）

| 场景 | 形状 | 实测样例 |
|---|---|---|
| rpc 不存在（GET/DELETE 404） | JSON `{"status","message","errorCode":32,"timestamp"}` | `{"status":404,"message":"Rpc with id [4b2c8a86-...] is not found","errorCode":32,"timestamp":1795349312010}` |
| 设备不存在（POST 提交、按设备 GET 404） | **纯文本（非 JSON！）** | `Device with requested id wasn't found!` |
| 路径不存在（/api/v2/rpc/* 404） | JSON，message 带 `No static resource` | `{"status":404,"message":"No static resource api/v2/rpc/oneway/...","errorCode":32,"timestamp":...}` |
| 认证失败（401） | JSON，errorCode=10 | §1 样例 |

解析注意：TbClient 旧 `doExchange` 对纯文本错误体会 readTree 失败并把状态码吞进
IllegalStateException；Task 3 已在 TbClient 增设 `exchangeRaw`（返回原始 ResponseEntity，
非 401 HTTP 错误抛 `TbHttpException` 携带状态码+原始 body），适配器据此映射 404→NOT_FOUND。

## 6. 待 M0 验证项清单（真机，零 API 猜测残留）

1. **M0-1 提交响应体精确形状**：persistent 提交 200 的 body 是 `"rpcId"`（JSON 字符串）/裸 UUID 文本/
   对象包裹三种候选之一（TB 文档只说 "the result is rpcId UUID"；本实例无法用不存在设备验证成功体）。
   适配器已做三形兼容解析，M0 真机首单复核。
2. **M0-2 已投递 RPC 的 DELETE 行为**：TB 3.8 源码 `RpcV2Controller.deleteRpc` 无状态检查（DELIVERED 也可删，
   返回 200）——与 spec §5.1 "已投递不可删→COMMAND_ALREADY_DELIVERED" 假设不符。Port 保留
   ALREADY_DELIVERED 分支（映射 400/409），M0 真机实测 DELIVERED 态 DELETE 实际返回并回填本节。
3. **M0-3 OC connector 对 params `{"fPort","dataHex","confirmed"}` 的实投行为**（fPort=10 探测、
   0x39 写入即触发一次上报的观测，归 M0 六步骤 c/f）。
4. **M0-4 ACK 帧可达性**（M0 六步骤 b）：决定 Task 7 ack-matching flag。
5. **M0-5 expirationTime 语义复核**：真机观察到期 RPC 是否转 EXPIRED 并被清理（对齐 Reaper 的
   TTL→EXPIRED 迁移）。

## 7. 探测记录（2026-11-22，123 跳板 → 172.22.3.105）

| # | 探测 | 结果 |
|---|---|---|
| 1 | `POST /api/auth/login` | 200，`{token(586), refreshToken}`；错误口令 401（errorCode=10） |
| 2 | `GET /v3/api-docs`（免认证可达） | 815KB，openapi 3.1.0，RPC 路径 7 条（§2 表）；`Rpc`/`RpcId` schema 全文抓取 |
| 3 | `POST /api/rpc/oneway/{随机UUID}` persistent=true | 404 纯文本 `Device with requested id wasn't found!` |
| 4 | `POST /api/v2/rpc/oneway/{随机UUID}` | 404 `No static resource ...`（前缀不存在） |
| 5 | `GET /api/rpc/persistent/{随机UUID}` | 404 JSON `Rpc with id [...] is not found`（errorCode=32） |
| 6 | `GET /api/v2/rpc/persistent/{随机UUID}` | 404 路径不存在 |
| 7 | `DELETE /api/rpc/persistent/{随机UUID}` | 404 JSON 同上（取消 404→NOT_FOUND 映射依据） |
| 8 | `GET /api/rpc/persistent/device/{随机UUID}?pageSize=10&page=0` | 404 纯文本 device-not-found |
| 9 | `GET /api/system/info` | `{"version":"3.8.0"}` |

红线遵守：全部探测用随机生成 UUID，无真实设备/RPC 被触碰；凭据临时文件即用即删（远端 /tmp 均已验证清除）。

## 8. 版本门槛与备选

- TB 3.8.0 = persistent RPC REST v2 管理面完整（提交/查状态/按设备查/取消），满足本模块需求，**无需升级**。
- 若未来实例降级/更换且 v2 persistent 不可用：Port 接口不变，换 NS 备选适配器（spec §7.4，
  ChirpStack enqueue），Reaper 的状态同步退化为本地状态机（spec §7.4 已知限制）。
- 单实例 Reaper 假设（plan P-3）：HA 需求出现时引 ShedLock，见 plan §2 P-3。

---

# 运维章节（Task 8 增补）

## 9. 种子设备与 TB 关联（V9__seed_command_caps.sql）

V9 向 dev 库插入 1 台测试 TRACKER（**演示对象，非真实设备**），使全新库部署后即可走通命令链路。行形状（逐列）：

| 列 | 种子值 | 依据 |
|---|---|---|
| `dev_eui` | `TESTTRACKER00000001` | 显式测试值，满足 V1 `UNIQUE(project, dev_eui)` |
| `tb_device_id` | **NULL** | 迁移不耦合真实 TB 设备 UUID；由下方关联步骤补（`CommandService` 对未绑定设备返回 422） |
| `project` | `LIVESTOCK` | 首个消费方（smart-livestock，issue #22） |
| `device_type` | `TRACKER` | 0x39/0x80 目标机型（GAT-100） |
| `expected_report_interval_seconds` | `60` | TRACKER 注册默认（V3 头注 R-06：tracker 60）；对种子行即 plan §2 P-1 所述"错值"——首个 ACKED `setReportConfig` 回写纠偏，本演示对象即为展示该纠偏流 |
| `capabilities` | `{"downlink":true,"deviceClass":"A","fPort":10,"commands":["setTimeSync","setReportConfig"]}` | spec §6 downlink 段；fPort=10 为 D2=B 默认，M0 定案后一行 UPDATE 更新（plan §4） |
| `status` | `ACTIVE` | `RegistrationStatus` 合法已注册字面（成功注册的终态，`DeviceProvisioningService` 成功分支所置；枚举字面：PENDING/ACTIVE/FAILED/DECOMMISSIONED） |

**关联步骤（§10 冒烟的硬前置动作）**：

1. 取真实测试设备的 TB UUID：真机已在 DeviceHub 注册 → 直接读其 `registered_devices.tb_device_id`；否则从 TB（172.22.3.105）设备页复制。
2. 一行 UPDATE 绑定种子行到真实测试设备：

```sql
UPDATE registered_devices SET tb_device_id = '<真实测试设备TB UUID>'
WHERE dev_eui = 'TESTTRACKER00000001';
```

未关联就发命令会得到 `422 DEVICE_NOT_DOWNLINK_CAPABLE`（message：`device has no ThingsBoard binding; nothing to submit against`）——这是预期守卫行为，不是故障。

**版本序说明（V9 尾注摘录）**：V8（alarm_events）由 plan Task 10 稍后补入；全新库 Flyway 按版本序 V8→V9 正常应用；**任何已应用 V9 的库后补 V8 会触发 Flyway out-of-order 拒绝**（out-of-order 默认关闭）——本仓迁移只在全任务完成后的部署时一次应用。

## 10. 部署后冒烟（plan §6 第 3 条）——**§6 部署后执行**

> ⚠ 本节在 Task 8 编码期**未执行**：本机无 docker CLI（已实证），compose 起服务 + Flyway 应用
> V7/V8/V9 + 下列 curl 全部留待部署后按 plan §6 执行；未实际运行前不得标记通过。

前置：dev compose 起服务（`docker compose -f docker-compose.dev.yml up -d`）、`/actuator/health` 探活、应用日志确认 Flyway V7/V8/V9 应用成功、§9 关联步骤完成。

```bash
HUB=http://172.17.10.206:8080   # dev

# 0. 找种子设备 id（q 模糊匹配 devEui）
curl -s "$HUB/api/v1/devices?q=TESTTRACKER00000001" | jq '.content[] | {id, devEui, status}'
# 记下 id -> $DEVICE_ID

# 1. 创建命令（setReportConfig 合法 payload，单槽自动复制到槽2）
curl -s -X POST "$HUB/api/v1/devices/$DEVICE_ID/commands" \
  -H 'X-Project: LIVESTOCK' -H 'Content-Type: application/json' \
  -d '{"command":"setReportConfig","payload":{"runMode":1,"idleReportIntervalMinutes":30,"slots":[{"start":"06:00","end":"20:00","intervalMinutes":30}]}}'
# 预期 202：{"commandId":<n>,"status":"PENDING","tbRpcId":"<uuid>"}
# 记下 commandId -> $COMMAND_ID
#   （TB 不可达时改答 503 COMMAND_QUEUE_UNAVAILABLE 且行已落 FAILED——降级路径非冒烟失败，TB 恢复后重试即新命令）

# 2. 列表（created_at 倒序，status/limit/offset 可过滤）
curl -s -H 'X-Project: LIVESTOCK' "$HUB/api/v1/devices/$DEVICE_ID/commands?limit=20&offset=0"
# 预期 200：{"items":[...],"total":1}

# 2b. 全局命令列表（plan Task 9 v3.4 A 案，console/ops 专用端点：跨设备、X-Project 视野）
curl -s -H 'X-Project: LIVESTOCK' "$HUB/api/v1/commands?limit=20&offset=0"
# 预期 200：{"items":[...],"total":n}（deviceId/status/command/from/to 均可选筛选；from/to ISO-8601 含头含尾）
# 交叉验证（不泄露口径）：PARKING 头 + LIVESTOCK 设备的 deviceId -> 200 空列表（不是 404）
#   curl -s -H 'X-Project: PARKING' "$HUB/api/v1/commands?deviceId=$DEVICE_ID"
# 守卫：头缺失 -> 400 {"code":"MISSING_PROJECT_HEADER"}（curl 不带 -H 即触发）
# ⚠ JPQL 语义正确性 mock 无法验证——本端点首次真实查询在此处完成验证（plan Task 9 验证步骤）

# 3. 详情（payload 回显 = 校验后的规范化 JSON）
curl -s -H 'X-Project: LIVESTOCK' "$HUB/api/v1/commands/$COMMAND_ID"
# 预期 200：单对象，含 command/status/payload/tbRpcId/correlationId/expectedIntervalAtCreation/各时间戳

# 4. 取消（PENDING 行，TB DELETE 原子结果裁决；TB 404 亦 200=幂等取消）
curl -s -X POST -H 'X-Project: LIVESTOCK' "$HUB/api/v1/commands/$COMMAND_ID/cancel"
# 预期 200：{"commandId":<n>,"status":"CANCELLED"}
#   变体：帧已投递（SENT）再 cancel -> 409 {"code":"COMMAND_ALREADY_DELIVERED"}；
#         终态再 cancel -> 409 {"code":"COMMAND_TERMINAL"}

# 5. 越权（PARKING 头打 LIVESTOCK 设备 -> 反泄露统一 404）
curl -s -X POST "$HUB/api/v1/devices/$DEVICE_ID/commands" \
  -H 'X-Project: PARKING' -H 'Content-Type: application/json' \
  -d '{"command":"setTimeSync"}'
# 预期 404：{"status":404,"error":"Not Found","message":"...","code":"DEVICE_NOT_FOUND"}
#           （message 恒定，不区分"不存在/跨项目"）

# 5b. 头缺失
curl -s -X POST "$HUB/api/v1/devices/$DEVICE_ID/commands" -H 'Content-Type: application/json' -d '{"command":"setTimeSync"}'
# 预期 400：{"code":"MISSING_PROJECT_HEADER"}
```

**内网暴露面（Task 9 v3.4 增补）**：命令监管视图 `console/index.html#/commands` 与端点 `GET /api/v1/commands` 随 DeviceHub 主服务同端口暴露（dev=172.17.10.206:8080，内网可达面与既有 console 各视图一致，无新增端口/新增鉴权边界）。`GET /api/v1/commands` 为运维只读端点（console/ops only，工单②不消费）；写操作（取消/重发）仍走既有冻结契约端点，X-Project 头在 console 侧全量携带。

## 11. springdoc 命令端点快照核对——**§6 部署后执行**

1. 打开 `http://172.17.10.206:8080/swagger-ui.html`；
2. 核对命令五端点齐备（v3.4 A 案起为五条）：`POST /api/v1/devices/{deviceId}/commands`、`GET /api/v1/devices/{deviceId}/commands`、**`GET /api/v1/commands`（Task 9 A 案，console/ops only）**、`GET /api/v1/commands/{commandId}`、`POST /api/v1/commands/{commandId}/cancel`；
3. 路径快照：`curl -s http://172.17.10.206:8080/v3/api-docs | jq '.paths | keys[]' | grep command` 应恰好返回上述五条（无 501 占位残留）；
4. schema 抽查：文档含 `CreateCommandResponse`（commandId/status/tbRpcId）、`CancelResponse`（commandId/status）、`CommandDetailResponse`（payload 回显 + 各时间戳）与统一错误四字段载体 `{status,error,message,code}`。

## 12. M0 六步骤操作指引（真机；等待用户排期设备）

判定项与证据点的正本在 spec §3；本节是操作串流（在 §10 冒烟通过后执行）：

1. **前置**：真机 GAT-100 已注册且 `tb_device_id` 已绑（用 §9 的 UPDATE 把种子行绑到真机，或直接用真机自己的注册行）；台架供电；串口日志可读（`main.c:55` 每 10s 打印当前间隔与 `Systime Now`）。
2. **链路探针 = 0x80 时间同步**（无持久副作用）：`POST /commands` body `{"command":"setTimeSync"}`。设备收到后 `gps_stamp=Timestamp` **立即触发一次 GPS 定位+上报**（`communicate.c:412`），RX 窗口分钟级重开、可连发多轮，无需等 30min 周期。**0x39 有效写入同样立即触发一次上报**（plan §2b P3）——观测利好：改完很快就能看到回读帧。
3. **证据点盯梢**（spec §3 步骤 4）：a. TB 状态流转 `GET /api/rpc/persistent/{rpcId}`（路径正本 §2/§4）；b. NS 下行证据——`n_f_cnt_down/a_f_cnt_down` 是已发射计数仅作趋势，确证用 backup MQTT（topic `org/1/project/#` 直接抓原始帧，含 ACK）；c. **ACK 帧 `68 6B 74 00 ?? FF FF` 是否以 dataHex 进遥测通道**（M0 最关键判定，决定 Task 7 ack-matching flag 是否打开）；d. 串口 `Systime Now` 翻转证实 0x80 生效（上行帧无时间字段，"RTC 已同步"不可从遥测观测）。
4. **fPort 探测**：fPort=10 无 ACK → 把种子行 `capabilities.fPort` 改 2 重复一轮（无副作用命令，不消耗配置语义）；定案后一行 UPDATE 回写种子（plan §4）。
5. **双时段判决实验**（spec §3 步骤 6，约 30min）：0x80 同步后 POST 0x39 `runMode=1、idleReportIntervalMinutes=60、slots=[{"start":"<当前+10min>","end":"<同日起点>","intervalMinutes":5}]`，盯串口边界 ±1s 内 `Current GPS Report Interval` 60→5 翻转=分支A（常驻运行、双时段生效）；不翻=分支B（报间隙睡眠、双时段失效，恢复 F1 P0）。旁证：电流稳态 mA 级=常驻 / μA 级+尖峰=睡眠。
6. **结论回写（M0 已执行，2026-11-23）**：ACK 可达 ✅（M0-4 实证，帧经 dataHex 入遥测通道）→ 开启 = 置 `DEVICEHUB_COMMANDS_ACK_MATCHING_ENABLED=true`（纯配置；B1–B3 修复后 Reaper UNACKED 判定与回写均为 CAS/列级，开启安全）；fPort 定案 ✅ 端口 10 端到端可用（规则链硬编码，种子/能力段 fPort 为信息性字段）；M0-2 ✅（DELIVERED 态 DELETE=200 但删不掉 NS 已入队帧——设备端"后到者覆盖"是唯一兜底，spec 已按此设计）；双时段终裁 → 待 F1 实验（runMode=1 台架），回写 `firmware-scheduling-deep-analysis.md` 与 `firmware-optimization-requirements.md` F1。
7. **缺陷记录（2026-11-23，ACK 识别永不命中 → 已修）**：开启 flag 后命令仍停在「已投递」（设备 56 命令 #269：09:50:38 设备已回 ACK 帧、09:51:15 即时上报 TB 可查，仍不 ACKED）。根因：`TbFrameNormalizer` 对带权威 `result` 的帧一律 `dataHex=null`，2s 窗口内的 `dataHex` 点被当作"同一帧"跳过（REST `normalizePage` 与 WS `normalizeWsPoint` 两处）；ACK 帧恰是"解码成功但 `decodeData.properties` 为空"的帧 → 事件永远不带 hex → `AckMatcher.uplinkBytes` 拿不到字节 → 永不匹配。**flag 开启也不生效的原因**：开关只控制 matcher 是否运行，不解决输入缺 hex——matcher 收到的每个 result 事件都无 dataHex。修法（用户裁决方案 A，遥测契约增量变更）：TB 存有原始 hex 时事件始终携带 `dataHex`（REST 通道 2s 窗口就近附着；WS 通道 hex 晚到时以同 frameId 发补全事件，消费方按 frameId 幂等去重）。修复见 `docs/telemetry-event-contract.md` 变更记录与 MR `fix/telemetry-frame-raw-hex`。

## 13. Reaper 停摆拨测接入（123 sp-monitoring；⚠待核实）

目的：Reaper/服务停摆不靠人发现。DeviceHub 已暴露 `/actuator/prometheus`（application.yml `management.endpoints` 已含 prometheus）。sp-monitoring 飞书告警链（NIX-126，adapter.py）的 **SERVICE_NAMES 已含 devicehub**（spec §5.6 实据），但 **123 prometheus 当前是否已在抓 DeviceHub ⚠待核实**——本节第 1 步完成前，第 2/3 步与 §14 均不得实施。

1. **核实**（123 上）：查 sp-monitoring 的 prometheus 配置 `scrape_configs` 中是否已有 devicehub / `172.17.10.206:8080` 目标（`grep -rn -B2 -A6 'devicehub' <prometheus.yml 路径>`）。
2. **未抓则加 scrape**（dev 优先；86/223 生产化时按各自主机地址追加）：

```yaml
  - job_name: 'devicehub'
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['172.17.10.206:8080']
```

3. **Watchdog 模式建议**（Alertmanager 惯例）：规则组恒真心跳 `Watchdog`（expr `vector(1)`）单独路由到飞书链；另加"心跳缺席"告警（`absent(...)`/`for: 10m`），心跳消失=采集链或服务断，立即触达。配合 `up{job="devicehub"} == 0 for 2m` 覆盖实例级宕机。命令/告警业务指标（命令状态计数、Reaper 时延、静默计数）由 plan Task 11 落地，本步接通后自动可用。

## 14. 过渡期 IM 桥接（plan P3-2；**L2#2 上线即拆**）

**前提**：§13 第 1 步核实通过（123 prometheus 已抓到 DeviceHub 指标）。未核实通过前本节不实施。

- **做法**：Alertmanager 规则消费命令/告警指标（FAILED/EXPIRED 计数增长、设备静默计数、Reaper 停摆）→ 走 sp-monitoring 既有 adapter.py 飞书链临时触达。
- **已知代价**（plan Task 11 声明）：告警口径临时分裂——alarm_events/`NOTIFY_REQUEST`（Task 10）是正本事件流，本桥接只是运维兜底，两侧阈值/去重各自为政，接受为已知过渡项。
- **拆除条件（明码，到期即拆）**：**L2 svc-base 工单 l2/svc-suite#2 上线——通知中心开始消费 `NOTIFY_REQUEST` 并提供 IM 触达之日**，删除本节新增的 Alertmanager 桥接规则（位于 123 sp-monitoring 规则目录，仅删本节相关项，Watchdog 心跳保留），防止同一告警双轨重复触达。拆除动作在 l2/svc-suite#2 验收单加勾选项："DeviceHub 告警触达改道 L2 成功、桥接规则已删"。

## 15. 回滚

- **服务回滚 = 回退镜像**：以上一版本构建重跑部署（`scripts/deploy-dev.sh`）。命令模块对既有遥测链路零侵入（Dispatcher 挂点 flag 隔离：`ack-matching.enabled=false` 即旁路）。
- **DDL 不回滚**：V7（device_commands）/V8（alarm_events，Task 10）/V9（种子行）均为纯新增对象，不改既有列（P-1：registered_devices 自 V3 后未被命令模块触碰）——回退镜像后旧代码不读新表，无兼容问题。
- **开关止血**（配置级，无需回镜像）：`DEVICEHUB_COMMANDS_REAPER_ENABLED=false` 停状态轮询；`DEVICEHUB_COMMANDS_ACK_MATCHING_ENABLED=false` 停 ACK 识别（默认即关）。
- **可选彻底清除（通常不做，会丢审计链）**：

```sql
DROP TABLE IF EXISTS device_commands;
DROP TABLE IF EXISTS alarm_events;   -- V8，Task 10 落地后才有
DELETE FROM registered_devices WHERE dev_eui = 'TESTTRACKER00000001';
```

> DROP 后 `flyway_schema_history` 仍记录 V7/V8/V9 已成功应用——若之后需要重放迁移，须先清理对应 history 行（lessons #12：动文件前先查 history）。
