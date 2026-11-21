# 调研笔记：Class A 设备下行命令的排队设计（TB / ChirpStack / Azure 对标）

> 工单①（issue #22 / l1!1 spec）D4 裁决的支撑材料。
> 结论先行：**推荐架构 A —— 复用 ThingsBoard persistent RPC 作为线上主队列，DeviceHub 收缩为业务编排层**。
> 对标时点：2026-11-21，TB master、ChirpStack v4 master、Azure IoT Hub 官方文档。

## 1. 问题（业务语言）

牛羊追踪器是 Class A 设备：平时深度睡眠，只有自己"说话"（周期上报）之后才睁一只眼（打开接收窗）听一小会儿。所以平台下发的"改成每 10 分钟上报"命令，不能像发短信那样随时送达——必须在网侧排队，等设备醒来那一刻投递；投递后还可能失败，要能重试、能超时、能作废，且服务重启不能把排队中的命令弄丢。

这套"每设备排队"能力与具体业务无关（畜牧间隔、停车参数都一样），应下沉到 DeviceHub 成为通用能力。

## 2. 对标事实（源码级）

### 2.1 ThingsBoard persistent RPC（推荐复用）

| 能力 | 事实 | 源码锚点 |
|---|---|---|
| 状态机 | QUEUED → SENT → DELIVERED → SUCCESSFUL / TIMEOUT / EXPIRED / FAILED / DELETED；TIMEOUT 非终态可重试；one-way 的 DELIVERED 即终态成功 | `common/data/.../rpc/RpcStatus.java` |
| 持久化 | `Rpc` 实体落 DB：expirationTime(TTL)、request/response、requestId、oneway | `Rpc.java` |
| 每设备串行 | 每设备一个 actor，`toDeviceRpcPendingMap=LinkedHashMap`；非 BURST 策略下"not its turn in the sequential queue - deferring send" | `DeviceActorMessageProcessor` |
| 提交策略 | BURST / SEQUENTIAL_ON_ACK_FROM_DEVICE / SEQUENTIAL_ON_RESPONSE_FROM_DEVICE（默认 BURST，可配） | `RpcSubmitStrategy` |
| 重启恢复 | init() → loadInFlightRpcs() 按 createdTime+requestId 重载，SENT 无主问题被平台解决 | 同上 |
| 设备离线 | 投递失败保持 QUEUED，设备重连（SubscribeToRPC）补发 | 同上 |
| 默认参数 | max-retries 5、response-timeout 30s、submit-strategy BURST | thingsboard.yml |
| REST 面 | POST /api/v2/rpc/{oneway|twoway}/{deviceId}（body 带 TTL/retries/persistent）、按设备查询、DELETE 取消 | `RpcV2Controller` |

### 2.2 ChirpStack v4 设备队列（备选/参照）

- `DeviceQueueService`：Enqueue（可选 flush_queue 先清空）、FlushQueue、DeleteQueueItem（pending 项不可删）。
- `DeviceQueueItem`：confirmed、f_port、data、is_pending（已发待确认）、expires_at（过期自动移除）。
- 语义：**NS 层只管"帧级"排队**（一条一条发、confirmed 等确认），不理解命令业务、无 TTL 重试策略可配、无跨重启业务状态。

### 2.3 Azure IoT Hub C2D（云端标尺）

- 每设备队列上限 50 条 FIFO；Enqueued → Invisible（锁 1min）→ Completed / Rejected（dead-letter，无回收队列）/ Abandoned（回队 + 计数，锁过期回队不计数）。
- TTL 默认 1h 最长 2 天；maxDeliveryCount 1~100 默认 10。
- 反馈通道 iothub-ack（positive/negative/full），批量 64 条或 15s；MessageId 关联反馈。

## 3. 三方案对比

| 维度 | A：TB persistent RPC 作主队列 | B：DeviceHub 自建队列（roadmap 原案） | C：直投 ChirpStack 队列 |
|---|---|---|---|
| 队列/TTL/重试/重启恢复 | 平台内置，已验证 | 全部自研（device_commands 全状态机 + reaper + 调度器） | NS 只管帧级排队，业务语义缺失 |
| 代码量 | 少：业务守卫 + 编码 + 确认 | 大：V7 DDL + application/command + scheduling 全套 | 中，但能力弱 |
| 与现有链路 | TB 已是设备接入层（3.105 实例），零新增组件 | 平行一套状态，与 TB RPC 状态需对账 | DeviceHub 绕过 TB 直连 NS，破坏现有拓扑 |
| 与业界对标 | TB 状态机 ≈ Azure C2D 精简版（少 dead-letter 回收站） | 重造 Azure 已验证的设计 | ≈ 只用 Azure 的 Invisible 锁 |

## 4. 推荐设计（架构 A）

- **线上主队列 = TB persistent RPC**：TTL、重试、设备离线补发、服务重启恢复全部由 TB actor 承担；提交策略配 SEQUENTIAL_ON_ACK_FROM_DEVICE 实现每设备串行。
- **DeviceHub `device_commands` 收缩为业务层**，只保留：project 越权守卫（deviceId 属 LIVESTOCK 才放行）、0x39 帧编码、supersede（新间隔命令作废排队中旧命令——TB 侧用 DELETE persistent RPC 实现）、回读比对确认（CONFIRMED）。
- 状态映射：TB DELIVERED ≈ 我们的 SENT/ACKED（帧已收），CONFIRMED 仍由 DeviceHub 判定（TB 不懂 0x39 回读）。EXPIRED 对齐 TB TTL。
- **M0 新增证据点**：persistent RPC 在 172.22.3.105 TB 实例上真机走通（创建→设备在线投递→DELETE 取消）。

## 5. 风险与边界

- TB 3.105 是既有共享实例：提交策略/max-retries 是全局配置（thingsboard.yml/tenant 级），改默认值影响其他业务 → DeviceHub 侧按请求带 TTL/retries，不动全局默认。
- ChirpStack is_pending 的"已发待确认"窗口内 DeleteQueueItem 不可删 → supersede 作废可能赶不上已发射的帧，业务层靠回读比对兜底（最终一致）。
- TB 无 dead-letter 回收站（Azure 有）：EXPIRED 即终态，配合告警可见性足够。
