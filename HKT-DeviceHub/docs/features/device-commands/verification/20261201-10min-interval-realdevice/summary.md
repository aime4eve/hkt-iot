# 真机验证：setReportConfig 10 分钟间隔生效（命令 #285）

- 设备：00956906000fb987（LIVESTOCK / TRACKER，Class A）
- 日期：2026-12-01；环境：dev（172.17.10.206 DeviceHub + PG）
- 结论：**PASS** —— 下行投递、ACK 回执、上报间隔变更三段全部真机确认。

## 时间线（本地 UTC+8）

| 时刻 | 事件 |
|---|---|
| 11:26:35 | #285 setReportConfig(10min) 投递（SENT，设备开机首帧后，Class A 时序正确） |
| 11:27:15 | ACK 回执（0x80），SENT→ACKED 仅 40s |
| 11:40:10 → 12:10:10 | 连续 4 帧间隔精确 10.0 分钟 |

## 帧间隔证据（telemetry_frame_records，ACK 前后）

```
 frame   | gap_min
 11:27:06 |     1.0     <- 开机首帧
 11:27:15 |     0.2     <- ACK 帧
 11:30:10 |     2.9     <- 出厂 5min 节拍残余
 11:40:10 |    10.0     <- 新配置生效
 11:50:10 |    10.0
 12:00:10 |    10.0
 12:10:10 |    10.0
```

判定：ACK 后 ≥3 帧间隔落在 [9,11] 分钟 → 实测 4/4 → PASS。
出厂默认 5 分钟 vs 生效后 10 分钟，区分明确。

## 验证命令（实际执行）

```bash
ssh hkt@172.17.10.206 "docker exec devicehub-postgres psql -U devicehub -d devicehub -c \"
WITH f AS (SELECT ts, lag(ts) OVER (ORDER BY ts) prev FROM telemetry_frame_records
WHERE dev_eui='00956906000fb987' AND ts > '2026-12-01 03:20:00+00')
SELECT to_char(ts AT TIME ZONE 'Asia/Shanghai','HH24:MI:SS'), round(extract(epoch FROM ts-prev)/60.0,1) FROM f WHERE prev IS NOT NULL ORDER BY ts;\""
```

## 遗留

- 1 分钟新下限（MR !10 commit 9c1937b0）需部署新包后在 dev 补验（旧后端对 <10 分钟仍 422）。
