// Differential harness: runs the baseline and the patched encoder on the same
// inputs. Everything that worked before must stay byte-identical; only the two
// intended behaviour changes may differ. Usage: node harness.js base.js patched.js
'use strict';
const fs = require('fs');

function load(path) {
  const src = fs.readFileSync(path, 'utf8');
  return new Function('msg', 'metadata', 'msgType', src);
}
const base = load(process.argv[2]);
const patched = load(process.argv[3]);

// Extract enum keys and their parameter names from the baseline source.
const bsrc = fs.readFileSync(process.argv[2], 'utf8');
const enumSrc = bsrc.slice(bsrc.indexOf('var CmdCodecEnum = {'), bsrc.indexOf('\nfunction number2Hex'));
const keys = Array.from(enumSrc.matchAll(/^    ([A-Za-z0-9]+): \{/gm)).map(m => m[1]);
const attrNames = Object.fromEntries(Array.from(enumSrc.matchAll(/^    ([A-Za-z0-9]+): \{[\s\S]*?attrName: "?([A-Za-z0-9]+)"?/gm)).map(m => [m[1], m[2]]));

function paramsFor(method) {
  // Value 5 satisfies every numeric range check in the script.
  const numeric = new Proxy({}, { get: (t, k) => (typeof k === 'string' && k.length ? 5 : undefined), has: () => true });
  const specials = {
    WorkingModeConfig: Object.assign(Object.create(null), { workMode: 1 }),
    SynchronizeSystemTime: { systemTime: '2026-11-22 23:04:36' },
    GateMagneticCountingTimePeriod: { gateMagneticCountingTimePeriod: '08:00~18:00' },
  };
  return specials[method] || numeric;
}

function run(fn, method, params, metadata) {
  const msg = { method, params };
  try {
    const out = fn(msg, metadata || {}, 'RPC_CALL_FROM_SERVER_TO_DEVICE');
    return out.msg.cmd;
  } catch (e) {
    return 'THROWS:' + String(e).slice(0, 40);
  }
}

let failures = 0;
function check(cond, label) {
  if (!cond) { failures++; console.log('  FAIL', label); }
}

console.log('enum keys:', keys.length);
let identical = 0;
for (const k of keys) {
  if (k === 'RawDownlink') continue;
  const p = paramsFor(k);
  for (const variant of [p, JSON.stringify(p.workMode !== undefined || k === 'SynchronizeSystemTime' || k === 'GateMagneticCountingTimePeriod' ? p : { [attrNames[k] || 'v']: 5 })]) {
    const a = run(base, k, variant);
    const b = run(patched, k, variant);
    const isFixedMode = k === 'WorkingModeConfig' && variant.workMode === 0;
    if (isFixedMode) continue;
    if (a === b) identical++; else { failures++; console.log('  DIFF', k, JSON.stringify(variant).slice(0, 60), '\n     base=', a, '\n     new =', b); }
  }
}
console.log('identical (method, params) cases:', identical);
{
  const ok = keys.filter(k => { const v = run(base, k, paramsFor(k)); return typeof v === 'string' && v.startsWith('686B74'); });
  const thr = keys.filter(k => String(run(base, k, paramsFor(k))).startsWith('THROWS'));
  console.log('baseline encodes for', ok.length, 'methods:', ok.join(','));
  console.log('baseline throws/undefined for', thr.length, 'methods:', thr.join(','));
}

// Intended change 1: fixed mode frame is now 21 bytes with idle in the trailing field.
const fixed30 = run(patched, 'WorkingModeConfig', { workMode: 0, fixedReportInterval: 30 });
console.log('fixed-mode(30): base =', run(base, 'WorkingModeConfig', { workMode: 0, fixedReportInterval: 30 }));
console.log('fixed-mode(30): new  =', fixed30);
check(fixed30 === '686B7400013900000000000000000000000000001E', 'fixed-mode 30 -> 21 bytes, idle=0x001E');
check(run(patched, 'WorkingModeConfig', { workMode: 0, fixedReportInterval: 1 }) === '686B74000139000000000000000000000000000001', 'fixed-mode 1 matches historical production frame');
check(run(patched, 'WorkingModeConfig', { workMode: 0, fixedReportInterval: 0 }) === undefined, 'fixed-mode 0 still rejected');
check(run(patched, 'WorkingModeConfig', { workMode: 0, fixedReportInterval: 1441 }) === undefined, 'fixed-mode 1441 still rejected');
const dual = { workMode: 1, segment1ReportInterval: 5, segment1StartHour: 8, segment1StartMin: 0, segment1EndHour: 12, segment1EndMin: 0, segment2ReportInterval: 60, segment2StartHour: 12, segment2StartMin: 0, segment2EndHour: 8, segment2EndMin: 0, idleReportInterval: 30 };
console.log('dual-slot golden:', run(patched, 'WorkingModeConfig', dual));
check(run(base, 'WorkingModeConfig', dual) === run(patched, 'WorkingModeConfig', dual), 'dual-slot frame unchanged by fix');
check(run(patched, 'WorkingModeConfig', dual) === '686B7400013901000508000C00003C0C000800001E', 'dual-slot frame matches firmware layout (12h = 0x0C)');

// Intended change 2: RawDownlink passes the full frame through untouched.
const frame = '686B74012E801A0A16170436';
check(run(base, 'RawDownlink', { payload: frame }) === undefined, 'baseline has no RawDownlink');
check(run(patched, 'RawDownlink', { payload: frame }) === frame, 'raw frame forwarded as-is');
check(run(patched, 'RawDownlink', { payload: frame.toLowerCase() }) === frame, 'raw frame normalised to upper case');
check(run(patched, 'RawDownlink', { payload: '68 6B 74 01 2E 80 1A 0A 16 17 04 36' }) === frame, 'whitespace stripped');
check(run(patched, 'RawDownlink', JSON.stringify({ payload: frame })) === frame, 'string params accepted');
check(run(patched, 'RawDownlink', { payload: '686B74012E801A0A1617043' }) === undefined, 'odd length rejected');
check(run(patched, 'RawDownlink', { payload: '686B74' }) === undefined, 'header-only rejected');
check(run(patched, 'RawDownlink', { payload: '006B74012E801A0A16170436' }) === undefined, 'wrong sync header rejected');
check(run(patched, 'RawDownlink', { payload: '686B74012G801A0A16170436' }) === undefined, 'non-hex rejected');
check(run(patched, 'RawDownlink', { payload: 123 }) === undefined, 'non-string payload rejected');
check(run(patched, 'RawDownlink', {}) === undefined, 'missing payload rejected');
check(run(patched, 'downlink', { payload: frame }) === undefined, 'unknown method still yields no cmd');

console.log(failures ? 'RESULT: %d failure(s)' : 'RESULT: all checks passed', failures ? failures : '');
process.exit(failures ? 1 : 0);
