# DeviceHub 下行命令 M0 真机探测报告（两台牛羊追踪器）

> 日期：2026-11-22 22:09–23:22（CST）｜探测人：主智能体｜设备：`0095690600028590`（设备1，NS 项目 263）、`00956906000fb9e3`（设备2，NS 项目 240）
> 关联：l1/hkt-iot issue #1（命令模块）、`spec.md`、`plan.md`、`../runbook-device-commands.md`、`../../thingsboard/rule-chains/oc-shared-ab4b7b50/README.md`（规则链配置即代码）、`m0-followups.md`（待回写清单）
> 凭据全程取自 dev 容器 env / 网关客户端属性，即用即删，**本文不含任何凭据**。

## 1. 结论速览

| 编号 | 问题 | 结论 |
|---|---|---|
| M0-1 | persistent RPC 提交响应体形状 | `200 {"rpcId":"<UUID>"}`（对象形，非裸字符串） |
| M0-2 | 已投递 RPC 的 DELETE | `200`，复查 `404`；无 ALREADY_DELIVERED 保护；**但删不掉 NS 已入队的帧**（NS 队列 API 三路径全 404） |
| M0-3 | 网关对 params 的实投 | 网关把 `params` **原样**发布到 NS；**载荷由规则链「编码器」节点决定**——未知 method 的 payload 被丢弃 |
| M0-4 | ACK 帧可达性 | **可达**。设备回 `68 6B 74 00 <seq> FF FF`（fPort 10），TB 落库并通过下游过滤 → DeviceHub 可见，ack-matching 可启用 |
| M0-5 | expirationTime 到期语义 | 网关会话常在线时 TB **秒级标 SUCCESSFUL**（`response={"success":true}`），TTL 过后状态不变——TB 状态≠设备收到 |
| D2 | fPort 定案 | **端口 10 端到端可用**（历史 0x39 + 本次 0x80）；端口 2 未测且不必要（固件不校验 fPort；规则链硬编码 10） |
| 阻塞项 | DeviceHub→TB RPC 下行 | 探测时走不通（规则链编码器只认自己的 method 名）；**已修复**：共用链编码器新增 `RawDownlink` 直通条目并修复 workMode=0 帧，规则链 version 30→31，见 §7、§9 |

## 2. 下行链路真身（本次查实）

```
DeviceHub ──TB REST RPC──▶ TB 规则引擎
   Device Profile → Message Type Switch → 编码器#10(TbTransformMsg) → 构建OC请求参数#7 → 网关#8
        ──▶ thingsboard-gateway「通用接入网关」OC connector（serverSideRpc）
        ──▶ MQTT publish  org/1/device/{deviceName}/down
            body = {"type":"HEX","fport":10,"confirmed":true,"payload":"<hex>"}
        ──▶ NS 设备队列（FIFO，下一上行开窗投递）
```

- 规则链 `ab4b7b50-2be2-11f1-8ac2-9b57e1be74c1`（TB 3.8.0，`GET /api/ruleChain/{id}/metadata`）被 **10 个设备 profile 共用**：牛羊追踪器-OC-配置-v2、燃气表、垃圾溢满传感器、空气质量、一氧化碳传感器、门磁、地磁、烟感、瘤胃胶囊、动物追踪器。
- serverSideRpc 原文：`[{"type":"oneWay","deviceNameFilter":".*","methodFilter":".*","requestTopicExpression":"org/1/device/${deviceName}/down","valueExpression":"${params}"}]`——method 任意匹配，`deviceName`=TB 设备名=DevEUI。
- 配置位置：网关设备的**客户端属性** key=`OC` → `configurationJson`（`configuration` 只是文件名 `oc.json`；shared scope 查不到）。提取：`GET /api/plugins/telemetry/DEVICE/{网关id}/values/attributes`。
- NS HTTP API 在 **80 端口**（`http://172.17.201.15/backend/...`；8080 是前端）。登录 `POST /backend/api/login/` → `data.token`，头 `x-token`。DeviceHub `NsProperties.baseUrl` 默认 8080 需改。
- NS 上行原始流可旁听：`org/1/project/{id}/device/{EUI}/dat/up`，JSON 字段 `project/app/channel/ts/devEUI/fPort/data(base64)/object/downlink_gateway/rssi/loRaSnR/rxInfo[]`。**每帧一条，含 7 字节 ACK 帧**。

## 3. 编码器节点真相（本地 Node 执行实证）

`encode()`：`cmd = CmdCodecEnum[method]`；**不在枚举 → null → `msg.cmd` 为 undefined → #7 组出的 params 没有 payload 键** → NS 不入队（导出表无「下行」行），而 TB 秒级标 SUCCESSFUL。这就是 11-22 全部 TB RPC 探针（`method:"downlink"`，无论 params 用 `fPort/dataHex`、`cmd` 还是 NS 形状）零反应的根因。

| method | 产出帧 | 判定 |
|---|---|---|
| `WorkingModeConfig` workMode=0, fixedReportInterval=30 | `686B74000139 00 001E 00×10`（19 字节） | **畸形**：间隔落在时段1 interval 字段（`srcHex[2..3]`），idle 字段 `srcHex[14..15]` 越界 → 固件必拒。历史下行帧 `39 00 +12 字节 0 + 00 1E` 不是它产出的 |
| `WorkingModeConfig` workMode=1 | `686B74000139 01 0005 0800 1200 003C 1200 0800 001E`（21 字节） | 布局正确 |
| `SynchronizeSystemTime` | `…80 1A 0A 16 17 05 00`（上海时区） / `…0F 05 00`（UTC） | **依赖 TB JVM 时区**，TB 服务器时区未知 |
| 帧头 | 恒 `68 6B 74 00 01` | **无应答位（special=00）、seq 恒 01** |

## 4. 真机行为实证（NS 直连探针，23:04:54 发布，端口 10，confirmed）

| 设备 | 下发帧 | 周期上报 | **ACK 帧** | 0x80 即时上报 |
|---|---|---|---|---|
| 设备1 | `686B74012E801A0A16170436` | 23:17:39.8 seq F3 | **23:17:46.5 `686B7400F4FFFF`** | 23:18:19.6 seq F5 |
| 设备2 | `686B74012F801A0A16170436` | 23:20:24.0 seq 3F | **23:20:32.2 `686B740040FFFF`** | 23:20:53.8 seq 41 |

- 时延：周期上报→ACK **6.7 s / 8.2 s**；ACK→即时上报 **33.1 s / 21.6 s**。两台行为完全一致。
- ACK 帧第 5 字节=设备自身上行序号（F3→F4→F5），**不回显下行 seq（0x2E）**——与固件 `communicate.c:302-320` 一致，关联只能靠时间窗+图案。
- TB 侧三帧全部落库（`dataHex`+`result` 历史可查，需带 `startTs/endTs`）；ACK 帧 `result.decodeStatus=true, properties={}, events=[]` → 通过「过滤无用的数据包」（`return !!msg.result`）→ 入库并推送 Kafka。
- 0x80 副作用=立即定位上报（≈20–35 s），对 M0 探测是利好（缩短等待）。

### 历史佐证（用户导出 `00956906000fb9e3-历史数据.xlsx`，NS 侧 1503 条上行/2 条下行）

- 11-19 18:29:12 下行入队（idle=1 min，`686B7400013900…01`，special=00/seq=01）→ 18:54:46 下一开窗投递（回读仍 30）→ **18:55:03 即时上报回读 idle=1（17 s）** → 此后每分钟一帧约 24 h。
- 11-20 18:19:22 下行入队（idle=30）→ 18:20:26 回读 30（21 s）→ 18:50:26 恢复 30 min 节奏。
- **定案：0x39 经端口 10 真机生效；写入后约 20 s 有一次带回读的即时上报（回读确认路径成立）；导出表「下行」时间戳=入队时间，投递在下一开窗。**

## 5. 被推翻的旧认知（勿再沿用）

1. ~~TB 时序只存最新值~~ → 错。`limit=N` 不带范围只回 1 条；带 `startTs/endTs` 回全量历史。
2. ~~`n_f_cnt_down` 增量=下行已发射~~ → 错。两台设备该值恒等于 `f_cnt_up`。
3. ~~`request.body.params` 可判断实投内容~~ → 错。恒被改写成 `{"type":"HEX","fport":10,"confirmed":true}`。
4. ~~历史 223 次下行走 TB RPC~~ → 错。设备 persistent RPC 历史 total=1（仅本次探针）。
5. **本次自身失误**：首个 0x80 探针用 123 服务器 UTC 时间（`0E`=14 时）编码 → 设备1 RTC 慢 8 h 约 1 h，23:04 探针已纠正。`DownlinkEncoder` 应用代码本身正确（显式 UTC+8），纯手工 curl 坑。上行帧无时间字段，RTC 正确性**无法直接观测**（F6）。
6. 坑：123 服务器与 NS 主机均为 UTC；构造 epoch 一律用 `tzinfo=utc` 显式偏移；paho 在 123 上是 **v2**（`mqtt.Client(mqtt.CallbackAPIVersion.VERSION1, client_id=…)`），否则静默死亡。

## 6. 对 spec/plan/代码的影响

1. **`TbDownlinkQueueAdapter` / `CommandService` 提交契约须改**（Task 3/4 现发 `params={"fPort","dataHex","confirmed"}` 会被规则链丢载荷）：具体形状取决于 §7 裁决（直通条目 → `method=<约定名>`、`params={"payload":"<完整帧hex>"}`；或 NS 直连适配器）。
2. **Reaper 语义**：TB `SUCCESSFUL` 仅表示"已交给网关"（=本地 `SENT` 观察态，spec 已如此定义）；`SENT/TIMEOUT/EXPIRED` 在网关常在线时**实际观测不到**，EXPIRED 不会发生。runbook §2/§6/§12 相应段落需改写。
3. **Task 7 ack-matching 可启用**（M0-4 可达）；开发环境联调通过后置 `DEVICEHUB_COMMANDS_ACK_MATCHING_ENABLED=true`。
4. ACK 确认时序有了实测数：设备开窗后 **~10 s 内 ACK、~35 s 内带回读的即时上报**——判窗公式不变（等待主要来自"下一开窗"）。
5. `NsProperties.baseUrl` 默认端口 8080 → 80（或 env 覆盖）。
6. 取消/supersede 的真实能力边界：TB DELETE 可删记录，**NS 队列中的帧无法撤回**（无 API）→ 设备端"后到者覆盖/幂等"是唯一兜底（spec 已如此设计，现有了实证）。
7. 未做：F1 双时段判决实验（需发 runMode=1 的 0x39 并跨时段边界观测间隔，约 30 min 台架）；TB JVM 时区核实（仅选项 D 需要）。

## 7. 裁决与执行（2026-11-22 23:43 用户裁决）

- **下行架构 = TB 为主 + NS 直发备用（自动降级）**。用户明确要求"不能有单点瓶颈"：TB、网关进程、规则链任一环节故障时，命令改走 DeviceHub→NS MQTT 直发；NS 本身是唯一且无法去除的汇聚点。备用通道的 DeviceHub 侧实现见 `m0-followups.md` 增补 Task 12。
- **规则链修法 = 共用编码器加直通条目 + 修复既有 bug**，由主智能体执行并纳入 GitLab 版本管理：`thingsboard/rule-chains/oc-shared-ab4b7b50/`（脚本正本、差分测试、带漂移保护的 apply/rollback、整链快照）。
- 否决的方案：追踪器专用链（多一条链要维护）；DeviceHub 直连 NS 为主（推翻既有裁决）；沿用规则链结构化 method（workMode=0 帧畸形、时间同步依赖 TB 时区、无应答位）。

| 修法候选 | 结论 |
|---|---|
| A 共用链加「原始帧直通」条目 | **采纳**，附修 workMode=0 |
| B 追踪器专用链 | 否决 |
| C DeviceHub 直连 NS 为主 | 否决为主通道；**采纳为备用通道** |
| D 用规则链现有结构化 method | 不可行 |

## 8. 证据索引

- TB RPC 探针记录：`77409ad2`（22:09:56，设备1，UTC 错误时间）、`5f4213fe`（22:16:49，设备2，fPort=2 臂）、`a42d6283`/`e680ea65`（cmd 版，已删）、`bc8a0299`/`62313162`（NS 形状，22:26:57，均 SUCCESSFUL 但零反应，保留作 M0-5 证据）。
- NS 直连探针：23:04:54 两帧（见 §4），三帧连环原始日志已核对，临时文件与凭据已清理。
- 规则链/编码器全文可在 TB 重新提取（§2 路径），未落盘到仓库（内部脚本，随 TB 版本变化）。

## 9. 执行记录

| 时间（CST） | 事项 | 结果 |
|---|---|---|
| 23:51 | 本地差分测试（`tests/harness.js`） | 26 个旧 method × 2 形态共 54 例逐字节一致；两处预期变更与 11 项直通校验通过 |
| 23:52 | TB 服务端执行补丁脚本（`/api/ruleChain/testScript`，Nashorn） | `RawDownlink` 原样放行、非法帧不放行；workMode=0 → `686B7400013900…00001E`（21 字节）；workMode=1、Heartbeat 与基线一致 |
| 23:53 | `apply.py apply` | 规则链 `ab4b7b50…` version **30 → 31**，18 节点中仅 #10「编码器」变化，connections 不变；快照 `snapshots/metadata.v31-2026-11-22.json` |
| 11-23 00:16–00:21 | 真机回归（两台 GAT-100，经 TB RPC，method=`RawDownlink`，发 0x80） | **通过**：下行主题收到完整帧 2/2；设备1 开窗后 6.7 s 回 ACK `686B7400F8FFFF`、23 s 后即时上报；设备2 8.4 s 回 ACK `686B740044FFFF`、24 s 后即时上报；TB 历史 6 帧可查 |
| 11-23 11:57–14:19 | **F1 双时段判决实验**（设备 00956906000fb9e3，经 dev DeviceHub API #276/#277/#278 + NS broker 旁听 `/tmp/f1watch.log`） | **分支A 成立：双时段生效**——时段内 10 分钟节奏实测（12:58:00→13:08:55→13:18:55，gap 598.1s/599.8s）；时段结束回落 idle=30（14:19:48 回读 runMode=0 idle=30）；附带定案 **ACK≠生效**（13:29:37 直发非法配置帧，设备 13:49:06 回 ACK 但回读不变、无即时上报）；三命令全 ACKED（#276 04:14:58Z / #277 04:15:36Z / #278 06:19:27Z） |

回滚：`python3 apply.py rollback`（仅在 live 脚本仍为 patched 时执行，恢复 baseline，版本号再 +1）。
