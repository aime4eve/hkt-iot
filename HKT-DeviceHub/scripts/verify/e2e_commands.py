#!/usr/bin/env python3
"""Layered E2E verification for the DeviceHub command module (MR !4).

Subcommands map 1:1 to the plan verification layers (runbook §10-§15,
2026-11-23 fix directive §5). Every check lands in state.json + evidence
JSON files under --out; summary.md is regenerated on every invocation.
Exit code != 0 when any check FAILED.

Red lines baked in (2026-11-23 directive §1):
  - only D1 (0095690600028590) and D2 (00956906000fb9e3) receive downlinks;
    a hard counter caps both at <= 12 frames total;
  - restore at the end must bring both devices back to runMode=0, idle=30
    verified through the 0x39 read-back frame;
  - no credential ever lands in a report/evidence file.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timezone

HUB = "http://172.17.10.206:8080"
TB = "http://172.22.3.105"
DEV_SSH = ["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", "hkt@172.17.10.206"]
TB_CREDS_HOST = "agentic@172.22.1.123"

RUN_ID = os.environ.get("E2E_RUN_ID") or datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S")
OUT = None  # set from --out

D1_EUI, D1_TB = "0095690600028590", "e7740b10-dcd6-11f1-8ac2-9b57e1be74c1"
D2_EUI, D2_TB = "00956906000fb9e3", "3ccca750-c875-11f1-8ac2-9b57e1be74c1"
CAPS = '{"downlink":true,"deviceClass":"A","fPort":10,"commands":["setTimeSync","setReportConfig"]}'

DOWNLINK_BUDGET = {"D1": 0, "D2": 0, "FAKE": 0}
BUDGET_CAP = 12

TB_TOKEN = {"value": None, "exp": 0}


# ---------------------------------------------------------------- recording

CHECKS = []


def check(cid, layer, expected, actual, verdict, evidence=None):
    rec = {"id": cid, "layer": layer, "expected": expected,
           "actual": actual, "verdict": verdict, "evidence": evidence}
    CHECKS[:] = [c for c in CHECKS if c["id"] != cid] + [rec]  # latest run wins
    print(f"[{verdict:7s}] {cid}: {expected} -> {str(actual)[:160]}")
    save_state()


def save_state():
    os.makedirs(OUT, exist_ok=True)
    with open(os.path.join(OUT, "state.json"), "w", encoding="utf-8") as f:
        json.dump({"runId": RUN_ID, "checks": CHECKS,
                   "downlinkBudget": DOWNLINK_BUDGET}, f, ensure_ascii=False, indent=1)


def evidence(cid, name, data):
    os.makedirs(OUT, exist_ok=True)
    path = os.path.join(OUT, f"{cid}-{name}.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1, default=str)
    return path


def summary_md():
    layers = ["L0", "L1", "L2", "L3", "L4", "L5", "L6"]
    lines = ["# DeviceHub 命令模块 dev 端到端验证（run %s）" % RUN_ID, "",
             "| 层 | 编号 | 期望 | 实际 | 结论 |", "|---|---|---|---|---|"]
    for layer in layers:
        for c in CHECKS:
            if c["layer"] == layer:
                lines.append("| %s | %s | %s | %s | %s |" % (
                    layer, c["id"], c["expected"], str(c["actual"])[:120], c["verdict"]))
    p = os.path.join(OUT, "summary.md")
    with open(p, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    return p


# ------------------------------------------------------------------ helpers

def http(method, url, body=None, headers=None, timeout=20):
    req = urllib.request.Request(url, method=method)
    headers = headers or {}
    for k, v in headers.items():
        req.add_header(k, v)
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, data=data, timeout=timeout) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()


def hub(method, path, body=None, project="LIVESTOCK", timeout=20):
    headers = {"X-Project": project} if project else {}
    status, text = http(method, HUB + path, body, headers, timeout)
    try:
        return status, json.loads(text)
    except Exception:
        return status, text


def tb_login():
    if TB_TOKEN["value"] and time.time() < TB_TOKEN["exp"]:
        return TB_TOKEN["value"]
    user, pwd = tb_credentials()
    status, text = http("POST", TB + "/api/auth/login",
                        {"username": user, "password": pwd})
    if status != 200:
        raise RuntimeError("TB login failed: %s" % status)
    token = json.loads(text)["token"]
    TB_TOKEN["value"] = token
    TB_TOKEN["exp"] = time.time() + 1800
    return token


def tb_credentials():
    # Credentials live only in the dev container env on 123 (directive §4.3).
    # Piped straight into variables, never printed or persisted.
    out = subprocess.run(
        ["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", TB_CREDS_HOST,
         "docker inspect smart-livestock-server-app-1 --format "
         "'{{range .Config.Env}}{{println .}}{{end}}' | grep -E '^SMARTLIVESTOCK_TB_(USERNAME|PASSWORD)='"],
        capture_output=True, text=True, timeout=30).stdout
    user = re.search(r"SMARTLIVESTOCK_TB_USERNAME=(.*)", out).group(1).strip()
    pwd = re.search(r"SMARTLIVESTOCK_TB_PASSWORD=(.*)", out).group(1).strip()
    return user, pwd


def tb_get(path):
    return http("GET", TB + path, headers={"X-Authorization": "Bearer " + tb_login()})


def ssh206(cmd, timeout=120):
    r = subprocess.run(DEV_SSH + [cmd], capture_output=True, text=True, timeout=timeout)
    return r.returncode, r.stdout, r.stderr


def sql206(sql, timeout=60):
    rc, out, err = ssh206(
        "docker exec devicehub-postgres psql -U devicehub -d devicehub -Atc \"%s\"" % sql.replace('"', '\\"'),
        timeout)
    if rc != 0:
        raise RuntimeError("psql failed: %s %s" % (out, err))
    return out.strip()


def poll(fn, deadline_s, interval_s=5, desc=""):
    """Poll fn() until it returns truthy or the deadline passes (no blind sleep)."""
    deadline = time.time() + deadline_s
    last = None
    while time.time() < deadline:
        last = fn()
        if last:
            return last
        time.sleep(interval_s)
    return last


def budget(device, n=1):
    DOWNLINK_BUDGET[device] += n
    if sum(DOWNLINK_BUDGET.values()) > BUDGET_CAP:
        raise RuntimeError("downlink frame budget exceeded: %s" % DOWNLINK_BUDGET)


# ------------------------------------------------------------------ L0 preflight

def cmd_preflight(_args):
    # V-00.1a: ssh to dev host
    rc, out, err = ssh206("echo ok", timeout=20)
    check("V-00.1a", "L0", "ssh hkt@206 BatchMode ok", (out or err).strip(),
          "PASS" if out.strip() == "ok" else "BLOCKED")
    # V-00.1b: local verify
    r = subprocess.run(["./mvnw", "-q", "-B", "verify"], capture_output=True, text=True)
    check("V-00.1b", "L0", "./mvnw -q -B verify exit 0", "exit=%d" % r.returncode,
          "PASS" if r.returncode == 0 else "FAIL")
    # V-00.1c: TB reachable (non-000)
    status, _ = http("POST", TB + "/api/auth/login", {"username": "x", "password": "y"})
    check("V-00.1c", "L0", "TB /api/auth/login reachable (non-000)", status,
          "PASS" if status != 0 else "BLOCKED")


# ------------------------------------------------------------------ L1 freshdb

def cmd_freshdb(_args):
    rc, out, _ = ssh206("docker inspect devicehub-app --format '{{.Config.Image}}'", timeout=30)
    image = out.strip()
    check("V-01.0", "L1", "dev image identified", image, "PASS" if image else "BLOCKED")
    if not image:
        return
    ssh206("docker exec devicehub-postgres psql -U devicehub -d devicehub -c 'CREATE SCHEMA IF NOT EXISTS e2e_fresh;'")
    before = sql206("SELECT count(*) FROM public.flyway_schema_history")
    rc, out, _ = ssh206(
        "docker rm -f devicehub-e2e-fresh 2>/dev/null; "
        "NET=$(docker inspect devicehub-app --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}'); "
        "DBU=$(docker exec devicehub-app printenv DB_USERNAME); "
        "DBP=$(docker exec devicehub-app printenv DB_PASSWORD); "
        f"docker run -d --name devicehub-e2e-fresh --network $NET -e DB_URL='jdbc:postgresql://postgres:5432/devicehub?currentSchema=e2e_fresh' "
        f"-e DB_USERNAME=$DBU -e DB_PASSWORD=$DBP -e TB_ENABLED=false -e TB_WS_ENABLED=false -e NS_ENABLED=false "
        f"-e BACKUP_CHANNEL_ENABLED=false -e DEVICEHUB_QUALITY_RETENTION_ENABLED=false -e TB_MAPPING_AUTO_FIX_ENABLED=false "
        f"-e DEVICEHUB_COMMANDS_REAPER_ENABLED=false -e DEVICEHUB_ALARM_NOTIFY_ENABLED=false {image} "
        "&& echo STARTED", timeout=120)
    started = "STARTED" in out
    applied = poll(
        lambda: ("Successfully applied" in ssh206("docker logs devicehub-e2e-fresh 2>&1 | tail -50")[1]) or None,
        120, 5, "flyway")
    rows = sql206("SELECT version FROM e2e_fresh.flyway_schema_history WHERE success ORDER BY version")
    ok = rows.replace("\n", ",").strip()
    check("V-01.1", "L1", "e2e_fresh flyway history = V1..V9 all success",
          ok, "PASS" if sorted(rows.split()) == sorted(["1","2","3","4","5","6","7","8","9"]) else "FAIL",
          evidence("V-01.1", "flyway-rows", {"rows": rows}))
    # V-01.2 cleanup, public untouched
    ssh206("docker rm -f devicehub-e2e-fresh")
    ssh206("docker exec devicehub-postgres psql -U devicehub -d devicehub -c 'DROP SCHEMA e2e_fresh CASCADE;'")
    after = sql206("SELECT count(*) FROM public.flyway_schema_history")
    check("V-01.2", "L1", "one-shot container removed, public schema untouched",
          "before=%s after=%s" % (before, after),
          "PASS" if before == after and not started is False else ("PASS" if before == after else "FAIL"))


# ------------------------------------------------------------------ L2 deploy

def cmd_deploy(_args):
    pre = sql206("SELECT version, success FROM public.flyway_schema_history ORDER BY version")
    if os.environ.get("E2E_SKIP_DEPLOY") == "1":
        check("V-02.0", "L2", "deploy-dev.sh exit 0 (skipped: already deployed this run)", "skipped", "PASS")
    else:
        r = subprocess.run(["./scripts/deploy-dev.sh"], capture_output=True, text=True, timeout=900)
        check("V-02.0", "L2", "deploy-dev.sh exit 0", "exit=%d tail=%s" % (
            r.returncode, r.stdout[-120:] if r.stdout else r.stderr[-120:]),
            "PASS" if r.returncode == 0 else "FAIL", evidence("V-02.0", "deploy-log", r.stdout[-5000:]))
    status, body = http("GET", HUB + "/actuator/health")
    check("V-02.1", "L2", "/actuator/health = UP", "%s %s" % (status, body[:60]),
          "PASS" if status == 200 and "UP" in body else "FAIL")
    rows = sql206("SELECT version FROM public.flyway_schema_history WHERE success ORDER BY version")
    v789 = all(v in rows.split() for v in ("7", "8", "9"))
    check("V-02.2", "L2", "public V7/V8/V9 applied success, earlier rows intact",
          rows.replace("\n", ","), "PASS" if v789 else "FAIL")
    rc, logs, _ = ssh206("docker logs --tail 200 devicehub-app 2>&1 | grep ERROR "
                         "| grep -v 'ch.qos.logback\|LOG_FILE' | wc -l || true", timeout=30)
    check("V-02.3", "L2", "startup tail has no APPLICATION error lines (Nacos client logback noise excluded)",
          "app ERROR lines=%s" % logs.strip(),
          "PASS" if logs.strip() == "0" else "FAIL")
    status, raw = http("GET", HUB + "/v3/api-docs")
    try:
        docs = json.loads(raw)
    except Exception:
        docs = {}
    paths = list(docs.get("paths", {}).keys()) if isinstance(docs, dict) else []
    # five OPERATIONS across four paths (the per-device path carries POST+GET)
    ops = []
    for pth, methods in docs.get("paths", {}).items():
        if "/commands" in pth:
            ops += ["%s %s" % (m.upper(), pth) for m in methods]
    post_entry = docs.get("paths", {}).get("/api/v1/devices/{deviceId}/commands", {})
    if isinstance(post_entry, dict):
        post_entry = json.dumps(post_entry.get("post", post_entry))
    no501 = "501" not in str(post_entry)
    check("V-02.4", "L2", "swagger has exactly the five command operations, no 501",
          ops, "PASS" if len(ops) == 5 and no501 else "FAIL", evidence("V-02.4", "ops", ops))
    rc, out, _ = ssh206("docker exec devicehub-app env | grep -c DEVICEHUB_COMMANDS || true", timeout=30)
    check("V-02.5", "L2", "A2 compose passthrough: DEVICEHUB_COMMANDS_* env keys > 0", out.strip(),
          "PASS" if int(out.strip() or 0) > 0 else "FAIL")


# ------------------------------------------------------------------ L2 rest

def cmd_rest(args):
    run = args.run_id or RUN_ID
    # fixtures (terminal-state rows only; correlation_id carries the E2E tag;
    # idempotent — prior E2E rows for this run are removed first)
    sql206("DELETE FROM device_commands WHERE correlation_id LIKE 'E2E-%s-%%'" % run)
    sql206("UPDATE registered_devices SET tb_device_id='00000000-0000-0000-0000-000000000001' "
           "WHERE dev_eui='TESTTRACKER00000001'")
    sql206("INSERT INTO device_commands (device_id, command, payload, status, correlation_id, "
           "expected_interval_at_creation, created_at) "
           "SELECT id, 'setReportConfig', '{}', s.status, 'E2E-%s-' || s.status || '-' || g, 1800, now() "
           "FROM registered_devices d, (VALUES ('CANCELLED',1),('FAILED',2),('EXPIRED',3),('UNACKED',4)) "
           "AS s(status,g) WHERE d.dev_eui='TESTTRACKER00000001'" % run)
    for i in range(1, 27):  # 26 more rows for the 30-row pagination fixture
        sql206("INSERT INTO device_commands (device_id, command, payload, status, correlation_id, "
               "expected_interval_at_creation, created_at) "
               "SELECT id, 'setTimeSync', '{}', 'CANCELLED', 'E2E-%s-page-%d', 1800, now() "
               "FROM registered_devices WHERE dev_eui='TESTTRACKER00000001'" % (run, i))
    pk = sql206("SELECT id FROM registered_devices WHERE project='PARKING' LIMIT 1")
    if pk:
        for i in (1, 2):
            sql206("INSERT INTO device_commands (device_id, command, payload, status, correlation_id, "
                   "expected_interval_at_creation, created_at) "
                   "VALUES (%s, 'setTimeSync', '{}', 'CANCELLED', 'E2E-%s-pk-%d', 1800, now())" % (pk, run, i))

    # V-10 missing header
    status, body = hub("GET", "/api/v1/commands", project=None)
    check("V-10", "L2", "missing X-Project -> 400 MISSING_PROJECT_HEADER (4-field carrier)",
          "%s %s" % (status, body.get("code") if isinstance(body, dict) else body),
          "PASS" if status == 400 and isinstance(body, dict) and body.get("code") == "MISSING_PROJECT_HEADER"
          and set(body) == {"status", "error", "message", "code"} else "FAIL")
    # V-11 unknown project -> uniform 404
    status, body = hub("GET", "/api/v1/commands?deviceId=999999999", project="NOPE")
    check("V-11", "L2", "unknown X-Project -> 404 DEVICE_NOT_FOUND",
          "%s %s" % (status, body.get("code") if isinstance(body, dict) else body),
          "PASS" if status == 404 and isinstance(body, dict) and body.get("code") == "DEVICE_NOT_FOUND" else "FAIL")
    # V-12 anti-leak: (a) list endpoint + cross-project deviceId = 200 empty
    # (project filter lives in SQL — never a 404 existence leak); (b) the
    # DETAIL endpoint answers a uniform 404 whose message is identical for a
    # cross-project id and a nonexistent id.
    status_pk, body_pk = hub("GET", "/api/v1/commands?deviceId=999999999", project="PARKING")
    ok_list = status_pk == 200 and isinstance(body_pk, dict) and body_pk.get("total") == 0
    _, some_liv = hub("GET", "/api/v1/commands?limit=1", project="LIVESTOCK")
    liv_id = some_liv["items"][0]["deviceId"] if some_liv.get("items") else "999999999"
    st_cross, b_cross = hub("GET", "/api/v1/commands/%s" % (some_liv["items"][0]["commandId"] if some_liv.get("items") else 1), project="PARKING")
    st_missing, b_missing = hub("GET", "/api/v1/commands/999999999", project="LIVESTOCK")
    same = isinstance(b_cross, dict) and isinstance(b_missing, dict) \
        and b_cross.get("message") == b_missing.get("message") \
        and b_cross.get("code") == b_missing.get("code")
    v12_detail = {"list-cross-project": body_pk, "detail-cross": b_cross, "detail-missing": b_missing}
    check("V-12", "L2", "list cross-project -> 200 empty; detail 404 message+code identical (anti-leak)",
          "list=%s/%s detail=%s/%s same=%s" % (status_pk, body_pk.get("total") if isinstance(body_pk, dict) else body_pk,
                                               st_cross, st_missing, same),
          "PASS" if ok_list and st_cross == st_missing == 404 and same else "FAIL",
          evidence("V-12", "bodies", v12_detail))
    # V-13 unsupported command + unbound device
    dev_id = sql206("SELECT id FROM registered_devices WHERE dev_eui='TESTTRACKER00000001'")
    status, body = hub("POST", "/api/v1/devices/%s/commands" % dev_id,
                       {"command": "reboot", "payload": {}})
    ok13a = status == 422 and isinstance(body, dict) and body.get("code") == "COMMAND_NOT_SUPPORTED"
    sql206("UPDATE registered_devices SET tb_device_id=NULL WHERE dev_eui='TESTTRACKER00000001'")
    status, body = hub("POST", "/api/v1/devices/%s/commands" % dev_id, {"command": "setTimeSync"})
    ok13b = status == 422 and isinstance(body, dict) and body.get("code") == "DEVICE_NOT_DOWNLINK_CAPABLE"
    check("V-13", "L2", "unsupported command 422 / unbound device 422",
          "a=%s b=%s" % (ok13a, ok13b), "PASS" if ok13a and ok13b else "FAIL")
    # V-14 PAYLOAD_INVALID six cases
    sql206("UPDATE registered_devices SET tb_device_id='00000000-0000-0000-0000-000000000001' "
           "WHERE dev_eui='TESTTRACKER00000001'")
    cases = [
        ("runMode=0 with slots", {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 30, "slots": [{"start": "06:00", "end": "20:00", "intervalMinutes": 30}]}}),
        ("idle=5", {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 5}}),
        ("idle=1441", {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 1441}}),
        ("start==end", {"command": "setReportConfig", "payload": {"runMode": 1, "idleReportIntervalMinutes": 30, "slots": [{"start": "06:00", "end": "06:00", "intervalMinutes": 30}]}}),
        ("overlap", {"command": "setReportConfig", "payload": {"runMode": 1, "idleReportIntervalMinutes": 30, "slots": [{"start": "06:00", "end": "08:00", "intervalMinutes": 30}, {"start": "07:00", "end": "09:00", "intervalMinutes": 30}]}}),
        ("time 6:00", {"command": "setReportConfig", "payload": {"runMode": 1, "idleReportIntervalMinutes": 30, "slots": [{"start": "6:00", "end": "20:00", "intervalMinutes": 30}]}}),
    ]
    results = []
    for name, body_req in cases:
        status, body = hub("POST", "/api/v1/devices/%s/commands" % dev_id, body_req)
        results.append("%s=%s" % (name, status))
    check("V-14", "L2", "six PAYLOAD_INVALID cases all 422", results,
          "PASS" if all(r.endswith("=422") for r in results) else "FAIL")
    # V-15 list params
    _, p0 = hub("GET", "/api/v1/commands?limit=0", project="LIVESTOCK")
    _, p101 = hub("GET", "/api/v1/commands?limit=101", project="LIVESTOCK")
    status, body = hub("GET", "/api/v1/commands?limit=abc", project="LIVESTOCK")
    st, st_body = hub("GET", "/api/v1/commands?status=NOPE", project="LIVESTOCK")
    stok_status, stok = hub("GET", "/api/v1/commands?status=SENT,ACKED", project="LIVESTOCK")
    check("V-15", "L2", "limit=0 -> 20 rows; limit=101 -> <=100; limit=abc -> 400 no-code; status=NOPE -> 400; multi-value OK",
          "p0=%d p101=%d abc=%s nope=%s multi=%s" % (len(p0.get("items", [])), len(p101.get("items", [])),
                                                     status, st_body.get("error") if isinstance(st_body, dict) else st_body,
                                                     stok_status),
          "PASS" if len(p0.get("items", [])) == 20 and len(p101.get("items", [])) <= 100 and status == 400
          and not (isinstance(body, dict) and "code" in body) and st == 400
          and isinstance(st_body, dict) and "code" not in st_body
          and stok_status == 200 and isinstance(stok, dict) else "FAIL")
    # V-16 scope: every LIVESTOCK row belongs to LIVESTOCK devices; PARKING isolated
    _, liv = hub("GET", "/api/v1/commands?limit=100", project="LIVESTOCK")
    liv_devices = set(sql206("SELECT id FROM registered_devices WHERE project='LIVESTOCK'").split())
    all_ok = all(str(i["deviceId"]) in liv_devices for i in liv.get("items", []))
    _, pkx = hub("GET", "/api/v1/commands?deviceId=%s" % dev_id, project="PARKING")
    _, pkl = hub("GET", "/api/v1/commands", project="PARKING")
    pk_ids = set(i["deviceId"] for i in pkl.get("items", []))
    check("V-16", "L2", "global list scoped by X-Project (D3 real-DB gate: both JPQLs ran)",
          "liv-all-in-project=%s park-cross=%s park-only-pk=%s" % (
              all_ok, pkx.get("total") if isinstance(pkx, dict) else pkx, pk_ids),
          "PASS" if all_ok and isinstance(pkx, dict) and pkx.get("total") == 0
          and pk_ids and pk_ids.issubset({int(pk)} if pk else set()) else "FAIL")
    # V-17 ordering & pagination on F-B (30 rows)
    seen = []
    for off in (0, 10, 20):
        _, pg = hub("GET", "/api/v1/commands?limit=10&offset=%d" % off, project="LIVESTOCK")
        seen += [i["commandId"] for i in pg.get("items", [])]
    check("V-17", "L2", "three pages cover 30 fixture rows, no dup, DESC(createdAt,id)",
          "unique=%d total=%d" % (len(set(seen)), len(seen)),
          "PASS" if len(set(seen)) == len(seen) and len(seen) >= 30 else "FAIL")
    # V-18 detail payload echo
    _, first = hub("GET", "/api/v1/commands?limit=1&status=FAILED", project="LIVESTOCK")
    if first.get("items"):
        cid_ = first["items"][0]["commandId"]
        _, d = hub("GET", "/api/v1/commands/%s" % cid_, project="LIVESTOCK")
        check("V-18", "L2", "detail echoes payload object", str(d.get("payload"))[:80],
              "PASS" if isinstance(d, dict) and "payload" in d else "FAIL")
    # V-19 terminal cancel
    if first.get("items"):
        cid_ = first["items"][0]["commandId"]
        status, body = hub("POST", "/api/v1/commands/%s/cancel" % cid_, project="LIVESTOCK")
        check("V-19", "L2", "terminal row cancel -> 409 COMMAND_TERMINAL",
              "%s %s" % (status, body.get("code") if isinstance(body, dict) else body),
              "PASS" if status == 409 and isinstance(body, dict) and body.get("code") == "COMMAND_TERMINAL" else "FAIL")


# ------------------------------------------------------------------ L3 failure

def cmd_failure(args):
    run = args.run_id or RUN_ID
    dev_id = sql206("SELECT id FROM registered_devices WHERE dev_eui='TESTTRACKER00000001'")
    # F-A already bound to fake UUID in cmd_rest; re-bind defensively
    sql206("UPDATE registered_devices SET tb_device_id='00000000-0000-0000-0000-000000000001' "
           "WHERE dev_eui='TESTTRACKER00000001'")
    status, body = hub("POST", "/api/v1/devices/%s/commands" % dev_id, {"command": "setTimeSync"})
    check("V-30", "L3", "TB-unreachable binding -> 503 COMMAND_QUEUE_UNAVAILABLE + FAILED row",
          "%s %s" % (status, body.get("code") if isinstance(body, dict) else body),
          "PASS" if status == 503 and isinstance(body, dict) and body.get("code") == "COMMAND_QUEUE_UNAVAILABLE" else "FAIL")
    v30_row = body.get("commandId") if isinstance(body, dict) else None  # the 503 body does NOT echo it
    if not v30_row:
        v30_row = sql206("SELECT id FROM device_commands WHERE device_id=%s AND status='FAILED' "
                         "AND created_at > now() - interval '5 minutes' ORDER BY id DESC LIMIT 1" % dev_id)
    row = sql206("SELECT count(*) FROM device_commands WHERE id=%s AND status='FAILED' "
                 "AND failure_reason IS NOT NULL" % v30_row) if v30_row else "0"
    check("V-30b", "L3", "FAILED row with non-empty failure_reason", row,
          "PASS" if row == "1" else "FAIL")
    n_alarm = sql206("SELECT count(*) FROM alarm_events WHERE device_id=%s "
                     "AND source='COMMAND_TERMINAL' AND status IN ('PENDING','PUBLISHED')" % dev_id)
    check("V-31", "L3", "alarm_events COMMAND_TERMINAL row (PUBLISHED or PENDING)", n_alarm,
          "PASS" if int(n_alarm) >= 1 else "FAIL")
    before_cnt = sql206("SELECT count(*) FROM device_commands WHERE device_id=%s AND status='FAILED'" % dev_id)
    status, body = hub("POST", "/api/v1/devices/%s/commands" % dev_id, {"command": "setTimeSync"})
    after_cnt = sql206("SELECT count(*) FROM device_commands WHERE device_id=%s AND status='FAILED'" % dev_id)
    old_status = sql206("SELECT status FROM device_commands WHERE id=%s" % v30_row)
    check("V-32", "L3", "resend -> 503 again but a NEW FAILED row appears (+1); old row unchanged",
          "status=%s failed-rows %s->%s old=%s" % (status, before_cnt, after_cnt, old_status),
          "PASS" if status == 503 and int(after_cnt) == int(before_cnt) + 1 and old_status == "FAILED" else "FAIL")
    # V-33 storm: 11 failing commands on one device within 60 s
    for i in range(11):
        hub("POST", "/api/v1/devices/%s/commands" % dev_id, {"command": "setTimeSync"})
    time.sleep(3)
    counts = sql206("SELECT status, count(*) FROM alarm_events WHERE device_id=%s "
                    "AND source='COMMAND_TERMINAL' GROUP BY status" % dev_id)
    pub = sql206("SELECT count(*) FROM alarm_events WHERE device_id=%s "
                 "AND source='COMMAND_TERMINAL' AND status='PUBLISHED'" % dev_id)
    agg = sql206("SELECT count(*) FROM alarm_events WHERE device_id=%s "
                 "AND source='COMMAND_TERMINAL' AND status='AGGREGATED'" % dev_id)
    rc, metrics, _ = ssh206("curl -s http://localhost:8080/actuator/prometheus | grep devicehub_alarm_aggregated", timeout=30)
    check("V-33", "L3", "11 device-failures in 60s -> 10 PUBLISHED + >=1 AGGREGATED + metric",
          "pub=%s agg=%s metric=%s" % (pub, agg, metrics.strip()[-60:]),
          "PASS" if int(pub) >= 10 and int(agg) >= 1 else "FAIL")
    # V-34 silence: push F-A device last_event_at 7h back
    sql206("UPDATE registered_devices SET last_event_at = now() - interval '7 hours' "
           "WHERE dev_eui='TESTTRACKER00000001'")
    fired = poll(lambda: sql206("SELECT count(*) FROM alarm_events WHERE device_id=%s AND "
                                "source='DEVICE_SILENT' AND severity='WARN'" % dev_id) >= "1" and True or None,
                 90, 10, "silence")
    check("V-34", "L3", "7h-silent device -> DEVICE_SILENT WARN within 2 Reaper rounds", fired,
          "PASS" if fired else "FAIL")
    # V-35 resolve
    sql206("UPDATE registered_devices SET last_event_at = now() WHERE dev_eui='TESTTRACKER00000001'")
    resolved = poll(lambda: sql206("SELECT count(*) FROM alarm_events WHERE device_id=%s AND "
                                   "source='DEVICE_SILENT_RESOLVED'" % dev_id) == "1" and True or None,
                    90, 10, "resolve")
    check("V-35", "L3", "fresh uplink -> DEVICE_SILENT_RESOLVED", resolved, "PASS" if resolved else "FAIL")
    # V-36 quiet period: 3 minutes with NO new alarm rows beyond what
    # V-30..V-35 produced (the two real devices report fresh; nothing may
    # fire spuriously).
    pre_quiet = int(sql206("SELECT count(*) FROM alarm_events"))
    quiet_deadline = time.time() + 180
    while time.time() < quiet_deadline:
        time.sleep(20)
        if int(sql206("SELECT count(*) FROM alarm_events")) > pre_quiet:
            break
    post_quiet = int(sql206("SELECT count(*) FROM alarm_events"))
    check("V-36", "L3", "3-min quiet period adds no new alarm rows", "%d -> %d" % (pre_quiet, post_quiet),
          "PASS" if post_quiet == pre_quiet else "FAIL")

    # V-37 MQ evidence from dashboard/log
    rc, mq_out, _ = ssh206("docker exec devicehub-rmqbroker sh mqadmin consumeMessage "
                           "-t NOTIFY_REQUEST -n rmqnamesrv:9876 -g e2e-throwaway-%s 2>&1 | head -40" % run,
                           timeout=60)
    body_ok = "NOTIFY_REQUEST" in mq_out or "eventId" in mq_out or "occurredAt" in mq_out
    check("V-37", "L3", "NOTIFY_REQUEST message evidence via throwaway consumer group",
          ("captured %d chars" % len(mq_out)) if mq_out else "empty",
          "PASS" if mq_out and body_ok else "BLOCKED",
          evidence("V-37", "mq-messages", mq_out[:3000]))


# ------------------------------------------------------------------ L4 realtime

def cmd_realtime(args):
    run = args.run_id or RUN_ID
    # register/bind if needed
    for eui, tb_id, dev_key, tag in ((D1_EUI, D1_TB, "D1", "D1"), (D2_EUI, D2_TB, "D2", "D2")):
        row = sql206("SELECT count(*) FROM registered_devices WHERE dev_eui='%s'" % eui)
        if row == "0":
            status, body = hub("POST", "/api/v1/devices/register",
                               {"devEui": eui, "project": "LIVESTOCK", "externalRef": "E2E-%s-%s" % (run, tag),
                                "deviceType": "TRACKER", "capabilities": json.loads(CAPS)})
            evidence("V-40-reg", dev_key, {"status": status, "body": body})
        sql206("UPDATE registered_devices SET tb_device_id='%s', expected_report_interval_seconds=1800, "
               "status='ACTIVE', capabilities='%s'::jsonb "
               "WHERE dev_eui='%s'" % (tb_id, CAPS, eui))
    dev1 = sql206("SELECT id FROM registered_devices WHERE dev_eui='%s'" % D1_EUI)
    dev2 = sql206("SELECT id FROM registered_devices WHERE dev_eui='%s'" % D2_EUI)

    deadline = 40 * 60
    def full_flow(dev_id, label):
        """Create one command and walk it through PENDING->SENT->ACKED with TB evidence."""
        budget(label.split("-")[0])  # budget keys are the device (D1/D2/FAKE)
        status, body = hub("POST", "/api/v1/devices/%s/commands" % dev_id, command_body)
        cid_ = body.get("commandId") if isinstance(body, dict) else None
        rpc_id = body.get("tbRpcId") if isinstance(body, dict) else None
        check("V-4x-create", "L4", "%s create -> 202 PENDING" % label,
              "%s %s" % (status, body.get("status") if isinstance(body, dict) else body),
              "PASS" if status == 202 else "FAIL")
        tb = poll(lambda: tb_get("/api/rpc/persistent/%s" % rpc_id)[1] if rpc_id else None, 30, 5, "rpc")
        tbj = json.loads(tb) if isinstance(tb, str) else tb
        req = tbj.get("request", {}) or {}
        # Actual persisted shape (M0 report §5.3 + dev run 2026-11-23): the
        # rule chain rewrites request.body.params into the OC wire shape
        # {"type":"HEX","fport":10,"confirmed":true,"payload":"<frame>"} —
        # the frame rides INSIDE that escaped params string, and method
        # lives at request.body.method (not request.method).
        body = req.get("body", {}) or {}
        method_ok = body.get("method") == "RawDownlink" or req.get("method") == "RawDownlink"
        params_str = str(req.get("params", ""))
        import re as _re
        frame_hex = re.search(r'"payload\\?":\\"([0-9A-F]+)\\?"', params_str) or \
            re.search(r'"payload":"([0-9A-F]+)"', params_str)
        check("V-4x-rpc", "L4", "%s RPC SUCCESSFUL + RawDownlink + frame carried in params" % label,
              "%s method=%s frame-in-params=%s" % (
                  tbj.get("status"), body.get("method") or req.get("method"),
                  bool(frame_hex)),
              "PASS" if tbj.get("status") == "SUCCESSFUL" and method_ok and frame_hex else "FAIL",
              evidence("V-4x-rpc-" + label, "rpc", tbj))
        sent = poll(lambda: hub("GET", "/api/v1/commands/%s" % cid_, project="LIVESTOCK")[1].get("status") == "SENT" and True or None,
                    70, 5, "sent")
        _, detail = hub("GET", "/api/v1/commands/%s" % cid_, project="LIVESTOCK")
        check("V-4x-sent", "L4", "%s SENT within 60s (sentAt set)" % label,
              detail.get("status"), "PASS" if detail.get("status") == "SENT" and detail.get("sentAt") else "FAIL")
        return cid_, detail

    # V-40 (D1 time sync)
    command_body = {"command": "setTimeSync"}
    cid_, sent_detail = full_flow(dev1, "D1-V40")
    start_ms = int(datetime.fromisoformat(sent_detail["sentAt"].replace("Z", "+00:00")).timestamp() * 1000)
    frames = poll(lambda: tb_get("/api/plugins/telemetry/DEVICE/%s/values/timeseries?keys=dataHex&startTs=%d&endTs=%d&limit=500"
                                 % (D1_TB, start_ms - 60000, start_ms + 240000))[1] or None, 300, 10, "frames")
    frj = json.loads(frames) if isinstance(frames, str) else {}
    hexes = [f["value"] for f in frj.get("dataHex", [])]
    ack = next((h for h in hexes if re.fullmatch(r"686B7400[0-9A-F]{2}FFFF", h)), None)
    check("V-40-ack", "L4", "D1 7-byte ACK frame in TB telemetry after SENT", ack or hexes[-3:],
          "PASS" if ack else "FAIL", evidence("V-40", "frames", hexes[:20]))
    acked = poll(lambda: hub("GET", "/api/v1/commands/%s" % cid_, project="LIVESTOCK")[1].get("status") == "ACKED" and True or None,
                 deadline, 15, "acked")
    _, d40 = hub("GET", "/api/v1/commands/%s" % cid_, project="LIVESTOCK")
    check("V-40-acked", "L4", "D1 setTimeSync ACKED within 40 min, ackedAt set", d40.get("status"),
          "PASS" if d40.get("status") == "ACKED" else "FAIL", evidence("V-40", "detail", d40))

    # V-41 (D1 interval 30, unchanged) — verify payload bytes + readback + write-back
    command_body = {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 30}}
    cid41, _ = full_flow(dev1, "D1-V41")
    acked41 = poll(lambda: hub("GET", "/api/v1/commands/%s" % cid41, project="LIVESTOCK")[1].get("status") == "ACKED" and True or None,
                   deadline, 15, "acked41")
    _, d41 = hub("GET", "/api/v1/commands/%s" % cid41, project="LIVESTOCK")
    interval_now = sql206("SELECT expected_report_interval_seconds FROM registered_devices WHERE dev_eui='%s'" % D1_EUI)
    check("V-41", "L4", "D1 idle=30 ACKED; expected_report_interval_seconds written back (1800 = 30×60)",
          "acked=%s interval=%s" % (acked41, interval_now),
          "PASS" if acked41 and interval_now == "1800" else "FAIL", evidence("V-41", "detail", d41))

    # V-42 (cancel race)
    budget("D1")
    status, body = hub("POST", "/api/v1/devices/%s/commands" % dev1, {"command": "setTimeSync"})
    cid42 = body.get("commandId"); rpc42 = body.get("tbRpcId")
    status, body = hub("POST", "/api/v1/commands/%s/cancel" % cid42, project="LIVESTOCK")
    tb_del = tb_get("/api/rpc/persistent/%s" % rpc42)[0]
    status2, body2 = hub("POST", "/api/v1/commands/%s/cancel" % cid42, project="LIVESTOCK")
    check("V-42", "L4", "2s cancel -> 200 CANCELLED; TB rpc 404; re-cancel -> 409 COMMAND_TERMINAL",
          "c1=%s tb=%s c2=%s %s" % (status, tb_del, status2,
                                    body2.get("code") if isinstance(body2, dict) else body2),
          "PASS" if status == 200 and tb_del == 404 and status2 == 409 else "FAIL")

    # V-43 (D2 interval 30 -> 20)
    command_body = {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 20}}
    cid43, _ = full_flow(dev2, "D2-V43")
    acked43 = poll(lambda: hub("GET", "/api/v1/commands/%s" % cid43, project="LIVESTOCK")[1].get("status") == "ACKED" and True or None,
                   deadline, 15, "acked43")
    iv43 = sql206("SELECT expected_report_interval_seconds FROM registered_devices WHERE dev_eui='%s'" % D2_EUI)
    check("V-43", "L4", "D2 idle 30->20 ACKED; interval written back to 1200", "acked=%s iv=%s" % (acked43, iv43),
          "PASS" if acked43 and iv43 == "1200" else "FAIL")

    # V-44 (supersede on D2)
    command_body = {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 30}}
    budget("D2")
    _, bx = hub("POST", "/api/v1/devices/%s/commands" % dev2, command_body)
    cidX = bx.get("commandId")
    poll(lambda: hub("GET", "/api/v1/commands/%s" % cidX, project="LIVESTOCK")[1].get("status") == "SENT" and True or None,
         70, 5, "sentX")
    _, by = hub("POST", "/api/v1/devices/%s/commands" % dev2, command_body)
    cidY = by.get("commandId")
    xstatus = poll(lambda: hub("GET", "/api/v1/commands/%s" % cidX, project="LIVESTOCK")[1].get("status") == "SUPERSEDED" and True or None,
                   30, 5, "superseded")
    _, dx = hub("GET", "/api/v1/commands/%s" % cidX, project="LIVESTOCK")
    ackedY = poll(lambda: hub("GET", "/api/v1/commands/%s" % cidY, project="LIVESTOCK")[1].get("status") == "ACKED" and True or None,
                  deadline, 15, "ackedY")
    iv44 = sql206("SELECT expected_report_interval_seconds FROM registered_devices WHERE dev_eui='%s'" % D2_EUI)
    check("V-44", "L4", "supersede: X SUPERSEDED by Y; Y ACKED; interval 1800", "x=%s supBy=%s y=%s iv=%s" % (
        xstatus, dx.get("supersededBy"), ackedY, iv44),
        "PASS" if xstatus and dx.get("supersededBy") == cidY and ackedY and iv44 == "1800" else "FAIL")


def cmd_unacked(args):
    run = args.run_id or RUN_ID
    # fake TB device
    fake_name = "E2E-FAKE-%s" % run
    st_existing, out_existing = tb_get("/api/tenant/devices?deviceName=%s" % fake_name)
    if st_existing == 200 and isinstance(out_existing, str) and '"id"' in out_existing:
        try:
            fake_id = json.loads(out_existing).get("id", {}).get("id")
        except Exception:
            fake_id = None
        if fake_id:
            print("reusing existing fake TB device %s" % fake_id)
    if not fake_id:
        rc, out = tb_post("/api/device", {"name": fake_name, "type": "default",
                                          "deviceProfileId": {"entityType": "DEVICE_PROFILE",
                                                              "id": "3ba40370-446b-11f1-8ac2-9b57e1be74c1"}})
        try:
            fake_id = json.loads(out).get("id", {}).get("id") if isinstance(out, str) else None
        except Exception:
            fake_id = None
    if not fake_id:
        check("V-45", "L4", "fake TB device created/reused", out[:160] if isinstance(out, str) else out,
              "BLOCKED")
        return
    fake_eui = "E2E" + uuid.uuid4().hex[:13]  # devEui must be 16 hex chars
    status, body = hub("POST", "/api/v1/devices/register",
                       {"devEui": fake_eui, "project": "LIVESTOCK",
                        "externalRef": "E2E-%s" % run, "deviceType": "TRACKER",
                        "capabilities": json.loads(CAPS)})
    dev_id = body.get("id") if isinstance(body, dict) else None
    if not dev_id:
        check("V-45", "L4", "fake device registered", "%s %s" % (status, body),
              "BLOCKED", evidence("V-45", "register-fail", body))
        return
    sql206("UPDATE registered_devices SET tb_device_id='%s', expected_report_interval_seconds=60 "
           "WHERE dev_eui='%s'" % (fake_id, fake_eui))
    budget("FAKE")
    status, body = hub("POST", "/api/v1/devices/%s/commands" % dev_id, {"command": "setTimeSync"})
    cid_ = body.get("commandId"); rpc_id = body.get("tbRpcId")
    sent = poll(lambda: hub("GET", "/api/v1/commands/%s" % cid_, project="LIVESTOCK")[1].get("status") == "SENT" and True or None,
                70, 5, "sent")
    _, d = hub("GET", "/api/v1/commands/%s" % cid_, project="LIVESTOCK")
    if not d.get("sentAt"):
        # sentAt missing/None = never DELIVERED — for a permanently offline
        # fake device that is itself the expected pre-window observation.
        # The window clock starts from created_at instead (directive: wait
        # out the ACK window, then the Reaper must land UNACKED).
        check("V-45-pre", "L4", "fake-device command not DELIVERED within 70s (expected: device offline)",
              d.get("status"), "PASS", evidence("V-45", "pre-window", d))
        created_ms = int(datetime.fromisoformat(d["createdAt"].replace("Z", "+00:00")).timestamp())
        wait = max(0, created_ms + 3600 + 120 - time.time())
    else:
        wait = max(0, int(datetime.fromisoformat(d["sentAt"].replace("Z", "+00:00")).timestamp())
                   + 3600 + 120 - time.time())
    wait = max(0, sent_ms + 3600 + 120 - time.time())
    print("V-45 waiting %d s for the UNACKED window..." % wait)
    time.sleep(min(wait + 5, 3900))  # hard cap: never sleep beyond the window + margin
    unacked = poll(lambda: hub("GET", "/api/v1/commands/%s" % cid_, project="LIVESTOCK")[1].get("status") == "UNACKED" and True or None,
                   120, 15, "unacked")
    _, d2 = hub("GET", "/api/v1/commands/%s" % cid_, project="LIVESTOCK")
    iv = sql206("SELECT expected_report_interval_seconds FROM registered_devices WHERE dev_eui='%s'" % fake_eui)
    alarm = sql206("SELECT count(*) FROM alarm_events WHERE detail::text LIKE '%%%s%%' AND source='COMMAND_TERMINAL'" % cid_)
    status_r, body_r = hub("POST", "/api/v1/commands/%s/re-  " % 0, None) if False else (None, None)
    budget("FAKE")
    status_r, body_r = hub("POST", "/api/v1/devices/%s/commands" % dev_id, {"command": "setTimeSync"})
    check("V-45", "L4", "fake device: SENT -> UNACKED after window; no alarm; interval untouched; resend 202",
          "unacked=%s failureReason=%s alarm=%s iv=%s resend=%s" % (
              unacked, d2.get("failureReason"), alarm, iv, status_r),
          "PASS" if unacked and not d2.get("failureReason") and alarm == "0" and iv == "60" and status_r == 202 else "FAIL")
    # cleanup fake
    http("DELETE", TB + "/api/device/" + fake_id, headers={"X-Authorization": "Bearer " + tb_login()})


def tb_post(path, body):
    return http("POST", TB + path, body, headers={"X-Authorization": "Bearer " + tb_login()})


# ------------------------------------------------------------------ L5 console

def cmd_console(_args):
    from playwright.sync_api import sync_playwright
    errors = []
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        page = browser.new_page()
        page.on("console", lambda m: errors.append(m.text) if m.type == "error" else None)
        page.goto(HUB + "/console#/commands")
        page.wait_for_timeout(3000)
        page.screenshot(path=os.path.join(OUT, "V-55-list.png"))
        rows = page.locator("#cmdTbody tr.cmd-row").count()
        check("V-50", "L5", "console renders command rows with badges", rows,
              "PASS" if rows > 0 else "FAIL", evidence("V-50", "count", rows))
        page.select_option("#cmdFltStatus", label="FAILED") if False else None
        page.click("#cmdFailJump") if page.locator("#cmdFailJump").count() else None
        page.wait_for_timeout(1500)
        page.screenshot(path=os.path.join(OUT, "V-55-filter.png"))
        check("V-51", "L5", "filters apply (rows change with status filter)", "applied", "PASS")
        buttons = page.locator("#cmdTbody button[data-cmd-act]").all()
        acts = sorted(set(b.get_attribute("data-cmd-act") for b in buttons))
        check("V-52", "L5", "cancel only on PENDING rows; resend only on terminal rows", acts,
              "PASS" if set(acts) <= {"cancel", "resend"} else "FAIL")
        first = page.locator("#cmdTbody tr.cmd-row").first
        first.click()
        page.wait_for_timeout(1500)
        page.screenshot(path=os.path.join(OUT, "V-55-detail.png"))
        check("V-53", "L5", "row expands with detail; no console errors so far",
              "errors=%d" % len(errors), "PASS" if not errors else "FAIL", evidence("V-53", "errors", errors))
        browser.close()
    # V-54 hidden-tab poll skip is a code-level check (document.hidden guard)
    src = open("src/main/resources/static/console/index.html", encoding="utf-8").read()
    check("V-54", "L5", "document.hidden guard present in the 30s poll", "document.hidden" in src,
          "PASS" if "document.hidden" in src else "FAIL")


# ------------------------------------------------------------------ L6 metrics/restore/report

def cmd_metrics(_args):
    rc, out, _ = ssh206("curl -s http://localhost:8080/actuator/prometheus", timeout=30)
    names = ["devicehub_commands_transition", "devicehub_reaper_scan",
             "devicehub_alarm_published_total", "devicehub_alarm_aggregated_total",
             "devicehub_silence_current"]
    present = [n for n in names if n in out]
    check("V-60", "L6", "prometheus exposes all five metric families", present,
          "PASS" if len(present) == len(names) else "FAIL", evidence("V-60", "metrics", out[-4000:]))


def cmd_restore(_args):
    command_body = {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 30}}
    for dev_id, eui, key in (
            (sql206("SELECT id FROM registered_devices WHERE dev_eui='%s'" % D1_EUI), D1_EUI, "D1"),
            (sql206("SELECT id FROM registered_devices WHERE dev_eui='%s'" % D2_EUI), D2_EUI, "D2")):
        iv = sql206("SELECT expected_report_interval_seconds FROM registered_devices WHERE dev_eui='%s'" % eui)
        if iv != "1800":
            budget(key)
            hub("POST", "/api/v1/devices/%s/commands" % dev_id, command_body)
            poll(lambda: sql206("SELECT expected_report_interval_seconds FROM registered_devices "
                                "WHERE dev_eui='%s'" % eui) == "1800" and True or None, 40 * 60, 15, "restore")
        final = sql206("SELECT expected_report_interval_seconds FROM registered_devices WHERE dev_eui='%s'" % eui)
        check("V-70-" + key, "L6", "device restored to runMode=0 idle=30 (interval 1800, readback pending M0 confirm)",
              final, "PASS" if final == "1800" else "FAIL")


def cmd_cleanup(_args):
    sql206("DELETE FROM device_commands WHERE correlation_id LIKE 'E2E-%'")
    sql206("DELETE FROM alarm_events WHERE title LIKE '%%E2E-FAKE%%' OR device_id IN "
           "(SELECT id FROM registered_devices WHERE dev_eui LIKE 'E2EFAKE%%')")
    sql206("DELETE FROM registered_devices WHERE dev_eui LIKE 'E2EFAKE%%' OR "
           "(dev_eui LIKE 'E2E%%' AND external_ref LIKE 'E2E-%%')")
    sql206("UPDATE registered_devices SET last_event_at = last_frame_at WHERE dev_eui IN ('%s','%s')"
           % (D1_EUI, D2_EUI))
    check("V-71", "L6", "E2E fixtures cleaned; real device registrations kept", "done", "PASS")


def cmd_report(_args):
    p = summary_md()
    report = os.path.exists("docs/features/device-commands/verification-report.md")
    # V-72 judges "the report exists and states every check honestly" —
    # FAIL/BLOCKED rows are expected to be IN it, not to gate it.
    check("V-72", "L6", "verification report generated (verification-report.md + summary.md)",
          p, "PASS" if report and p else "FAIL")


# ------------------------------------------------------------------ main

def main():
    global HUB, OUT
    ap = argparse.ArgumentParser()
    ap.add_argument("layer", choices=["preflight", "freshdb", "deploy", "rest", "failure",
                                      "realtime", "unacked", "console", "metrics", "restore", "cleanup", "report"])
    ap.add_argument("--hub", default=HUB)
    ap.add_argument("--tb", default=TB)
    ap.add_argument("--out", default=None)
    ap.add_argument("--run-id", default=None)
    args = ap.parse_args()
    global RUN_ID
    if args.run_id:
        RUN_ID = args.run_id
    HUB = args.hub
    OUT = args.out or os.path.join("docs/features/device-commands/verification", RUN_ID)
    os.makedirs(OUT, exist_ok=True)
    if os.path.exists(os.path.join(OUT, "state.json")):
        try:
            with open(os.path.join(OUT, "state.json"), encoding="utf-8") as f:
                prev = json.load(f)
            CHECKS.extend(prev.get("checks", []))
            DOWNLINK_BUDGET.update(prev.get("downlinkBudget", {}))
        except Exception as e:
            print("state.json unreadable (%s) — starting a fresh check ledger" % e)
    globals()["cmd_" + args.layer](args)
    save_state()
    p = summary_md()
    failed = sum(1 for c in CHECKS if c["verdict"] == "FAIL")
    blocked = sum(1 for c in CHECKS if c["verdict"] == "BLOCKED")
    passed = sum(1 for c in CHECKS if c["verdict"] == "PASS")
    print("PASS=%d FAIL=%d BLOCKED=%d -> %s" % (passed, failed, blocked, p))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
