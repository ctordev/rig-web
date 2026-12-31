// Formatting helpers shared by the views — the vanilla UI's display strings
// and number formats, kept byte-identical for the Russian product strings
// (plan §12.1 parity). Leaf module: no imports, no React.

export function fmtNum(v: number | null | undefined, digits = 1): string {
  // non-finite is «no data»; trailing zeros are stripped («1.0» -> «1»),
  // the vanilla display convention
  if (v === null || v === undefined || typeof v !== "number" || !Number.isFinite(v)) return "—";
  let s = v.toFixed(digits);
  if (s.indexOf(".") >= 0) s = s.replace(/0+$/, "").replace(/\.$/, "");
  return s;
}

export function fmtInt(v: number | null | undefined): string {
  if (v === null || v === undefined || typeof v !== "number" || !Number.isFinite(v)) return "—";
  return String(v);
}

/** RFC3339 timestamp -> the localized date-time of the vanilla tables */
export function fmtTime(rfc3339: string | null | undefined): string {
  if (!rfc3339) return "—";
  const d = new Date(rfc3339);
  if (Number.isNaN(d.getTime())) return String(rfc3339);
  return d.toLocaleString("ru-RU", {
    day: "2-digit",
    month: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  });
}

export function fmtBytes(n: number | null | undefined): string {
  if (typeof n !== "number" || !Number.isFinite(n)) return "—";
  if (n >= 1048576) return fmtNum(n / 1048576, 1) + " МиБ";
  if (n >= 1024) return fmtNum(n / 1024, 1) + " КиБ";
  return fmtInt(n) + " Б";
}

export const STATUS_RU: Record<string, string> = {
  up: "работает",
  degraded: "деградация",
  down: "недоступен",
  misconfigured: "настроен неверно",
};

export function statusText(s: string | null | undefined): string {
  return (s && STATUS_RU[s]) || s || "—";
}

/** the SSE connection states of the «поток: …» pill (plan §12.1, sse.js) */
export const SSE_STATE_RU: Record<string, string> = {
  connecting: "поток: подключение",
  live: "поток: активен",
  reconnecting: "поток: переподключение",
  closed: "поток: отключён",
};

export function sseStateText(state: string): string {
  return SSE_STATE_RU[state] || "поток: " + state;
}

/** The quiet build-version badge text (VERSION-CORE batch, owner directive
 *  2026-12-31): «v1.2.0», or «v1.2.0 (abc1234)» when the build carries a
 *  commit; the empty string when the payload has no version — the badge
 *  renders nothing then (the wire fields are omitempty). */
export function versionBadgeText(version?: string | null, commit?: string | null): string {
  const v = (version ?? "").trim();
  if (!v) return "";
  const c = (commit ?? "").trim();
  return c ? "v" + v + " (" + c + ")" : "v" + v;
}

/** The newest sample only, and only when it is a real number: a trailing
 *  null means «no reading now», not «show the last value we ever saw». */
export function lastValue(values: ArrayLike<number | null | undefined> | null | undefined): number | null {
  if (!values || values.length === 0) return null;
  const v = values[values.length - 1];
  return typeof v === "number" && Number.isFinite(v) ? v : null;
}
