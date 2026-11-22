#!/usr/bin/env python3
"""Apply, verify or roll back the encoder node of the OC shared rule chain.

The rule chain is shared by ten device profiles, so this tool is deliberately
narrow: it touches exactly one node ("编码器") and refuses to write unless the
live script is byte-identical to a state recorded in this directory.

    verify    report which recorded state (baseline / patched / unknown) is live
    apply     baseline -> patched (no-op if already patched, aborts on drift)
    rollback  patched  -> baseline (no-op if already baseline, aborts on drift)

Credentials are read from the environment and are never written anywhere:
    TB_URL     e.g. http://172.22.3.105
    TB_USER    tenant administrator account
    TB_PASS    its password
"""
import hashlib
import json
import os
import sys
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
RULE_CHAIN_ID = "ab4b7b50-2be2-11f1-8ac2-9b57e1be74c1"
NODE_NAME = "编码器"
BASELINE = os.path.join(HERE, "encoder", "10-encoder.baseline-2026-11-22.js")
PATCHED = os.path.join(HERE, "encoder", "10-encoder.js")


def sha(data):
    return hashlib.sha256(data).hexdigest()[:16]


def http(method, url, token=None, body=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["X-Authorization"] = "Bearer " + token
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        sys.exit("%s %s -> HTTP %d: %s" % (method, url, exc.code, exc.read().decode("utf-8", "replace")[:300]))


def login(base):
    body = {"username": os.environ["TB_USER"], "password": os.environ["TB_PASS"]}
    token = http("POST", base + "/api/auth/login", body=body).get("token")
    if not token:
        sys.exit("login failed: no token in response")
    return token


def fetch_metadata(base, token):
    return http("GET", "%s/api/ruleChain/%s/metadata" % (base, RULE_CHAIN_ID), token)


def encoder_index(meta):
    hits = [i for i, node in enumerate(meta["nodes"]) if node["name"] == NODE_NAME]
    if len(hits) != 1:
        sys.exit("expected exactly one node named %r, found %d" % (NODE_NAME, len(hits)))
    return hits[0]


def live_state(script):
    live = sha(script.encode("utf-8"))
    for label, path in (("baseline", BASELINE), ("patched", PATCHED)):
        if live == sha(open(path, "rb").read()):
            return label
    return "unknown(%s)" % live


def main():
    action = sys.argv[1] if len(sys.argv) == 2 and sys.argv[1] in ("verify", "apply", "rollback") else None
    if not action:
        sys.exit(__doc__)
    for key in ("TB_URL", "TB_USER", "TB_PASS"):
        if not os.environ.get(key):
            sys.exit("missing environment variable %s" % key)

    base = os.environ["TB_URL"].rstrip("/")
    token = login(base)
    meta = fetch_metadata(base, token)
    index = encoder_index(meta)
    node = meta["nodes"][index]
    live = live_state(node["configuration"]["jsScript"])
    print("rule chain %s version %s, node #%d %r, live script: %s" % (RULE_CHAIN_ID, meta.get("version"), index, NODE_NAME, live))

    source, expect, target = {
        "apply": (PATCHED, "baseline", "patched"),
        "rollback": (BASELINE, "patched", "baseline"),
    }.get(action, (None, None, None))

    if action == "verify":
        return 0
    if live == target:
        print("already %s, nothing to do" % target)
        return 0
    if live != expect:
        sys.exit("refusing to write: live script is not the recorded %s; review the drift by hand first" % expect)

    node["configuration"]["jsScript"] = open(source, "rb").read().decode("utf-8")
    saved = http("POST", base + "/api/ruleChain/metadata", token, meta)
    after = fetch_metadata(base, token)
    if live_state(after["nodes"][encoder_index(after)]["configuration"]["jsScript"]) != target:
        sys.exit("post-write verification failed: live script is not %s" % target)
    print("rule chain %s: version %s -> %s, node #%d now %s" % (RULE_CHAIN_ID, meta.get("version"), after.get("version"), index, target))
    return 0


if __name__ == "__main__":
    sys.exit(main())
