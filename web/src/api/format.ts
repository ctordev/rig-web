// Formatting helpers shared by the views. Leaf module: no imports.
//
// The Stats buckets are aligned by the RIG's local time (the backend uses
// time.localtime), which need not be the browser's zone. When /api/stats
// carries `server_tz_offset_sec`, bucketLabel/ymd/fromYmd render in that
// zone; without it they fall back to the browser's local zone.
//
// Locale: the interface language drives the number formats, the date/time
// renderings and the unit words below (i18n/index.ts calls setLocale on
// every switch). All exported fmt* signatures stay stable — the views never
// rebase; `compact`/`plain` are `export let` live bindings, so consumers
// that imported them directly pick up the fresh instances automatically.

export type FormatLang = "ru" | "en";

let formatLang: FormatLang = "ru";

const NUM_LOCALES: Record<FormatLang, string> = { ru: "ru-RU", en: "en-US" };

/** per-language unit tokens. Symbols that are English in both languages
 *  (₽, °C, MiB, GiB, tok/s) are shared and stay at the call sites; only the
 *  words that actually differ live here. */
const UNITS: Record<FormatLang, { kWh: string; Wh: string; d: string; h: string; min: string; s: string }> = {
  ru: { kWh: "кВт·ч", Wh: "Вт·ч", d: "д", h: "ч", min: "мин", s: "с" },
  en: { kWh: "kWh", Wh: "Wh", d: "d", h: "h", min: "min", s: "s" },
};

const makeCompact = (): Intl.NumberFormat =>
  new Intl.NumberFormat(NUM_LOCALES[formatLang], { notation: "compact", maximumFractionDigits: 1 });
const makePlain = (): Intl.NumberFormat => new Intl.NumberFormat(NUM_LOCALES[formatLang]);

/** `export let` + reassignment: ESM live bindings hand the fresh instances to
 *  every importer without touching the views */
export let compact = makeCompact();
export let plain = makePlain();

/** point the number formats at a language (idempotent) */
export function setLocale(lang: FormatLang): void {
  formatLang = lang;
  compact = makeCompact();
  plain = makePlain();
}

export function getLocale(): FormatLang {
  return formatLang;
}

let rigTzOffsetSec: number | null = null;

/** Set the rig's UTC offset (seconds east of UTC); null/undefined restores
 *  the browser-local fallback. */
export function setRigTzOffset(sec: number | null | undefined): void {
  rigTzOffsetSec =
    typeof sec === "number" && Number.isFinite(sec)
      ? Math.max(-18 * 3600, Math.min(18 * 3600, Math.round(sec)))
      : null;
}

export function getRigTzOffset(): number | null {
  return rigTzOffsetSec;
}

const pad2 = (n: number): string => String(n).padStart(2, "0");

export function fmtNum(v: number | null | undefined, digits = 1): string {
  // Infinity.toFixed prints «Infinity» on the screen: non-finite is «no data»
  if (v === null || v === undefined || !Number.isFinite(v)) return "—";
  return v.toFixed(digits);
}

/** integer counters and token counts: rounded to whole units with digit
 *  separators («1 234 567»); counters are whole on the wire, a stray
 *  fraction is a rounding artefact, not data */
export function fmtCount(v: number | null | undefined): string {
  return v == null || !Number.isFinite(v) ? "—" : plain.format(Math.round(v));
}

export function fmtContext(ctx: number | null | undefined): string {
  if (!ctx) return "—";
  // binary units: a «256k» model means 256×1024 tokens, so the divisor is
  // 1024, not 1000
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
  const u = UNITS[formatLang];
  if (wh >= 1000) return `${(wh / 1000).toFixed(2)} ${u.kWh}`;
  if (wh < 10) return `${wh.toFixed(1)} ${u.Wh}`;
  return `${wh.toFixed(0)} ${u.Wh}`;
}

/** energy split into its value and unit parts for stacked axis labels: the
 *  same ladder and decimals as fmtWh, but kept separate so a chart can put
 *  the unit on a second line; a no-data read carries «—» as the value with
 *  an empty unit (fmtWh prints the bare «—») */
export function fmtWhParts(wh: number | undefined): { value: string; unit: string } {
  if (wh === undefined || !Number.isFinite(wh)) return { value: "—", unit: "" };
  if (wh <= 0) return { value: "—", unit: "" };
  const u = UNITS[formatLang];
  if (wh >= 1000) return { value: (wh / 1000).toFixed(2), unit: u.kWh };
  if (wh < 10) return { value: wh.toFixed(1), unit: u.Wh };
  return { value: wh.toFixed(0), unit: u.Wh };
}

/** a duration carried in milliseconds (decode time): hours above one, minutes
 *  above one, seconds below — the same resolution ladder as fmtDuration */
export function fmtHours(ms: number | undefined): string {
  if (ms === undefined || !Number.isFinite(ms) || ms <= 0) return "—";
  const u = UNITS[formatLang];
  const h = ms / 3_600_000;
  if (h >= 1) return `${h.toFixed(1)} ${u.h}`;
  const m = ms / 60_000;
  return m >= 1 ? `${m.toFixed(0)} ${u.min}` : `${Math.round(ms / 1000)} ${u.s}`;
}

/** x-axis label of a stats bucket: a date for the daily buckets, a time for
 *  the hourly ones. In the rig's zone when the API supplied its offset. */
export function bucketLabel(t: number, bucketSec: number): string {
  const loc = NUM_LOCALES[formatLang];
  if (rigTzOffsetSec != null) {
    const d = new Date((t + rigTzOffsetSec) * 1000);
    return bucketSec >= 86400
      ? d.toLocaleDateString(loc, { day: "numeric", month: "short", timeZone: "UTC" })
      : d.toLocaleTimeString(loc, { hour: "2-digit", minute: "2-digit", timeZone: "UTC" });
  }
  const d = new Date(t * 1000);
  return bucketSec >= 86400
    ? d.toLocaleDateString(loc, { day: "numeric", month: "short" })
    : d.toLocaleTimeString(loc, { hour: "2-digit", minute: "2-digit" });
}

/** YYYY-MM-DD in the rig's zone (or the browser's local zone as fallback) */
export function ymd(sec: number): string {
  if (rigTzOffsetSec != null) {
    const d = new Date((sec + rigTzOffsetSec) * 1000);
    return `${d.getUTCFullYear()}-${pad2(d.getUTCMonth() + 1)}-${pad2(d.getUTCDate())}`;
  }
  const d = new Date(sec * 1000);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

/** the inverse of ymd: midnight of that date in the rig's zone (or the
 *  browser's local zone as fallback); null for an invalid date string */
export function fromYmd(s: string): number | null {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(s);
  if (!m) return null;
  const y = Number(m[1]);
  const month = Number(m[2]);
  const day = Number(m[3]);
  if (rigTzOffsetSec != null) {
    const utc = Date.UTC(y, month - 1, day);
    const check = new Date(utc);
    if (
      check.getUTCFullYear() !== y ||
      check.getUTCMonth() !== month - 1 ||
      check.getUTCDate() !== day
    ) {
      return null;
    }
    return Math.floor(utc / 1000) - rigTzOffsetSec;
  }
  const d = new Date(y, month - 1, day);
  if (d.getFullYear() !== y || d.getMonth() !== month - 1 || d.getDate() !== day) {
    return null;
  }
  return Math.floor(d.getTime() / 1000);
}

/** duration in seconds: days+hours, hours+minutes, minutes+seconds or bare
 *  seconds (the unit suffixes come from the per-language table) — the
 *  seconds stay inside the minute range (stage timings and generation times
 *  are read at that resolution) */
export function fmtDuration(sec: number | null | undefined): string {
  if (sec === null || sec === undefined || !Number.isFinite(sec)) return "—";
  const u = UNITS[formatLang];
  const s = Math.max(0, Math.round(sec));
  const d = Math.floor(s / 86400);
  const h = Math.floor((s % 86400) / 3600);
  const m = Math.floor((s % 3600) / 60);
  if (d > 0) return `${d} ${u.d} ${h} ${u.h}`;
  if (h > 0) return `${h} ${u.h} ${m} ${u.min}`;
  if (m > 0) return `${m} ${u.min} ${s % 60} ${u.s}`;
  return `${s} ${u.s}`;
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
  return new Date(epochSec * 1000).toLocaleTimeString(NUM_LOCALES[formatLang]);
}

/** money: $100+ rounds, $1+ two decimals, cents four */
export function fmtUsd(v: number | undefined): string {
  if (v === undefined || !Number.isFinite(v)) return "—";
  return `$${v >= 100 ? v.toFixed(0) : v >= 1 ? v.toFixed(2) : v.toFixed(4)}`;
}
