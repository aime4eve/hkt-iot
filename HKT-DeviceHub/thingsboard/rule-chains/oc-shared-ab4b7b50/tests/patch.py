#!/usr/bin/env python3
"""Build the patched OC encoder (rule chain node #10) from the baseline.

Every replacement must match exactly once; otherwise the script aborts and
writes nothing, so an unexpected baseline drift can never be patched blindly.
"""
import hashlib
import sys

import os
HERE = os.path.dirname(os.path.abspath(__file__))
BASE = os.path.join(HERE, "..", "encoder", "10-encoder.baseline-2026-11-22.js")
OUT = os.path.join(HERE, "..", "encoder", "10-encoder.js")
EXPECT_BASE_SHA = "bc7a00b09c633f56"

src = open(BASE, encoding="utf-8", newline="").read()  # keep CRLF
assert src.count("\r\n") == src.count("\n"), "expected CRLF line endings"
digest = hashlib.sha256(src.encode("utf-8")).hexdigest()[:16]
if digest != EXPECT_BASE_SHA:
    sys.exit("baseline drift: sha256 prefix %s != %s" % (digest, EXPECT_BASE_SHA))


def replace_once(text, old, new):
    old = old.replace("\n", "\r\n")
    new = new.replace("\n", "\r\n")
    if text.count(old) != 1:
        sys.exit("anchor count %d != 1 for: %r" % (text.count(old), old[:60]))
    return text.replace(old, new)


# 1) Fix the fixed-mode (workMode=0) frame: the firmware expects a 16-byte
#    value = type + runMode + two zeroed 6-byte slot blocks + idle (u16 BE).
src = replace_once(
    src,
    '''                return number2Hex(0x39, 2) +
                    number2Hex(workMode, 2) +
                    number2Hex(reportInterval, 4) +
                    "00000000000000000000";
''',
    '''                // Fixed-mode frame per firmware (16-byte value): type, runMode,
                // two zeroed 6-byte slot blocks, then idleReportInterval (u16 BE).
                return number2Hex(0x39, 2) +
                    number2Hex(workMode, 2) +
                    "000000000000000000000000" +
                    number2Hex(reportInterval, 4);
''',
)

# 2) Add the raw pass-through codec entry.
src = replace_once(
    src,
    '''    Ack: {
        cmd: 0xFF,
''',
    '''    RawDownlink: {
        // Pass-through entry: the caller supplies the complete frame (header
        // 68 6B 74 + special + seq + TLVs) and it is forwarded unchanged.
        cmd: null,
        attrName: null,
        byteNum: 0,
        rawDownlink: true,
        downCmd: function(params) {
            var payload = params.payload;
            if (typeof payload !== 'string') {
                return null;
            }
            var hex = payload.replace(/\\s/g, '').toUpperCase();
            if (!/^686B74[0-9A-F]{4}([0-9A-F]{2})+$/.test(hex)) {
                return null;
            }
            return hex;
        }
    },
    Ack: {
        cmd: 0xFF,
''',
)

# 3) encode(): raw frames must not get the fixed 686B740001 header prepended.
src = replace_once(
    src,
    '''    var encodeResult = downCmd(cmd, params);
    if (encodeResult === null) {
        return null;
    }

''',
    '''    var encodeResult = downCmd(cmd, params);
    if (encodeResult === null) {
        return null;
    }

    if (cmd.rawDownlink) {
        return encodeResult;
    }

''',
)

open(OUT, "w", encoding="utf-8", newline="").write(src)
print("patched sha256 prefix:", hashlib.sha256(src.encode("utf-8")).hexdigest()[:16], "bytes:", len(src.encode("utf-8")))
