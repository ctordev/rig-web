// Stats: usage and cost from the persistent journal (server/collectors/usage.py).
// Period chips + a manual date range; stacked bar charts per bucket (tokens,
// ₽, energy) — clicking a day column drills into that day hour by hour («Назад»
// returns); fresh and reused (cache-hit) tokens are separate numbers everywhere;
// a per-model table, an editable price list with a dedicated cached-token price
// (cost is recomputed retroactively on read) and a journal reset.

import { memo, useCallback, useEffect, useRef, useState } from "react";
import {
  bucketLabel,
  compact,
  errorText,
  fetchStats,
  fmtClock,
  fmtHours,
  fmtRub,
  fmtUsd,
  fmtWh,
  fromYmd,
  plain,
  resetStats,
  savePrices,
  storageGet,
  storageRemove,
  storageSet,
  usePoll,
  ymd,
  type Prices,
  type StatsRange,
  type StatsResponse,
  type StatsWindow,
} from "../api";
import { Bars } from "../components/Bars";
import { Badge, Card, Stats as StatRow } from "../components/ui";
import { useArmConfirm } from "../components/useArmConfirm";
import { useGuardedFetch } from "../components/useGuardedFetch";
import { C } from "../palette";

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

// memo: App re-renders at 2 Hz off the SSE stream; this tab takes no props
// and reads no stream itself, so without memo every tick re-rendered the
// whole per-model table (hundreds of SVG nodes) for nothing
export const Stats = memo(function Stats() {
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
  // full-journal reset: the same two-press arming as every other destructive
  // control, with the shared 5 s window — an armed wipe button must not sit
  // armed indefinitely (the 2026-12-11 incident: a manual reset wiped the
  // whole journal with no backup)
  const resetArm = useArmConfirm<"reset">();
  const armedReset = resetArm.armed === "reset";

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
  // one for up to the whole poll interval (the shared guard: sequence +
  // unmount; the task checks isCurrent before setState, as before)
  const { load } = useGuardedFetch((signal, isCurrent) => {
    const r = win === "custom" ? range : null;
    if (win === "custom" && !r) return;
    return fetchStats(win, r, { signal })
      .then((d) => {
        if (!isCurrent()) return;
        setData(d);
        setError(null);
        if (!dirty.current) setForm(toForm(d.prices));
      })
      .catch((e) => {
        if (!isCurrent()) return;
        setError(errorText(e));
      });
  });

  // period changes reload immediately; the interval uses the latest closure
  // through usePoll's ref (and through the hook's taskRef)
  useEffect(() => {
    load();
  }, [load, win, range]);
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
    const next = toForm(p);
    // usd_rub/tariff are the rig's own rates, not the preset's: whatever the
    // form holds carries over verbatim — an emptied field stays emptied. The
    // old Number(form?.x ?? p.x) turned an emptied field into 0, and that
    // zero passed onSave's empty-string filter, silently repricing the whole
    // history at 0 ₽/$
    if (form) {
      next.usd_rub = form.usd_rub;
      next.tariff_rub_kwh = form.tariff_rub_kwh;
    }
    setForm(next);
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
          data-tip="Каждый столбец — сумма с начала периода по этот час/день включительно, а не значение за сам интервал: сколько накопилось к этому моменту"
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
                    <th className="num" data-tip="путь GEN: запросы без перекрыва, окно — до 1000 последних использований пути">соло</th>
                    <th className="num" data-tip="путь слотов: суммарно по перекрывающимся потокам, окно — до 1000 последних использований пути">мульти</th>
                    <th className="num">API</th>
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
                            <span className="cmd-name" data-tip={m.model}>{m.model}</span>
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
                        data-tip={sp && sp.tps_stream > 0 ? `путь GEN: один поток · окно — последние ${sp.solo_requests} использований` : undefined}
                      >
                        {sp && sp.tps_stream > 0 ? `${sp.tps_stream.toFixed(0)} t/s` : "—"}
                      </td>
                      <td
                        className="num"
                        data-tip={sp && sp.tps > 0 ? `путь слотов: суммарно · окно — последние ${sp.multi_requests} использований` : undefined}
                      >
                        {sp && sp.tps > 0 ? `${sp.tps.toFixed(0)} t/s` : "—"}
                      </td>
                      <td className="num">{fmtUsd(costUsd(m.fresh, m.reused, m.output))}</td>
                      <td className="num mono">{fmtClock(m.last_ts)}</td>
                      <td className="num">
                        <button
                          type="button"
                          className={`btn btn-sm${raw !== null && confirmRow === raw ? " btn-danger" : ""}`}
                          disabled={raw === null}
                          data-tip={raw === null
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
            {armedReset ? (
              <>
                <button
                  type="button"
                  className="btn btn-danger"
                  onClick={() => {
                    // the second press within the 5 s window fires; after it
                    // the arming is gone with or without a click
                    if (resetArm.press("reset")) void onReset();
                  }}
                >
                  Точно удалить весь журнал?
                </button>{" "}
                <button type="button" className="btn" onClick={resetArm.disarm}>
                  Отмена
                </button>
              </>
            ) : (
              <button type="button" className="btn btn-danger" onClick={() => resetArm.press("reset")}>
                Сбросить метрики
              </button>
            )}
            {msg && <span className="price-msg">{msg}</span>}
          </div>
        </Card>
      </div>
    </div>
  );
});
