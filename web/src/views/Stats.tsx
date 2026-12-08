// Stats: usage and cost from the persistent journal (server/collectors/usage.py).
// Period chips, stacked bar charts per bucket (tokens, ₽, energy), a per-model
// table, an editable price list (cost is recomputed retroactively on read)
// and a journal reset. Data refreshes every 10 s — the ledger is sampled
// server-side, so the page just polls /api/stats.

import { useCallback, useEffect, useRef, useState } from "react";
import {
  fetchStats,
  fmtClock,
  resetStats,
  savePrices,
  type Prices,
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

// approximate public API prices ($ per 1M tokens) — a starting point, every
// field stays editable and is applied to the whole history retroactively
const PRESETS: Prices[] = [
  { label: "deepseek-v3", price_in_usd: 0.27, price_out_usd: 1.1, cached_factor: 0.26, usd_rub: 90, tariff_rub_kwh: 6 },
  { label: "gpt-4o-mini", price_in_usd: 0.15, price_out_usd: 0.6, cached_factor: 0.25, usd_rub: 90, tariff_rub_kwh: 6 },
  { label: "gpt-4o", price_in_usd: 2.5, price_out_usd: 10, cached_factor: 0.5, usd_rub: 90, tariff_rub_kwh: 6 },
  { label: "claude-sonnet", price_in_usd: 3, price_out_usd: 15, cached_factor: 0.1, usd_rub: 90, tariff_rub_kwh: 6 },
  { label: "llama-3.3-70b", price_in_usd: 0.61, price_out_usd: 0.87, cached_factor: 1, usd_rub: 90, tariff_rub_kwh: 6 },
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

// --------------------------------------------------------------------- bars

interface Series {
  label: string;
  color: string;
  values: number[];
}

/** Stacked SVG columns; the native <title> tooltip carries the exact values. */
function Bars({ series, labels, fmt }: { series: Series[]; labels: string[]; fmt: (v: number) => string }) {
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
  { key: "price_in_usd", label: "input $/M", step: "0.01" },
  { key: "price_out_usd", label: "output $/M", step: "0.01" },
  { key: "cached_factor", label: "кэш ×", step: "0.01" },
  { key: "usd_rub", label: "₽ / $", step: "0.1" },
  { key: "tariff_rub_kwh", label: "₽ / кВт·ч", step: "0.01" },
];

function toForm(p: Prices): PriceForm {
  return {
    label: p.label,
    price_in_usd: String(p.price_in_usd),
    price_out_usd: String(p.price_out_usd),
    cached_factor: String(p.cached_factor),
    usd_rub: String(p.usd_rub),
    tariff_rub_kwh: String(p.tariff_rub_kwh),
  };
}

// --------------------------------------------------------------------- view

export function Stats() {
  const [win, setWin] = useState<StatsWindow>(() => {
    const saved = localStorage.getItem("rigweb.statsWindow");
    return saved === "day" || saved === "month" || saved === "all" ? saved : "week";
  });
  useEffect(() => {
    localStorage.setItem("rigweb.statsWindow", win);
  }, [win]);

  const [data, setData] = useState<StatsResponse | null>(null);
  const [error, setError] = useState<string | null>(null);

  const [form, setForm] = useState<PriceForm | null>(null);
  const dirty = useRef(false);
  const [saving, setSaving] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  const [confirmReset, setConfirmReset] = useState(false);

  const load = useCallback(() => {
    fetchStats(win)
      .then((d) => {
        setData(d);
        setError(null);
        if (!dirty.current) setForm(toForm(d.prices));
      })
      .catch((e) => setError(e instanceof Error ? e.message : String(e)));
  }, [win]);

  useEffect(() => {
    load();
    const t = window.setInterval(load, 10_000);
    return () => window.clearInterval(t);
  }, [load]);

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

  const totals = data?.totals;
  const buckets = data ?? null;
  const bucketSec = data?.bucket_sec ?? 3600;
  const labels = buckets ? buckets.buckets.map((b) => bucketLabel(b.t, bucketSec)) : [];
  const cachePct = totals && totals.prompt_tokens > 0 ? Math.round((totals.reused / totals.prompt_tokens) * 100) : 0;
  const prices = data?.prices;
  // average power over the time that actually has energy samples: the ledger
  // started somewhere inside the window (dividing by the whole 7-day span
  // would read «0 Вт» forever), and the newest bucket counts only the time
  // elapsed in it, not its full width
  const nowSec = Date.now() / 1000;
  let measuredH = 0;
  for (const b of buckets?.buckets ?? []) {
    if (b.gpu_wh + b.cpu_wh <= 0) continue;
    const width = Math.min(b.t + bucketSec, nowSec) - b.t;
    if (width > 0) measuredH += width / 3600;
  }
  const avgW = totals && measuredH > 0 ? (totals.energy_wh.gpu + totals.energy_wh.cpu) / measuredH : 0;
  const noData = data !== null && data.first_ts === null;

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
            onClick={() => setWin(w.id)}
          >
            {w.label}
          </button>
        ))}
      </div>

      <div className="stats-grid">
        <Card title="Использование">
          <StatRow
            items={[
              { label: "запросы", value: totals ? plain.format(totals.requests) : "—" },
              { label: "токены вывода", value: totals ? compact.format(totals.output_tokens) : "—" },
              {
                label: "prompt",
                value: totals ? `${compact.format(totals.prompt_tokens)} · кэш ${cachePct} %` : "—",
                tone: "accent",
              },
              { label: "генерация", value: fmtHours(totals?.decode_ms) },
            ]}
          />
          {noData ? (
            <div className="hint">нет данных — журнал пуст</div>
          ) : (
            <Bars
              labels={labels}
              fmt={(v) => compact.format(v)}
              series={[
                { label: "кэш prompt", color: "#3f4b63", values: buckets?.buckets.map((b) => b.reused) ?? [] },
                { label: "prompt", color: "var(--accent)", values: buckets?.buckets.map((b) => Math.max(b.prompt - b.reused, 0)) ?? [] },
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
            <Bars
              labels={labels}
              fmt={fmtRub}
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
                    <th className="num">prompt</th>
                    <th className="num">кэш</th>
                    <th className="num">вывод</th>
                    <th className="num">генерация</th>
                    <th className="num">API</th>
                    <th className="num">последний</th>
                    <th></th>
                  </tr>
                </thead>
                <tbody>
                  {data.by_model.map((m) => (
                    <tr key={m.model}>
                      <td className="cmd">{m.model}</td>
                      <td className="num">{plain.format(m.requests)}</td>
                      <td className="num">{compact.format(m.prompt)}</td>
                      <td className="num">{m.prompt > 0 ? `${Math.round((m.reused / m.prompt) * 100)} %` : "—"}</td>
                      <td className="num">{compact.format(m.output)}</td>
                      <td className="num">{fmtHours(m.decode_ms)}</td>
                      <td className="num">{fmtUsd(m.api_cost_usd)}</td>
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
