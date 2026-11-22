# OC 共用规则链（ab4b7b50）编码器节点：配置即代码

> 规则链 `ab4b7b50-2be2-11f1-8ac2-9b57e1be74c1`（TB 3.8.0）被 10 个设备 profile 共用：
> 牛羊追踪器-OC-配置-v2、动物追踪器、瘤胃胶囊、燃气表、门磁、地磁、烟感、空气质量、一氧化碳传感器、垃圾溢满传感器（均为 `-OC-配置-v2`）。
> 本目录只管理其中一个节点：**#10「编码器」**（`TbTransformMsgNode`，JS）。其余节点不在版本管理内，仅在 `snapshots/` 留有变更当时的整链快照。

## 这个节点在链路里的位置

```
TB RPC(downlink) → Device Profile → Message Type Switch → #10 编码器 → #7 构建OC请求参数 → 网关(OC connector)
                                                                                    │
                                        payload = msg.cmd ────────────────────────────┘
                                        MQTT org/1/device/{DevEUI}/down
                                        {"type":"HEX","fport":10,"confirmed":true,"payload":"<hex>"}
```

- 编码器把 `method + params` 变成 `msg.cmd`（十六进制帧）。**method 不在 `CmdCodecEnum` 里就不产生 `msg.cmd`**，#7 仍会发布一条没有 `payload` 的消息，TB 侧 RPC 显示成功——2026-11-22 真机探测即栽在这里（见 `docs/features/device-commands/m0-real-device-probe.md`）。
- 旧条目统一加帧头 `68 6B 74 00 01`（无应答位、seq 恒 01）；DeviceHub 需要自己控制应答位与序号，因此走新加的直通条目。

## `RawDownlink` 直通条目（2026-11-22 新增）

| 项 | 约定 |
|---|---|
| method | `RawDownlink` |
| params | `{"payload": "<完整帧十六进制>"}`，可含空白、大小写不限；帧必须以 `68 6B 74` 开头，后接 special(1B)+seq(1B)+≥1 字节 TLV |
| 结果 | `msg.cmd` = 规范化后的大写帧，**原样**下发，不加帧头、不改内容 |
| 校验失败 | 不产生 `msg.cmd`（与旧条目的既有行为一致） |
| fPort / confirmed | 本节点不管；由 #7 硬编码为 `fport=10, confirmed=true` |

调用示例（TB RPC）：

```json
{"method":"RawDownlink","params":{"payload":"686B74012E801A0A16170436"},"persistent":true,"expirationTime":1763917200000}
```

## 同次修复：`WorkingModeConfig` workMode=0 帧畸形

- 修复前：`686B740001 39 00 <interval> 00×10`（19 字节）——间隔落在时段 1 的 interval 字段，`idleReportInterval` 字段越界，固件必拒并静默丢弃。
- 修复后：`686B740001 39 00 00×12 <interval>`（21 字节），与历史上真机生效的手工帧 `686B740001390000…0001` 布局一致。
- workMode=1 分支**未改动**（已知遗留：允许 `idleReportInterval=0`，固件会拒绝；未处理，留待后续工单）。

## 目录内容

| 文件 | 说明 |
|---|---|
| `encoder/10-encoder.baseline-2026-11-22.js` | 变更前脚本正本（sha256 前缀 `bc7a00b09c633f56`，CRLF） |
| `encoder/10-encoder.js` | 期望状态脚本正本（sha256 前缀 `683288c6d19ea6d5`，CRLF） |
| `tests/patch.py` | 由 baseline 精确生成 patched（锚点必须恰好命中一次） |
| `tests/harness.js` | 差分测试：26 个旧 method 输出逐字节一致 + 两处预期变更 + 直通校验 |
| `snapshots/metadata.v30-2026-11-22.json` | 变更前整链元数据快照（version 30） |
| `apply.py` | `verify / apply / rollback`，只在 live 脚本与记录状态逐字节一致时才写入 |
| `CHANGELOG.md` | 变更记录与回归证据 |

`.gitattributes` 声明 `* -text`，保证脚本字节（含 CRLF）入库不变，`apply.py` 才能按哈希比对。

## 操作手册

凭据只走环境变量（与 DeviceHub 相同的租户管理员账号），不落文件：

```bash
export TB_URL=http://172.22.3.105 TB_USER=… TB_PASS=…
python3 apply.py verify      # 只读：报告 live 脚本是 baseline / patched / unknown
python3 apply.py apply       # baseline -> patched；已是 patched 则无操作；出现第三种状态直接拒绝
python3 apply.py rollback    # patched -> baseline，同样带漂移保护
```

TB 用元数据里的 `version` 做乐观锁；保存成功后版本号 +1（可在 TB 规则链页面的版本历史里对照）。

### 改这个脚本的流程

1. 把 live 脚本另存为新的 `encoder/10-encoder.baseline-<日期>.js`，更新 `tests/patch.py` 的锚点与期望哈希；
2. `python3 tests/patch.py && node tests/harness.js <baseline> <patched>` 必须全绿；
3. 走 MR 评审合并后再 `apply`；
4. 用真机回归：经 TB RPC 发 `RawDownlink`（0x80 时间同步，UTC+8 墙钟），确认 NS 下行 topic 出现完整帧、设备回 ACK 帧 `68 6B 74 00 <seq> FF FF`、随后一次即时上报。

### 波及面

- 改动只新增条目、不触碰旧条目的输出（差分测试覆盖）；`workMode=0` 修复只影响此前必然失败的调用。
- 近 30 天 TB 审计日志里，共用此链的 RPC 下行只有 2026-11-22 的两台测试设备；生产 RPC 下行都在其他规则链。
