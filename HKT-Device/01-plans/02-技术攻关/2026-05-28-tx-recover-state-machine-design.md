# LoRaWAN TX Recover State Machine Implementation Plan

> **For Claude:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Replace the single-tier "5 fails = rejoin" LoRaWAN recovery with a three-tier state machine: backoff -> module recover -> rejoin.

**Architecture:** New `TxRecoverManager` state machine in `LoRaWAN_APPLY` module. `communicate.c` calls `LoRaWAN_ReportTxFail(type)` / `LoRaWAN_ReportTxSuccess()` instead of managing `send_failcnt` directly. `LoRaWAN_TxRecoverProcess()` is called in the main thread loop to drive state transitions.

**Tech Stack:** C (Keil MDK / ARMCC), STM32L431, ThreadX RTOS, LoRaWAN Class A/C via LSD4WN-2L817M90 module.

**Design doc:** This file serves as both design doc and implementation plan.

---

# LoRaWAN 发送失败三级恢复状态机设计

## 1. 背景

当前 6 合 1 固件（LoRaWAN_IAQ300）在发送失败时采用单级恢复策略：连续失败 5 次立即清 `joinState` 并触发重入网。该策略将短时信道抖动、模组唤醒异常等可恢复问题误判为网络会话失效，导致低功耗设备频繁重入网、功耗上升、恢复变慢。

本文档将"连续失败 5 次即重入网"的单级恢复升级为"轻恢复 -> 模组恢复 -> 重入网"的三级恢复状态机。

## 2. 设计决策

| 决策项 | 选择 | 理由 |
|--------|------|------|
| 方案范围 | 推荐改动版（第15节） | 完整状态机，长期可维护 |
| 代码架构 | 集中式管理（LoRaWAN_APPLY 模块） | 恢复策略是协议层关注的问题 |
| 日志机制 | 复用现有 DEBUG_TRACE | 不引入新依赖，最小化改动 |
| 退避参数 | 建议文档推荐值 | 经过工程验证 |

## 3. 新增数据结构

### 3.1 发送恢复状态枚举（LoRaWAN_APPLY.h）

```c
typedef enum TxRecoverState
{
    TX_RECOVER_IDLE,      // 空闲，正常工作
    TX_RECOVER_BACKOFF,   // 短退避等待
    TX_RECOVER_MODULE,    // 模组恢复中
    TX_RECOVER_REJOIN,    // 重入网
} TxRecoverState_t;
```

### 3.2 失败类型枚举（LoRaWAN_APPLY.h）

```c
typedef enum TxFailType
{
    TX_FAIL_NONE,           // 无失败
    TX_FAIL_BUSY_TIMEOUT,   // BUSY 超时
    TX_FAIL_STAT_TIMEOUT,   // STAT 超时/发送失败
    TX_FAIL_UPLINK,         // 上行业务发送失败
    TX_FAIL_ACK,            // ACK 应答发送失败
} TxFailType_t;
```

### 3.3 发送恢复管理结构体（LoRaWAN_APPLY.h）

```c
struct TxRecoverManager
{
    TxRecoverState_t state;     // 当前恢复状态
    TxFailType_t lastFailType;  // 最近一次失败类型
    u8  uplink_fail_cnt;        // 上行发送失败计数
    u8  ack_fail_cnt;           // ACK 发送失败计数
    u8  busy_timeout_cnt;       // BUSY 超时计数
    u8  stat_timeout_cnt;       // STAT 超时计数
    u8  module_recover_cnt;     // 模组恢复执行次数
    u8  rejoin_trigger_cnt;     // 重入网触发次数
    u8  backoff_level;          // 退避级别 (0-3)
    time_t last_tx_success_ts;  // 最近成功发送时间
    time_t backoff_target_ts;   // 退避到期时间
};
```

### 3.4 新增接口声明（LoRaWAN_APPLY.h）

```c
extern struct TxRecoverManager txRecover;

void LoRaWAN_ReportTxFail(TxFailType_t type);
void LoRaWAN_ReportTxSuccess(void);
void LoRaWAN_TxRecoverProcess(void);
```

## 4. 状态机运行逻辑

### 4.1 状态转换图

```
IDLE --发送失败--> BACKOFF --持续失败(uplink>=6)--> MODULE --模组恢复无效--> REJOIN
  ^                                                       |                    |
  |             发送成功，任意阶段                           |                    |
  +-------------------------------------------------------+                    |
  |                                                                            |
  +---------------------------- 入网成功 --------------------------------------+
```

### 4.2 TX_RECOVER_IDLE

- 正常状态，不做额外处理
- 调用 `LoRaWAN_ReportTxFail(type)` 时转换到 BACKOFF

### 4.3 TX_RECOVER_BACKOFF

- 检查 `backoff_target_ts`，未到期则等待
- 到期后允许下一次发送尝试
- 如果再次失败且 `uplink_fail_cnt + ack_fail_cnt >= 6`，转换到 MODULE
- 退避时间表（按 `backoff_level`）：
  - level 0: 30 秒
  - level 1: 1 分钟
  - level 2: 3 分钟
  - level 3: 5 分钟

### 4.4 TX_RECOVER_MODULE

- 执行模组恢复动作：
  1. 重新拉高 WAKE
  2. 延长稳定等待（连续 3 次采样 BUSY=1，每 100ms 采样）
  3. 强制切回命令模式，查询模组状态
  4. 必要时执行模组软复位 (`rstLoRaWANModule`)
  5. 恢复后做一次状态确认
- `module_recover_cnt++`
- 恢复后回到 BACKOFF 尝试发送
- 如果 `module_recover_cnt >= 2` 且仍失败，且最近 15 分钟无成功发送，转换到 REJOIN

### 4.5 TX_RECOVER_REJOIN

- 设置 `LoRaWAN.joinState = 0`
- 设置 `LoRaWAN.status = LoRaWAN_STATUS_NET_ERROR`
- 设置 `LoRaWAN.joinEvent = LoRaWAN_JOINEVENT_IDLE`
- 按退避策略设置 `reconnect_stamp`：
  - 第 1 次: 10 分钟
  - 第 2 次: 30 分钟
  - 第 3 次: 1 小时
  - 第 4 次: 2 小时
  - 第 5 次: 8 小时
  - 5 次以上: 24 小时
- `rejoin_trigger_cnt++`
- 由 `LoRaWAN_JoinInit()` 在退避到期后执行实际重入网
- 入网成功后回到 IDLE

### 4.6 接口函数

**`LoRaWAN_ReportTxFail(TxFailType_t type)`**:
- 按类型累加对应计数器
- 记录 `lastFailType`
- 如果 state == IDLE，转到 BACKOFF，设置退避时间
- 如果 state == BACKOFF 且已达阈值，升级到 MODULE 或 REJOIN

**`LoRaWAN_ReportTxSuccess(void)`**:
- 重置所有失败计数器
- 记录 `last_tx_success_ts = Timestamp`
- 重置 state 为 IDLE、backoff_level 为 0

**`LoRaWAN_TxRecoverProcess(void)`**:
- 在主循环中周期性调用
- 驱动 BACKOFF/MODULE/REJOIN 状态的处理

## 5. communicate.c 改造

### 5.1 sendLoRaWANData() 改造

将原有的 `send_failcnt++` 和 `>= 5` 重入网逻辑替换为：
- `getLoRaWANBusyStat()` 失败时调用 `LoRaWAN_ReportTxFail(TX_FAIL_BUSY_TIMEOUT)`
- `getLoRaWANSendStat()` 失败时调用 `LoRaWAN_ReportTxFail(TX_FAIL_UPLINK)`
- 成功时调用 `LoRaWAN_ReportTxSuccess()`
- 缓存逻辑（lwrb_write）保持不变
- 删除原有的 `send_failcnt >= 5` 重入网代码块

### 5.2 fromLoRaWANDataHandle() ACK 改造

同理，ACK 发送失败改为：
- `getLoRaWANBusyStat()` 失败时调用 `LoRaWAN_ReportTxFail(TX_FAIL_BUSY_TIMEOUT)`
- `getLoRaWANSendStat()` 失败时调用 `LoRaWAN_ReportTxFail(TX_FAIL_ACK)`
- 成功时调用 `LoRaWAN_ReportTxSuccess()`

### 5.3 device_t.send_failcnt

保留字段但不再使用，新增的计数器全部在 `TxRecoverManager` 中管理。

## 6. 日志事件

复用 `DEBUG_TRACE` 宏，新增以下事件名：

| 事件名 | 触发时机 | 级别 |
|--------|---------|------|
| `TX_FAIL_BUSY_TIMEOUT` | BUSY 超时 | WARN_TAG |
| `TX_FAIL_STAT_TIMEOUT` | STAT 超时 | WARN_TAG |
| `TX_FAIL_UPLINK` | 上行发送失败 | WARN_TAG |
| `TX_FAIL_ACK` | ACK 发送失败 | WARN_TAG |
| `MODULE_WAKE_RECOVER` | 模组唤醒恢复 | LOG_TAG |
| `MODULE_SOFT_RESET` | 模组软复位 | LOG_TAG |
| `REJOIN_TRIGGER_BY_TX_FAIL` | 因发送失败触发重入网 | WARN_TAG |
| `REJOIN_TRIGGER_BY_STATUS` | 因状态检查触发重入网 | WARN_TAG |
| `TX_RECOVER_BACKOFF` | 进入退避等待 | LOG_TAG |
| `TX_RECOVER_TO_MODULE` | 升级到模组恢复 | WARN_TAG |
| `TX_RECOVER_SUCCESS` | 恢复成功回到 IDLE | LOG_TAG |
| `JOIN_SUCCESS` | 入网成功 | LOG_TAG |

## 7. 改动文件清单

| 文件 | 改动内容 |
|------|---------|
| `LoRaWAN_APPLY.h` | 新增枚举、结构体、接口声明 |
| `LoRaWAN_APPLY.c` | 新增 `txRecover` 实例和三个接口函数实现 |
| `communicate.c` | 替换 send_failcnt 逻辑为状态机接口调用 |
| `control_center.c` | 主循环添加 `LoRaWAN_TxRecoverProcess()` 调用 |

不修改 `control_center.h`、`LoRaWAN_ATCMD.c`、`LoRaWAN_JoinInit()` 等已有逻辑。

## 8. 影响分析

- **低功耗**：新增状态机不增加额外唤醒，退避期间正常睡眠
- **内存**：TxRecoverManager 约 20 字节
- **Flash**：新增约 200-300 行代码
- **兼容性**：send_failcnt 字段保留，不影响其他引用

---

# Implementation Tasks

All file paths are relative to `3.LORAWAN空气质量传感器/6合1&9合1/代码/LoRaWAN_IAQ300/`.

---

### Task 1: Add enums and struct to LoRaWAN_APPLY.h

**Files:**
- Modify: `Compents/LoRa/include/LoRaWAN_APPLY.h:56-103` (after `FreqStruct`, before `extern` block)

**Step 1: Add TxRecoverState_t enum**

Insert after line 56 (closing brace of `FreqStruct`), before line 58 (`typedef enum LoRaWAN_Status`):

```c
typedef enum TxRecoverState
{
    TX_RECOVER_IDLE,
    TX_RECOVER_BACKOFF,
    TX_RECOVER_MODULE,
    TX_RECOVER_REJOIN,
} TxRecoverState_t;

typedef enum TxFailType
{
    TX_FAIL_NONE,
    TX_FAIL_BUSY_TIMEOUT,
    TX_FAIL_STAT_TIMEOUT,
    TX_FAIL_UPLINK,
    TX_FAIL_ACK,
} TxFailType_t;

struct TxRecoverManager
{
    TxRecoverState_t state;
    TxFailType_t lastFailType;
    u8 uplink_fail_cnt;
    u8 ack_fail_cnt;
    u8 busy_timeout_cnt;
    u8 stat_timeout_cnt;
    u8 module_recover_cnt;
    u8 rejoin_trigger_cnt;
    u8 backoff_level;
    time_t last_tx_success_ts;
    time_t backoff_target_ts;
};
```

**Step 2: Add extern declarations and function prototypes**

In the `extern` block near line 111, add after `extern time_t reconnect_stamp;`:

```c
extern struct TxRecoverManager txRecover;
```

After the existing `void LoRaWAN_JoinInit(void);` declaration (line 128), add:

```c
void LoRaWAN_ReportTxFail(TxFailType_t type);
void LoRaWAN_ReportTxSuccess(void);
void LoRaWAN_TxRecoverProcess(void);
```

**Step 3: Commit**

```bash
git add "3.LORAWAN空气质量传感器/6合1&9合1/代码/LoRaWAN_IAQ300/Compents/LoRa/include/LoRaWAN_APPLY.h"
git commit -m "feat: add TxRecover state machine types and declarations"
```

---

### Task 2: Implement txRecover instance and helper functions in LoRaWAN_APPLY.c

**Files:**
- Modify: `Compents/LoRa/LoRaWAN_APPLY.c:28-31` (global variables area) and append new functions at end of file

**Step 1: Add global instance and backoff table**

After line 30 (`struct LoRaParam LoRaWAN;`), add:

```c
struct TxRecoverManager txRecover;

/* Send-failure backoff: 30s, 60s, 180s, 300s */
static const u16 tx_backoff_table[] = {30, 60, 180, 300};
/* Rejoin backoff: 10min, 30min, 1h, 2h, 8h, 24h (in seconds) */
static const u32 rejoin_backoff_table[] = {600, 1800, 3600, 7200, 28800, 86400};
```

**Step 2: Implement LoRaWAN_ReportTxSuccess()**

Append after `LoRaWAN_JoinInit()` (after line 575):

```c
void LoRaWAN_ReportTxSuccess(void)
{
    if (txRecover.state != TX_RECOVER_IDLE) {
        DEBUG_TRACE(LOG_TAG, "TX_RECOVER_SUCCESS (was in state %d, total fails: uplink=%d ack=%d)",
                    txRecover.state, txRecover.uplink_fail_cnt, txRecover.ack_fail_cnt);
    }
    txRecover.state = TX_RECOVER_IDLE;
    txRecover.lastFailType = TX_FAIL_NONE;
    txRecover.uplink_fail_cnt = 0;
    txRecover.ack_fail_cnt = 0;
    txRecover.busy_timeout_cnt = 0;
    txRecover.stat_timeout_cnt = 0;
    txRecover.module_recover_cnt = 0;
    txRecover.backoff_level = 0;
    txRecover.last_tx_success_ts = Timestamp;
    txRecover.backoff_target_ts = 0;
}
```

**Step 3: Implement LoRaWAN_ReportTxFail()**

```c
static void txRecover_enter_backoff(void)
{
    if (txRecover.backoff_level > 3)
        txRecover.backoff_level = 3;
    txRecover.backoff_target_ts = Timestamp + tx_backoff_table[txRecover.backoff_level];
    txRecover.state = TX_RECOVER_BACKOFF;
    /* Add small random jitter (0-15s) using rand() to avoid periodic collision */
    txRecover.backoff_target_ts += (rand() % 16);
    DEBUG_TRACE(LOG_TAG, "TX_RECOVER_BACKOFF level=%d, resume at %ld",
                txRecover.backoff_level, txRecover.backoff_target_ts);
}

static void txRecover_enter_rejoin(void)
{
    txRecover.rejoin_trigger_cnt++;
    u8 idx = txRecover.rejoin_trigger_cnt;
    if (idx > 5)
        idx = 5;
    reconnect_stamp = Timestamp + rejoin_backoff_table[idx - 1];

    LoRaWAN.joinState = 0;
    LoRaWAN.status = LoRaWAN_STATUS_NET_ERROR;
    LoRaWAN.joinEvent = LoRaWAN_JOINEVENT_IDLE;

    txRecover.state = TX_RECOVER_REJOIN;
    DEBUG_TRACE(WARN_TAG, "REJOIN_TRIGGER_BY_TX_FAIL cnt=%d, reconnect at %ld",
                txRecover.rejoin_trigger_cnt, reconnect_stamp);
}

void LoRaWAN_ReportTxFail(TxFailType_t type)
{
    txRecover.lastFailType = type;

    switch (type) {
    case TX_FAIL_BUSY_TIMEOUT:
        txRecover.busy_timeout_cnt++;
        break;
    case TX_FAIL_STAT_TIMEOUT:
        txRecover.stat_timeout_cnt++;
        break;
    case TX_FAIL_UPLINK:
        txRecover.uplink_fail_cnt++;
        break;
    case TX_FAIL_ACK:
        txRecover.ack_fail_cnt++;
        break;
    default:
        break;
    }

    u8 total_fails = txRecover.uplink_fail_cnt + txRecover.ack_fail_cnt;

    switch (txRecover.state) {
    case TX_RECOVER_IDLE:
        txRecover_enter_backoff();
        break;

    case TX_RECOVER_BACKOFF:
        txRecover.backoff_level++;
        if (total_fails >= 6) {
            txRecover.state = TX_RECOVER_MODULE;
            DEBUG_TRACE(WARN_TAG, "TX_RECOVER_TO_MODULE (total_fails=%d)", total_fails);
        } else {
            txRecover_enter_backoff();
        }
        break;

    case TX_RECOVER_MODULE:
        /* Will be handled by TxRecoverProcess */
        break;

    case TX_RECOVER_REJOIN:
        /* Already in rejoin, do nothing extra */
        break;
    }
}
```

**Step 4: Commit**

```bash
git add "3.LORAWAN空气质量传感器/6合1&9合1/代码/LoRaWAN_IAQ300/Compents/LoRa/LoRaWAN_APPLY.c"
git commit -m "feat: implement ReportTxFail/ReportTxSuccess and backoff logic"
```

---

### Task 3: Implement LoRaWAN_TxRecoverProcess() state driver

**Files:**
- Modify: `Compents/LoRa/LoRaWAN_APPLY.c` (append after Task 2 code)

**Step 1: Add the process function**

```c
static void txRecover_do_module_recover(void)
{
    DEBUG_TRACE(LOG_TAG, "MODULE_WAKE_RECOVER (attempt %d)", txRecover.module_recover_cnt + 1);
    setLoRaWANStatus(LoRaWAN_WAKE_STATUS);
    LoRa_DelayMs(100);

    /* Sample BUSY pin 3 times at 100ms intervals for stability */
    u8 stable_cnt = 0;
    for (u8 i = 0; i < 10; i++) {
        LoRa_DelayMs(10);
        if (getLoRaWANBusyIOLevel()) {
            stable_cnt++;
            if (stable_cnt >= 3)
                break;
        } else {
            stable_cnt = 0;
        }
    }

    if (stable_cnt < 3) {
        DEBUG_TRACE(LOG_TAG, "MODULE_SOFT_RESET");
        setLoRaWANMode(LoRaWAN_CMD_MODE);
        rstLoRaWANModule();
        LoRa_DelayMs(200);
        setLoRaWANMode(LoRaWAN_PASSTHROUGH_MODE);
        LoRa_DelayMs(100);
    } else {
        setLoRaWANMode(LoRaWAN_CMD_MODE);
        LoRa_DelayMs(50);
        setLoRaWANMode(LoRaWAN_PASSTHROUGH_MODE);
        LoRa_DelayMs(50);
    }

    txRecover.module_recover_cnt++;
    txRecover.backoff_level = 0;
    txRecover_enter_backoff();
}

void LoRaWAN_TxRecoverProcess(void)
{
    switch (txRecover.state) {
    case TX_RECOVER_IDLE:
        break;

    case TX_RECOVER_BACKOFF:
        if (Timestamp < txRecover.backoff_target_ts)
            break;
        /* Backoff expired — allow next send attempt. State will be updated
           by the next ReportTxFail or ReportTxSuccess call. */
        break;

    case TX_RECOVER_MODULE:
        if (Timestamp < txRecover.backoff_target_ts)
            break;
        if (txRecover.module_recover_cnt >= 2 &&
            (Timestamp - txRecover.last_tx_success_ts) >= 15 * 60) {
            txRecover_enter_rejoin();
        } else {
            txRecover_do_module_recover();
        }
        break;

    case TX_RECOVER_REJOIN:
        /* LoRaWAN_JoinInit() handles actual rejoin. Once join succeeds,
           LoRaWAN_JOINEVENT_JOINED will set joinState=1 and we reset on
           next ReportTxSuccess. Nothing to do here. */
        break;
    }
}
```

**Step 2: Commit**

```bash
git add "3.LORAWAN空气质量传感器/6合1&9合1/代码/LoRaWAN_IAQ300/Compents/LoRa/LoRaWAN_APPLY.c"
git commit -m "feat: implement TxRecoverProcess state driver with module recovery"
```

---

### Task 4: Replace send_failcnt logic in sendLoRaWANData()

**Files:**
- Modify: `USER/Drive/communicate.c:253-283`

**Step 1: Replace BUSY/STAT failure handling in sendLoRaWANData()**

Replace the block from line 253 to line 283 (the `if (getLoRaWANBusyStat())` through `device_t.sleepLock = 0;`) with:

```c
    if (getLoRaWANBusyStat()) {
        DEBUG_TRACE(WARN_TAG, "TX_FAIL_BUSY_TIMEOUT");
        LoRaWAN_ReportTxFail(TX_FAIL_BUSY_TIMEOUT);
        goto __fail;
    }
    if (getLoRaWANSendStat()) {
    __fail:
        DEBUG_TRACE(WARN_TAG, "TX_FAIL_UPLINK (uplink=%d, ack=%d)",
                    txRecover.uplink_fail_cnt, txRecover.ack_fail_cnt);
        int free_number = lwrb_get_free(&lwrbBuff_t);
        if (free_number >= (sendNum + 1)) {
            lwrb_write(&lwrbBuff_t, &sendNum, 1);
            lwrb_write(&lwrbBuff_t, sendBuffer, sendNum);
            lwrb_write_count++;
        } else {
            DEBUG_TRACE(ERROR_TAG, "Lwrb Already Full");
        }
        packSyncNumber--;
        if (txRecover.lastFailType != TX_FAIL_BUSY_TIMEOUT)
            LoRaWAN_ReportTxFail(TX_FAIL_UPLINK);
        memset(uartLoRa.recvData, 0, sizeof(uartLoRa.recvData));
        uartLoRa.recvLen = 0;
        device_t.sleepLock = 0;
        return;
    }
    LoRaWAN_ReportTxSuccess();
    DEBUG_TRACE(LOG_TAG, "LoRa SendData Success");
    uartLoRa.sendDelay = 5 * SEC_DELAY;
    if (device_t.sleepDelay < WAIT_SLEEP_TIME_DELAY)
        device_t.sleepDelay = WAIT_SLEEP_TIME_DELAY;
    device_t.sleepLock = 0;
```

**Step 2: Commit**

```bash
git add "3.LORAWAN空气质量传感器/6合1&9合1/代码/LoRaWAN_IAQ300/USER/Drive/communicate.c"
git commit -m "feat: replace send_failcnt in sendLoRaWANData with state machine calls"
```

---

### Task 5: Replace send_failcnt logic in fromLoRaWANDataHandle() ACK path

**Files:**
- Modify: `USER/Drive/communicate.c:346-377`

**Step 1: Replace BUSY/STAT failure handling in ACK send path**

Replace the block from line 346 to line 377 (the ACK send `if (getLoRaWANBusyStat())` through `device_t.sleepDelay = WAIT_SLEEP_TIME_DELAY;`) with:

```c
        if (getLoRaWANBusyStat()) {
            DEBUG_TRACE(WARN_TAG, "TX_FAIL_BUSY_TIMEOUT");
            LoRaWAN_ReportTxFail(TX_FAIL_BUSY_TIMEOUT);
            goto __fail_ack;
        }
        if (getLoRaWANSendStat()) {
        __fail_ack:
            DEBUG_TRACE(WARN_TAG, "TX_FAIL_ACK (uplink=%d, ack=%d)",
                        txRecover.uplink_fail_cnt, txRecover.ack_fail_cnt);
            int free_number = lwrb_get_free(&lwrbBuff_t);
            if (free_number >= (sendNum + 1)) {
                lwrb_write(&lwrbBuff_t, &sendNum, 1);
                lwrb_write(&lwrbBuff_t, sendBuffer, sendNum);
                lwrb_write_count++;
            } else {
                DEBUG_TRACE(ERROR_TAG, "Lwrb Already Full");
            }
            packSyncNumber--;
            if (txRecover.lastFailType != TX_FAIL_BUSY_TIMEOUT)
                LoRaWAN_ReportTxFail(TX_FAIL_ACK);
            return;
        }
        LoRaWAN_ReportTxSuccess();
        DEBUG_TRACE(LOG_TAG, "LoRa SendData Success");
        uartLoRa.sendDelay = 5 * SEC_DELAY;
        if (device_t.sleepDelay < WAIT_SLEEP_TIME_DELAY)
            device_t.sleepDelay = WAIT_SLEEP_TIME_DELAY;
```

Note: The ACK path `__fail` label is renamed to `__fail_ack` to avoid conflict with the `__fail` label in `sendLoRaWANData()` (they are in different scopes but renaming avoids any confusion).

**Step 2: Commit**

```bash
git add "3.LORAWAN空气质量传感器/6合1&9合1/代码/LoRaWAN_IAQ300/USER/Drive/communicate.c"
git commit -m "feat: replace send_failcnt in ACK path with state machine calls"
```

---

### Task 6: Add LoRaWAN_TxRecoverProcess() to main thread loop

**Files:**
- Modify: `USER/Drive/communicate.c:1219` (thread_communicate while loop)

**Step 1: Insert TxRecoverProcess call in main loop**

In `thread_communicate()` at line 1219, after `LoRaWAN_JoinInit();`, add:

```c
        LoRaWAN_TxRecoverProcess();
```

The loop should look like:

```c
    while (1) {
        LoRaWAN_JoinInit();
        LoRaWAN_TxRecoverProcess();
        fromUartDataHandle();
        DeviceStateProcess();
        tx_thread_sleep(100);
```

**Step 2: Commit**

```bash
git add "3.LORAWAN空气质量传感器/6合1&9合1/代码/LoRaWAN_IAQ300/USER/Drive/communicate.c"
git commit -m "feat: integrate TxRecoverProcess into main thread loop"
```

---

### Task 7: Add JOIN_SUCCESS log and reset txRecover on join success

**Files:**
- Modify: `Compents/LoRa/LoRaWAN_APPLY.c:503-528` (LoRaWAN_JOINEVENT_JOINED case)

**Step 1: Add txRecover reset in join success handler**

In the `LoRaWAN_JOINEVENT_JOINED` case, after line 512 (`jion_fail_cnt = 0;`), add:

```c
        /* Reset TX recover state machine on successful join */
        txRecover.state = TX_RECOVER_IDLE;
        txRecover.lastFailType = TX_FAIL_NONE;
        txRecover.uplink_fail_cnt = 0;
        txRecover.ack_fail_cnt = 0;
        txRecover.busy_timeout_cnt = 0;
        txRecover.stat_timeout_cnt = 0;
        txRecover.module_recover_cnt = 0;
        txRecover.rejoin_trigger_cnt = 0;
        txRecover.backoff_level = 0;
        txRecover.last_tx_success_ts = Timestamp;
        DEBUG_TRACE(LOG_TAG, "JOIN_SUCCESS");
```

**Step 2: Commit**

```bash
git add "3.LORAWAN空气质量传感器/6合1&9合1/代码/LoRaWAN_IAQ300/Compents/LoRa/LoRaWAN_APPLY.c"
git commit -m "feat: reset txRecover state machine on successful join"
```

---

### Task 8: Final integration commit

**Step 1: Verify all changes compile-ready**

Review all modified files for consistency:
- `LoRaWAN_APPLY.h`: enums, struct, externs, prototypes
- `LoRaWAN_APPLY.c`: `txRecover` instance, 3 interface functions, process function, join-success reset
- `communicate.c`: replaced `send_failcnt` in both send paths, added `LoRaWAN_TxRecoverProcess()` call

**Step 2: Squash or final commit**

If desired, create a single squashed commit with message:

```bash
git add -A
git commit -m "feat: implement three-tier TX recovery state machine

Replace single-tier '5 fails = rejoin' with:
- TX_RECOVER_IDLE -> BACKOFF (30s-5min backoff with jitter)
- BACKOFF -> MODULE (wake recover + soft reset after 6 fails)
- MODULE -> REJOIN (only after 2 module recovers + 15min no success)

Separate uplink and ACK failure counting for better diagnostics.
Reset state machine on successful join."
```

---

## Notes for Implementer

- `Timestamp` is declared in `systick.h` as `extern time_t Timestamp` — already included by `LoRaWAN_APPLY.c`
- `device_t` is declared in `control_center.h` — already included
- `DEBUG_TRACE` macros use `LOG_TAG`, `WARN_TAG`, `ERROR_TAG` — defined in `control_center.h`
- The `__fail` label in `sendLoRaWANData()` and the `__fail` label in `fromLoRaWANDataHandle()` are in different function scopes — they won't conflict, but the ACK path label is renamed to `__fail_ack` for clarity
- `rand()` is available via `stdlib.h` — already included in `communicate.c`, add include to `LoRaWAN_APPLY.c` if not present
- ThreadX `tx_thread_sleep()` ticks are typically 1ms in this project
