#!/usr/bin/env python3
"""V-80~V-82 chain runner (2026-11-23 ACK-fix verification, device 57).

Stage 1: wait for #272 (setTimeSync) and #274 (idle=30) to reach ACKED —
         the 11:02 uplink window delivers both, FIFO order.
Stage 2: create a fresh idle=20 row (the original #273 was SUPERSEDED by
         #274 — same-command in-flight supersede, spec §5.1) and wait for
         ACKED; then verify expectedReportIntervalSeconds == 1200.
Stage 3: create idle=30 restore row, wait for ACKED; verify 1800.
Every stage has its own deadline; a missed uplink window means waiting for
the next natural one (device idle cadence), hence the generous budget.
"""
import json
import time
import urllib.request
from datetime import datetime, timezone

BASE = "http://127.0.0.1:8080"
HEADERS = {"Content-Type": "application/json", "X-Project": "LIVESTOCK"}
LOG = "/Volumes/DEV/00-products-dev/hkt-smart-agentic/L1-hkt-iot/HKT-DeviceHub/docs/features/device-commands/verification/20261123-ack/chain.log"

IDLE20 = None  # created in stage 2
IDLE30 = None


def log(msg):
    line = f"{datetime.now(timezone.utc).astimezone().strftime('%H:%M:%S')} {msg}"
    print(line, flush=True)
    with open(LOG, "a") as f:
        f.write(line + "\n")


def api(path, method="GET", body=None):
    req = urllib.request.Request(BASE + path, headers=HEADERS, method=method)
    if body is not None:
        req.data = json.dumps(body).encode()
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read())


def wait_status(command_id, wanted, deadline_epoch, poll=5):
    while time.time() < deadline_epoch:
        row = api(f"/api/v1/commands/{command_id}")
        status = row.get("status")
        if status in wanted:
            log(f"command {command_id}: status={status} ackedAt={row.get('ackedAt')} sentAt={row.get('sentAt')}")
            return row
        time.sleep(poll)
    row = api(f"/api/v1/commands/{command_id}")
    log(f"command {command_id}: DEADLINE exceeded, status={row.get('status')}")
    return row


def device_interval():
    dev = api("/api/v1/devices/57")
    return dev.get("expectedReportIntervalSeconds")


def main():
    now = time.time()
    stage1_deadline = now + 35 * 60   # 11:02 window + slack
    stage2_deadline = now + 100 * 60  # possibly the 11:32 window
    stage3_deadline = now + 150 * 60  # possibly the 11:52 window

    log("== stage 1: wait #272 setTimeSync + #274 idle=30 ACKED ==")
    r272 = wait_status(272, {"ACKED"}, stage1_deadline)
    r274 = wait_status(274, {"ACKED"}, stage1_deadline)
    log(f"stage1 done: #272={r272['status']} #274={r274['status']} interval={device_interval()}s")

    log("== stage 2: create idle=20, wait ACKED, verify interval 1200 ==")
    created = api("/api/v1/devices/57/commands", "POST",
                  {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 20}})
    IDLE20 = created["commandId"]
    log(f"created idle=20 command {IDLE20}: {json.dumps(created)}")
    r20 = wait_status(IDLE20, {"ACKED"}, stage2_deadline)
    interval_after_20 = device_interval()
    log(f"stage2: idle20={r20['status']} interval={interval_after_20}s (expect 1200)")
    if r20["status"] != "ACKED":
        log("!! idle=20 did not reach ACKED — aborting before restore (device must not be left at 20min)")

        log("fallback: sending restore idle=30 regardless, then verifying")
    log("== stage 3: create idle=30 restore, wait ACKED, verify interval 1800 ==")
    restored = api("/api/v1/devices/57/commands", "POST",
                   {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 30}})
    IDLE30 = restored["commandId"]
    log(f"created idle=30 command {IDLE30}: {json.dumps(restored)}")
    r30 = wait_status(IDLE30, {"ACKED"}, stage3_deadline)
    interval_final = device_interval()
    log(f"stage3: idle30={r30['status']} interval={interval_final}s (expect 1800)")

    summary = {
        "v80": {"commandId": 272, "status": r272["status"], "ackedAt": r272.get("ackedAt")},
        "v81_superseded_original": {"commandId": 273, "note": "SUPERSEDED by #274 (same-command in-flight)"},
        "v81_retry_idle20": {"commandId": IDLE20, "status": r20["status"], "ackedAt": r20.get("ackedAt"),
                             "intervalAfter": interval_after_20},
        "v82_restore_idle30": {"commandId": IDLE30, "status": r30["status"], "ackedAt": r30.get("ackedAt"),
                               "intervalFinal": interval_final},
    }
    with open(LOG.rsplit("/", 1)[0] + "/chain-summary.json", "w") as f:
        json.dump(summary, f, indent=2)
    log(f"summary written: {json.dumps(summary)}")


if __name__ == "__main__":
    main()
