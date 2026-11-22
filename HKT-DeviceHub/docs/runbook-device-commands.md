# 下行命令队列运行手册（TB persistent RPC 实测正本）

> 工单① plan Task 3 首步产出（2026-11-22 实测探测）。正本来源：172.22.3.105 实例 swagger
> `/v3/api-docs` + TB v3.8 源码交叉核对 + 实例 curl 存在性探测。**与 spec §7.2 正文不一致处
> 以本文为准**（差异清单见 §3）。探测全程只用随机 UUID（不存在设备/rpc id），零副作用，
> 未对任何真实设备提交 RPC；凭据经 ssh stdin→远端临时文件→即用即删，未落盘未入报告。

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
| `method` | 是 | RPC 方法名（本模块固定 `downlink`，M0 定案） |
| `params` | 是 | JSON 参数（OC connector 侧 `{"fPort","dataHex","confirmed"}` 等放这里） |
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
