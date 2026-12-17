// Formatting helpers shared by the views. Leaf module: no imports.

// ---------------------------------------------------------------------------
// formatting helpers shared by the views
// ---------------------------------------------------------------------------

// shared number formatting: the Stats period view is the heaviest consumer,
// but every view may use them
export const compact = new Intl.NumberFormat("ru-RU", { notation: "compact", maximumFractionDigits: 1 });
export const plain = new Intl.NumberFormat("ru-RU");

export function fmtNum(v: number | null | undefined, digits = 1): string {
  // Infinity.toFixed prints «Infinity» on the screen: non-finite is «no data»
  if (v === null || v === undefined || !Number.isFinite(v)) return "—";
  return v.toFixed(digits);
}

/** integer counters and token counts: rounded to whole units with digit
 *  separators («1 234 567»). Counters are whole numbers on the wire, so a
 *  stray fraction is a rounding artefact, not data — the per-view copies
 *  this replaces disagreed on it (one rounded, one left up to three
 *  decimals), and the same number read differently from tab to tab */
export function fmtCount(v: number | null | undefined): string {
  return v == null || !Number.isFinite(v) ? "—" : plain.format(Math.round(v));
}

export function fmtContext(ctx: number | null | undefined): string {
  if (!ctx) return "—";
  // binary units: a «256k» model means 256×1024 tokens, so the divisor is
  // 1024 — the decimal one printed 262144 as «262K» and contradicted the
  // model's own name
  if (ctx >= 1_048_576) return `${(ctx / 1_048_576).toFixed(ctx % 1_048_576 === 0 ? 0 : 1)}M`;
  if (ctx >= 1024) return `${Math.round(ctx / 1024)}K`;
  return String(ctx);
}

/** money in rubles: whole rubles once the amount is large enough to read so */
export function fmtRub(v: number | undefined): string {
  if (v === undefined || !Number.isFinite(v)) return "—";
  return `${v >= 100 ? plain.format(Math.round(v)) : v.toFixed(2)} ₽`;
}

/** energy in watt-hours, scaled to kWh where it reads better */
export function fmtWh(wh: number | undefined): string {
  if (wh === undefined || !Number.isFinite(wh)) return "—";
  if (wh <= 0) return "—";
  if (wh >= 1000) return `${(wh / 1000).toFixed(2)} кВт·ч`;
  if (wh < 10) return `${wh.toFixed(1)} Вт·ч`;
  return `${wh.toFixed(0)} Вт·ч`;
}

/** a duration carried in milliseconds (decode time): hours above one, minutes
 *  above one, seconds below — the same resolution ladder as fmtDuration */
export function fmtHours(ms: number | undefined): string {
  if (ms === undefined || !Number.isFinite(ms) || ms <= 0) return "—";
  const h = ms / 3_600_000;
  if (h >= 1) return `${h.toFixed(1)} ч`;
  const m = ms / 60_000;
  return m >= 1 ? `${m.toFixed(0)} мин` : `${Math.round(ms / 1000)} с`;
}

/** x-axis label of a stats bucket: a date for the daily buckets, a time for
 *  the hourly ones */
export function bucketLabel(t: number, bucketSec: number): string {
  const d = new Date(t * 1000);
  return bucketSec >= 86400
    ? d.toLocaleDateString("ru-RU", { day: "numeric", month: "short" })
    : d.toLocaleTimeString("ru-RU", { hour: "2-digit", minute: "2-digit" });
}

/** local YYYY-MM-DD for <input type="date"> */
export function ymd(sec: number): string {
  const d = new Date(sec * 1000);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
}

/** the inverse of ymd: null for anything that is not a valid date string */
export function fromYmd(s: string): number | null {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(s)) return null;
  const t = new Date(`${s}T00:00:00`).getTime() / 1000;
  return Number.isFinite(t) ? t : null;
}

/** duration in seconds: "3 д 4 ч", "2 ч 5 мин", "12 мин 30 с", "42 с" — the
 *  seconds stay inside the minute range (stage timings and generation times
 *  are read at that resolution); the per-view copies this replaces disagreed
 *  on it, one printing «12 мин» where the other printed «12 мин 30 с» */
export function fmtDuration(sec: number | null | undefined): string {
  if (sec === null || sec === undefined || !Number.isFinite(sec)) return "—";
  const s = Math.max(0, Math.round(sec));
  const d = Math.floor(s / 86400);
  const h = Math.floor((s % 86400) / 3600);
  const m = Math.floor((s % 3600) / 60);
  if (d > 0) return `${d} д ${h} ч`;
  if (h > 0) return `${h} ч ${m} мин`;
  if (m > 0) return `${m} мин ${s % 60} с`;
  return `${s} с`;
}

export function fmtUptime(bootTime: number | null | undefined, nowSec: number): string {
  if (!bootTime || !Number.isFinite(nowSec)) return "—";
  return fmtDuration(nowSec - bootTime);
}

/** The newest sample only, and only when it is a real number: a trailing
 *  null means «no reading now», not «show the last value we ever saw». */
export function lastValue(
  values: ArrayLike<number | null | undefined> | null | undefined,
): number | null {
  if (!values || values.length === 0) return null;
  const v = values[values.length - 1];
  return typeof v === "number" && Number.isFinite(v) ? v : null;
}

export function fmtClock(epochSec: number | null | undefined): string {
  if (!epochSec) return "—";
  return new Date(epochSec * 1000).toLocaleTimeString("ru-RU");
}

/** money: $100+ rounds, $1+ two decimals, cents four */
export function fmtUsd(v: number | undefined): string {
  if (v === undefined || !Number.isFinite(v)) return "—";
  return `$${v >= 100 ? v.toFixed(0) : v >= 1 ? v.toFixed(2) : v.toFixed(4)}`;
}
