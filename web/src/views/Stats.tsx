// Stats: usage and cost from the persistent journal (server/collectors/usage.py).
// Period chips + a manual date range; stacked bar charts per bucket (tokens,
// ₽, energy) — clicking a day column drills into that day hour by hour («Назад»
// returns); fresh and reused (cache-hit) tokens are separate numbers everywhere;
// a per-model table, an editable price list with a dedicated cached-token price
// (cost is recomputed retroactively on read) and a journal reset.

import { useCallback, useEffect, useRef, useState } from "react";
import {
  errorText,
  fetchStats,
  fmtClock,
  fmtUsd,
  resetStats,
  savePrices,
  storageGet,
  storageRemove,
  storageSet,
  usePoll,
  type Prices,
  type StatsRange,
  type StatsResponse,
  type StatsWindow,
} from "../api";
import { Badge, Card, Stats as StatRow } from "../components/ui";
import { C } from "../palette";

// phone breakpoint for the bar labels; a change listener (not a matchMedia
// read in render) so the label density follows rotations/resizes
function useNarrow(query = "(max-width: 700px)"): boolean {
  const [narrow, setNarrow] = useState(() => window.matchMedia(query).matches);
  useEffect(() => {
    const mq = window.matchMedia(query);
    const onChange = () => setNarrow(mq.matches);
    mq.addEventListener("change", onChange);
    return () => mq.removeEventListener("change", onChange);
  }, [query]);
  return narrow;
}

const WINDOWS: { id: StatsWindow; label: string }[] = [
  { id: "day", label: "Сутки" },
  { id: "week", label: "Неделя" },
  { id: "month", label: "Месяц" },
  { id: "all", label: "Всё" },
];

// approximate public API prices ($ per 1M tokens: fresh prompt / cached prompt
// / output) — a starting point, every field stays editable and is applied to
// the whole history retroactively
const PRESETS: Prices[] = [
  { label: "deepseek-v3", price_in_usd: 0.27, price_cached_usd: 0.07, price_out_usd: 1.1, usd_rub: 90, tariff_rub_kwh: 6 },
  { label: "gpt-4o-mini", price_in_usd: 0.15, price_cached_usd: 0.0375, price_out_usd: 0.6, usd_rub: 90, tariff_rub_kwh: 6 },
  { label: "gpt-4o", price_in_usd: 2.5, price_cached_usd: 1.25, price_out_usd: 10, usd_rub: 90, tariff_rub_kwh: 6 },
  { label: "claude-sonnet", price_in_usd: 3, price_cached_usd: 0.3, price_out_usd: 15, usd_rub: 90, tariff_rub_kwh: 6 },
  { label: "llama-3.3-70b", price_in_usd: 0.61, price_cached_usd: 0.61, price_out_usd: 0.87, usd_rub: 90, tariff_rub_kwh: 6 },
];

// ------------------------------------------------------------------ formats

const compact = new Intl.NumberFormat("ru-RU", { notation: "compact", maximumFractionDigits: 1 });
const plain = new Intl.NumberFormat("ru-RU");

function fmtRub(v: number | undefined): string {
  if (v === undefined || !Number.isFinite(v)) return "—";
  return `${v >= 100 ? plain.format(Math.round(v)) : v.toFixed(2)} ₽`;
}

function fmtWh(wh: number | undefined): string {
  if (wh === undefined || !Number.isFinite(wh)) return "—";
  if (wh <= 0) return "—";
  if (wh >= 1000) return `${(wh / 1000).toFixed(2)} кВт·ч`;
  if (wh < 10) return `${wh.toFixed(1)} Вт·ч`;
  return `${wh.toFixed(0)} Вт·ч`;
}

function fmtHours(ms: number | undefined): string {
  if (ms === undefined || !Number.isFinite(ms) || ms <= 0) return "—";
  const h = ms / 3_600_000;
  if (h >= 1) return `${h.toFixed(1)} ч`;
  const m = ms / 60_000;
  return m >= 1 ? `${m.toFixed(0)} мин` : `${Math.round(ms / 1000)} с`;
}

function bucketLabel(t: number, bucketSec: number): string {
  const d = new Date(t * 1000);
  return bucketSec >= 86400
    ? d.toLocaleDateString("ru-RU", { day: "numeric", month: "short" })
    : d.toLocaleTimeString("ru-RU", { hour: "2-digit", minute: "2-digit" });
}

/** local YYYY-MM-DD for <input type="date"> */
function ymd(sec: number): string {
  const d = new Date(sec * 1000);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
}

function fromYmd(s: string): number | null {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(s)) return null;
  const t = new Date(`${s}T00:00:00`).getTime() / 1000;
  return Number.isFinite(t) ? t : null;
}

// --------------------------------------------------------------------- bars

interface Series {
  label: string;
  color: string;
  values: number[];
  /** bars stack; lines overlay the same scale (e.g. savings next to costs) */
  kind?: "bar" | "line";
}

/** ~4 gridlines at round steps (1/2/5 × 10^n) with the top rounded up */
function niceScale(max: number): { top: number; step: number } {
  if (!(max > 0)) return { top: 1, step: 0.25 };
  const pow = 10 ** Math.floor(Math.log10(max / 4));
  const m = max / 4 / pow;
  const step = (m <= 1 ? 1 : m <= 2 ? 2 : m <= 5 ? 5 : 10) * pow;
  return { top: Math.ceil(max / step) * step, step };
}

/**
 * Column chart with a real Y scale: round gridlines with labels, a dashed
 * average line over buckets that have data, value labels above the columns
 * when there are few of them, a hover crosshair + tooltip listing every
 * series (the native <title> could not compete), and an optional click
 * action per column (day drill-down). Small series stay visible thanks to a
 * minimum bar height — the exact value is in the tooltip.
 */
function Bars({
  series,
  labels,
  fmt,
  onBarClick,
  clickHint,
  extra,
  showAvg = true,
}: {
  series: Series[];
  labels: string[];
  fmt: (v: number) => string;
  onBarClick?: (i: number) => void;
  clickHint?: string;
  /** extra tooltip lines for bucket i */
  extra?: (i: number) => string[];
  showAvg?: boolean;
}) {
  const [hover, setHover] = useState<number | null>(null);
  const bars = series.filter((s) => s.kind !== "line");
  const lines = series.filter((s) => s.kind === "line");
  const totals = labels.map((_, i) => bars.reduce((s, x) => s + (x.values[i] ?? 0), 0));
  const max = Math.max(0, ...totals, ...lines.flatMap((s) => s.values));
  const { top, step } = niceScale(max);
  const ticks: number[] = [];
  for (let v = step; v <= top + step / 2; v += step) ticks.push(v);
  const n = Math.max(labels.length, 1);
  const bw = 100 / n;
  const pad = Math.min(bw * 0.15, 0.9);
  // eight labels across on desktop, six on phones — «05.12» at 12 px clips
  // in a ~260 px plot; the breakpoint arrives through a change listener
  const narrow = useNarrow();
  const every = Math.max(1, Math.ceil(n / (narrow ? 6 : 8)));
  // average of the bucket sums over buckets that actually have data
  const activeN = totals.filter((t) => t > 0).length;
  const avg = showAvg && activeN > 0 ? totals.reduce((s, t) => s + t, 0) / activeN : 0;
  const y = (v: number) => 100 - (Math.min(v, top) / top) * 100;
  const tipLeft = hover === null ? 0 : (hover + 0.5) * bw;
  const tipShift = tipLeft < 34 ? "0" : tipLeft > 66 ? "-100%" : "-50%";
  return (
    <div className="bars">
      <div className="bars-plot">
        <div className="bars-grid mono">
          {ticks.map((v) => (
            <span key={v} style={{ bottom: `${(v / top) * 100}%` }}>
              {fmt(v)}
            </span>
          ))}
        </div>
        <div className="bars-canvas" onMouseLeave={() => setHover(null)}>
          <svg className="bars-svg" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden>
            {ticks.map((v) => (
              <line key={v} x1="0" y1={y(v)} x2="100" y2={y(v)} className="bars-gridline" vectorEffect="non-scaling-stroke" />
            ))}
            <line x1="0" y1="0.5" x2="100" y2="0.5" className="bars-topline" vectorEffect="non-scaling-stroke" />
            {hover !== null && <rect x={hover * bw} y="0" width={bw} height="100" className="bars-hover" />}
            {labels.map((_, i) => (
              <g key={i}>
                {(() => {
                  let acc = 0;
                  return bars.map((s) => {
                    const v = s.values[i] ?? 0;
                    if (v <= 0) return null;
                    const h = Math.min(Math.max((v / top) * 100, 1.6), 100 - acc);
                    acc += h;
                    return (
                      <rect key={s.label} x={i * bw + pad} y={100 - acc} width={Math.max(bw - pad * 2, 0.4)} height={h} fill={s.color} />
                    );
                  });
                })()}
              </g>
            ))}
            {avg > 0 && (
              <line x1="0" y1={y(avg)} x2="100" y2={y(avg)} className="bars-avg" vectorEffect="non-scaling-stroke" />
            )}
            {lines.map((s) => {
              // skip the dead zero stretch at the edges: a ledger that starts
              // mid-period would otherwise draw a flat line along the axis
              const nz = s.values.map((v, i) => (v > 0 ? i : -1)).filter((i) => i >= 0);
              if (nz.length === 0) return null;
              const pts: string[] = [];
              for (let i = nz[0]; i <= nz[nz.length - 1]; i++) {
                pts.push(`${(i + 0.5) * bw},${y(s.values[i] ?? 0)}`);
              }
              return (
                <polyline key={s.label} points={pts.join(" ")} className="bars-line" stroke={s.color} vectorEffect="non-scaling-stroke" />
              );
            })}
            {labels.map((_, i) => (
              <rect
                key={`hit${i}`}
                className={`bars-hit${onBarClick ? " bars-hit-act" : ""}`}
                x={i * bw}
                y={0}
                width={bw}
                height={100}
                fill="transparent"
                onMouseEnter={() => setHover(i)}
                // touch has no hover: a tap shows the tooltip on charts
                // without a drill-down, and a second tap hides it again
                onClick={() =>
                  onBarClick ? onBarClick(i) : setHover((h) => (h === i ? null : i))
                }
              />
            ))}
          </svg>
          {n <= 14 &&
            totals.map((t, i) =>
              t > 0 ? (
                <span key={i} className="bars-val mono" style={{ left: `${(i + 0.5) * bw}%`, bottom: `calc(${(t / top) * 100}% + 3px)` }}>
                  {fmt(t)}
                </span>
              ) : null
            )}
          {hover !== null && hover < labels.length && (
            <div className="bars-tip" style={{ left: `${tipLeft}%`, transform: `translateX(${tipShift})` }}>
              <div className="bars-tip-title">
                {labels[hover]}
                {onBarClick && clickHint ? ` — ${clickHint}` : ""}
              </div>
              {bars.map((s) => (
                <div key={s.label} className="bars-tip-row">
                  <i style={{ background: s.color }} />
                  <span>{s.label}</span>
                  <b className="mono">{fmt(s.values[hover] ?? 0)}</b>
                </div>
              ))}
              {lines.map((s) => (
                <div key={s.label} className="bars-tip-row">
                  <i className="bars-tip-line" style={{ background: s.color }} />
                  <span>{s.label}</span>
                  <b className="mono">{fmt(s.values[hover] ?? 0)}</b>
                </div>
              ))}
              {bars.length > 1 && (
                <div className="bars-tip-row bars-tip-sum">
                  <span>итого</span>
                  <b className="mono">{fmt(totals[hover] ?? 0)}</b>
                </div>
              )}
              {extra?.(hover).map((row, k) => (
                <div key={k} className="bars-tip-extra">
                  {row}
                </div>
              ))}
            </div>
          )}
        </div>
      </div>
      <div className="bars-x mono">
        {labels.map((lab, i) => (
          <span key={i} className="bars-xi">{i % every === 0 ? lab : ""}</span>
        ))}
      </div>
      <div className="bars-legend">
        {series.map((s) => (
          <span key={s.label}>
            <i className={s.kind === "line" ? "bars-legend-line" : ""} style={{ background: s.color }} />
            {s.label}
          </span>
        ))}
        {avg > 0 && (
          <span>
            <i className="bars-legend-line" style={{ background: "var(--text-faint)" }} />
            в среднем {fmt(avg)}
          </span>
        )}
      </div>
    </div>
  );
}

// -------------------------------------------------------------------- form

type PriceForm = Record<keyof Prices, string>;

/** everything but the text label — the numeric fields the form edits */
type NumericPriceKey = Exclude<keyof Prices, "label">;

const FIELDS: { key: NumericPriceKey; label: string; step: string }[] = [
  { key: "price_in_usd", label: "prompt $/M", step: "0.01" },
  { key: "price_cached_usd", label: "reused $/M", step: "0.01" },
  { key: "price_out_usd", label: "вывод $/M", step: "0.01" },
  { key: "usd_rub", label: "₽ / $", step: "0.1" },
  { key: "tariff_rub_kwh", label: "₽ / кВт·ч", step: "0.01" },
];

function toForm(p: Prices): PriceForm {
  return {
    label: p.label,
    price_in_usd: String(p.price_in_usd),
    price_cached_usd: String(p.price_cached_usd),
    price_out_usd: String(p.price_out_usd),
    usd_rub: String(p.usd_rub),
    tariff_rub_kwh: String(p.tariff_rub_kwh),
  };
}

// --------------------------------------------------------------------- view

export function Stats() {
  // the period: a preset chip or a manual/drilled custom range; the custom
  // range survives a reload (localStorage)
  const [range, setRange] = useState<StatsRange | null>(() => {
    try {
      const r = JSON.parse(storageGet("rigweb.statsRange") || "null");
      if (r && Number.isFinite(r.from) && Number.isFinite(r.to) && r.to > r.from) return r;
    } catch {
      /* nothing stored */
    }
    return null;
  });
  const [win, setWin] = useState<StatsWindow>(() => {
    const saved = storageGet("rigweb.statsWindow");
    if (saved === "custom") return range ? "custom" : "week";
    return saved === "day" || saved === "month" || saved === "all" || saved === "week" ? saved : "week";
  });
  useEffect(() => {
    storageSet("rigweb.statsWindow", win);
  }, [win]);
  // cumulative charts: each bucket shows the running total over the period
  const [cum, setCum] = useState(() => storageGet("rigweb.statsCum") === "1");
  useEffect(() => {
    storageSet("rigweb.statsCum", cum ? "1" : "0");
  }, [cum]);
  // when off, reused (cache-hit) tokens drop out of the charts, the cost and
  // the table: fresh + output only. Display mode — the journal and the price
  // list stay untouched.
  const [reusedOn, setReusedOn] = useState(() => storageGet("rigweb.statsReused") !== "0");
  useEffect(() => {
    storageSet("rigweb.statsReused", reusedOn ? "1" : "0");
  }, [reusedOn]);

  // the <input type="date"> pair — kept in sync with the applied range
  const [draftFrom, setDraftFrom] = useState(() => (range ? ymd(range.from) : ymd(Date.now() / 1000 - 6 * 86400)));
  const [draftTo, setDraftTo] = useState(() => (range ? ymd(range.to - 60) : ymd(Date.now() / 1000)));
  // where «Назад» returns after a day drill-down
  const [backTo, setBackTo] = useState<{ win: StatsWindow; range: StatsRange | null } | null>(null);

  const [data, setData] = useState<StatsResponse | null>(null);
  const [error, setError] = useState<string | null>(null);

  const [form, setForm] = useState<PriceForm | null>(null);
  const dirty = useRef(false);
  const [saving, setSaving] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  const [confirmReset, setConfirmReset] = useState(false);

  // one timer for the save/reset message: a newer message replaces the
  // pending clear instead of stacking timers; successes clear in 2.5 s,
  // errors hold 10 s — an error nobody can read flashes by unnoticed
  const msgTimer = useRef(0);
  useEffect(() => () => window.clearTimeout(msgTimer.current), []);
  const showMsg = useCallback((text: string, ms: number) => {
    setMsg(text);
    window.clearTimeout(msgTimer.current);
    msgTimer.current = window.setTimeout(() => setMsg(null), ms);
  }, []);

  // a fast period switch can resolve an older fetch last: only the newest
  // request may touch the state, or a stale answer overwrites the fresh
  // one for up to the whole poll interval
  const loadSeq = useRef(0);

  const load = useCallback((signal?: AbortSignal, isCurrent?: () => boolean) => {
    const r = win === "custom" ? range : null;
    if (win === "custom" && !r) return;
    const seq = ++loadSeq.current;
    return fetchStats(win, r, { signal })
      .then((d) => {
        if (signal?.aborted || (isCurrent && !isCurrent()) || seq !== loadSeq.current) return;
        setData(d);
        setError(null);
        if (!dirty.current) setForm(toForm(d.prices));
      })
      .catch((e) => {
        if (signal?.aborted || (isCurrent && !isCurrent()) || seq !== loadSeq.current) return;
        setError(errorText(e));
      });
  }, [win, range]);

  // period changes reload immediately; the interval uses the latest closure
  // through usePoll's ref
  useEffect(() => {
    load();
  }, [load]);
  usePoll((signal, isCurrent) => load(signal, isCurrent), 10_000, { immediate: false });

  // ---------------------------------------------------------------- period

  const applyRange = (fStr = draftFrom, tStr = draftTo) => {
    const nowS = Math.floor(Date.now() / 1000);
    let f = fromYmd(fStr);
    let t = fromYmd(tStr);
    if (f === null) f = nowS - 7 * 86400;
    if (t === null) t = nowS;
    if (t < f) {
      const s = f;
      f = t;
      t = s;
    }
    // the «to» day is inclusive: the range ends at the start of the next day;
    // clamped to now, not past it — an open day's range must not carry the
    // upcoming hour's empty bucket onto the axis
    const r = { from: f, to: Math.min(t + 86400, nowS) };
    setRange(r);
    setWin("custom");
    setBackTo(null);
    storageSet("rigweb.statsRange", JSON.stringify(r));
  };

  const selectWindow = (id: StatsWindow) => {
    if (id === "custom") {
      applyRange();
      return;
    }
    setWin(id);
    setRange(null);
    setBackTo(null);
    storageRemove("rigweb.statsRange");
  };

  // click on a day column: open that day hour by hour
  const drillDay = (t: number) => {
    setBackTo({ win, range });
    const r = { from: t, to: t + (data?.bucket_sec ?? 86400) };
    setRange(r);
    setWin("custom");
    setDraftFrom(ymd(t));
    setDraftTo(ymd(t + 86400 - 60));
    storageSet("rigweb.statsRange", JSON.stringify(r));
  };

  const back = () => {
    const p = backTo;
    if (!p) return;
    setWin(p.win);
    setRange(p.range);
    if (p.range) {
      storageSet("rigweb.statsRange", JSON.stringify(p.range));
      setDraftFrom(ymd(p.range.from));
      setDraftTo(ymd(p.range.to - 60));
    } else {
      storageRemove("rigweb.statsRange");
    }
    setBackTo(null);
  };

  // ----------------------------------------------------------------- price

  const applyPreset = (label: string) => {
    const p = PRESETS.find((x) => x.label === label);
    if (!p) return;
    dirty.current = true;
    setForm(toForm({ ...p, usd_rub: Number(form?.usd_rub ?? p.usd_rub), tariff_rub_kwh: Number(form?.tariff_rub_kwh ?? p.tariff_rub_kwh) }));
  };

  const onSave = async () => {
    if (!form) return;
    const patch: Partial<Prices> = { label: form.label };
    for (const f of FIELDS) {
      // an emptied field means "keep the saved value", not 0: Number("") is
      // 0, and a zero sent in the patch would silently null the price with
      // a retroactive recount of the whole history
      const raw = form[f.key].trim();
      if (raw === "") continue;
      const v = Number(raw);
      if (Number.isFinite(v)) patch[f.key] = v;
    }
    setSaving(true);
    try {
      const next = await savePrices(patch);
      dirty.current = false;
      setForm(toForm(next));
      showMsg("сохранено", 2500);
      load();
    } catch (e) {
      showMsg(errorText(e), 10_000);
    } finally {
      setSaving(false);
    }
  };

  // ----------------------------------------------------------------- reset

  const onReset = async () => {
    try {
      await resetStats();
      setConfirmReset(false);
      showMsg("журнал очищен", 2500);
      load();
    } catch (e) {
      showMsg(errorText(e), 10_000);
    }
  };

  // per-model reset: only that model's requests; energy is whole-rig and stays.
  // K3: key by model_raw (the display name is "—" for unnamed rows)
  const [confirmRow, setConfirmRow] = useState<string | null>(null);
  const onResetModel = async (modelRaw: string, label: string) => {
    if (typeof modelRaw !== "string") {
      showMsg("сервер не отдал ключ модели; обновите страницу", 10_000);
      return;
    }
    try {
      await resetStats(modelRaw);
      setConfirmRow(null);
      showMsg(`журнал «${label}» удалён`, 2500);
      load();
    } catch (e) {
      showMsg(errorText(e), 10_000);
    }
  };

  // ------------------------------------------------------------------ view

  const totals = data?.totals;
  const buckets = data ?? null;
  const bucketSec = data?.bucket_sec ?? 3600;
  const labels = buckets ? buckets.buckets.map((b) => bucketLabel(b.t, bucketSec)) : [];
  const cachePct = totals && totals.prompt_tokens > 0 ? Math.round((totals.reused / totals.prompt_tokens) * 100) : 0;
  const prices = data?.prices;
  const nowSec = Date.now() / 1000;
  // average power over the time the collectors actually measured (measured_sec
  // from the ledger): the journal starts somewhere inside the window, so the
  // wall-clock width of the window would understate the power
  const measuredH = (totals?.measured_sec ?? 0) / 3600;
  const avgW = totals && measuredH > 0 ? (totals.energy_wh.gpu + totals.energy_wh.cpu) / measuredH : 0;
  const noData = data !== null && data.first_ts === null;
  // day columns of daily charts open that day hour by hour
  const canDrill = bucketSec >= 86400;
  const onDayClick = canDrill ? (i: number) => drillDay(buckets!.buckets[i].t) : undefined;
  const today = ymd(nowSec);
  // «Накопительно»: running totals instead of per-bucket values
  const maybeCum = (a: number[]): number[] => {
    if (!cum) return a;
    let acc = 0;
    return a.map((v) => (acc += v));
  };
  // speed comes from the rolling last-1000-uses window, not the selected one
  const speedBy = new Map((data?.speeds ?? []).map((s) => [s.model_raw ?? s.model, s]));
  // cost recomputed client-side so the «reused» toggle can drop cached
  // tokens: mirrors _usd_for on the server (fresh·in + reused·cached +
  // output·out), so with the toggle on the numbers match the API's
  const costUsd = (fresh: number, reused: number, out: number) =>
    (fresh * (prices?.price_in_usd ?? 0) +
      (reusedOn ? reused * (prices?.price_cached_usd ?? 0) : 0) +
      out * (prices?.price_out_usd ?? 0)) /
      1e6;

  return (
    <div className="stats-view">
      {error && <div className="hint tone-err">{error}</div>}

      <div className="dash-toolbar">
        <span className="dash-toolbar-label">период</span>
        {WINDOWS.map((w) => (
          <button
            key={w.id}
            type="button"
            className={`chip${win === w.id ? " chip-active" : ""}`}
            onClick={() => selectWindow(w.id)}
          >
            {w.label}
          </button>
        ))}
        <button
          type="button"
          className={`chip${win === "custom" ? " chip-active" : ""}`}
          onClick={() => selectWindow("custom")}
        >
          Диапазон
        </button>
        {win === "custom" && (
          <span className="range-edit">
            <input
              type="date"
              className="field field-date"
              value={draftFrom}
              max={today}
              onChange={(e) => {
                setDraftFrom(e.target.value);
                applyRange(e.target.value, draftTo);
              }}
            />
            <span className="range-arrow">→</span>
            <input
              type="date"
              className="field field-date"
              value={draftTo}
              max={today}
              onChange={(e) => {
                setDraftTo(e.target.value);
                applyRange(draftFrom, e.target.value);
              }}
            />
            {backTo && (
              <button type="button" className="btn btn-sm" onClick={back}>
                ← Назад
              </button>
            )}
          </span>
        )}
        <button
          type="button"
          className={`chip${cum ? " chip-active" : ""}`}
          onClick={() => setCum((c) => !c)}
          title="Каждый столбец — сумма с начала периода по этот час/день включительно, а не значение за сам интервал: сколько накопилось к этому моменту"
        >
          Накопительно
        </button>
        <label className="switch">
          <input
            type="checkbox"
            checked={reusedOn}
            onChange={(e) => setReusedOn(e.target.checked)}
          />
          <span className="switch-track">
            <span className="switch-knob" />
          </span>
          reused в учёте
        </label>
      </div>

      <div className="stats-grid">
        <Card title="Использование">
          <StatRow
            items={[
              { label: "запросы", value: totals ? plain.format(totals.requests) : "—" },
              { label: "prompt fresh", value: totals ? compact.format(totals.fresh) : "—", tone: "accent" },
              ...(reusedOn
                ? [{ label: "prompt reused", value: totals ? `${compact.format(totals.reused)} · ${cachePct} %` : "—" }]
                : []),
              { label: "токены вывода", value: totals ? compact.format(totals.output_tokens) : "—" },
              { label: "генерация", value: fmtHours(totals?.decode_ms) },
            ]}
          />
          {noData ? (
            <div className="hint">нет данных — журнал пуст</div>
          ) : (
            <Bars
              labels={labels}
              fmt={(v) => compact.format(v)}
              onBarClick={onDayClick}
              clickHint="открыть по часам"
              showAvg={!cum}
              extra={(i) => {
                const b = buckets?.buckets[i];
                if (!b) return [];
                return [`запросы: ${plain.format(b.requests)}`];
              }}
              // series colors are palette constants, not the CSS accents:
              // after the Strata restyle --accent and --green are the same
              // emerald, and fresh+output stacked in one color read as a
              // single series (the dark cache gray disappeared the same way)
              series={[
                ...(reusedOn
                  ? [{ label: "reused (кэш)", color: C.dim, values: maybeCum(buckets?.buckets.map((b) => b.reused) ?? []) }]
                  : []),
                { label: "prompt fresh", color: C.blue, values: maybeCum(buckets?.buckets.map((b) => b.fresh) ?? []) },
                { label: "вывод", color: C.green, values: maybeCum(buckets?.buckets.map((b) => b.output) ?? []) },
              ]}
            />
          )}
        </Card>

        <Card title="Стоимость">
          <StatRow
            items={[
              { label: "эквивалент API", value: totals ? fmtUsd(costUsd(totals.fresh, totals.reused, totals.output_tokens)) : "—", tone: "accent" },
              {
                label: "в рублях",
                value: totals && prices ? fmtRub(costUsd(totals.fresh, totals.reused, totals.output_tokens) * prices.usd_rub) : "—",
              },
              ...(reusedOn
                ? [
                    {
                      label: "экономия на кэше",
                      value: fmtRub(totals && prices ? totals.cache_saved_usd * prices.usd_rub : undefined),
                      tone: "ok" as const,
                    },
                  ]
                : []),
              { label: "электричество", value: fmtRub(totals?.energy_rub), tone: "warn" },
            ]}
          />
          {noData ? (
            <div className="hint">нет данных — журнал пуст</div>
          ) : (
            <Bars
              labels={labels}
              fmt={fmtRub}
              onBarClick={onDayClick}
              clickHint="открыть по часам"
              showAvg={!cum}
              series={[
                {
                  label: "API ₽",
                  color: "var(--violet)",
                  values: maybeCum(buckets?.buckets.map((b) => costUsd(b.fresh, b.reused, b.output) * (prices?.usd_rub ?? 0)) ?? []),
                },
                {
                  label: "свет ₽",
                  color: "var(--amber)",
                  values: maybeCum(buckets?.buckets.map((b) => ((b.gpu_wh + b.cpu_wh) / 1000) * (prices?.tariff_rub_kwh ?? 0)) ?? []),
                },
                ...(reusedOn
                  ? [
                      {
                        label: "экономия на кэше ₽",
                        color: "var(--green)",
                        kind: "line" as const,
                        values: maybeCum(buckets?.buckets.map((b) => b.saved_usd * (prices?.usd_rub ?? 0)) ?? []),
                      },
                    ]
                  : []),
              ]}
            />
          )}
        </Card>

        <Card title="Энергия">
          <StatRow
            items={[
              { label: "GPU", value: fmtWh(totals?.energy_wh.gpu) },
              { label: "CPU", value: fmtWh(totals?.energy_wh.cpu) },
              { label: "средняя мощность", value: avgW > 0 ? `${avgW.toFixed(0)} Вт` : "—" },
            ]}
          />
          {noData ? (
            <div className="hint">нет данных — журнал пуст</div>
          ) : (
            <Bars
              labels={labels}
              fmt={(v) => fmtWh(v)}
              onBarClick={onDayClick}
              clickHint="открыть по часам"
              showAvg={!cum}
              extra={(i) => {
                const b = buckets?.buckets[i];
                if (!b) return [];
                const wh = b.gpu_wh + b.cpu_wh;
                return wh > 0 && b.measured_sec > 0
                  ? [`средняя мощность: ${(wh / (b.measured_sec / 3600)).toFixed(0)} Вт · ${((b.gpu_wh / wh) * 100).toFixed(0)} % GPU`]
                  : [];
              }}
              series={[
                { label: "GPU", color: "var(--violet)", values: maybeCum(buckets?.buckets.map((b) => b.gpu_wh) ?? []) },
                { label: "CPU", color: "var(--accent)", values: maybeCum(buckets?.buckets.map((b) => b.cpu_wh) ?? []) },
              ]}
            />
          )}
        </Card>

        <Card title="По моделям" className="stats-wide">
          {data && data.by_model.length > 0 ? (
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>модель</th>
                    <th className="num">запросы</th>
                    <th className="num">prompt fresh</th>
                    {reusedOn && <th className="num">prompt reused</th>}
                    <th className="num">вывод</th>
                    <th className="num">генерация</th>
                    <th className="num" title="путь GEN: запросы без перекрыва, окно — до 1000 последних использований пути">соло</th>
                    <th className="num" title="путь слотов: суммарно по перекрывающимся потокам, окно — до 1000 последних использований пути">мульти</th>
                    <th className="num">API</th>
                    {reusedOn && <th className="num">экономия</th>}
                    <th className="num">последний</th>
                    <th></th>
                  </tr>
                </thead>
                <tbody>
                  {data.by_model.map((m, mi) => {
                    // An old/partially upgraded backend may omit model_raw.
                    // Never let that fall through to resetStats(undefined),
                    // which means a FULL journal wipe — disable the row reset.
                    const raw = typeof m.model_raw === "string" ? m.model_raw : null;
                    const sp = speedBy.get(raw ?? "");
                    // the config's starter is gone from the rig: the journal
                    // row stays, but reads as archived (dimmed + badge)
                    const inactive = m.active === false;
                    return (
                    <tr key={`${raw ?? m.model}-${mi}`} className={inactive ? "row-inactive" : undefined}>
                      <td className={inactive ? "cmd cmd-cell" : "cmd"}>
                        {inactive ? (
                          <>
                            <span className="cmd-name" title={m.model}>{m.model}</span>
                            <Badge tone="warn" title="стартер удалён с рига — конфигурация неактивна; строка живёт только в журнале">
                              неактивна
                            </Badge>
                          </>
                        ) : (
                          m.model
                        )}
                      </td>
                      <td className="num">{plain.format(m.requests)}</td>
                      <td className="num">{compact.format(m.fresh)}</td>
                      {reusedOn && <td className="num">{compact.format(m.reused)}</td>}
                      <td className="num">{compact.format(m.output)}</td>
                      <td className="num">{fmtHours(m.decode_ms)}</td>
                      <td
                        className="num"
                        title={sp && sp.tps_stream > 0 ? `путь GEN: один поток · окно — последние ${sp.solo_requests} использований` : undefined}
                      >
                        {sp && sp.tps_stream > 0 ? `${sp.tps_stream.toFixed(0)} t/s` : "—"}
                      </td>
                      <td
                        className="num"
                        title={sp && sp.tps > 0 ? `путь слотов: суммарно · окно — последние ${sp.multi_requests} использований` : undefined}
                      >
                        {sp && sp.tps > 0 ? `${sp.tps.toFixed(0)} t/s` : "—"}
                      </td>
                      <td className="num">{fmtUsd(costUsd(m.fresh, m.reused, m.output))}</td>
                      {reusedOn && <td className="num tone-ok">{prices ? fmtRub(m.saved_usd * prices.usd_rub) : "—"}</td>}
                      <td className="num mono">{fmtClock(m.last_ts)}</td>
                      <td className="num">
                        <button
                          type="button"
                          className={`btn btn-sm${raw !== null && confirmRow === raw ? " btn-danger" : ""}`}
                          disabled={raw === null}
                          title={raw === null
                            ? "сервер не отдал ключ модели — обновите страницу"
                            : undefined}
                          onClick={() => {
                            if (raw === null) return;
                            if (confirmRow === raw) onResetModel(raw, m.model);
                            else setConfirmRow(raw);
                          }}
                          onBlur={() => setConfirmRow((c) => (c === raw ? null : c))}
                        >
                          {raw !== null && confirmRow === raw ? "Точно?" : "Сброс"}
                        </button>
                      </td>
                    </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          ) : (
            <div className="hint">нет данных — журнал пуст</div>
          )}
        </Card>

        <Card title="Цены и тариф" className="stats-wide">
          <div className="price-form">
            <label className="field-wrap">
              пресет
              <select
                className="field field-wide"
                value={PRESETS.some((p) => p.label === form?.label) ? form?.label ?? "" : "__manual"}
                onChange={(e) => applyPreset(e.target.value)}
              >
                {PRESETS.map((p) => (
                  <option key={p.label} value={p.label}>
                    {p.label}
                  </option>
                ))}
                <option value="__manual">ручную</option>
              </select>
            </label>
            {FIELDS.map((f) => (
              <label className="field-wrap" key={f.key}>
                {f.label}
                <input
                  className="field"
                  type="number"
                  step={f.step}
                  value={form?.[f.key] ?? ""}
                  onChange={(e) => {
                    dirty.current = true;
                    setForm((prev) => (prev ? { ...prev, [f.key]: e.target.value } : prev));
                  }}
                />
              </label>
            ))}
            <button type="button" className="btn btn-primary" onClick={onSave} disabled={saving || !form}>
              {saving ? "…" : "Сохранить"}
            </button>
          </div>
          <div className="price-reset">
            {confirmReset ? (
              <>
                <button type="button" className="btn btn-danger" onClick={onReset}>
                  Точно удалить весь журнал?
                </button>{" "}
                <button type="button" className="btn" onClick={() => setConfirmReset(false)}>
                  Отмена
                </button>
              </>
            ) : (
              <button type="button" className="btn btn-danger" onClick={() => setConfirmReset(true)}>
                Сбросить метрики
              </button>
            )}
            {msg && <span className="price-msg">{msg}</span>}
          </div>
        </Card>
      </div>
    </div>
  );
}
