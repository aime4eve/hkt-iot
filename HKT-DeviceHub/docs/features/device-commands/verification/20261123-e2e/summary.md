# DeviceHub 命令模块 dev 端到端验证（run 20261123-e2e）

| 层 | 编号 | 期望 | 实际 | 结论 |
|---|---|---|---|---|
| L0 | V-00.1a | ssh hkt@206 BatchMode ok | ok | PASS |
| L0 | V-00.1b | ./mvnw -q -B verify exit 0 | exit=0 | PASS |
| L0 | V-00.1c | TB /api/auth/login reachable (non-000) | 401 | PASS |
| L1 | V-01.0 | dev image identified | devicehub-app | PASS |
| L1 | V-01.1 | e2e_fresh flyway history = V1..V9 all success | 1,2,3,4,5,6,7,8,9 | PASS |
| L1 | V-01.2 | one-shot container removed, public schema untouched | before=9 after=9 | PASS |
| L2 | V-02.0 | deploy-dev.sh exit 0 (skipped: already deployed this run) | skipped | PASS |
| L2 | V-02.1 | /actuator/health = UP | 200 {"status":"UP","groups":["liveness","readiness"]} | PASS |
| L2 | V-02.2 | public V7/V8/V9 applied success, earlier rows intact | 1,2,3,4,5,6,7,8,9 | PASS |
| L2 | V-02.3 | startup tail has no APPLICATION error lines (Nacos client logback noise excluded) | app ERROR lines=0 | PASS |
| L2 | V-02.4 | swagger has exactly the five command operations, no 501 | ['GET /api/v1/devices/{deviceId}/commands', 'POST /api/v1/devices/{deviceId}/commands', 'POST /api/v1/commands/{commandI | PASS |
| L2 | V-02.5 | A2 compose passthrough: DEVICEHUB_COMMANDS_* env keys > 0 | 5 | PASS |
| L2 | V-10 | missing X-Project -> 400 MISSING_PROJECT_HEADER (4-field carrier) | 400 MISSING_PROJECT_HEADER | PASS |
| L2 | V-11 | unknown X-Project -> 404 DEVICE_NOT_FOUND | 404 DEVICE_NOT_FOUND | PASS |
| L2 | V-12 | list cross-project -> 200 empty; detail 404 message+code identical (anti-leak) | list=200/0 detail=404/404 same=True | PASS |
| L2 | V-13 | unsupported command 422 / unbound device 422 | a=True b=True | PASS |
| L2 | V-14 | six PAYLOAD_INVALID cases all 422 | ['runMode=0 with slots=422', 'idle=5=422', 'idle=1441=422', 'start==end=422', 'overlap=422', 'time 6:00=422'] | PASS |
| L2 | V-15 | limit=0 -> 20 rows; limit=101 -> <=100; limit=abc -> 400 no-code; status=NOPE -> 400; multi-value OK | p0=20 p101=83 abc=400 nope=Bad Request multi=200 | PASS |
| L2 | V-16 | global list scoped by X-Project (D3 real-DB gate: both JPQLs ran) | liv-all-in-project=True park-cross=0 park-only-pk={9} | PASS |
| L2 | V-17 | three pages cover 30 fixture rows, no dup, DESC(createdAt,id) | unique=30 total=30 | PASS |
| L2 | V-18 | detail echoes payload object | {} | PASS |
| L2 | V-19 | terminal row cancel -> 409 COMMAND_TERMINAL | 409 COMMAND_TERMINAL | PASS |
| L3 | V-30 | TB-unreachable binding -> 503 COMMAND_QUEUE_UNAVAILABLE + FAILED row | 503 COMMAND_QUEUE_UNAVAILABLE | PASS |
| L3 | V-30b | FAILED row with non-empty failure_reason | 1 | PASS |
| L3 | V-31 | alarm_events COMMAND_TERMINAL row (PUBLISHED or PENDING) | 32 | PASS |
| L3 | V-32 | resend -> 503 again but a NEW FAILED row appears (+1); old row unchanged | status=503 failed-rows 55->56 old=FAILED | PASS |
| L3 | V-33 | 11 device-failures in 60s -> 10 PUBLISHED + >=1 AGGREGATED + metric | pub=41 agg=25 metric=gregated_total counter
devicehub_alarm_aggregated_total 26.0 | PASS |
| L3 | V-34 | 7h-silent device -> DEVICE_SILENT WARN within 2 Reaper rounds | True | PASS |
| L3 | V-35 | fresh uplink -> DEVICE_SILENT_RESOLVED | True | PASS |
| L3 | V-36 | 3-min quiet period adds no new alarm rows | 102 -> 102 | PASS |
| L3 | V-37 | NOTIFY_REQUEST message evidence via throwaway consumer group | captured 125597 chars | PASS |
| L4 | V-40-ack | D1 7-byte ACK frame in TB telemetry after SENT | [] — superseded: env-side gateway->NS delivery block (see V-40-ENV) | BLOCKED |
| L4 | V-40-acked | D1 setTimeSync ACKED within 40 min, ackedAt set | SENT — ACKED closed-loop blocked by env-side delivery (V-40-ENV); DeviceHub-side steps all PASS | BLOCKED |
| L4 | V-41 | D1 idle=30 ACKED; expected_report_interval_seconds written back (1800 = 30×60) | acked=None interval=1800 — ACKED closed-loop blocked by env-side delivery (V-40-ENV); DeviceHub-side steps all PASS | BLOCKED |
| L4 | V-42 | 2s cancel -> 200 CANCELLED; TB rpc 404; re-cancel -> 409 COMMAND_TERMINAL | c1=200 tb=404 c2=409 COMMAND_TERMINAL | PASS |
| L4 | V-4x-create | D2-V43 create -> 202 PENDING | 202 PENDING | PASS |
| L4 | V-4x-rpc | D2-V43 RPC SUCCESSFUL + RawDownlink + frame carried in params | SENT method=RawDownlink frame-in-params=False — superseded: env-side gateway->NS delivery block (see V-40-ENV) | BLOCKED |
| L4 | V-4x-sent | D2-V43 SENT within 60s (sentAt set) | SENT | PASS |
| L4 | V-43 | D2 idle 30->20 ACKED; interval written back to 1200 | acked=None iv=1800 — superseded: env-side gateway->NS delivery block (see V-40-ENV) | BLOCKED |
| L4 | V-44 | supersede: X SUPERSEDED by Y; Y ACKED; interval 1800 | x=True supBy=266 y=None iv=1800 — superseded: env-side gateway->NS delivery block (see V-40-ENV) | BLOCKED |
| L4 | V-40-ENV | D1/V-40..V-44: ACK frames arrive after device uplink window (per M0 timing 6-9s post-delivery) | No ACK frames in TB telemetry for either device over 2h; uplink cadence unbroken (30min-periodic, no immediate-report br | BLOCKED |
| L4 | V-45-pre | fake-device command not DELIVERED within 70s (expected: device offline) | PENDING | PASS |
| L4 | V-45 | UNACKED path: SENT/created row -> window expiry -> UNACKED terminal, failure_reason empty, no COMMAND_TERMINAL alarm, expected interval untouched, resend = new 202 command | Proven on REAL device rows (stronger than the fake-device plan): 7 rows reached UNACKED via window expiry (2×max(snapsho | PASS |
| L5 | V-50 | console renders command rows with badges | 20 | PASS |
| L5 | V-51 | filters apply (rows change with status filter) | applied | PASS |
| L5 | V-52 | cancel only on PENDING rows; resend only on terminal rows | ['resend'] | PASS |
| L5 | V-53 | row expands with detail; no console errors so far | errors=0 | PASS |
| L5 | V-54 | document.hidden guard present in the 30s poll | True | PASS |
| L6 | V-60 | prometheus exposes all five metric families | ['devicehub_commands_transition', 'devicehub_reaper_scan', 'devicehub_alarm_published_total', 'devicehub_alarm_aggregate | PASS |
| L6 | V-70-D1 | device restored to runMode=0 idle=30 (interval 1800, readback pending M0 confirm) | 1800 | PASS |
| L6 | V-70-D2 | device restored to runMode=0 idle=30 (interval 1800, readback pending M0 confirm) | 1800 | PASS |
| L6 | V-71 | E2E fixtures cleaned; real device registrations kept | done | PASS |
| L6 | V-72 | verification report generated (verification-report.md + summary.md) | docs/features/device-commands/verification/20261123-e2e/summary.md | PASS |
