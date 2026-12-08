// Stats: usage and cost from the persistent journal (server/collectors/usage.py).
// Period chips + a manual date range; stacked bar charts per bucket (tokens,
// ₽, energy) — clicking a day column drills into that day hour by hour («Назад»
// returns); fresh and reused (cache-hit) tokens are separate numbers everywhere;
// a per-model table, an editable price list with a dedicated cached-token price
// (cost is recomputed retroactively on read) and a journal reset.

import { useCallback, useEffect, useRef, useState } from "react";
import {
  fetchStats,
  fmtClock,
  resetStats,
  savePrices,
  type Prices,
  type StatsRange,
  type StatsResponse,
  type StatsWindow,
} from "../api";
import { Card, Stats as StatRow } from "../components/ui";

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

function fmtUsd(v: number | undefined): string {
  if (v === undefined || !Number.isFinite(v)) return "—";
  return `$${v >= 100 ? v.toFixed(0) : v >= 1 ? v.toFixed(2) : v.toFixed(4)}`;
}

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
}

/**
 * Stacked SVG columns; the native <title> tooltip carries the exact values.
 * With onBarClick every column becomes clickable (day drill-down).
 */
function Bars({
  series,
  labels,
  fmt,
  onBarClick,
  clickHint,
}: {
  series: Series[];
  labels: string[];
  fmt: (v: number) => string;
  onBarClick?: (i: number) => void;
  clickHint?: string;
}) {
  const n = Math.max(labels.length, 1);
  const totals = labels.map((_, i) => series.reduce((s, x) => s + (x.values[i] ?? 0), 0));
  const max = Math.max(...totals, 0);
  const bw = 100 / n;
  const pad = Math.min(bw * 0.15, 0.9);
  const every = Math.max(1, Math.ceil(n / 8));
  return (
    <div className="bars">
      <div className="bars-head mono">{max > 0 ? fmt(max) : ""}</div>
      <svg className="bars-svg" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden>
        <line x1="0" y1="0.5" x2="100" y2="0.5" className="bars-topline" vectorEffect="non-scaling-stroke" />
        {labels.map((lab, i) => {
          let acc = 0;
          return (
            <g key={i}>
              {series.map((s) => {
                const v = s.values[i] ?? 0;
                if (v <= 0) return null;
                const h = (v / max) * 100;
                const y = 100 - acc - h;
                acc += h;
                return (
                  <rect key={s.label} x={i * bw + pad} y={y} width={Math.max(bw - pad * 2, 0.4)} height={h} fill={s.color}>
                    <title>{`${lab} · ${s.label}: ${fmt(v)}`}</title>
                  </rect>
                );
              })}
            </g>
          );
        })}
        {onBarClick &&
          labels.map((lab, i) => (
            <rect
              key={`hit${i}`}
              className="bars-hit"
              x={i * bw}
              y={0}
              width={bw}
              height={100}
              fill="transparent"
              onClick={() => onBarClick(i)}
            >
              <title>{clickHint ? `${lab} — ${clickHint}` : lab}</title>
            </rect>
          ))}
      </svg>
      <div className="bars-x mono">
        {labels.map((lab, i) => (
          <span key={i} className="bars-xi">{i % every === 0 ? lab : ""}</span>
        ))}
      </div>
      <div className="bars-legend">
        {series.map((s) => (
          <span key={s.label}>
            <i style={{ background: s.color }} />
            {s.label}
          </span>
        ))}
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
      const r = JSON.parse(localStorage.getItem("rigweb.statsRange") || "null");
      if (r && Number.isFinite(r.from) && Number.isFinite(r.to) && r.to > r.from) return r;
    } catch {
      /* nothing stored */
    }
    return null;
  });
  const [win, setWin] = useState<StatsWindow>(() => {
    const saved = localStorage.getItem("rigweb.statsWindow");
    if (saved === "custom") return range ? "custom" : "week";
    return saved === "day" || saved === "month" || saved === "all" || saved === "week" ? saved : "week";
  });
  useEffect(() => {
    localStorage.setItem("rigweb.statsWindow", win);
  }, [win]);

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

  const load = useCallback(() => {
    const r = win === "custom" ? range : null;
    if (win === "custom" && !r) return;
    fetchStats(win, r)
      .then((d) => {
        setData(d);
        setError(null);
        if (!dirty.current) setForm(toForm(d.prices));
      })
      .catch((e) => setError(e instanceof Error ? e.message : String(e)));
  }, [win, range]);

  useEffect(() => {
    load();
    const t = window.setInterval(load, 10_000);
    return () => window.clearInterval(t);
  }, [load]);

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
    // the «to» day is inclusive: the range ends at the start of the next day
    const r = { from: f, to: Math.min(t + 86400, nowS + 3600) };
    setRange(r);
    setWin("custom");
    setBackTo(null);
    localStorage.setItem("rigweb.statsRange", JSON.stringify(r));
  };

  const selectWindow = (id: StatsWindow) => {
    if (id === "custom") {
      applyRange();
      return;
    }
    setWin(id);
    setRange(null);
    setBackTo(null);
    localStorage.removeItem("rigweb.statsRange");
  };

  // click on a day column: open that day hour by hour
  const drillDay = (t: number) => {
    setBackTo({ win, range });
    const r = { from: t, to: t + (data?.bucket_sec ?? 86400) };
    setRange(r);
    setWin("custom");
    setDraftFrom(ymd(t));
    setDraftTo(ymd(t + 86400 - 60));
    localStorage.setItem("rigweb.statsRange", JSON.stringify(r));
  };

  const back = () => {
    const p = backTo;
    if (!p) return;
    setWin(p.win);
    setRange(p.range);
    if (p.range) {
      localStorage.setItem("rigweb.statsRange", JSON.stringify(p.range));
      setDraftFrom(ymd(p.range.from));
      setDraftTo(ymd(p.range.to - 60));
    } else {
      localStorage.removeItem("rigweb.statsRange");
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
      const v = Number(form[f.key]);
      if (Number.isFinite(v)) patch[f.key] = v;
    }
    setSaving(true);
    try {
      const next = await savePrices(patch);
      dirty.current = false;
      setForm(toForm(next));
      setMsg("сохранено");
      load();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : String(e));
    } finally {
      setSaving(false);
      window.setTimeout(() => setMsg(null), 2500);
    }
  };

  // ----------------------------------------------------------------- reset

  const onReset = async () => {
    try {
      await resetStats();
      setConfirmReset(false);
      setMsg("журнал очищен");
      load();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : String(e));
    }
    window.setTimeout(() => setMsg(null), 2500);
  };

  // per-model reset: only that model's requests; energy is whole-rig and stays
  const [confirmRow, setConfirmRow] = useState<string | null>(null);
  const onResetModel = async (model: string) => {
    try {
      await resetStats(model);
      setConfirmRow(null);
      setMsg(`журнал «${model}» удалён`);
      load();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : String(e));
    }
    window.setTimeout(() => setMsg(null), 2500);
  };

  // ------------------------------------------------------------------ view

  const totals = data?.totals;
  const buckets = data ?? null;
  const bucketSec = data?.bucket_sec ?? 3600;
  const labels = buckets ? buckets.buckets.map((b) => bucketLabel(b.t, bucketSec)) : [];
  const cachePct = totals && totals.prompt_tokens > 0 ? Math.round((totals.reused / totals.prompt_tokens) * 100) : 0;
  const prices = data?.prices;
  // average power over the time that actually has energy samples: the ledger
  // started somewhere inside the window, and the newest bucket counts only
  // the time elapsed in it
  const nowSec = Date.now() / 1000;
  let measuredH = 0;
  for (const b of buckets?.buckets ?? []) {
    if (b.gpu_wh + b.cpu_wh <= 0) continue;
    const width = Math.min(b.t + bucketSec, nowSec) - b.t;
    if (width > 0) measuredH += width / 3600;
  }
  const avgW = totals && measuredH > 0 ? (totals.energy_wh.gpu + totals.energy_wh.cpu) / measuredH : 0;
  const noData = data !== null && data.first_ts === null;
  // day columns of daily charts open that day hour by hour
  const canDrill = bucketSec >= 86400;
  const onDayClick = canDrill ? (i: number) => drillDay(buckets!.buckets[i].t) : undefined;
  const today = ymd(nowSec);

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
      </div>

      <div className="stats-grid">
        <Card title="Использование">
          <StatRow
            items={[
              { label: "запросы", value: totals ? plain.format(totals.requests) : "—" },
              { label: "prompt fresh", value: totals ? compact.format(totals.fresh) : "—", tone: "accent" },
              { label: "prompt reused", value: totals ? `${compact.format(totals.reused)} · ${cachePct} %` : "—" },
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
              series={[
                { label: "reused (кэш)", color: "#3f4b63", values: buckets?.buckets.map((b) => b.reused) ?? [] },
                { label: "prompt fresh", color: "var(--accent)", values: buckets?.buckets.map((b) => b.fresh) ?? [] },
                { label: "вывод", color: "var(--green)", values: buckets?.buckets.map((b) => b.output) ?? [] },
              ]}
            />
          )}
        </Card>

        <Card title="Стоимость">
          <StatRow
            items={[
              { label: "эквивалент API", value: fmtUsd(totals?.api_cost_usd), tone: "accent" },
              { label: "в рублях", value: fmtRub(totals?.api_cost_rub) },
              { label: "экономия на кэше", value: fmtRub(totals && prices ? totals.cache_saved_usd * prices.usd_rub : undefined), tone: "ok" },
              { label: "электричество", value: fmtRub(totals?.energy_rub), tone: "warn" },
            ]}
          />
          {noData ? (
            <div className="hint">нет данных — журнал пуст</div>
          ) : (
            <>
              <Bars
                labels={labels}
                fmt={fmtRub}
                onBarClick={onDayClick}
                clickHint="открыть по часам"
                series={[
                  {
                    label: "API ₽",
                    color: "var(--violet)",
                    values: buckets?.buckets.map((b) => b.api_cost_usd * (prices?.usd_rub ?? 0)) ?? [],
                  },
                  {
                    label: "свет ₽",
                    color: "var(--amber)",
                    values: buckets?.buckets.map((b) => ((b.gpu_wh + b.cpu_wh) / 1000) * (prices?.tariff_rub_kwh ?? 0)) ?? [],
                  },
                ]}
              />
              <div className="chart-caption">экономия на reused-токенах, ₽</div>
              <Bars
                labels={labels}
                fmt={fmtRub}
                series={[
                  {
                    label: "reused дешевле fresh",
                    color: "var(--green)",
                    values: buckets?.buckets.map((b) => b.saved_usd * (prices?.usd_rub ?? 0)) ?? [],
                  },
                ]}
              />
            </>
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
              series={[
                { label: "GPU", color: "var(--violet)", values: buckets?.buckets.map((b) => b.gpu_wh) ?? [] },
                { label: "CPU", color: "var(--accent)", values: buckets?.buckets.map((b) => b.cpu_wh) ?? [] },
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
                    <th className="num">prompt reused</th>
                    <th className="num">вывод</th>
                    <th className="num">генерация</th>
                    <th className="num">API</th>
                    <th className="num">экономия</th>
                    <th className="num">последний</th>
                    <th></th>
                  </tr>
                </thead>
                <tbody>
                  {data.by_model.map((m) => (
                    <tr key={m.model}>
                      <td className="cmd">{m.model}</td>
                      <td className="num">{plain.format(m.requests)}</td>
                      <td className="num">{compact.format(m.fresh)}</td>
                      <td className="num">{compact.format(m.reused)}</td>
                      <td className="num">{compact.format(m.output)}</td>
                      <td className="num">{fmtHours(m.decode_ms)}</td>
                      <td className="num">{fmtUsd(m.api_cost_usd)}</td>
                      <td className="num tone-ok">{prices ? fmtRub(m.saved_usd * prices.usd_rub) : "—"}</td>
                      <td className="num mono">{fmtClock(m.last_ts)}</td>
                      <td className="num">
                        <button
                          type="button"
                          className={`btn btn-sm${confirmRow === m.model ? " btn-danger" : ""}`}
                          onClick={() =>
                            confirmRow === m.model ? onResetModel(m.model) : setConfirmRow(m.model)
                          }
                          onBlur={() => setConfirmRow((c) => (c === m.model ? null : c))}
                        >
                          {confirmRow === m.model ? "Точно?" : "Сброс"}
                        </button>
                      </td>
                    </tr>
                  ))}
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
