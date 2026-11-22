# 变更记录 — OC 共用规则链编码器（#10）

## 2026-11-22 — 新增 `RawDownlink` 直通条目；修复 workMode=0 帧畸形

- **起因**：M0 真机探测发现 DeviceHub 经 TB RPC 下发的帧被本节点丢弃载荷（method 不在枚举 → 无 `msg.cmd`），TB 仍显示 RPC 成功；同时发现 `WorkingModeConfig` workMode=0 产出的帧只有 19 字节且字段错位，固件必拒。
- **变更**（`tests/patch.py` 可复现）：
  1. `CmdCodecEnum` 新增 `RawDownlink`（`rawDownlink: true`），`params.payload` 为完整帧时原样返回，否则返回 `null`；
  2. `encode()`：`rawDownlink` 条目不再前置 `686B740001` 帧头；
  3. `WorkingModeConfig` workMode=0：`39 00 <interval> 00×10` → `39 00 00×12 <interval>`（21 字节）。
- **差分测试**（`tests/harness.js`）：26 个旧 method × 2 种 params 形态共 54 例输出逐字节一致；workMode=1 golden `686B7400013901000508000C00003C0C000800001E` 不变；直通条目 11 项校验通过。
- **哈希**：baseline `bc7a00b09c633f56` → patched `683288c6d19ea6d5`（均按 CRLF 原始字节）。
- **应用记录**：`apply.py apply` 于 2026-11-22 23:53（CST）执行，规则链 version **30 → 31**，复查仅 #10 变化。
- **真机回归**（2026-11-23 00:16–00:21 CST）：两台 GAT-100 经 TB RPC（`method=RawDownlink`）发 0x80，下行主题 `org/1/device/{devEui}/down` 收到完整帧 2/2；设备开窗后 6.7 s / 8.4 s 回 ACK 帧，23 s / 24 s 后发即时上报；TB 历史 6 帧可查。
