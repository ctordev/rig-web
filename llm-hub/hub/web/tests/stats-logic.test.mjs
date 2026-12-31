// Unit tests of the stats period helpers (src/statsLogic.ts, owner task
// 2026-12-31 «контроль + ручной диапазон»): the query-param shape, the
// whole-«to»-day inclusivity under the half-open [from, to) contract, the
// clamp-to-now and the backwards swap, the invalid-draft fallback and the
// real-window description. All expectations build through the same local
// Date construction as the helpers — timezone-independent.
// NOTE: node 18.13's TAP parser chokes on non-ASCII («», —) inside test
// names and failure diagnostics — the runner reports ERR_TAP_LEXER_ERROR
// and hides the real failure. Test names and assertion messages below stay
// ASCII; if a failure still looks like a lexer error, run the file with
// plain `node tests/stats-logic.test.mjs` for the real diff. «» survive in
// comments and in the UI sources.
import test from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/statsLogic.ts");
test.after(cleanup);
const {
  NAMED_WINDOWS,
  ymd,
  todayYmd,
  localMidnight,
  addDaysYmd,
  clampRange,
  toRFC3339Local,
  buildStatsParams,
  describeWindowSpan,
} = mod;

/** local noon of the given day — a stable "now" for the fixed-date cases */
function localNoon(day) {
  return localMidnight(day) + 12 * 3600;
}

const RFC3339_RE = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}[+-]\d{2}:\d{2}$/;

test("named windows pass through verbatim", () => {
  const now = localNoon("2026-12-31");
  assert.deepEqual(NAMED_WINDOWS, ["today", "yesterday", "week", "month", "all"]);
  for (const w of NAMED_WINDOWS) {
    assert.deepEqual(buildStatsParams(w, "", "", now), { window: w });
  }
  // the default period stays «today» (the existing llm-hub behavior)
  assert.deepEqual(buildStatsParams("today", "2026-12-25", "2026-12-26", now), {
    window: "today",
  });
});

test("a custom range becomes RFC3339 from/to bounds with the local offset", () => {
  const now = localNoon("2026-12-31");
  const p = buildStatsParams("custom", "2026-12-25", "2026-12-26", now);
  assert.equal(p.window, undefined, "a custom range sends no window name");
  assert.match(p.from, RFC3339_RE);
  assert.match(p.to, RFC3339_RE);
  // from = local midnight of fromDay; to = local midnight of (toDay + 1)
  assert.equal(Date.parse(p.from) / 1000, localMidnight("2026-12-25"));
  assert.equal(Date.parse(p.to) / 1000, localMidnight("2026-12-27"));
  // round trip through the RFC3339 rendering
  assert.equal(toRFC3339Local(localNoon("2026-03-15")), (() => {
    const d = new Date(localNoon("2026-03-15") * 1000);
    const pad = (n) => String(n).padStart(2, "0");
    const off = -d.getTimezoneOffset();
    const sign = off < 0 ? "-" : "+";
    const a = Math.abs(off);
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}${sign}${pad(Math.floor(a / 60))}:${pad(a % 60)}`;
  })());
});

test("the to-day is inclusive: the whole picked day stays inside [from, to)", () => {
  const now = localNoon("2026-12-31");
  const p = buildStatsParams("custom", "2026-12-25", "2026-12-26", now);
  const from = Date.parse(p.from) / 1000;
  const to = Date.parse(p.to) / 1000;
  // the first and the last second of the to-day both belong to the range
  const toDayStart = new Date(2026, 11, 26, 0, 0, 0).getTime() / 1000;
  const toDayEnd = new Date(2026, 11, 26, 23, 59, 59).getTime() / 1000;
  assert.ok(toDayStart >= from && toDayStart < to, "the to-day start must be inside");
  assert.ok(toDayEnd >= from && toDayEnd < to, "the to-day end must be inside");
  // the bound itself is exclusive: the next midnight is outside
  assert.equal(to, localMidnight("2026-12-27"));
});

test("both ends clamp to now (future days never push past the data)", () => {
  const now = localNoon("2026-12-31");
  // toDay = today: the raw bound (next midnight) is in the future -> now
  const r = clampRange("2026-12-30", "2026-12-31", now);
  assert.equal(r.from, localMidnight("2026-12-30"));
  assert.equal(r.to, now);
  // a future fromDay clamps onto now as well
  const r2 = clampRange("2027-01-05", "2027-01-06", now);
  assert.equal(r2.from, now);
  assert.equal(r2.to, now);
});

test("a backwards range swaps: the earlier day becomes the start", () => {
  const now = localNoon("2026-12-31");
  // picked 28.12 -> 25.12: the range covers the whole days 25..28, i.e.
  // [midnight 25.12, midnight 29.12) — the later picked day stays inclusive
  const r = clampRange("2026-12-28", "2026-12-25", now);
  assert.equal(r.from, localMidnight("2026-12-25"));
  assert.equal(r.to, localMidnight("2026-12-29"));
  const p = buildStatsParams("custom", "2026-12-28", "2026-12-25", now);
  assert.equal(Date.parse(p.from) / 1000, localMidnight("2026-12-25"));
  assert.equal(Date.parse(p.to) / 1000, localMidnight("2026-12-29"));
});

test("an invalid draft falls back to the default named window", () => {
  const now = localNoon("2026-12-31");
  // emptied / half-typed / impossible dates: no bogus request goes out
  assert.deepEqual(buildStatsParams("custom", "", "2026-12-26", now), { window: "today" });
  assert.deepEqual(buildStatsParams("custom", "2026-12-25", "", now), { window: "today" });
  assert.deepEqual(buildStatsParams("custom", "2026-02-30", "2026-12-26", now), { window: "today" });
  assert.equal(clampRange("2026-02-30", "2026-12-26", now), null);
  assert.equal(localMidnight("2026-02-30"), null);
  assert.equal(localMidnight("nope"), null);
  assert.equal(localMidnight("2026-12-25"), new Date(2026, 11, 25).getTime() / 1000);
});

test("day helpers: calendar arithmetic, not 86400 s", () => {
  assert.equal(addDaysYmd("2026-12-31", 1), "2027-01-01");
  assert.equal(addDaysYmd("2026-03-01", -1), "2026-02-28");
  assert.equal(addDaysYmd("garbage", 1), "garbage");
  assert.equal(ymd(new Date(2026, 11, 25, 13, 30).getTime() / 1000), "2026-12-25");
  assert.equal(todayYmd(new Date(2026, 11, 25, 23, 59).getTime() / 1000), "2026-12-25");
});

test("describeWindowSpan states the REAL covered days", () => {
  // a whole-day range describes as its single day (the bound is exclusive)
  const one = describeWindowSpan(toRFC3339Local(localMidnight("2026-12-25")), toRFC3339Local(localMidnight("2026-12-26")));
  assert.equal(one, "25.12.2026");
  // a multi-day range ends on the last covered day, never the day after
  const many = describeWindowSpan(toRFC3339Local(localMidnight("2026-12-25")), toRFC3339Local(localMidnight("2026-12-28")));
  assert.equal(many, "25.12.2026 — 27.12.2026");
  // a clamped bound (to = noon) still describes the covered day
  const clamped = describeWindowSpan(toRFC3339Local(localMidnight("2026-12-25")), toRFC3339Local(localNoon("2026-12-25")));
  assert.equal(clamped, "25.12.2026");
  // unparseable input stays empty (the view hides the line)
  assert.equal(describeWindowSpan("nope", "also-nope"), "");
});
