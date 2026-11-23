#!/usr/bin/env python3
"""Resume chain after #275 (idle=20) reaches its uplink window (~11:33 local).

All output goes to the external volume log (ENOSPC-safe); stdout stays quiet.
Stage A: wait for #275 ACKED (deadline 12:10 — covers the 11:33 idle=30 window
         plus slack). FIFO note: the ACK may attribute to #272 (older SENT
         inside its window) — that is the declared weak-association loss, and
         #275 then waits one more window.
Stage B: on #275 ACKED verify expectedReportIntervalSeconds == 1200, create
         the idle=30 restore row, wait for its ACKED, verify 1800.
"""
import json
import time
import urllib.request
from datetime import datetime, timezone

BASE = "http://127.0.0.1:8080"
HEADERS = {"Content-Type": "application/json", "X-Project": "LIVESTOCK"}
OUT_DIR = ("/Volumes/DEV/00-products-dev/hkt-smart-agentic/L1-hkt-iot/"
           "HKT-DeviceHub/docs/features/device-commands/verification/20261123-ack")
LOG = OUT_DIR + "/resume.log"


def log(msg):
    line = f"{datetime.now(timezone.utc).astimezone().strftime('%H:%M:%S')} {msg}"
    with open(LOG, "a") as f:
        f.write(line + "\n")


def api(path, method="GET", body=None):
    req = urllib.request.Request(BASE + path, headers=HEADERS, method=method)
    if body is not None:
        req.data = json.dumps(body).encode()
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read())


def wait_terminal(command_id, deadline_epoch, poll=20):
    while time.time() < deadline_epoch:
        row = api(f"/api/v1/commands/{command_id}")
        if row.get("status") not in ("SENT", "PENDING"):
            log(f"command {command_id}: {row.get('status')} ackedAt={row.get('ackedAt')}")
            return row
        time.sleep(poll)
    row = api(f"/api/v1/commands/{command_id}")
    log(f"command {command_id}: deadline exceeded, status={row.get('status')}")
    return row


def main():
    now = time.time()
    stage_a_deadline = now + 62 * 60
    stage_b_deadline = now + 110 * 60

    log("== stage A: wait #275 (idle=20) ACKED ==")
    r275 = wait_terminal(275, stage_a_deadline)
    if r275.get("status") == "ACKED":
        log(f"interval after idle=20: {api('/api/v1/devices/57').get('expectedReportIntervalSeconds')} (expect 1200)")
    elif r275.get("status") == "SENT" or r275.get("status") == "PENDING":
        log("stage A unresolved at deadline")
        return

    log("== stage B: create idle=30 restore, wait ACKED, verify 1800 ==")
    created = api("/api/v1/devices/57/commands", "POST",
                  {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 30}})
    restore_id = created["commandId"]
    log(f"created restore idle=30 command {restore_id}")
    r30 = wait_terminal(restore_id, stage_b_deadline)
    interval_final = api("/api/v1/devices/57").get("expectedReportIntervalSeconds")
    log(f"final: restore={r30.get('status')} interval={interval_final} (expect 1800)")

    summary = {
        "idle20_275": {"status": r275.get("status"), "ackedAt": r275.get("ackedAt")},
        "restore": {"commandId": restore_id, "status": r30.get("status"), "ackedAt": r30.get("ackedAt")},
        "intervalFinal": interval_final,
    }
    with open(OUT_DIR + "/resume-summary.json", "w") as f:
        json.dump(summary, f, indent=2)
    log("summary written")


if __name__ == "__main__":
    main()
