# 固件调度机制全源码分析（F1 复核）

> 起因：spec 评审的 P0 发现 F1「双时段调度大概率不生效」被用户质疑（"总觉得有点不可思议，把源代码全部拿出来好好分析一下"，issue #22 讨论记录 2026-11-21）。本文是对固件调度链路的逐文件复核结论，**修正 F1 的定性**：从"大概率不生效"降级为"**条件性生效——取决于一个静态分析无法终裁的睡眠门极性问题，M0 台架 30 分钟实验可终裁**"。
>
> 复核方式：逐文件亲读全量源码（非抽样、非转述），代码树 = `02-firmware/4.LORAWAN牛羊追踪器/LoRaWAN_Animals_Track/`（单次导入 commit 15fbba91，无历史版本可比对）。

## 1. 结论摘要

| 问题 | 结论 |
|---|---|
| 双时段切换的判定机制 | **只在软件 1 秒 tick 的"分钟进位那一秒"做整分等值匹配**（`tm_hour==start_hour && tm_min==start_min`），醒着才执行 |
| 已入网设备会不会进 STOP 睡眠 | **按当前源码字面读法：不会**（睡眠门第二臂要求 `!LoRaWAN.joinState`，而入网成功后 `joinState=1` 且正常运行期间永不清零）→ MCU 常驻运行 → 每分钟判定必然执行 → **双时段按设计生效** |
| 为什么评审一度判定"不生效" | 若部署版固件的睡眠门是"报间隙 STOP"极性（见 §4 分支B），唤醒窗 ~110s 撞不上 30min 网格的边界秒，失效率 94%~99.9% |
| 两种读法的矛盾证据 | 本树存在"只有入网设备会睡才有意义"的代码（`tim.c:465` 用 `gps_stamp` 设闹钟、`control_center.c:177` 醒后重同步）——暗示曾有另一种门极性，本树可能是中间态或 `!` 是后期引入的 bug |
| 如何终裁 | **M0 台架判决性实验**（§5）：观察 `main.c:55` 每 10s 打印的间隔日志在时段边界是否翻转 + 电流表钉死睡眠行为 |

## 2. 证据链：五个关键机制的代码事实

### 2.1 时间与调度的唯一驱动 = 软件 1 秒 tick（TIM6）

- `USER/Drive/tim.c:17-24` `TIM6_IRQHandler` 驱动 1ms tick；`Systick_1ms_Handler`（`tim.c` 内）每秒调用 `SystemTimer()`（`systick.c:155-241`）。
- TIM6 是 APB1 外设定时器，**STOP 模式下停摆**；醒后在 `control_center.c:146` 重初始化——这是代码自己证明"STOP 期间 tick 不走"的内证。
- RTC（LSE 驱动）在 STOP 期间继续走；醒后 `control_center.c:177` `sysTimeSwitchToRtcTime()` 重同步。

### 2.2 时段切换 = 分钟进位瞬间的整分等值匹配

`USER/Drive/systick.c:174-208`（原文核对）：

```c
if (systime.tm_sec > 59)
{
    systime.tm_sec = 0;
    systime.tm_min++;
    sysTimeSwitchToRtcTime();          // hard resync from RTC every minute
    if (system_schedule_t.runMode == 1 && Timestamp > 1682870400)   // must be after 2023-05-01
    {
        if (systime.tm_hour == system_schedule_t.start_hour[0] && systime.tm_min == system_schedule_t.start_min[0])
        {
            device_t.gpsLocateInterval = system_schedule_t.reportInterval[0];
            gps_stamp = Timestamp;
            ...
            runTime = (scheduleHour * 60 + scheduleMin) * 60 + (scheduleHour * 60 + scheduleMin) * 2.5;  // +2.5min/h compensation
        }
        else if (/* slot 2 same */) { ... }
    }
}
```

要点：
- **每分钟只在 `tm_sec` 进位那一秒执行一次**等值匹配：错过 `hh:mm:00` 这一秒（例如当时在 STOP），本次边界就完全错过，只能等下一个周期性唤醒窗口碰运气。
- 命中后 `gps_stamp = Timestamp` 立即重置定位节拍；`runTime`（时段剩余秒数）从 `systick.c:164-172` 每秒递减，归零恢复 `idleReportInterval`。
- 守门 `Timestamp > 1682870400`：**未时间同步的设备（RTC 默认 2022，`systick.c:142`）runMode=1 完全不评估**——双时段生效的前置条件是先下发 0x80 时间同步。此条不受本文修正影响，仍然成立。
- `runTime` 的递减也依赖 tick：若设备睡眠，时段结束的恢复同样被拖慢（睡眠占空比多少就慢多少；+2.5min/h 的名义补偿远不够）。

### 2.3 睡眠门（本案核心争议点）

`USER/Drive/control_center.c:100-101`（原文逐字核对）：

```c
if ((!device_t.powerState && !ledGreenBlinkTime && !ledRedBlinkTime && getButtonPressState() && !device_t.pressLongEvent) ||
    (!device_t.rtcWakeEvent && !device_t.extiWakeEvent && !uartLoRa.sendDelay && !device_t.sleepDelay && (!LoRaWAN.joinState && LoRaWAN.joinEvent == LoRaWAN_JOINEVENT_IDLE)))
```

- 第一臂 = **关机态**（`powerState=0`）：满足即进 STOP，不设 RTC 闹钟（`control_center.c:112` 走 ACC 下电分支），仅按钮 EXTI 可唤醒——出厂/运输态合理。
- 第二臂 = **开机态睡眠门**：要求 `!rtcWakeEvent && !extiWakeEvent && !sendDelay && !sleepDelay && (!joinState && joinEvent==IDLE)`。

`joinState` 的生命周期（全代码清点）：
- `Compents/LoRa/LoRaWAN_APPLY.c:503`：收到 JOINEVENT_JOINED → `joinState=1`，且随后 `joinEvent=IDLE`；
- `joinState=0` 仅出现在：`LoRaWAN_APPLY.c:106`（模块硬复位）、`:454`（重新发起入网）、`communicate.c:251/:351`（连发失败 5 次断连）。
- 即：**正常入网运行的设备 `joinState=1` 恒成立 → 第二臂的 `!LoRaWAN.joinState` 恒为假 → 睡眠门永不开 → 永不进 STOP**（字面读法）。

### 2.4 RTC 闹钟的唯一设防点

- 全工程 `RTC_AlarmInit` 只被 `tim.c:470` 的 `lpmSleepTimeInit()`（`tim.c:452-471`）调用；`lpmSleepTimeInit()` 只被 `control_center.c:108`（进 STOP 前、`powerState=1` 分支）调用。
- `lpmSleepTimeInit` 内部：`!joinState` → 用 `reconnect_stamp` 设闹钟（断连重连退避，最长 24h）；`joinState` → 用 `gps_stamp` 设闹钟（**"下次上报时刻唤醒"**）。
- `AlarmMask = DATEWEEKDAY`（`tim.c:301`）：只匹配时分秒，不匹配日期。

### 2.5 主循环与观测点

`USER/main.c:63-64` 主循环顺序：`systemLowPowerMode_Config → LoRaWAN_JoinInit → DeviceStateProcess → fromUartDataHandle → Gps_Handler → Acc_Handler → readSHT40XConvertResult`。
`main.c:55-61` 每 10s 打印 `Current GPS Report Interval %dmin, GPS Reopen Timestamp %d, Systime Now ...`——**判决性实验的现成观测点，无需改固件**。

## 3. 分支推演

### 分支A：字面读法（本源码树）——已入网设备常驻运行

- 睡眠门第二臂被 `!joinState` 钉死 → MCU + TIM6 常驻运行（仅 LoRa 模组在发送间隙休眠，`control_center.c:92-98`）。
- 每分钟的等值匹配必然执行 → **双时段每天在 `hh:mm:00`±1s 精确切换**；`runTime` 实时递减，时段结束恢复 idle；结束点因 +2.5min/h 名义补偿略滞后（8h 时段约多 20min，设计裕量）。
- 功耗口径：MCU 常驻 ~0.5-1mA → 38000mAh 对应 4-8 年，与培训文档">3年@48次/天"及"上报越密寿命越短"（GPS/TX 增量成本）自洽。
- 此分支下 **F1 不成立**，评审 P0 判定错误。

### 分支B：报间隙 STOP（评审原假设）

- 若睡眠门极性为"入网后仍睡"（例如 `!joinState` 实为 `joinState`，或部署二进制不同版本）：
- 唤醒窗 = 90s GPS 等待 + 上报 + 10s 收尾 ≈ 110s，锚定在 `gps_stamp` 任意相位；边界秒 `hh:mm:00` 落入窗内的概率 ≈ 110/1800 ≈ **6%**（idle=30min）→ ~1% 以下（idle=1440min）→ **双时段实质失效**，评审 P0 成立。
- 且 `runTime` 递减同步慢化（睡多少慢多少），时段结束恢复拖长可达数倍。

## 4. 矛盾证据清单（为什么静态分析不能终裁）

支持分支A（常驻）：
1. 睡眠门第二臂原文要求 `!LoRaWAN.joinState`（`control_center.c:101`），入网后恒假；
2. 常驻功耗与电池/寿命宣传自洽；
3. 双时段、runTime 递减、每分钟 RTC 硬同步（`systick.c:178`）在此分支下全部有意义。

支持分支B（会睡）：
1. `lpmSleepTimeInit` 的 `joinState` 分支（`tim.c:465`）专门用 `gps_stamp` 设"下次上报唤醒"闹钟——**只有入网设备会睡的版本里这段才不是死代码**；
2. 醒后重初始化 TIM6/时钟/串口 + `sysTimeSwitchToRtcTime()`（`control_center.c:143-177`）在常驻分支下几乎不可达（仅断连重连窗口用到）；
3. `control_center.h:14` `WAIT_SLEEP_TIME_DELAY=10s` 的注释意图"10 秒无操作进 STOP"；
4. 培训文档的功耗叙事隐含"深睡眠省电"模型。

两分支各有代码层证据且互斥 → **本树可能是重构中间态，或 `!` 为后期引入的 bug，或部署二进制与源码树不同版本**。固件仓无历史（单次导入 commit），静态分析到此为止。

## 5. 判决性实验（并入 M0 台架，约 30 分钟）

1. 台架真机入网后，下发 0x80 时间同步（顺带验证 12B/月 0-based 编码），再下发 0x39：`runMode=1`、`idleReportInterval=60min`、时段 `起点=当前时刻+10min`、时段间隔 `5min`、跨一个时段边界。
2. 盯串口日志（`main.c:55` 每 10s 打印）：**边界时刻 ±1s 内 `Current GPS Report Interval` 从 60 翻转为 5 → 等值匹配被执行 → 分支A**；整点过后仍 60 且下一天边界也不翻 → 分支B。
3. 旁证：电流表/功耗计串在电池回路：稳态基流 ~mA 级 → 常驻；μA 级+间歇尖峰 → 报间隙 STOP。
4. 实验结果三用：终裁 F1 / 决定固件优化文档 F1 是否保留 P0 / 决定平台侧双时段 UI（D3）的承诺口径。

## 6. 对既有文档的修正

- `firmware-optimization-requirements.md` F1：P0 → **条件性（待 M0 实验终裁）**，补本文链接与实验方案；若实验裁定分支B，F1 恢复 P0 并给出修复方向（为时段边界设 RTC 闹钟，替代整分等值匹配）。
- spec 修订 MR（待发）：M0 证据点清单加入本实验；"双时段生效性"相关表述改为条件性口径。
- 其余 F2-F7 结论不受本次复核影响。
