// Formatting helpers shared by the views. Leaf module: no imports.

// ---------------------------------------------------------------------------
// formatting helpers shared by the views
// ---------------------------------------------------------------------------

export function fmtNum(v: number | null | undefined, digits = 1): string {
  // Infinity.toFixed prints «Infinity» on the screen: non-finite is «no data»
  if (v === null || v === undefined || !Number.isFinite(v)) return "—";
  return v.toFixed(digits);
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

/** duration in seconds: "3 д 4 ч", "2 ч 5 мин", "7 мин", "42 с" */
export function fmtDuration(sec: number | null | undefined): string {
  if (sec === null || sec === undefined || !Number.isFinite(sec)) return "—";
  const s = Math.max(0, Math.round(sec));
  const d = Math.floor(s / 86400);
  const h = Math.floor((s % 86400) / 3600);
  const m = Math.floor((s % 3600) / 60);
  if (d > 0) return `${d} д ${h} ч`;
  if (h > 0) return `${h} ч ${m} мин`;
  if (m > 0) return `${m} мин`;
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
