// Pure helpers of the stats period control (owner task 2026-12-31:
// «статистика, окно, сделать интерфейс как в статистике риг веб», scope
// «контроль + ручной диапазон»). No React and no network: the clamp/swap/
// day-inclusivity rules and the query-param shape are unit-testable in
// node (tests/stats-logic.test.mjs).
//
// The period contract mirrors the rig-web Stats tab: named-window chips
// plus a «Диапазон» custom range built from two <input type="date"> values.
// The hub resolves windows half-open [from, to) (usage.resolveWindow):
// `to` is EXCLUSIVE, so a custom range ends at the local midnight AFTER the
// picked «to» day — the whole «to» day stays inside the range. Both ends
// are clamped to now and swapped when picked backwards.

import type { StatsQueryParams } from "./api/types";

/** the named windows the backend resolveWindow knows (empty = today) */
export const NAMED_WINDOWS = ["today", "yesterday", "week", "month", "all"] as const;

/** a [from, to) range in unix seconds (to exclusive) */
export interface RangeSec {
  from: number;
  to: number;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : String(n);
}

function ymdParts(d: Date): string {
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

/** YYYY-MM-DD of a unix timestamp in the BROWSER-local zone (the value
 *  shape of <input type="date">) */
export function ymd(sec: number): string {
  return ymdParts(new Date(sec * 1000));
}

/** YYYY-MM-DD of "now" (or of nowSec when given) */
export function todayYmd(nowSec?: number): string {
  return ymd(nowSec ?? Math.floor(Date.now() / 1000));
}

/** local midnight of a YYYY-MM-DD day in unix seconds; null for an empty,
 *  half-typed or impossible date (2026-02-30) — the date-input draft may
 *  be transiently invalid while the user types */
export function localMidnight(day: string): number | null {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(day);
  if (!m) return null;
  const y = Number(m[1]);
  const mo = Number(m[2]);
  const d = Number(m[3]);
  // Date construction rolls overflow days over (2026-02-30 -> 03-02):
  // reject anything that does not land back on the picked day
  const dt = new Date(y, mo - 1, d);
  if (dt.getFullYear() !== y || dt.getMonth() !== mo - 1 || dt.getDate() !== d) return null;
  return Math.floor(dt.getTime() / 1000);
}

/** the YYYY-MM-DD day n calendar days after `day` (DST-safe: the arithmetic
 *  runs on calendar components, never on 86400 s); the input unchanged
 *  when it does not parse */
export function addDaysYmd(day: string, n: number): string {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(day);
  if (!m) return day;
  const dt = new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]) + n);
  return ymdParts(dt);
}

/** Normalize the two picked days into a [from, to) range:
 *  backwards picks swap first (the earlier day becomes the start), both
 *  ends clamp to now, and the upper bound covers the WHOLE «to» day —
 *  it is the local midnight AFTER the later picked day (the range is
 *  half-open, `to` exclusive). null when either day does not parse — the
 *  caller keeps the draft instead of firing a bogus request. */
export function clampRange(fromDay: string, toDay: string, nowSec: number): RangeSec | null {
  const f0 = localMidnight(fromDay);
  const t0 = localMidnight(toDay);
  if (f0 === null || t0 === null) return null;
  const reversed = t0 < f0;
  const from = Math.min(reversed ? t0 : f0, nowSec);
  // the «to» day is the later picked day; its whole day stays inside the
  // range, so the bound is the midnight after it (never past now)
  const laterDay = reversed ? fromDay : toDay;
  const nextMidnight = localMidnight(addDaysYmd(laterDay, 1));
  const to = Math.min(nextMidnight ?? from + 86400, nowSec);
  return { from, to };
}

/** RFC3339 in the LOCAL zone offset (the shape usage.resolveWindow parses;
 *  every API timestamp is RFC3339, §9.3) */
export function toRFC3339Local(sec: number): string {
  const d = new Date(sec * 1000);
  const offMin = -d.getTimezoneOffset(); // minutes east of UTC
  const sign = offMin < 0 ? "-" : "+";
  const abs = Math.abs(offMin);
  return (
    `${ymdParts(d)}T${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}` +
    `${sign}${pad2(Math.floor(abs / 60))}:${pad2(abs % 60)}`
  );
}

/** The query params of one stats request. A named window passes through
 *  verbatim; a custom range becomes RFC3339 from/to bounds. An invalid
 *  custom draft (emptied/half-typed date) falls back to the default named
 *  window «today» — the existing llm-hub default period. */
export function buildStatsParams(
  win: string,
  fromDay: string,
  toDay: string,
  nowSec?: number,
): StatsQueryParams {
  const now = nowSec ?? Math.floor(Date.now() / 1000);
  if (win !== "custom") return { window: win };
  const r = clampRange(fromDay, toDay, now);
  if (!r) return { window: "today" };
  return { from: toRFC3339Local(r.from), to: toRFC3339Local(r.to) };
}

/** A short human description of the REAL window a response covers
 *  («25.12.2026» or «25.12.2026 — 31.12.2026», dates only — the Russian
 *  words around it stay in the view). The bound is half-open, so the last
 *  covered instant is to-1 s: a whole-day range describes as its single
 *  day, never as the day after. Empty strings when unparseable. */
export function describeWindowSpan(fromRFC3339: string, toRFC3339: string): string {
  // Date.parse yields MILLISECONDS — normalize to unix seconds once here
  const f = Date.parse(fromRFC3339) / 1000;
  const t = Date.parse(toRFC3339) / 1000;
  if (!Number.isFinite(f) || !Number.isFinite(t)) return "";
  const last = t > f ? t - 1 : t;
  const fd = new Date(f * 1000);
  const ld = new Date(last * 1000);
  const fmt = (d: Date) => `${pad2(d.getDate())}.${pad2(d.getMonth() + 1)}.${d.getFullYear()}`;
  return ymdParts(fd) === ymdParts(ld) ? fmt(fd) : `${fmt(fd)} — ${fmt(ld)}`;
}
