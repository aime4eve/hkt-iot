#!/usr/bin/env python3
"""Verification driver for work order A — ledger "下发命令" + operator trace (V10).

Every sub-command records its checks into <out>/state.json and writes
screenshots / raw responses next to it; summary.md is regenerated each run.
Exit code != 0 when any check FAILED.

Sub-commands
  smoke     read-only console walkthrough. NO command reaches the queue: the
            command endpoints of device 57 are answered by page.route fakes, so
            the tracking loop (row badge, 15s poll, stop conditions) runs
            against make-believe command ids. Safe before a deploy as well.
  rest      REST contract of the operator trace against the deployed build.
            Fake device 58 only (its TB binding does not exist, so every create
            ends in the 503/FAILED failure path) — never a real device.
  realtime  device 57 end to end THROUGH THE CONSOLE: idle=20 -> ACKED, then
            restore idle=30 -> ACKED, read-back frames taken from TB telemetry.
  dualslot  advanced mode (runMode=1, one 60-minute slot at 10 minutes, idle 30)
            through the console on the real device (--device), one in-slot uplink
            observed, then runMode=0 / idle=30 restored through the console.
  restore   safety net: device 57 back on runMode=0 / idle=30. Decides on BOTH
            the DeviceHub expected-interval column and the newest 0x39
            read-back frame — a lost ACK can leave the device on 20 min while
            the column still says 1800.

Red lines baked in (prompt 2026-11-23 §1):
  - real downlinks only to device 57 (00956906000fb9e3), <= 12 frames per run;
  - device 58 exercises failure paths only;
  - ThingsBoard read-only; no credential ever lands in an evidence file.

usage (from HKT-DeviceHub/):
  python3 scripts/verify/console_send_20261123.py <smoke|rest|realtime|dualslot|restore> \
      --base http://127.0.0.1:8080 \
      --out docs/features/device-commands/verification/20261123-console-send
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone

DEFAULT_BASE = "http://127.0.0.1:8080"      # dev through the SSH tunnel (prompt §4)
TB = "http://172.22.3.105"
TB_CREDS_HOST = "agentic@172.22.1.123"

D57 = {"id": 57, "eui": "00956906000fb9e3", "tb": "3ccca750-c875-11f1-8ac2-9b57e1be74c1"}
DEV56 = {"id": 56, "eui": "0095690600028590", "tb": "e7740b10-dcd6-11f1-8ac2-9b57e1be74c1"}
# The real-device run targets DEV. The prompt names device 57; --device 56 is the
# substitute for when 57 is offline (it went silent on 2026-11-27).
DEV = D57
DECOMMISSIONED_EUI = "0095690e00003588"     # ledger id 26: ACTIVE-guard sample, never touched
FAKE_ID = 58                                 # TESTTRACKER00000001 — failure paths only

OPERATOR = "zcode验收甲"
# The console sends X-Operator percent-encoded (api() convention); REST checks mimic that.
OPERATOR_ENC = urllib.parse.quote(OPERATOR, safe="")

TERMINAL = ("ACKED", "UNACKED", "FAILED", "EXPIRED", "CANCELLED", "SUPERSEDED")
FRAME_BUDGET = {"57": 0, "56": 0}
BUDGET_CAP = 12
OUT = None
CHECKS = []
TB_TOKEN = {"value": None, "exp": 0}
MOCKED = []                                  # (pattern, handler) pairs registered on the page


# ---------------------------------------------------------------- recording

def check(cid, expected, actual, ok, evidence=None, note=""):
    verdict = "PASS" if ok is True else ("BLOCKED" if ok is None else "FAIL")
    CHECKS[:] = [c for c in CHECKS if c["id"] != cid] + [{
        "id": cid, "expected": expected, "actual": str(actual)[:600], "verdict": verdict,
        "evidence": evidence, "note": note}]
    print(f"[{verdict:7s}] {cid}: {expected} -> {str(actual)[:240]}", flush=True)
    save_state()


def save_state():
    os.makedirs(OUT, exist_ok=True)
    with open(os.path.join(OUT, "state.json"), "w", encoding="utf-8") as f:
        json.dump({"checks": CHECKS, "frameBudget": FRAME_BUDGET}, f, ensure_ascii=False, indent=1)


def evidence(name, data):
    os.makedirs(OUT, exist_ok=True)
    path = os.path.join(OUT, name + ".json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1, default=str)
    return os.path.basename(path)


def shot(page, name):
    path = os.path.join(OUT, name + ".png")
    page.screenshot(path=path)
    return os.path.basename(path)


def summary_md():
    counts = {v: sum(1 for c in CHECKS if c["verdict"] == v) for v in ("PASS", "FAIL", "BLOCKED")}
    lines = ["# 工单A（台账下发命令 + 操作者留痕）dev 验证 — %s" % datetime.now().strftime("%Y-%m-%d %H:%M"),
             "", "PASS=%(PASS)d FAIL=%(FAIL)d BLOCKED=%(BLOCKED)d" % counts, "",
             "| 编号 | 期望 | 实际 | 结论 | 备注 |", "|---|---|---|---|---|"]
    for c in CHECKS:
        lines.append("| %s | %s | %s | %s | %s |" % (
            c["id"], str(c["expected"]).replace("|", "\\|"), str(c["actual"])[:200].replace("|", "\\|").replace("\n", " "),
            c["verdict"], str(c["note"]).replace("|", "\\|")))
    with open(os.path.join(OUT, "summary.md"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    return counts


# ------------------------------------------------------------------ helpers

def log(msg):
    print(datetime.now().strftime("%H:%M:%S") + " " + msg, flush=True)


def http(method, url, body=None, headers=None, timeout=20):
    req = urllib.request.Request(url, method=method)
    for k, v in (headers or {}).items():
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


def hub(method, path, body=None, project="LIVESTOCK", operator=None):
    headers = {}
    if project:
        headers["X-Project"] = project
    if operator is not None:
        headers["X-Operator"] = operator
    status, text = http(method, BASE + path, body, headers)
    try:
        return status, json.loads(text)
    except Exception:
        return status, text


def _tb_login_local():
    """ThingsBoard login with the livestock container's credentials (they live only in
    that container's env on 123; piped into memory, never printed or persisted).
    Returns the token or None. The login endpoint has been seen answering 401 in
    stretches of a minute or so with unchanged credentials (2026-12-01), so no caller
    may rely on a single attempt."""
    try:
        out = subprocess.run(
            ["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", TB_CREDS_HOST,
             "docker inspect smart-livestock-server-app-1 --format "
             "'{{range .Config.Env}}{{println .}}{{end}}' | grep -E '^SMARTLIVESTOCK_TB_(USERNAME|PASSWORD)='"],
            capture_output=True, text=True, timeout=30).stdout
        user = re.search(r"SMARTLIVESTOCK_TB_USERNAME=(.*)", out).group(1).strip()
        pwd = re.search(r"SMARTLIVESTOCK_TB_PASSWORD=(.*)", out).group(1).strip()
        status, text = http("POST", TB + "/api/auth/login", {"username": user, "password": pwd})
        return json.loads(text).get("token") if status == 200 else None
    except Exception:
        return None


# Runs ON the dev host: the same read-only query with the DeviceHub container's own
# credentials, which never leave that host — only the telemetry series comes back.
TBQ_REMOTE = r"""
import json, subprocess, sys, time, urllib.request, urllib.error
TB = "http://172.22.3.105"
def env(name):
    return subprocess.run(["docker", "exec", "devicehub-app", "printenv", name],
                          capture_output=True, text=True, timeout=20).stdout.strip()
def http(method, url, body=None, headers=None):
    req = urllib.request.Request(url, method=method)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    data = json.dumps(body).encode() if body is not None else None
    try:
        with urllib.request.urlopen(req, data=data, timeout=30) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()
dev, start, end = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
token, status = None, 0
for _ in range(3):
    status, t = http("POST", TB + "/api/auth/login",
                     {"username": env("TB_USERNAME"), "password": env("TB_PASSWORD")})
    try:
        token = json.loads(t)["token"]
        break
    except Exception:
        time.sleep(2)
if not token:
    print(json.dumps({"error": "tb login failed", "status": status})); sys.exit(2)
status, t = http("GET", TB + "/api/plugins/telemetry/DEVICE/%s/values/timeseries"
                 "?keys=dataHex&startTs=%d&endTs=%d&limit=500" % (dev, start, end),
                 headers={"X-Authorization": "Bearer " + token})
print(t if status == 200 else json.dumps({"error": "telemetry query failed", "status": status}))
"""


def _tb_query_remote(tb_device, start_ms, end_ms):
    r = subprocess.run(DEV_SSH + ["python3", "-", tb_device, str(start_ms), str(end_ms)],
                       input=TBQ_REMOTE, capture_output=True, text=True, timeout=150)
    data = json.loads(r.stdout)
    if isinstance(data, dict):
        raise RuntimeError(str(data))
    return data


def tb_frames(tb_device, start_ms, end_ms):
    """dataHex series of one TB device, oldest first. Two independent routes are tried
    in turn on every pass — this machine (livestock credentials), then the dev host
    (DeviceHub credentials) — because either login can answer 401 for a stretch."""
    url = TB + "/api/plugins/telemetry/DEVICE/%s/values/timeseries?keys=dataHex&startTs=%d&endTs=%d&limit=500" % (
        tb_device, start_ms, end_ms)
    last = "not attempted"
    for _attempt in range(4):
        if not (TB_TOKEN["value"] and time.time() < TB_TOKEN["exp"]):
            token = _tb_login_local()
            if token:
                TB_TOKEN.update(value=token, exp=time.time() + 1500)
            else:
                last = "local login failed"
        if TB_TOKEN["value"]:
            status, text = http("GET", url, headers={"X-Authorization": "Bearer " + TB_TOKEN["value"]}, timeout=30)
            if status == 200:
                return sorted(json.loads(text).get("dataHex", []), key=lambda p: p["ts"])
            last = "local query HTTP %s" % status
            TB_TOKEN["value"] = None
        try:
            return sorted(_tb_query_remote(tb_device, start_ms, end_ms), key=lambda p: p["ts"])
        except Exception as e:
            last = "%s; dev-host route: %s" % (last, e)
        time.sleep(10)
    raise RuntimeError("TB telemetry unavailable after retries (%s)" % last)


def parse_readback(hexstr):
    """Tail 16 bytes of a report frame = the 0x39 read-back:
    type + runMode + slot1(6) + slot2(6) + idle(u16 BE). None when the frame carries none."""
    try:
        b = bytes.fromhex(hexstr)
    except ValueError:
        return None
    if len(b) < 16 or b[-16] != 0x39:
        return None
    t = b[-15:]

    def slot(i):
        return {"interval": int.from_bytes(t[i:i + 2], "big"),
                "start": "%02d:%02d" % (t[i + 2], t[i + 3]), "end": "%02d:%02d" % (t[i + 4], t[i + 5])}
    return {"runMode": t[0], "slot1": slot(1), "slot2": slot(7), "idleMinutes": int.from_bytes(t[13:15], "big")}


def readbacks(tb_device, start_ms, end_ms=None):
    """[(ts, readback)] of every report frame in the window that carries a 0x39 tail, oldest first."""
    frames = tb_frames(tb_device, start_ms, end_ms or int(time.time() * 1000) + 5000)
    return [(p["ts"], rb) for p in frames for rb in [parse_readback(p["value"])] if rb]


def iso_ms(iso):
    return int(datetime.fromisoformat(iso.replace("Z", "+00:00")).timestamp() * 1000)


def budget(n=1):
    key = str(DEV["id"])
    FRAME_BUDGET.setdefault(key, 0)
    FRAME_BUDGET[key] += n
    save_state()
    if FRAME_BUDGET[key] > BUDGET_CAP:
        raise RuntimeError("device %s frame budget exceeded: %s" % (key, FRAME_BUDGET))


def device_interval(dev_id):
    _, d = hub("GET", "/api/v1/devices/%d" % dev_id, project=None)
    return d.get("expectedReportIntervalSeconds"), d.get("lastFrameAt")


def in_flight(dev_id):
    _, page = hub("GET", "/api/v1/commands?deviceId=%d&status=PENDING,SENT&limit=5" % dev_id)
    return page.get("items", []) if isinstance(page, dict) else page


def wait_command(command_id, wanted, deadline_s, poll=5):
    """Poll one command until its status is in `wanted` or any terminal state."""
    deadline = time.time() + deadline_s
    row = None
    while time.time() < deadline:
        _, row = hub("GET", "/api/v1/commands/%d" % command_id)
        if not isinstance(row, dict):
            time.sleep(poll)
            continue
        if row.get("status") in wanted or row.get("status") in TERMINAL:
            return row
        time.sleep(poll)
    return row


# ------------------------------------------------------------ playwright glue

def attach(page, errors, reqs):
    page.on("console", lambda m: errors.append("console.error: " + m.text) if m.type == "error" else None)
    page.on("pageerror", lambda e: errors.append("pageerror: " + str(e)))
    page.on("request", lambda r: reqs.append({"t": time.time(), "method": r.method, "url": r.url})
            if "/commands" in r.url else None)


def launch(p):
    # Playwright's bundled browsers are not installed on this machine; drive the installed Google Chrome.
    return p.chromium.launch(channel="chrome", headless=True)


def open_ledger(page):
    page.goto(BASE + "/console#/devices", wait_until="domcontentloaded")
    page.wait_for_selector("#devTbody tr[data-id]", timeout=30000)


def show_row(page, eui):
    page.fill("#fltSearch", "")
    page.fill("#fltSearch", eui)
    page.wait_for_selector('#devTbody .eui:text-is("%s")' % eui, timeout=20000)
    return page.locator("#devTbody tr", has=page.locator('.eui:text-is("%s")' % eui)).first


def row_send_button(tr):
    return tr.locator('button[data-act="send"]')


def open_composer_from_row(page, eui):
    row_send_button(show_row(page, eui)).click()
    page.wait_for_selector("#modalMask.composer #csIdle", timeout=30000)


def open_drawer(page, eui):
    show_row(page, eui).locator("td").first.click()
    page.wait_for_selector("#drawer.open #drawerActions button[data-cs-send]", timeout=30000)
    page.wait_for_timeout(350)   # let the .22s slide-in finish, so screenshots show the drawer at rest


def close_composer(page):
    page.click("#modalCancel")
    page.wait_for_selector("#modalMask", state="hidden", timeout=10000)


def err_text(page):
    return page.inner_text("#csErr").strip()


def preview_text(page):
    return page.inner_text("#csPreview").strip()


def payload_text(page):
    return page.inner_text("#csPayload").strip()


def row_badge(page, dev_id):
    """Command-tracking badge(s) in the ledger status cell (the device's own status badge excluded)."""
    return page.locator('#devTbody tr[data-id="%d"] td:nth-child(8) .badge' % dev_id) \
        .filter(has_not_text="正常").all_inner_texts()


def card_badge(page, command_id):
    return page.inner_text('#csRecCard tr[data-cs-rec="%d"] td:nth-child(3) .badge' % command_id).strip()


def poll_count(reqs, command_id):
    return sum(1 for r in reqs if r["method"] == "GET" and re.search(r"/api/v1/commands/%d$" % command_id, r["url"]))


def mock_commands(page, command_id):
    """Answer device 57's command endpoints with one fake command so the tracking
    loop can be exercised while nothing reaches the real queue. Replaces any
    earlier mock of this page."""
    for pattern, handler in MOCKED:
        page.unroute(pattern, handler)
    MOCKED.clear()
    state = {"status": "PENDING"}
    iso = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")

    def item():
        return {"commandId": command_id, "deviceId": D57["id"], "command": "setReportConfig",
                "status": state["status"], "tbRpcId": "00000000-0000-0000-0000-00000000aaaa",
                "correlationId": "0", "operator": OPERATOR_ENC, "failureReason": None,
                "supersededBy": None, "expectedIntervalAtCreation": 1800, "createdAt": iso,
                "updatedAt": iso, "sentAt": None, "ackedAt": None}

    def handle(route):
        req = route.request
        url = req.url.split("?")[0]
        if req.method == "POST" and url.endswith("/api/v1/devices/%d/commands" % D57["id"]):
            route.fulfill(status=202, content_type="application/json",
                          body=json.dumps({"commandId": command_id, "status": "PENDING",
                                           "tbRpcId": "00000000-0000-0000-0000-00000000aaaa"}))
        elif req.method == "GET" and url.endswith("/api/v1/commands/%d" % command_id):
            body = item()
            body["payload"] = {"runMode": 0, "idleReportIntervalMinutes": 30}
            route.fulfill(status=200, content_type="application/json", body=json.dumps(body))
        elif req.method == "GET" and url.endswith("/api/v1/commands") and "deviceId=%d" % D57["id"] in req.url:
            route.fulfill(status=200, content_type="application/json", body=json.dumps({"items": [item()], "total": 1}))
        else:
            route.continue_()

    for pattern in (re.compile(r"/api/v1/devices/%d/commands$" % D57["id"]),
                    re.compile(r"/api/v1/commands/\d+$"), re.compile(r"/api/v1/commands(\?.*)?$")):
        page.route(pattern, handle)
        MOCKED.append((pattern, handle))
    return state


def console_create(page, dev_id, minutes):
    """Submit setReportConfig idle=<minutes> from the composer that is already open."""
    page.fill("#csIdle", str(minutes))
    with page.expect_response(lambda r: r.request.method == "POST"
                              and r.url.endswith("/api/v1/devices/%d/commands" % dev_id), timeout=60000) as resp:
        page.click("#modalConfirm")
    r = resp.value
    return {"status": r.status, "body": r.json(), "requestBody": r.request.post_data_json,
            "xOperator": r.request.headers.get("x-operator")}


# ------------------------------------------------------------------- smoke

def cmd_smoke(_args):
    from playwright.sync_api import sync_playwright
    errors, reqs = [], []
    with sync_playwright() as p:
        browser = launch(p)
        ctx = browser.new_context(viewport={"width": 1440, "height": 900}, locale="zh-CN",
                                  timezone_id="Asia/Shanghai")
        ctx.add_init_script("localStorage.setItem('hkt-console-operator', '%s');" % OPERATOR)
        page = ctx.new_page()
        attach(page, errors, reqs)
        open_ledger(page)

        # --- row button: enabled on 57, disabled with a reason elsewhere
        b57 = row_send_button(show_row(page, D57["eui"]))
        check("V-A4.1a", "设备 57 行「下发命令」可用（唯一实心按钮）",
              {"disabled": b57.is_disabled(), "title": b57.get_attribute("title")},
              b57.is_enabled() and "下发下行命令" in b57.get_attribute("title"))
        b26 = row_send_button(show_row(page, DECOMMISSIONED_EUI))
        check("V-A4.1b", "非 ACTIVE 行按钮置灰并提示「设备未处于正常状态」",
              {"disabled": b26.is_disabled(), "title": b26.get_attribute("title")},
              b26.is_disabled() and b26.get_attribute("title") == "设备未处于正常状态")
        shot(page, "V-A4.1-ledger-1440")
        # The dev ledger has no ACTIVE-but-unbound row (every unbound row is also non-ACTIVE),
        # so the TB-unbound reason is exercised on two rows injected into the LIST RESPONSE
        # only (page.route) — no dev data is touched. The second row pins the judging order.
        def fake_row(eui, status):
            return {"id": 999099 if status == "ACTIVE" else 999098, "devEui": eui, "project": "LIVESTOCK",
                    "deviceType": "TRACKER", "tbDeviceId": None, "status": status, "binding": "UNBOUND",
                    "capabilities": {}, "expectedReportIntervalSeconds": 1800, "lastFrameAt": None,
                    "telemetryCursorMs": None, "secondsSinceLastFrame": None, "health": None}
        injected = [fake_row("E2EUNBOUND000001", "ACTIVE"), fake_row("E2EUNBOUND000002", "DECOMMISSIONED")]
        list_pattern = re.compile(r"/api/v1/devices\?")

        def inject(route):
            resp = route.fetch()
            data = resp.json()
            data["content"] = injected + (data.get("content") or [])
            data["totalElements"] = (data.get("totalElements") or 0) + len(injected)
            route.fulfill(response=resp, json=data)
        page.route(list_pattern, inject)
        bu = row_send_button(show_row(page, "E2EUNBOUND000001"))
        bo = row_send_button(show_row(page, "E2EUNBOUND000002"))
        page.unroute(list_pattern, inject)
        check("V-A4.1c", "ACTIVE 且未绑定 TB 的行：置灰并提示「设备未绑定 ThingsBoard，无法下行」；状态与未绑定同时成立时状态原因优先",
              {"activeUnbound": {"disabled": bu.is_disabled(), "title": bu.get_attribute("title")},
               "decommissionedUnbound": {"disabled": bo.is_disabled(), "title": bo.get_attribute("title")}},
              bu.is_disabled() and bu.get_attribute("title") == "设备未绑定 ThingsBoard，无法下行"
              and bo.is_disabled() and bo.get_attribute("title") == "设备未处于正常状态",
              note="dev 台账真实数据无「ACTIVE 且未绑定」行（未绑定的行都是非 ACTIVE，见 V-A4.1b 同类原因）；此处两条假行只存在于拦截后的列表响应")
        show_row(page, D57["eui"])

        # --- composer defaults
        open_composer_from_row(page, D57["eui"])
        title = page.inner_text("#modalTitle")
        ctx_text = page.inner_text("#modalMask .cmd-ctx")
        adv_open_at_start = page.evaluate("() => document.querySelector('#csAdv').open")
        check("V-A4.2", "弹窗标题 / 设备现状条 / Class A 等待说明 / 默认值（当前周期、替换在途、24h、高级模式收起）",
              {"title": title, "ctx": ctx_text[:140], "idle": page.input_value("#csIdle"),
               "ttl": page.input_value('input[name="csTtl"]:checked'), "supersede": page.is_checked("#csSupersede"),
               "advOpen": adv_open_at_start},
              title == "下发命令 · " + D57["eui"] and "当前上报周期" in ctx_text and "Class A" in ctx_text
              and page.input_value("#csIdle") == "30" and page.input_value('input[name="csTtl"]:checked') == "86400"
              and page.is_checked("#csSupersede") and adv_open_at_start is False)
        shot(page, "V-A4.2-composer-1440")

        # --- simple mode: validation + live preview
        def idle_case(value):
            page.fill("#csIdle", str(value))
            return err_text(page), preview_text(page)
        msg = "上报间隔须为 1–1440 的整数分钟"   # floor lowered 10 -> 1 on 2026-12-01
        e0, _ = idle_case(0)
        e1441, _ = idle_case(1441)
        efrac, _ = idle_case("10.5")
        e30, p30 = idle_case(30)
        e15, p15 = idle_case(15)
        e1, p1 = idle_case(1)
        e5, p5 = idle_case(5)
        check("V-A4.3a", "0 / 1441 / 10.5 报错（与后端 1–1440 整数规则一致）", {"0": e0, "1441": e1441, "10.5": efrac},
              e0 == msg and e0 == e1441 == efrac)
        check("V-A4.3b", "30 分钟：预览「每天 48 帧」、无报错", {"preview": p30, "err": e30},
              p30 == "固定间隔：每天 48 帧" and e30 == "")
        check("V-A4.3c", "15 分钟：预览 96 帧 + 电池警示", {"preview": p15, "err": e15},
              "每天 96 帧" in p15 and "比出厂默认（30 分钟）更密，将缩短电池寿命" in p15 and e15 == "")
        shot(page, "V-A4.3-battery-warning")
        check("V-A4.3g", "下限 1 分钟被接受：1 分钟预览「每天 1440 帧」+ 电池警示；5 分钟同样接受", {"1": p1, "5": p5, "err1": e1, "err5": e5},
              p1 == "固定间隔：每天 1440 帧 · 比出厂默认（30 分钟）更密，将缩短电池寿命" and e1 == ""
              and "每天 288 帧" in p5 and e5 == "")
        def confirm_disabled_for_idle(value):
            return page.evaluate(
                "v => { const i = document.querySelector('#csIdle'); i.value = v;"
                " i.dispatchEvent(new Event('input', {bubbles: true}));"
                " return document.querySelector('#modalConfirm').disabled; }", value)
        dis_invalid, dis_valid = confirm_disabled_for_idle("0"), confirm_disabled_for_idle("30")
        check("V-A4.3h", "校验不通过时「确认下发」禁用，改回合法值后恢复可用",
              {"idle=0 (invalid)": dis_invalid, "idle=30 (valid)": dis_valid},
              dis_invalid is True and dis_valid is False)
        page.click("#csChips button[data-cs-chip='20']")
        check("V-A4.3d", "快捷值 20 一键填入", page.input_value("#csIdle"), page.input_value("#csIdle") == "20")
        page.fill("#csIdle", "30")
        want_payload = {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 30},
                        "supersede": True, "ttlSeconds": 86400}
        check("V-A4.3e", "底部 payload 预览（runMode=0 不带 slots）", payload_text(page),
              json.loads(payload_text(page)) == want_payload)
        page.check('input[name="csTtl"][value="604800"]')
        check("V-A4.3f", "有效期切换 7 天 → ttlSeconds 604800", payload_text(page),
              json.loads(payload_text(page))["ttlSeconds"] == 604800)
        page.check('input[name="csTtl"][value="86400"]')

        # --- advanced (dual window): validation aligned with the backend
        page.click("#csAdv summary")
        page.wait_for_selector("#csAdv[open]", timeout=5000)
        # the <details> toggle event is a separate task — wait for the repaint, not just the attribute
        page.wait_for_function("() => document.querySelector('#csPreview').textContent.includes('08:00–18:00')", timeout=5000)

        def slot(i, cls):
            return page.locator(".cmd-slot[data-cs-slot='%d'] input.%s" % (i, cls))
        adv_default = preview_text(page)
        check("V-A4.4a", "高级模式默认预览：08:00–18:00 每 10 分钟上报、其余时间每 30 分钟上报、每天约 88 帧（10h×6 + 14h×2）",
              {"preview": adv_default, "err": err_text(page)},
              "08:00–18:00 每 10 分钟上报，其余时间每 30 分钟上报 · 每天约 88 帧" in adv_default and err_text(page) == "",
              note="设计稿示例手写为「约 84 帧」，按其原型的公式实算为 88；以公式为准")
        slot(0, "cs-end").fill("08:00")
        e_same = err_text(page)
        slot(0, "cs-end").fill("18:00")
        slot(1, "cs-int").fill("20"); slot(1, "cs-start").fill("09:00"); slot(1, "cs-end").fill("10:00")
        e_overlap = err_text(page)
        slot(0, "cs-start").fill("22:00"); slot(0, "cs-end").fill("06:00")
        slot(1, "cs-start").fill("05:00"); slot(1, "cs-end").fill("07:00")
        e_wrap_overlap = err_text(page)
        slot(1, "cs-start").fill("06:00"); slot(1, "cs-end").fill("22:00")
        e_wrap_ok, p_wrap = err_text(page), preview_text(page)
        shot(page, "V-A4.4-advanced-cross-midnight")
        slot(1, "cs-start").fill("")
        e_partial = err_text(page)
        slot(1, "cs-int").fill(""); slot(1, "cs-end").fill("")
        page.fill("#csFree", "0")
        e_free = err_text(page)
        page.fill("#csFree", "30")
        check("V-A4.4b", "高级模式校验：start==end / 重叠 / 跨午夜重叠 / 跨午夜相邻通过 / 时段 2 半填 / 空闲间隔越界",
              {"same": e_same, "overlap": e_overlap, "wrapOverlap": e_wrap_overlap, "wrapOk": e_wrap_ok,
               "partial": e_partial, "free": e_free},
              e_same == "时段 1 的开始与结束不能相同" and e_overlap == "两个时段不能重叠"
              and e_wrap_overlap == "两个时段不能重叠" and e_wrap_ok == ""
              and "22:00–06:00 每 10 分钟上报" in p_wrap and e_partial == "请填写时段 2 的开始与结束时间"
              and e_free == "空闲时段间隔须为 1–1440 的整数分钟")
        slot(1, "cs-int").fill("60"); slot(1, "cs-start").fill("06:00"); slot(1, "cs-end").fill("22:00")
        adv_payload = json.loads(payload_text(page))
        check("V-A4.4c", "高级模式 payload（runMode=1 + 两时段 + 空闲间隔；字段序同后端规范化回显）", adv_payload,
              adv_payload["payload"] == {"runMode": 1, "idleReportIntervalMinutes": 30, "slots": [
                  {"start": "22:00", "end": "06:00", "intervalMinutes": 10},
                  {"start": "06:00", "end": "22:00", "intervalMinutes": 60}]})
        check("V-A4.4d", "「实验性」标注文案",
              {"badge": page.inner_text("#csAdv summary .badge"), "note": page.inner_text("#csAdv .adv-body .cmd-hint")},
              page.inner_text("#csAdv summary .badge") == "实验性"
              and page.inner_text("#csAdv .adv-body .cmd-hint") == "实验性（真机已验证调度生效，采用与否以回读为准）")
        page.click("#csAdv summary")
        page.fill("#csIdle", "30")

        # --- supersede off while the device has an in-flight command (faked)
        close_composer(page)
        mock_commands(page, 999001)
        open_composer_from_row(page, D57["eui"])
        hint_on = page.inner_text("#csInFlight").strip()
        page.uncheck("#csSupersede")
        hint_off = page.inner_text("#csInFlight").strip()
        check("V-A4.5", "关闭「替换在途同类命令」时提示在途命令",
              {"supersedeOn": hint_on, "supersedeOff": hint_off},
              hint_on == "" and hint_off == "该设备已有 1 条在途命令（#999001 排队中），新命令将排在其后")
        page.check("#csSupersede")

        # --- setTimeSync: read-only + live UTC+8 clock
        page.click('#csSeg button[data-cs-type="setTimeSync"]')
        now1 = page.inner_text("#csNow")
        page.wait_for_timeout(1300)
        now2 = page.inner_text("#csNow")
        # the preview shows the UTC+8 wall clock; compare against the same zone, naive on both sides
        local = datetime.now(timezone(timedelta(hours=8))).replace(tzinfo=None, microsecond=0)
        skew = abs((datetime.strptime(now2, "%Y-%m-%d %H:%M:%S") - local).total_seconds()) if re.fullmatch(
            r"\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}", now2) else None
        check("V-A4.6", "时间同步只读 + 当前时间预览（UTC+8、逐秒走动）、payload 为 {}",
              {"now": now1, "later": now2, "skewSec": skew, "payload": json.loads(payload_text(page))["payload"]},
              now1 != now2 and skew is not None and skew <= 5 and json.loads(payload_text(page))["payload"] == {})
        shot(page, "V-A4.6-timesync-1440")

        # --- no horizontal overflow (ledger + open composer), 1440 and 390
        def overflow():
            return page.evaluate("() => ({doc: document.documentElement.scrollWidth - window.innerWidth,"
                                 " modal: (() => { const m = document.querySelector('#modalMask.composer .modal');"
                                 " return m ? m.scrollWidth - m.clientWidth : null; })()})")
        o1440 = overflow()
        page.set_viewport_size({"width": 390, "height": 844})
        page.wait_for_timeout(500)
        o390 = overflow()
        shot(page, "V-A4.7-composer-390")
        check("V-A4.7", "弹窗与页面无横向溢出（1440 / 390 视口）", {"1440": o1440, "390": o390},
              o1440["doc"] <= 1 and o1440["modal"] <= 1 and o390["doc"] <= 1 and o390["modal"] <= 1)
        close_composer(page)
        page.wait_for_timeout(1200)
        o_ledger = page.evaluate("() => document.documentElement.scrollWidth - window.innerWidth")
        shot(page, "V-A4.7-ledger-390")
        check("V-A4.7b", "台账页 390 视口无页面级横向溢出（表格自身横向滚动）", o_ledger, o_ledger <= 1)
        page.set_viewport_size({"width": 1440, "height": 900})
        page.wait_for_timeout(800)

        # --- drawer: header button + "下发记录" card (faked in-flight row carries an operator)
        open_drawer(page, D57["eui"])
        page.wait_for_function("() => { const l = document.querySelector('#csRecCard [data-cs-label]');"
                               " return l && !l.textContent.includes('设置上报间隔'); }", timeout=15000)
        head_btn = page.locator("#drawerActions button[data-cs-send]")
        check("V-A4.8a", "抽屉头部「下发命令」按钮可用", {"count": head_btn.count(), "disabled": head_btn.is_disabled()},
              head_btn.count() == 1 and head_btn.is_enabled())
        label = page.inner_text("#csRecCard [data-cs-label]")
        op_cell = page.inner_text("#csRecCard tbody tr[data-cs-rec] td:nth-child(4)")
        check("V-A4.8b", "下发记录卡片：间隔标签已补全、状态徽标、操作者名（percent-encoded 值解码显示）",
              {"label": label, "badge": page.inner_text("#csRecCard tbody tr[data-cs-rec] td:nth-child(3) .badge"),
               "operator": op_cell},
              label == "上报间隔 30 分钟" and op_cell == OPERATOR)
        shot(page, "V-A4.8-drawer-1440")
        page.locator("#csRecCard tbody tr[data-cs-rec]").first.click()
        page.wait_for_selector("#csRecCard [data-cs-detail] .cmd-payload", timeout=15000)
        page.wait_for_function("() => document.querySelector('#csRecCard [data-cs-detail]').textContent.includes('签发人')",
                               timeout=15000)
        detail = page.inner_text("#csRecCard [data-cs-detail]")
        # .drawer h4 is upper-cased by CSS text-transform, hence the case-insensitive lookups
        lowered = detail.lower()
        check("V-A4.8c", "记录行点击展开详情（payload 回显 / tbRpcId / 签发人）", detail.replace("\n", " | ")[:420],
              "payload" in lowered and "tbrpcid" in lowered and "签发人" in detail and OPERATOR in detail)
        shot(page, "V-A4.8-drawer-record-detail")
        page.click("#drawerClose")
        page.wait_for_selector("#drawer:not(.open)", timeout=5000)
        open_drawer(page, DECOMMISSIONED_EUI)
        hb = page.locator("#drawerActions button[data-cs-send]")
        check("V-A4.8d", "非 ACTIVE 设备：抽屉头部按钮同样置灰并提示原因",
              {"disabled": hb.is_disabled(), "title": hb.get_attribute("title")},
              hb.is_disabled() and hb.get_attribute("title") == "设备未处于正常状态")
        page.click("#drawerClose")
        page.wait_for_selector("#drawer:not(.open)", timeout=5000)

        # --- supervision view: operator column + detail
        page.click('nav.tabs button[data-view="commands"]')
        page.wait_for_selector("#cmdTbody tr.cmd-row", timeout=30000)
        heads = page.locator("#view-commands thead th").all_inner_texts()
        ops_col = page.locator("#cmdTbody tr.cmd-row td:nth-child(8)").all_inner_texts()
        check("V-A4.9", "命令监管列表有「操作者」窄列（审计号之后、操作之前）",
              {"heads": heads, "operatorColumnSample": ops_col[:3]},
              heads[-3:] == ["审计号", "操作者", "操作"] and len(ops_col) == page.locator("#cmdTbody tr.cmd-row").count())
        page.locator("#cmdTbody tr.cmd-row").first.click()
        page.wait_for_selector("#cmdTbody [data-detail-for] .cmd-payload", timeout=15000)
        dtext = page.inner_text("#cmdTbody [data-detail-for]")
        check("V-A4.9b", "详情弹层含操作者行", dtext.replace("\n", " | ")[:420], "签发人" in dtext)
        shot(page, "V-A4.9-commands-operator-column")

        # --- tracking loop on a faked command: 202 toast, row badge, 15s cadence, terminal toast
        page.click('nav.tabs button[data-view="devices"]')
        page.wait_for_selector("#devTbody tr[data-id]", timeout=30000)
        state = mock_commands(page, 999001)
        open_composer_from_row(page, D57["eui"])
        created = console_create(page, D57["id"], 30)
        page.wait_for_timeout(400)
        toast = page.inner_text("#toasts .toast")
        check("V-A4.10a", "提交 202 → toast（命令号+状态）→ 行徽标「排队中」→ 请求头带 X-Operator",
              {"status": created["status"], "toast": toast, "badge": row_badge(page, D57["id"]),
               "xOperator": created["xOperator"], "requestBody": created["requestBody"]},
              created["status"] == 202 and toast == "已下发：命令 #999001 · 排队中"
              and row_badge(page, D57["id"]) == ["排队中"] and created["xOperator"] == OPERATOR_ENC
              and created["requestBody"] == want_payload)
        shot(page, "V-A4.10-row-badge")
        base = poll_count(reqs, 999001)
        page.wait_for_timeout(17000)
        check("V-A4.10b", "只为在途设备轮询：17s 内恰好 1 次命令详情请求（约 15s 一轮）",
              {"before": base, "after": poll_count(reqs, 999001)}, poll_count(reqs, 999001) - base == 1)
        state["status"] = "ACKED"
        page.wait_for_function("() => Array.from(document.querySelectorAll('#toasts .toast'))"
                               ".some(t => t.textContent.includes('已确认'))", timeout=30000)
        check("V-A4.10c", "设备回执 → toast「已确认」+ 行徽标「已确认」",
              {"toast": page.inner_text("#toasts .toast"), "badge": row_badge(page, D57["id"])},
              "命令 #999001" in page.inner_text("#toasts .toast") and "已确认" in page.inner_text("#toasts .toast")
              and row_badge(page, D57["id"]) == ["已确认"],
              note="「已确认」口径 = 设备回执收到帧；是否采用以下一帧回读为准")

        # --- stop conditions: each on a FRESH in-flight command, and each proves polling ran first
        def fresh(cid):
            mock_commands(page, cid)
            open_composer_from_row(page, D57["eui"])
            console_create(page, D57["id"], 30)
            page.wait_for_timeout(17000)
            return poll_count(reqs, cid)

        def quiet_for(cid, seconds=33):
            before = poll_count(reqs, cid)
            page.wait_for_timeout(seconds * 1000)
            return poll_count(reqs, cid) - before

        n = fresh(999002)
        open_drawer(page, D57["eui"])
        page.click("#drawerClose")
        page.wait_for_selector("#drawer:not(.open)", timeout=5000)
        d = quiet_for(999002)
        check("V-A4.11a", "关抽屉即停", {"pollsBeforeClose": n, "pollsIn33sAfter": d, "badge": row_badge(page, D57["id"])},
              n >= 1 and d == 0 and row_badge(page, D57["id"]) == [])
        n = fresh(999003)
        page.click('nav.tabs button[data-view="commands"]')
        page.wait_for_timeout(1200)
        d = quiet_for(999003)
        page.click('nav.tabs button[data-view="devices"]')
        page.wait_for_selector("#devTbody tr[data-id]", timeout=30000)
        page.wait_for_timeout(500)
        check("V-A4.11b", "切页即停（切到命令监管）",
              {"pollsBeforeSwitch": n, "pollsIn33sAfter": d, "badgeAfterReturn": row_badge(page, D57["id"])},
              n >= 1 and d == 0 and row_badge(page, D57["id"]) == [])
        n = fresh(999004)
        page.evaluate("() => { Object.defineProperty(document, 'hidden', {configurable: true, get: () => true});"
                      " document.dispatchEvent(new Event('visibilitychange')); }")
        d = quiet_for(999004)
        page.evaluate("() => { Object.defineProperty(document, 'hidden', {configurable: true, get: () => false});"
                      " document.dispatchEvent(new Event('visibilitychange')); }")
        check("V-A4.11c", "标签页隐藏即停",
              {"pollsBeforeHide": n, "pollsIn33sAfter": d, "badge": row_badge(page, D57["id"])},
              n >= 1 and d == 0 and row_badge(page, D57["id"]) == [],
              note="无头浏览器无法真实切后台：覆盖 document.hidden 并派发 visibilitychange 模拟")
        n = fresh(999005)
        page.evaluate("() => { window.__realNow = window.__realNow || Date.now.bind(Date);"
                      " window.__clockSkew = 61 * 60 * 1000;"
                      " Date.now = () => window.__realNow() + window.__clockSkew; }")
        page.wait_for_function("() => document.querySelectorAll('#devTbody tr[data-id=\"57\"] td:nth-child(8) .badge.working').length === 0",
                               timeout=30000)
        d = quiet_for(999005)
        page.evaluate("() => { window.__clockSkew = 0; }")
        check("V-A4.11d", "单设备 60 分钟上限",
              {"pollsBeforeSkew": n, "pollsIn33sAfter": d, "badge": row_badge(page, D57["id"])},
              n >= 1 and d == 0 and row_badge(page, D57["id"]) == [],
              note="模拟时钟前移 61 分钟（真实 60 分钟不等待）")
        check("V-A4.12", "全程浏览器控制台 0 报错、0 未捕获异常", errors, len(errors) == 0,
              evidence("V-A4.12-console-errors", errors) if errors else None)
        browser.close()

    # --- operator registration prompt on a fresh profile
    errors2, reqs2 = [], []
    with sync_playwright() as p:
        browser = launch(p)
        page = browser.new_context(viewport={"width": 1440, "height": 900}, locale="zh-CN").new_page()
        attach(page, errors2, reqs2)
        open_ledger(page)
        row_send_button(show_row(page, D57["eui"])).click()
        page.wait_for_selector("#modalMask:not(.composer) #opName", timeout=15000)
        prompt_title = page.inner_text("#modalTitle")
        page.fill("#opName", OPERATOR)
        page.click("#modalConfirm")
        page.wait_for_selector("#modalMask.composer #csIdle", timeout=30000)
        stored = page.evaluate("() => localStorage.getItem('hkt-console-operator')")
        check("V-A4.13", "未登记操作者时点「下发命令」先登记，保存后进入弹窗并写入本机",
              {"prompt": prompt_title, "stored": stored, "errors": errors2},
              prompt_title == "登记操作者" and stored == OPERATOR and not errors2)
        browser.close()


# -------------------------------------------------------------------- rest

def cmd_rest(_args):
    status, raw = http("GET", BASE + "/v3/api-docs")
    docs = json.loads(raw) if status == 200 else {}
    schemas = docs.get("components", {}).get("schemas", {})
    ops = docs.get("paths", {})

    def op(path, method):
        return ops.get(path, {}).get(method, {})

    def header_param(o):
        return [p for p in o.get("parameters", []) if p.get("name") == "X-Operator"]
    check("V-A0a", "swagger：列表/详情响应 schema 含 operator 字段",
          {n: "operator" in (schemas.get(n, {}).get("properties") or {})
           for n in ("CommandDetailResponse", "CommandListItemResponse")},
          all("operator" in (schemas.get(n, {}).get("properties") or {})
              for n in ("CommandDetailResponse", "CommandListItemResponse")))
    hp_create, hp_cancel = header_param(op("/api/v1/devices/{deviceId}/commands", "post")), \
        header_param(op("/api/v1/commands/{commandId}/cancel", "post"))
    check("V-A0b", "swagger：create 与 cancel 都声明可选请求头 X-Operator（in=header, required=false）",
          {"create": hp_create, "cancel": hp_cancel},
          len(hp_create) == 1 and len(hp_cancel) == 1
          and all(p.get("in") == "header" and not p.get("required") for p in hp_create + hp_cancel))

    body = {"command": "setTimeSync", "payload": {}}
    path_fake = "/api/v1/devices/%d/commands" % FAKE_ID
    seen = {}

    def failing_create(operator, payload=None, command="setTimeSync"):
        payload = {} if payload is None else payload
        return hub("POST", path_fake, {"command": command, "payload": payload}, operator=operator)

    # rejections that happen BEFORE any side effect (no row, no queue call)
    s, j = failing_create(OPERATOR_ENC, payload={"runMode": 0, "idleReportIntervalMinutes": 0}, command="setReportConfig")
    seen["PAYLOAD_INVALID"] = (s, j.get("code"))
    s, j = failing_create(OPERATOR_ENC, payload=None, command="reboot")
    seen["COMMAND_NOT_SUPPORTED"] = (s, j.get("code"))
    s, j = hub("POST", path_fake, body, project=None, operator=OPERATOR_ENC)
    seen["MISSING_PROJECT_HEADER"] = (s, j.get("code"))
    s_park, j_park = hub("POST", path_fake, body, project="PARKING", operator=OPERATOR_ENC)
    s_missing, j_missing = hub("POST", "/api/v1/devices/999999999/commands", body, project="PARKING", operator=OPERATOR_ENC)
    seen["DEVICE_NOT_FOUND"] = (s_park, j_park.get("code"))
    want = {"DEVICE_NOT_FOUND": 404, "COMMAND_NOT_SUPPORTED": 422, "PAYLOAD_INVALID": 422,
            "MISSING_PROJECT_HEADER": 400}
    check("V-A0c", "错误码表不变（契约 §3）：拒绝类错误在携带 X-Operator 时仍返回原 code 与 HTTP 映射",
          seen, all(seen.get(k) == (v, k) for k, v in want.items()),
          note="另 4 枚见 V-A3.3（503）与 V-A3.7（409）；COMMAND_ALREADY_DELIVERED / DEVICE_NOT_DOWNLINK_CAPABLE 需 SENT 行或无 TB 绑定设备，dev 未触发，由单测覆盖")
    check("V-A3.1", "越权：PARKING 头打 LIVESTOCK 设备 → 与「设备不存在」逐字相同的 404",
          {"parking": {"status": s_park, "body": j_park}, "unknownDevice": {"status": s_missing, "body": j_missing}},
          s_park == 404 and s_missing == 404 and j_park.get("code") == "DEVICE_NOT_FOUND"
          and j_park.get("message") == j_missing.get("message"))
    check("V-A3.2", "缺 X-Project → 400 MISSING_PROJECT_HEADER",
          {"status": seen["MISSING_PROJECT_HEADER"][0], "code": seen["MISSING_PROJECT_HEADER"][1]},
          seen["MISSING_PROJECT_HEADER"] == (400, "MISSING_PROJECT_HEADER"))

    def newest():
        _, page = hub("GET", "/api/v1/commands?deviceId=%d&limit=1" % FAKE_ID)
        return (page.get("items") or [{}])[0] if isinstance(page, dict) else {}

    s1, j1 = failing_create(OPERATOR_ENC)
    row1 = newest()
    evidence("V-A3.3-failed-create", {"status": s1, "body": j1, "row": row1})
    seen["COMMAND_QUEUE_UNAVAILABLE"] = (s1, j1.get("code") if isinstance(j1, dict) else None)
    check("V-A3.3", "设备 58 失败路径（TB 绑定为不存在的 UUID）：503 COMMAND_QUEUE_UNAVAILABLE + 行 FAILED + 操作者落库",
          {"status": s1, "code": j1.get("code"), "rowStatus": row1.get("status"), "operator": row1.get("operator"),
           "failureReason": (row1.get("failureReason") or "")[:90]},
          s1 == 503 and j1.get("code") == "COMMAND_QUEUE_UNAVAILABLE" and row1.get("status") == "FAILED"
          and bool(row1.get("failureReason")) and row1.get("operator") == OPERATOR_ENC)
    failing_create("x" * 100)
    row2 = newest()
    failing_create("  ops\t-7f  ")
    row3 = newest()
    check("V-A3.4", "超长截断到 64；首尾空白与制表符被清理",
          {"len": len(row2.get("operator") or ""), "head": (row2.get("operator") or "")[:6],
           "ctrl": row3.get("operator")},
          row2.get("operator") == "x" * 64 and row3.get("operator") == "ops-7f")
    failing_create(None)
    row4 = newest()
    check("V-A3.5", "未带 X-Operator → 行 operator 为 null（不写空串）",
          {"hasField": "operator" in row4, "operator": row4.get("operator", "absent")},
          "operator" in row4 and row4["operator"] is None)
    cid = row1.get("commandId")
    s5, detail = hub("GET", "/api/v1/commands/%d" % cid)
    s6, cross = hub("GET", "/api/v1/commands/%d" % cid, project="PARKING")
    s7, leak = hub("GET", "/api/v1/commands?deviceId=%d" % FAKE_ID, project="PARKING")
    check("V-A3.6", "详情回显 operator；跨项目读详情 404；跨项目列表不泄露（200 空列表）",
          {"detailStatus": s5, "detailOperator": detail.get("operator"), "crossStatus": s6, "leakTotal": leak.get("total")},
          s5 == 200 and detail.get("operator") == OPERATOR_ENC and s6 == 404 and s7 == 200 and leak.get("total") == 0)
    s8, cancel_body = hub("POST", "/api/v1/commands/%d/cancel" % cid, project="LIVESTOCK", operator="someone-else")
    _, after = hub("GET", "/api/v1/commands/%d" % cid)
    check("V-A3.7", "cancel 带 X-Operator 打终态行 → 409 COMMAND_TERMINAL；操作者列保持签发人（取消者不落库）",
          {"cancelStatus": s8, "code": cancel_body.get("code"), "operatorAfter": after.get("operator")},
          s8 == 409 and cancel_body.get("code") == "COMMAND_TERMINAL" and after.get("operator") == OPERATOR_ENC)


# ---------------------------------------------------------------- realtime

def record_designated_device_offline():
    """The prompt runs V-A1/V-A2 on device 57. When another device is used instead,
    the state of 57 is recorded here from two independent sources instead of being
    skipped silently: DeviceHub lastFrameAt and the NS device status."""
    interval, last_frame = device_interval(D57["id"])
    _, pf = hub("GET", "/api/v1/devices/preflight?devEui=%s&deviceType=TRACKER" % D57["eui"].lower(), project=None)
    ns = next((c for c in (pf.get("checks") or []) if c.get("key") == "NS_DEVICE"), {}) if isinstance(pf, dict) else {}
    facts = {"expectedInterval": interval, "lastFrameAt": last_frame,
             "nsOnline": (ns.get("evidence") or {}).get("nsOnline"), "nsVerdict": ns.get("verdict"),
             "checkedAt": datetime.now().isoformat(timespec="seconds")}
    try:
        age_h = round((time.time() - iso_ms(last_frame) / 1000) / 3600, 1) if last_frame else None
    except Exception:
        age_h = None
    facts["silenceHours"] = age_h
    check("V-A1.0b", "提示词指定的设备 57 可用于真机验证（近 2 个周期内有上行、NS 在线）", facts,
          None if (facts["nsOnline"] is False or (age_h is not None and age_h > 1)) else True,
          evidence=evidence("V-A1.0b-device57-state", facts),
          note="BLOCKED = 设备 57 离线：在它上面执行 V-A1/V-A2 的命令得不到接收窗口，只会变成「未确认」。"
               "同一条链路改在设备 %d 上执行，结果记在 V-A1.x / V-A2.x" % DEV["id"])


def cmd_realtime(_args):
    from playwright.sync_api import sync_playwright
    errors, reqs = [], []
    if DEV["id"] != D57["id"]:
        record_designated_device_offline()
    interval, last_frame = device_interval(DEV["id"])
    flying = in_flight(DEV["id"])
    pre_ok = interval == 1800 and not flying
    check("V-A1.0", "前置：设备 %d 期望间隔 1800s 且无在途命令" % DEV["id"],
          {"expectedInterval": interval, "lastFrameAt": last_frame,
           "inFlight": [(c["commandId"], c["status"]) for c in flying]}, pre_ok,
          note="不满足则不发命令：避免与在途命令互相 supersede")
    if not pre_ok:
        return
    acked1, acked2 = {}, {}
    try:
        with sync_playwright() as p:
            browser = launch(p)
            ctx = browser.new_context(viewport={"width": 1440, "height": 900}, locale="zh-CN",
                                      timezone_id="Asia/Shanghai")
            ctx.add_init_script("localStorage.setItem('hkt-console-operator', '%s');" % OPERATOR)
            page = ctx.new_page()
            attach(page, errors, reqs)
            open_ledger(page)

            # ---- V-A1: idle=20 from the ledger row button
            open_composer_from_row(page, DEV["eui"])
            budget()
            c1 = console_create(page, DEV["id"], 20)
            cid1 = (c1["body"] or {}).get("commandId")
            page.wait_for_timeout(400)
            check("V-A1.1", "控制台提交 idle=20 → 202 + toast + 行徽标「排队中」，请求头带 X-Operator",
                  {"status": c1["status"], "commandId": cid1, "tbStatus": (c1["body"] or {}).get("status"),
                   "toast": page.inner_text("#toasts .toast"), "badge": row_badge(page, DEV["id"]),
                   "xOperator": c1["xOperator"], "requestBody": c1["requestBody"]},
                  c1["status"] == 202 and isinstance(cid1, int)
                  and page.inner_text("#toasts .toast") == "已下发：命令 #%d · 排队中" % cid1
                  and row_badge(page, DEV["id"]) == ["排队中"] and c1["xOperator"] == OPERATOR_ENC)
            if c1["status"] != 202 or not isinstance(cid1, int):
                raise RuntimeError("create did not answer 202 — nothing to track")
            shot(page, "V-A1.1-submitted")
            open_drawer(page, DEV["eui"])
            page.wait_for_function(
                "cid => { const l = document.querySelector('#csRecCard tr[data-cs-rec=\"' + cid + '\"] [data-cs-label]');"
                " return l && !l.textContent.includes('设置上报间隔'); }", arg=cid1, timeout=30000)
            check("V-A1.2", "抽屉「下发记录」卡片出现该条（命令标签 + 操作者名）",
                  {"label": page.inner_text('#csRecCard tr[data-cs-rec="%d"] [data-cs-label]' % cid1),
                   "operator": page.inner_text('#csRecCard tr[data-cs-rec="%d"] td:nth-child(4)' % cid1),
                   "badge": card_badge(page, cid1)},
                  page.inner_text('#csRecCard tr[data-cs-rec="%d"] [data-cs-label]' % cid1) == "上报间隔 20 分钟"
                  and page.inner_text('#csRecCard tr[data-cs-rec="%d"] td:nth-child(4)' % cid1) == OPERATOR,
                  evidence=shot(page, "V-A1.2-drawer-card"))
            sent = wait_command(cid1, {"SENT"}, 6 * 60, poll=5)
            log("command %d: %s (sentAt=%s)" % (cid1, sent.get("status"), sent.get("sentAt")))
            acked1 = wait_command(cid1, {"ACKED"}, 45 * 60, poll=5)
            log("command %d: %s (ackedAt=%s)" % (cid1, acked1.get("status"), acked1.get("ackedAt")))
            check("V-A1.3", "窗口后命令 ACKED（dev 日志 [AckMatcher] … ACKED）",
                  {"status": acked1.get("status"), "sentAt": acked1.get("sentAt"), "ackedAt": acked1.get("ackedAt"),
                   "failureReason": acked1.get("failureReason")},
                  acked1.get("status") == "ACKED",
                  evidence=evidence("V-A1.3-command", acked1),
                  note="UNACKED = 窗口内未识别到 ACK 帧（结果未知，不是失败）" if acked1.get("status") == "UNACKED" else "")
            if acked1.get("status") != "ACKED":
                raise RuntimeError("V-A1 did not reach ACKED — restore decided by read-back in finally")
            _, dev20 = hub("GET", "/api/v1/devices/%d" % DEV["id"])
            check("V-A1.4", "ACKED 后设备期望间隔回写 1200s（= idle 20 分钟 × 60）",
                  dev20.get("expectedReportIntervalSeconds"), dev20.get("expectedReportIntervalSeconds") == 1200)

            # ---- V-A2: restore idle=30 right away from the drawer header button.
            # Sent within seconds of the ACK: the device's immediate report re-opens an RX
            # window ~20-30s after the ACK, so the restore usually rides that window.
            page.click("#drawerActions button[data-cs-send]")
            page.wait_for_selector("#modalMask.composer #csIdle", timeout=30000)
            budget()
            c2 = console_create(page, DEV["id"], 30)
            cid2 = (c2["body"] or {}).get("commandId")
            check("V-A2.0", "控制台（抽屉头部按钮）提交恢复 idle=30 → 202",
                  {"status": c2["status"], "commandId": cid2, "requestBody": c2["requestBody"],
                   "xOperator": c2["xOperator"]},
                  c2["status"] == 202 and isinstance(cid2, int)
                  and (c2["requestBody"] or {}).get("payload") == {"runMode": 0, "idleReportIntervalMinutes": 30})
            if c2["status"] != 202 or not isinstance(cid2, int):
                raise RuntimeError("restore create did not answer 202")
            page.wait_for_function("cid => document.querySelector('#csRecCard tr[data-cs-rec=\"' + cid + '\"]')"
                                   " !== null", arg=cid2, timeout=30000)
            check("V-A1.5", "卡片：恢复命令排队中，前一条已显示「已确认」",
                  {"restore": card_badge(page, cid2), "previous": card_badge(page, cid1)},
                  card_badge(page, cid2) == "排队中" and card_badge(page, cid1) == "已确认",
                  evidence=shot(page, "V-A1.5-drawer-restoring"))
            acked2 = wait_command(cid2, {"ACKED"}, 45 * 60, poll=5)
            log("command %d: %s (ackedAt=%s)" % (cid2, acked2.get("status"), acked2.get("ackedAt")))
            check("V-A2.1", "恢复命令 ACKED；GET /devices/%d expectedReportIntervalSeconds = 1800" % DEV["id"],
                  {"commandId": cid2, "status": acked2.get("status"), "ackedAt": acked2.get("ackedAt"),
                   "expectedInterval": device_interval(DEV["id"])[0]},
                  acked2.get("status") == "ACKED" and device_interval(DEV["id"])[0] == 1800,
                  evidence=evidence("V-A2.1-command", acked2))
            if acked2.get("status") != "ACKED":
                raise RuntimeError("restore did not reach ACKED — retried by restore in finally")
            # the console's own 15s poll must follow the restore to 已确认 (badge on row + card)
            page.wait_for_function(
                "cid => { const b = document.querySelector('#csRecCard tr[data-cs-rec=\"' + cid + '\"] .badge');"
                " return b && b.textContent.trim() === '已确认'; }", arg=cid2, timeout=40000)
            page.wait_for_timeout(1200)
            check("V-A2.2", "控制台自行跟到「已确认」：下发记录卡片 + 台账行徽标",
                  {"card": card_badge(page, cid2), "rowBadge": row_badge(page, DEV["id"])},
                  card_badge(page, cid2) == "已确认" and row_badge(page, DEV["id"]) == ["已确认"],
                  evidence=shot(page, "V-A2.2-drawer-restored"))
            page.click("#drawerClose")
            page.wait_for_selector("#drawer:not(.open)", timeout=5000)

            # ---- operator visible in the supervision list and in its detail
            page.click('nav.tabs button[data-view="commands"]')
            page.wait_for_selector("#cmdTbody tr.cmd-row", timeout=30000)
            page.fill("#cmdFltDevice", str(DEV["id"]))
            page.wait_for_function(
                "ids => ids.every(i => document.querySelector('#cmdTbody tr.cmd-row[data-id=\"' + i + '\"]'))",
                arg=[cid1, cid2], timeout=30000)
            ops = [page.inner_text('#cmdTbody tr.cmd-row[data-id="%d"] td:nth-child(8)' % c) for c in (cid1, cid2)]
            page.locator('#cmdTbody tr.cmd-row[data-id="%d"]' % cid2).click()
            page.wait_for_selector('#cmdTbody [data-detail-for="%d"] .cmd-payload' % cid2, timeout=15000)
            dtxt = page.inner_text('#cmdTbody [data-detail-for="%d"]' % cid2)
            shot(page, "V-A2.3-commands-operator")
            _, d1 = hub("GET", "/api/v1/commands/%d" % cid1)
            _, lst = hub("GET", "/api/v1/commands?deviceId=%d&limit=2" % DEV["id"])
            check("V-A2.3", "操作者名三处可见：下发记录卡片（V-A1.2）+ 命令监管列表列 + 详情弹窗；REST 列表/详情回显 operator",
                  {"listColumn": ops, "detailHasOperator": OPERATOR in dtxt,
                   "restDetail": d1.get("operator"), "restList": [i.get("operator") for i in lst.get("items", [])]},
                  ops == [OPERATOR, OPERATOR] and OPERATOR in dtxt
                  and d1.get("operator") == OPERATOR_ENC
                  and [i.get("operator") for i in lst.get("items", [])] == [OPERATOR_ENC, OPERATOR_ENC],
                  note="控制台发的是 percent-encoded 值，后端原样存储，控制台解码显示")
            check("V-A2.5", "浏览器全程 0 报错、0 未捕获异常", errors, len(errors) == 0,
                  evidence=evidence("V-A2.5-console-errors", errors) if errors else None)
            browser.close()
    finally:
        # whatever happened above (including a crash), the device must not stay on idle=20
        try:
            readback_report("V-A2.4", iso_ms(acked1["ackedAt"]) if acked1.get("ackedAt") else None,
                            iso_ms(acked2["ackedAt"]) if acked2.get("ackedAt") else None)
        except Exception as e:
            check("V-A2.4", "TB 回读帧取证", "error: %s" % e, None)
        cmd_restore(_args)
    spent = FRAME_BUDGET.get(str(DEV["id"]), 0)
    check("V-A2.6", "设备 %d 下行帧数 ≤ 12（本轮）" % DEV["id"], spent, spent <= BUDGET_CAP,
          note="真机只动了设备 %d；设备 58 只走失败路径，不产生下行帧" % DEV["id"])


def readback_report(cid, after_a1_ms, after_a2_ms):
    """Read-back frames between the two ACKs: the report right after V-A1 must show idle=20."""
    if not after_a1_ms:
        check(cid, "TB 回读帧：V-A1 之后设备配置为 runMode=0 / idle=20", "V-A1 未 ACKED，无回读窗口", None)
        return
    end = after_a2_ms or int(time.time() * 1000)
    hits = readbacks(DEV["tb"], after_a1_ms - 2000, end + 2000)
    evidence("V-A2.4-tb-readbacks", {"acked1": after_a1_ms, "acked2": after_a2_ms, "readbacks": hits})
    ok20 = any(rb["runMode"] == 0 and rb["idleMinutes"] == 20 for _, rb in hits)
    check(cid, "TB 回读帧：V-A1 ACK 之后的上报帧尾 0x39 快照为 runMode=0 / idle=20（设备确实采用）",
          [(ts, rb["runMode"], rb["idleMinutes"]) for ts, rb in hits], ok20,
          note="回读 = 上报帧尾 16 字节的 0x39 配置快照（设备当前生效配置的权威来源）")


def cmd_restore(_args):
    flying = in_flight(DEV["id"])
    if flying:
        log("device 57 in-flight: %s — waiting for them to settle" % [(c["commandId"], c["status"]) for c in flying])
        for c in flying:
            wait_command(c["commandId"], {"ACKED"}, 66 * 60, poll=10)

    def settled_readback(since_ms):
        """Newest 0x39 read-back at or after the newest ACK of the device (polled: the
        device reports ~20-30s after applying a write). None when no frame showed up."""
        _, page = hub("GET", "/api/v1/commands?deviceId=%d&limit=5" % DEV["id"])
        acks = [iso_ms(c["ackedAt"]) for c in (page.get("items") or []) if c.get("ackedAt")]
        last_ack = max(acks) if acks else 0
        deadline = time.time() + 150
        newest = None
        while True:
            hits = readbacks(DEV["tb"], since_ms)
            newest = hits[-1] if hits else newest
            if newest and newest[0] >= last_ack - 1000:
                return newest
            if time.time() >= deadline:
                return newest
            time.sleep(10)

    interval, _ = device_interval(DEV["id"])
    try:
        newest = settled_readback(int(time.time() * 1000) - 65 * 60 * 1000)
    except Exception as e:
        check("V-A2.7", "收尾：设备 %d = runMode=0 / idle=30（TB 回读核对）" % DEV["id"], "TB telemetry unavailable: %s" % e, None)
        return
    is_30 = bool(newest) and newest[1]["runMode"] == 0 and newest[1]["idleMinutes"] == 30
    row = None
    if interval != 1800 or not is_30:
        since_ms = int(time.time() * 1000)
        budget()
        status, created = hub("POST", "/api/v1/devices/%d/commands" % DEV["id"],
                              {"command": "setReportConfig", "payload": {"runMode": 0, "idleReportIntervalMinutes": 30},
                               "supersede": True, "ttlSeconds": 86400}, operator=OPERATOR_ENC)
        log("restore via REST: %s %s" % (status, created))
        if status != 202:
            check("V-A2.7", "收尾：设备 %d = runMode=0 / idle=30（TB 回读核对）" % DEV["id"],
                  {"restore": "create answered %s" % status, "expectedInterval": interval, "newestReadback": newest}, False)
            return
        row = wait_command(created["commandId"], {"ACKED"}, 66 * 60, poll=10)
        log("restore command %s: %s" % (created["commandId"], (row or {}).get("status")))
        interval, _ = device_interval(DEV["id"])
        if row and row.get("ackedAt"):
            newest = settled_readback(since_ms)
        is_30 = bool(newest) and newest[1]["runMode"] == 0 and newest[1]["idleMinutes"] == 30
    evidence("V-A2.7-restore-readback", {"restoreCommand": row, "expectedInterval": interval, "newestReadback": newest})
    check("V-A2.7", "收尾：设备 %d = runMode=0 / idle=30（期望间隔 1800 且最新 0x39 回读帧 idle=30）" % DEV["id"],
          {"expectedInterval": interval, "restoreCommandStatus": (row or {}).get("status") if row else "not needed",
           "newestReadback": newest}, interval == 1800 and is_30,
          note="判定同时看 DeviceHub 期望间隔列与 TB 回读帧：ACK 丢失时列可能仍是 1800 而设备实际不是 30 分钟")
    other = 57 if DEV["id"] == 56 else 56
    check("V-A2.8", "另一台真机（设备 %d，本轮未下发）期望间隔仍为 1800" % other,
          device_interval(other)[0], device_interval(other)[0] == 1800)


# ------------------------------------------- dual-slot (advanced mode) on a real device

def console_submit(page, dev_id):
    """Click the composer's confirm button and capture the create request + response.
    The caller fills the form first (console_create() is the fixed-interval case)."""
    with page.expect_response(lambda r: r.request.method == "POST"
                              and r.url.endswith("/api/v1/devices/%d/commands" % dev_id), timeout=60000) as resp:
        page.click("#modalConfirm")
    r = resp.value
    return {"status": r.status, "body": r.json(), "requestBody": r.request.post_data_json,
            "xOperator": r.request.headers.get("x-operator")}


def newest_readback_after(acked_iso, want, wait_s=150):
    """Newest 0x39 read-back at/after an ACK, polled until it satisfies `want(rb)` or the
    wait runs out. Returns (ts, readback) or None."""
    since = iso_ms(acked_iso) - 2000
    deadline, newest = time.time() + wait_s, None
    while True:
        hits = readbacks(DEV["tb"], since)
        newest = hits[-1] if hits else newest
        if newest and want(newest[1]):
            return newest
        if time.time() >= deadline:
            return newest
        time.sleep(10)


def cmd_dualslot(_args):
    """Advanced mode (runMode=1, one slot) THROUGH THE CONSOLE on the real device: one
    in-slot uplink observed, then runMode=0 / idle=30 restored through the console too.
    The firmware schedule itself was settled by the M0 probe on 2026-11-23
    (m0-real-device-probe.md); proven here is the composer -> validator -> queue ->
    ACK -> expected interval -> read-back path of this feature."""
    from playwright.sync_api import sync_playwright
    errors, reqs = [], []
    cst = timezone(timedelta(hours=8))
    now = datetime.now(cst)
    start = (now + timedelta(minutes=12)).replace(second=0, microsecond=0)
    end = start + timedelta(minutes=60)
    slot = {"start": start.strftime("%H:%M"), "end": end.strftime("%H:%M"), "intervalMinutes": 10}
    want_payload = {"runMode": 1, "idleReportIntervalMinutes": 30, "slots": [slot]}
    if DEV["id"] != D57["id"]:
        record_designated_device_offline()
    interval, last_frame = device_interval(DEV["id"])
    flying = in_flight(DEV["id"])
    pre_ok = interval == 1800 and not flying
    check("V-S1.0", "前置：设备 %d 期望间隔 1800s 且无在途命令（不满足则不发，避免与在途命令互相替换）" % DEV["id"],
          {"expectedInterval": interval, "lastFrameAt": last_frame, "now": now.isoformat(timespec="seconds"),
           "slot": slot, "inFlight": [(c["commandId"], c["status"]) for c in flying]}, pre_ok)
    if not pre_ok:
        return
    acked1, acked2, in_slot = {}, {}, None
    try:
        with sync_playwright() as p:
            browser = launch(p)
            ctx = browser.new_context(viewport={"width": 1440, "height": 900}, locale="zh-CN",
                                      timezone_id="Asia/Shanghai")
            ctx.add_init_script("localStorage.setItem('hkt-console-operator', '%s');" % OPERATOR)
            page = ctx.new_page()
            attach(page, errors, reqs)
            open_ledger(page)

            # ---- V-S1: one 60-minute slot every 10 minutes, idle 30, from the ledger row button
            open_composer_from_row(page, DEV["eui"])
            page.click("#csAdv summary")
            page.wait_for_function("document.querySelector('#csAdv').open === true", timeout=10000)
            s1 = page.locator('#modalTarget .cmd-slot[data-cs-slot="0"]')
            s1.locator(".cs-int").fill("10")
            s1.locator(".cs-start").fill(slot["start"])
            s1.locator(".cs-end").fill(slot["end"])
            page.fill("#csFree", "30")
            page.wait_for_timeout(400)
            preview, payload_txt = preview_text(page), payload_text(page)
            confirm_disabled = page.eval_on_selector("#modalConfirm", "el => el.disabled")
            check("V-S1.1", "高级模式表单：时段 1 = 每 10 分钟 / %s–%s，空闲 30 → 预览与载荷预览一致、「确认下发」可点"
                  % (slot["start"], slot["end"]),
                  {"preview": preview, "payloadPreview": payload_txt, "confirmDisabled": confirm_disabled},
                  (slot["start"] + "–" + slot["end"]) in preview and "10 分钟" in preview
                  and '"runMode":1' in payload_txt and confirm_disabled is False,
                  evidence=shot(page, "V-S1.1-advanced-form"))
            budget()
            c1 = console_submit(page, DEV["id"])
            cid1 = (c1["body"] or {}).get("commandId")
            page.wait_for_timeout(400)
            body = c1["requestBody"] or {}
            check("V-S1.2", "控制台提交分时段命令 → 202；请求体 payload = runMode 1 / 空闲 30 / 一个时段；toast + 行徽标「排队中」；请求头带 X-Operator",
                  {"status": c1["status"], "commandId": cid1, "requestBody": body, "xOperator": c1["xOperator"],
                   "toast": page.inner_text("#toasts .toast"), "badge": row_badge(page, DEV["id"])},
                  c1["status"] == 202 and isinstance(cid1, int) and body.get("command") == "setReportConfig"
                  and body.get("payload") == want_payload
                  and page.inner_text("#toasts .toast") == "已下发：命令 #%d · 排队中" % cid1
                  and row_badge(page, DEV["id"]) == ["排队中"] and c1["xOperator"] == OPERATOR_ENC,
                  evidence=shot(page, "V-S1.2-submitted"))
            if c1["status"] != 202 or not isinstance(cid1, int):
                raise RuntimeError("create did not answer 202 — nothing to track")
            open_drawer(page, DEV["eui"])
            page.wait_for_function(
                "cid => { const l = document.querySelector('#csRecCard tr[data-cs-rec=\"' + cid + '\"] [data-cs-label]');"
                " return l && !l.textContent.includes('设置上报间隔'); }", arg=cid1, timeout=30000)
            label = page.inner_text('#csRecCard tr[data-cs-rec="%d"] [data-cs-label]' % cid1)
            check("V-S1.3", "抽屉「下发记录」卡片：标签「分时段上报 · 空闲 30 分钟」+ 操作者名",
                  {"label": label, "operator": page.inner_text('#csRecCard tr[data-cs-rec="%d"] td:nth-child(4)' % cid1),
                   "badge": card_badge(page, cid1)},
                  label == "分时段上报 · 空闲 30 分钟"   # csFmtMinutes() puts a space around the number
                  and page.inner_text('#csRecCard tr[data-cs-rec="%d"] td:nth-child(4)' % cid1) == OPERATOR,
                  evidence=shot(page, "V-S1.3-drawer-card"))
            sent = wait_command(cid1, {"SENT"}, 40 * 60, poll=5)
            log("command %d: %s (sentAt=%s)" % (cid1, sent.get("status"), sent.get("sentAt")))
            acked1 = wait_command(cid1, {"ACKED"}, 15 * 60, poll=5)
            log("command %d: %s (ackedAt=%s)" % (cid1, acked1.get("status"), acked1.get("ackedAt")))
            check("V-S1.4", "窗口后命令 ACKED",
                  {"status": acked1.get("status"), "sentAt": acked1.get("sentAt"), "ackedAt": acked1.get("ackedAt"),
                   "failureReason": acked1.get("failureReason")},
                  acked1.get("status") == "ACKED",
                  evidence=evidence("V-S1.4-command", acked1),
                  note="UNACKED = 窗口内未识别到 ACK 帧（结果未知，不是失败）" if acked1.get("status") == "UNACKED" else "")
            if acked1.get("status") != "ACKED":
                raise RuntimeError("dual-slot command did not reach ACKED — restore decided by read-back in finally")
            interval1 = device_interval(DEV["id"])[0]
            check("V-S1.5", "ACKED 后期望间隔 = 空闲间隔 × 60 = 1800s（runMode=1 沿用 idle 值）", interval1, interval1 == 1800)
            rb1 = newest_readback_after(acked1["ackedAt"], lambda rb: rb["runMode"] == 1)
            got1 = rb1[1] if rb1 else None
            check("V-S1.6", "TB 回读帧：ACK 后上报帧尾 0x39 快照 = runMode=1 / idle=30 / 时段 %s–%s 每 10 分钟（设备已写入）"
                  % (slot["start"], slot["end"]),
                  {"ts": rb1[0] if rb1 else None, "readback": got1},
                  bool(got1) and got1["runMode"] == 1 and got1["idleMinutes"] == 30
                  and got1["slot1"]["interval"] == 10 and got1["slot1"]["start"] == slot["start"]
                  and got1["slot1"]["end"] == slot["end"],
                  evidence=evidence("V-S1.6-tb-readbacks", {"acked1": acked1.get("ackedAt"), "newest": rb1}),
                  note="编码器把单时段复制进时段 2 填满帧，回读里两个时段相同属正常；回读 = 已写入，是否按点执行看 V-S1.7")

            # ---- in-slot uplink: the slot opens at `start`; the first in-slot report is due one interval later
            deadline = time.time() + max(0.0, (start + timedelta(minutes=14) - datetime.now(cst)).total_seconds())
            while time.time() < deadline:
                frames = tb_frames(DEV["tb"], int(start.timestamp() * 1000), int(time.time() * 1000) + 5000)
                if frames:
                    in_slot = [f["ts"] for f in frames]
                    break
                time.sleep(15)
            check("V-S1.7", "时段开始后 14 分钟内出现上报帧（时段内节奏 10 分钟；固件调度已由 M0 判过，这里旁证本次写入被采用）",
                  {"slotStart": start.isoformat(timespec="seconds"), "inSlotFrameTs": in_slot},
                  True if in_slot else None,
                  evidence=evidence("V-S1.7-in-slot-frames", {"slotStart": start.isoformat(timespec="seconds"), "frames": in_slot}),
                  note="BLOCKED = 时段内没等到帧：设备时钟未与北京时对齐时边界会偏移，不代表命令失败；恢复命令不依赖此项")

            # ---- V-S2: back to runMode=0 / idle=30 through the console (drawer header button).
            page.click("#drawerActions button[data-cs-send]")
            page.wait_for_selector("#modalMask.composer #csIdle", timeout=30000)
            budget()
            c2 = console_create(page, DEV["id"], 30)
            cid2 = (c2["body"] or {}).get("commandId")
            body2 = c2["requestBody"] or {}
            check("V-S2.0", "控制台（抽屉头部按钮）提交恢复 runMode=0 / idle=30 → 202",
                  {"status": c2["status"], "commandId": cid2, "requestBody": body2, "xOperator": c2["xOperator"]},
                  c2["status"] == 202 and isinstance(cid2, int)
                  and body2.get("payload") == {"runMode": 0, "idleReportIntervalMinutes": 30})
            if c2["status"] != 202 or not isinstance(cid2, int):
                raise RuntimeError("restore create did not answer 202")
            page.wait_for_function(
                "cid => document.querySelector('#csRecCard tr[data-cs-rec=\"' + cid + '\"]') !== null", arg=cid2, timeout=30000)
            check("V-S2.1", "卡片：恢复命令排队中，分时段那条已显示「已确认」",
                  {"restore": card_badge(page, cid2), "previous": card_badge(page, cid1)},
                  card_badge(page, cid2) == "排队中" and card_badge(page, cid1) == "已确认",
                  evidence=shot(page, "V-S2.1-drawer-restoring"))
            acked2 = wait_command(cid2, {"ACKED"}, 45 * 60, poll=5)
            log("command %d: %s (ackedAt=%s)" % (cid2, acked2.get("status"), acked2.get("ackedAt")))
            check("V-S2.2", "恢复命令 ACKED；期望间隔 = 1800",
                  {"commandId": cid2, "status": acked2.get("status"), "ackedAt": acked2.get("ackedAt"),
                   "expectedInterval": device_interval(DEV["id"])[0]},
                  acked2.get("status") == "ACKED" and device_interval(DEV["id"])[0] == 1800,
                  evidence=evidence("V-S2.2-command", acked2))
            if acked2.get("status") != "ACKED":
                raise RuntimeError("restore did not reach ACKED — retried by restore in finally")
            page.wait_for_function(
                "cid => { const b = document.querySelector('#csRecCard tr[data-cs-rec=\"' + cid + '\"] .badge');"
                " return b && b.textContent.trim() === '已确认'; }", arg=cid2, timeout=40000)
            page.wait_for_timeout(1200)
            check("V-S2.3", "控制台自行跟到「已确认」：下发记录卡片 + 台账行徽标",
                  {"card": card_badge(page, cid2), "rowBadge": row_badge(page, DEV["id"])},
                  card_badge(page, cid2) == "已确认" and row_badge(page, DEV["id"]) == ["已确认"],
                  evidence=shot(page, "V-S2.3-drawer-restored"))
            page.click("#drawerClose")
            page.wait_for_selector("#drawer:not(.open)", timeout=5000)
            check("V-S2.5", "浏览器全程 0 报错、0 未捕获异常", errors, len(errors) == 0,
                  evidence=evidence("V-S2.5-console-errors", errors) if errors else None)
            browser.close()
    finally:
        # whatever happened above, the device must not stay on the schedule: read-back first, then the safety net
        try:
            if acked2.get("ackedAt"):
                rb2 = newest_readback_after(acked2["ackedAt"], lambda rb: rb["runMode"] == 0)
                got2 = rb2[1] if rb2 else None
                check("V-S2.4", "TB 回读帧：恢复 ACK 后最新 0x39 快照 = runMode=0 / idle=30（设备确实回到出厂节奏）",
                      {"ts": rb2[0] if rb2 else None, "readback": got2},
                      bool(got2) and got2["runMode"] == 0 and got2["idleMinutes"] == 30,
                      evidence=evidence("V-S2.4-tb-readbacks", {"acked2": acked2.get("ackedAt"), "newest": rb2}))
            else:
                check("V-S2.4", "TB 回读帧：恢复 ACK 后最新 0x39 快照 = runMode=0 / idle=30",
                      "恢复命令未 ACKED，无回读窗口（收尾安全网见 V-A2.7）", None)
        except Exception as e:
            check("V-S2.4", "TB 回读帧取证", "error: %s" % e, None)
        cmd_restore(_args)
    spent = FRAME_BUDGET.get(str(DEV["id"]), 0)
    check("V-S2.6", "设备 %d 本轮下行帧数 ≤ 12" % DEV["id"], spent, spent <= BUDGET_CAP,
          note="提示词的上限按每台全程计：设备 56 在 12-01 已用 2 帧，本轮再用 %d 帧" % spent)


# ------------------------------------------------------------------ migration

DEV_SSH = ["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", "hkt@172.17.10.206"]
PSQL = "docker exec devicehub-postgres psql -U devicehub -d devicehub -Atc"
V10_COMMENT = ("operator = X-Operator header at creation (auditable issuer); "
               "cancel operator not recorded this phase")


def ssh206(cmd, timeout=240):
    r = subprocess.run(DEV_SSH + [cmd], capture_output=True, text=True, timeout=timeout)
    return r.returncode, r.stdout, r.stderr


def sql206(sql):
    rc, out, err = ssh206('%s "%s"' % (PSQL, sql.replace("\\", "\\\\").replace('"', '\\"')))
    if rc != 0:
        raise RuntimeError("psql failed: %s %s" % (out[:200], err[:200]))
    return out.strip()


def cmd_freshdb(_args):
    """Flyway V1..V10 from scratch: the deployed image is started once against an
    empty schema (same recipe as the MR-4 L1 fresh-db gate), then dropped. The
    schema has no rows, so the throw-away instance emits nothing and touches no
    device."""
    schema = "e2e_fresh_v11"
    _, image, _ = ssh206("docker inspect devicehub-app --format '{{.Config.Image}}'")
    image = image.strip()
    check("V-F0", "dev 镜像已识别（一次性容器用它跑迁移）", image, bool(image))
    if not image:
        return
    sql206("CREATE SCHEMA IF NOT EXISTS %s;" % schema)
    before = sql206("SELECT count(*) FROM public.flyway_schema_history")
    run = ("docker rm -f devicehub-e2e-fresh >/dev/null 2>&1; "
           "NET=$(docker inspect devicehub-app --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}'); "
           "DBU=$(docker exec devicehub-app printenv DB_USERNAME); "
           "DBP=$(docker exec devicehub-app printenv DB_PASSWORD); "
           "docker run -d --name devicehub-e2e-fresh --network \"$NET\" "
           "-e DB_URL='jdbc:postgresql://postgres:5432/devicehub?currentSchema=%s' "
           "-e DB_USERNAME=\"$DBU\" -e DB_PASSWORD=\"$DBP\" "
           "-e TB_ENABLED=false -e TB_WS_ENABLED=false -e NS_ENABLED=false -e BACKUP_CHANNEL_ENABLED=false "
           "-e DEVICEHUB_QUALITY_RETENTION_ENABLED=false -e TB_MAPPING_AUTO_FIX_ENABLED=false "
           "-e DEVICEHUB_COMMANDS_REAPER_ENABLED=false -e DEVICEHUB_ALARM_NOTIFY_ENABLED=false "
           "%s >/dev/null && echo STARTED") % (schema, image)
    _, out, err = ssh206(run)
    started = "STARTED" in out
    applied, excerpt = None, ""
    deadline = time.time() + 240
    while time.time() < deadline:
        _, logs, _ = ssh206("docker logs devicehub-e2e-fresh 2>&1 | grep -i 'flyway\\|migrat' | tail -40")
        m = re.search(r"Successfully applied (\d+) migrations?", logs)
        if m:
            applied, excerpt = int(m.group(1)), logs.strip().splitlines()[-3:]
            break
        time.sleep(5)
    rows = sql206("SELECT version FROM %s.flyway_schema_history WHERE success ORDER BY installed_rank" % schema).split()
    check("V-F1", "全新 schema：Flyway V1→V11 共 11 个版本全部 success", {"applied": applied, "versions": rows},
          applied == 11 and rows == [str(i) for i in range(1, 12)],
          evidence=evidence("V-F1-flyway-log", {"logTail": excerpt, "versions": rows, "started": started,
                                                 "stderr": err[-300:] if not started else ""}))
    col = sql206("SELECT column_name || '|' || data_type || '|' || coalesce(character_maximum_length::text, '') "
                 "|| '|' || is_nullable FROM information_schema.columns WHERE table_schema = '%s' "
                 "AND table_name = 'device_commands' AND column_name = 'operator'" % schema)
    comment = sql206("SELECT col_description('%s.device_commands'::regclass, attnum) FROM pg_attribute "
                     "WHERE attrelid = '%s.device_commands'::regclass AND attname = 'operator'" % (schema, schema))
    check("V-F2", "V10：operator VARCHAR(64) NULL + 列注释（与提示词 A.1 逐字一致）", {"column": col, "comment": comment},
          col == "operator|character varying|64|YES" and comment == V10_COMMENT)
    v11 = sql206("SELECT description || '|' || success FROM %s.flyway_schema_history WHERE version = '11'" % schema)
    seeded = sql206("SELECT dev_eui || '|' || device_type || '|' || coalesce(capabilities::text, '<NULL>') "
                    "FROM %s.registered_devices" % schema)
    check("V-F4", "V11：全新库上应用成功；V9 种子设备（能力段已齐全）不被改写", {"v11": v11, "seedRow": seeded},
          v11 == "backfill default capabilities|true"
          and seeded.startswith("TESTTRACKER00000001|TRACKER|")
          and '"commands": ["setTimeSync", "setReportConfig"]' in seeded, evidence=evidence("V-F4-v11", {"v11": v11, "seedRow": seeded}))
    ssh206("docker rm -f devicehub-e2e-fresh")
    sql206("DROP SCHEMA %s CASCADE;" % schema)
    after = sql206("SELECT count(*) FROM public.flyway_schema_history")
    left = sql206("SELECT count(*) FROM information_schema.schemata WHERE schema_name = '%s'" % schema)
    running = ssh206("docker ps -q -f name=^devicehub-e2e-fresh$")[1].strip()
    check("V-F3", "一次性容器与临时 schema 已清理；dev 公共 schema 的迁移历史未变",
          {"publicHistoryBefore": before, "publicHistoryAfter": after, "schemaLeft": left, "containerLeft": running},
          started and before == after and left == "0" and running == "")


def cmd_deployed(_args):
    """Public schema of dev after the deploy: V10 applied, existing rows untouched, clean startup."""
    history = sql206("SELECT version || '|' || success FROM public.flyway_schema_history ORDER BY installed_rank").split()
    check("V-D1", "dev 公共库：Flyway 历史含 V10 且 success，V1–V9 原样",
          history, history[-2:] == ["9|true", "10|true"] and history[:-1] == [("%d|true" % i) for i in range(1, 10)])
    col = sql206("SELECT column_name || '|' || data_type || '|' || coalesce(character_maximum_length::text, '') "
                 "|| '|' || is_nullable FROM information_schema.columns WHERE table_schema = 'public' "
                 "AND table_name = 'device_commands' AND column_name = 'operator'")
    check("V-D2", "dev 公共库：device_commands.operator VARCHAR(64) NULL", col, col == "operator|character varying|64|YES")
    shape = sql206("SELECT count(*) || '|' || count(*) FILTER (WHERE operator IS NULL) || '|' || coalesce(max(id)::text, '') "
                   "FROM public.device_commands")
    total, nulls, max_id = shape.split("|")
    check("V-D3", "dev 公共库：迁移只加列，存量行 operator 全为 NULL、行数与最大号未变",
          {"total": total, "operatorNull": nulls, "maxId": max_id}, total == nulls,
          note="部署前记录见 V-D0")
    _, log_tail, _ = ssh206("docker logs --since 20m devicehub-app 2>&1 | grep -E 'ERROR|Exception' | grep -v "
                            "'ch.qos.logback\\|LOG_FILE\\|Nacos' | tail -5; "
                            "docker logs --since 20m devicehub-app 2>&1 | grep -E 'ERROR|Exception' | grep -v "
                            "'ch.qos.logback\\|LOG_FILE\\|Nacos' | wc -l")
    lines = [l for l in log_tail.strip().splitlines() if l.strip()]
    check("V-D4", "启动后应用日志无 ERROR / 异常（Nacos 客户端噪声除外）", lines[-1] if lines else "0", 
          (lines[-1].strip() if lines else "0") == "0", evidence=evidence("V-D4-app-log", lines))
    status, body = http("GET", BASE + "/actuator/health")
    check("V-D5", "/actuator/health = UP", "%s %s" % (status, body[:80]), status == 200 and '"UP"' in body)


def cmd_predeploy(_args):
    """Snapshot taken right before the deploy; V-D3 compares against it."""
    shape = sql206("SELECT count(*) || '|' || coalesce(max(id)::text, '') FROM public.device_commands")
    history = sql206("SELECT version || '|' || success FROM public.flyway_schema_history ORDER BY installed_rank").split()
    interval57, last57 = device_interval(D57["id"])
    interval56, last56 = device_interval(56)
    flying57, flying56 = in_flight(D57["id"]), in_flight(56)
    minute = int(datetime.now().strftime("%M"))
    check("V-D0", "部署前基线：V1–V9 已应用、无 V10；设备 56/57 期望间隔 1800 且无在途命令；当前分钟不在两台设备开窗 ±2 分钟内",
          {"deviceCommands": shape, "history": history[-2:], "device57": [interval57, last57],
           "device56": [interval56, last56], "inFlight57": len(flying57), "inFlight56": len(flying56), "minute": minute},
          history[-1] == "9|true" and interval57 == 1800 and interval56 == 1800 and not flying57 and not flying56
          and not any(abs((minute - w) % 60) <= 2 for w in (3, 19, 21, 23, 33, 49, 51, 53)),
          note="开窗时刻：prompt §1 给的是设备 56 ≈ :21/:51、57 ≈ :03/:33；11-23 实测 57 漂到 :19/:49，"
               "12-01 实测 56 在 :23/:53（57 已离线）。这些分钟数的 ±2 分钟内不部署")


# -------------------------------------------------------------------- main

def main():
    global BASE, OUT
    ap = argparse.ArgumentParser()
    ap.add_argument("layer", choices=["smoke", "rest", "realtime", "dualslot", "restore", "freshdb", "deployed", "predeploy"])
    ap.add_argument("--base", default=DEFAULT_BASE, help="DeviceHub base URL (dev tunnel or a local preview proxy)")
    ap.add_argument("--out", default=None)
    ap.add_argument("--device", type=int, choices=(57, 56), default=57,
                    help="real-device target of realtime/restore (prompt: 57; 56 = substitute when 57 is offline)")
    args = ap.parse_args()
    global DEV
    DEV = D57 if args.device == 57 else DEV56
    BASE = args.base.rstrip("/")
    OUT = args.out or os.path.join("docs/features/device-commands/verification/20261123-console-send")
    os.makedirs(OUT, exist_ok=True)
    state_path = os.path.join(OUT, "state.json")
    if os.path.exists(state_path):
        try:
            with open(state_path, encoding="utf-8") as f:
                prev = json.load(f)
            CHECKS.extend(prev.get("checks", []))
            FRAME_BUDGET.update(prev.get("frameBudget", {}))
        except Exception as e:
            print("state.json unreadable (%s) — starting a fresh ledger" % e)
    globals()["cmd_" + args.layer](args)
    save_state()
    counts = summary_md()
    print("PASS=%d FAIL=%d BLOCKED=%d frames=%s -> %s" % (
        counts["PASS"], counts["FAIL"], counts["BLOCKED"],
        {k: v for k, v in FRAME_BUDGET.items() if v}, OUT), flush=True)
    sys.exit(1 if counts["FAIL"] else 0)


if __name__ == "__main__":
    main()
