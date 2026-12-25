// Stats: usage and cost from the persistent journal (server/collectors/usage.py).
// Period chips + a manual date range; stacked bar charts per bucket (tokens,
// ₽, energy) with a day drill-down; fresh and reused (cache-hit) tokens are
// separate numbers everywhere; per-model table, editable price list, reset.

import { memo, useCallback, useEffect, useRef, useState } from "react";
import {
  bucketLabel,
  clampStatsRange,
  compact,
  errorText,
  fetchStats,
  fmtClock,
  fmtHours,
  fmtRub,
  fmtUsd,
  fmtWh,
  fmtWhParts,
  fromYmd,
  normalizeCustomRange,
  plain,
  resetStats,
  savePrices,
  setRigTzOffset,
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
import { t, useLang } from "../i18n";
import { C } from "../palette";

// the period presets are id-keyed (StatsWindow); only the labels go through t()
const WINDOWS: { id: StatsWindow; labelKey: string }[] = [
  { id: "day", labelKey: "stats.winDay" },
  { id: "week", labelKey: "stats.winWeek" },
  { id: "month", labelKey: "stats.winMonth" },
  { id: "all", labelKey: "stats.winAll" },
];

// approximate public API prices ($ per 1M tokens: fresh prompt / cached prompt
// / output) — a starting point, every field stays editable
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

// the price-form fields: the labels that differ between the dictionaries go
// through t(), the universal tokens ($/M, ₽ / $) stay literals
const FIELDS: { key: NumericPriceKey; labelKey?: string; literal?: string; step: string }[] = [
  { key: "price_in_usd", literal: "prompt $/M", step: "0.01" },
  { key: "price_cached_usd", literal: "reused $/M", step: "0.01" },
  { key: "price_out_usd", labelKey: "stats.fieldOut", step: "0.01" },
  { key: "usd_rub", literal: "₽ / $", step: "0.1" },
  { key: "tariff_rub_kwh", labelKey: "stats.fieldTariff", step: "0.01" },
];

function fieldLabel(f: { labelKey?: string; literal?: string }): string {
  return f.labelKey ? t(f.labelKey) : f.literal ?? "";
}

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

/** identity of the request a response belongs to: old data must never be
 *  rendered under a newly selected period */
function requestKey(win: StatsWindow, range: StatsRange | null): string {
  return win === "custom"
    ? `custom|${range?.from ?? ""}|${range?.to ?? ""}`
    : `${win}||`;
}

// --------------------------------------------------------------------- view

// memo: App re-renders at 2 Hz off the SSE stream; this tab takes no props,
// so without memo every tick re-rendered the whole table for nothing
export const Stats = memo(function Stats() {
  // language subscription: the component takes no props, so App's own
  // re-render cannot reach it — it must subscribe to the language itself
  useLang();
  // the period: a preset chip or a manual/drilled custom range; the custom
  // range survives a reload (localStorage)
  const [range, setRange] = useState<StatsRange | null>(() => {
    try {
      const r = JSON.parse(storageGet("rigweb.statsRange") || "null");
      if (r && Number.isFinite(r.from) && Number.isFinite(r.to) && r.to > r.from) {
        // a stored range may be in the future after a clock change: clamp it
        // now so it does not fall through to the backend's week fallback
        return clampStatsRange(r.from, r.to, Math.floor(Date.now() / 1000));
      }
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
  // the table: fresh + output only. Display mode — the journal stays untouched.
  const [reusedOn, setReusedOn] = useState(() => storageGet("rigweb.statsReused") !== "0");
  useEffect(() => {
    storageSet("rigweb.statsReused", reusedOn ? "1" : "0");
  }, [reusedOn]);

  // the <input type="date"> pair — kept in sync with the applied range
  const [draftFrom, setDraftFrom] = useState(() => (range ? ymd(range.from) : ymd(Date.now() / 1000 - 6 * 86400)));
  const [draftTo, setDraftTo] = useState(() => (range ? ymd(range.to - 60) : ymd(Date.now() / 1000)));
  // where the Back button returns after a day drill-down
  const [backTo, setBackTo] = useState<{ win: StatsWindow; range: StatsRange | null } | null>(null);

  const [data, setData] = useState<StatsResponse | null>(null);
  // key of the request that produced `data`; a response for another period
  // is never shown under the current period's label
  const [dataKey, setDataKey] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  // when the rig's zone becomes known, re-render the custom date inputs in
  // that zone (a range edit already syncs them through applyRange)
  const tzOffset = data?.server_tz_offset_sec;
  useEffect(() => {
    if (win !== "custom" || !range) return;
    setDraftFrom(ymd(range.from));
    setDraftTo(ymd(Math.max(range.from, range.to - 60)));
  }, [tzOffset]);

  const [form, setForm] = useState<PriceForm | null>(null);
  const dirty = useRef(false);
  // bumped on every user edit and around a save: a stats response that raced
  // the edit/save must not overwrite the form with stale prices
  const formRev = useRef(0);
  const [saving, setSaving] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  // full-journal reset: the same two-press arming as every other destructive
  // control — an armed wipe button must not sit armed indefinitely
  const resetArm = useArmConfirm<"reset">();
  const armedReset = resetArm.armed === "reset";

  // one timer for the save/reset message: successes clear in 2.5 s, errors
  // hold 10 s — an error nobody can read flashes by unnoticed
  const msgTimer = useRef(0);
  useEffect(() => () => window.clearTimeout(msgTimer.current), []);
  const showMsg = useCallback((text: string, ms: number) => {
    setMsg(text);
    window.clearTimeout(msgTimer.current);
    msgTimer.current = window.setTimeout(() => setMsg(null), ms);
  }, []);

  // a fast period switch can resolve an older fetch last: only the newest
  // request may touch the state (the shared guard: sequence + unmount)
  const { load } = useGuardedFetch((signal, isCurrent) => {
    const r = win === "custom" ? range : null;
    if (win === "custom" && !r) {
      setWin("week");
      setRange(null);
      storageRemove("rigweb.statsRange");
      return;
    }
    const key = requestKey(win, r);
    const rev = formRev.current;
    setLoading(true);
    return fetchStats(win, r, { signal })
      .then((d) => {
        if (!isCurrent()) return;
        // the backend may fall back to another window (custom with invalid
        // bounds silently becomes week): show the data under its REAL window
        const requested = win === "custom" ? "custom" : win;
        const responseWin: StatsWindow =
          d.window === "day" || d.window === "week" || d.window === "month" ||
          d.window === "all" || d.window === "custom"
            ? d.window
            : requested;
        let shownKey = key;
        if (responseWin !== requested) {
          if (responseWin === "custom") {
            const r2 = { from: d.from, to: d.to };
            setRange(r2);
            setWin("custom");
            setBackTo(null);
            storageSet("rigweb.statsRange", JSON.stringify(r2));
            shownKey = requestKey("custom", r2);
          } else {
            setWin(responseWin);
            setRange(null);
            setBackTo(null);
            storageRemove("rigweb.statsRange");
            shownKey = requestKey(responseWin, null);
          }
        }
        // the zone must be set before the render that formats labels
        setRigTzOffset(d.server_tz_offset_sec);
        setData(d);
        setDataKey(shownKey);
        setError(null);
        setLoading(false);
        // a response that raced a user edit or a save must not reset the form
        if (formRev.current === rev && !dirty.current) setForm(toForm(d.prices));
        // an armed per-model reset belongs to the previous data
        setConfirmRow(null);
      })
      .catch((e) => {
        if (!isCurrent()) return;
        setError(errorText(e));
        setLoading(false);
      });
  });

  // period changes reload immediately; the interval uses the latest closure
  // through usePoll's ref (and through the hook's taskRef). The previous
  // period's error must not linger over the new period's loading state.
  useEffect(() => {
    setError(null);
    load();
  }, [load, win, range]);
  usePoll((signal, isCurrent) => load(signal, isCurrent), 10_000, { immediate: false });

  // ---------------------------------------------------------------- period

  const applyRange = (fStr = draftFrom, tStr = draftTo) => {
    const nowS = Math.floor(Date.now() / 1000);
    const f0 = fromYmd(fStr);
    const t0 = fromYmd(tStr);
    // both ends are clamped to now, swapped when backwards, and the «to» day
    // is inclusive; a collapsed range becomes a valid one-second window
    // instead of falling through to the backend's week fallback
    const r = normalizeCustomRange(f0, t0, nowS);
    setRange(r);
    setWin("custom");
    setBackTo(null);
    // only rewrite the inputs when both dates parsed: an emptied/half-typed
    // field must not be replaced under the user's cursor
    if (f0 !== null && t0 !== null) {
      setDraftFrom(ymd(r.from));
      setDraftTo(ymd(Math.max(r.from, r.to - 60)));
    }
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

  // click on a day column: open that day hour by hour (the parameter is not
  // named `t`: the translation helper owns that name in this module)
  const drillDay = (dayTs: number) => {
    setBackTo({ win, range });
    // a daily bucket opens that day hour by hour; clamp to now so the open
    // day does not carry an empty bucket onto the axis
    const nowS = Math.floor(Date.now() / 1000);
    const r = normalizeCustomRange(dayTs, dayTs, nowS);
    setRange(r);
    setWin("custom");
    setDraftFrom(ymd(r.from));
    setDraftTo(ymd(Math.max(r.from, r.to - 60)));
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
    formRev.current += 1;
    const next = toForm(p);
    // usd_rub/tariff are the rig's own rates, not the preset's: whatever the
    // form holds carries over verbatim — an emptied field stays emptied (a 0
    // here would silently reprice the whole history)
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
      // an emptied field means "keep the saved value", not 0: a zero sent in
      // the patch would silently reprice the whole history
      const raw = form[f.key].trim();
      if (raw === "") continue;
      const v = Number(raw);
      if (!Number.isFinite(v)) {
        // a non-finite value (1e400 reads as Infinity) must not be dropped
        // silently: a "saved" confirmation over an unchanged price would lie
        showMsg(t("stats.badField", { field: fieldLabel(f) }), 10_000);
        return;
      }
      patch[f.key] = v;
    }
    // invalidate stats responses that are already in flight: they may have
    // read the prices before this save and must not overwrite the form after it
    const sentRev = formRev.current;
    formRev.current += 1;
    setSaving(true);
    try {
      const next = await savePrices(patch);
      const clean = formRev.current === sentRev + 1;
      // invalidate responses that raced the save, then reload fresh prices
      formRev.current += 1;
      if (clean) {
        dirty.current = false;
        setForm(toForm(next));
        showMsg(t("stats.saved"), 2500);
      } else {
        // the user kept typing while the request was in flight: keep those
        // edits, they are not part of the saved patch
        showMsg(t("stats.savedDirty"), 5000);
      }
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
      showMsg(t("stats.journalCleared"), 2500);
      load();
    } catch (e) {
      showMsg(errorText(e), 10_000);
    }
  };

  // per-model reset: only that model's requests; energy is whole-rig and stays.
  // key by model_raw (the display name is "—" for unnamed rows)
  const [confirmRow, setConfirmRow] = useState<string | null>(null);
  // the armed row belongs to the period/data it was armed on
  useEffect(() => {
    setConfirmRow(null);
  }, [win, range]);
  const onResetModel = async (modelRaw: string, label: string) => {
    if (typeof modelRaw !== "string") {
      showMsg(t("errors.modelKeyMissing"), 10_000);
      return;
    }
    try {
      await resetStats(modelRaw);
      setConfirmRow(null);
      showMsg(t("stats.journalModelCleared", { label }), 2500);
      load();
    } catch (e) {
      showMsg(errorText(e), 10_000);
    }
  };

  // ------------------------------------------------------------------ view

  // a response belongs to the period it was requested for: while a new
  // period loads, the old response is hidden instead of being labelled with
  // the new period
  const currentKey = requestKey(win, win === "custom" ? range : null);
  const view = data && dataKey === currentKey ? data : null;
  const totals = view?.totals;
  const buckets = view;
  const bucketSec = view?.bucket_sec ?? 3600;
  const labels = buckets ? buckets.buckets.map((b) => bucketLabel(b.t, bucketSec)) : [];
  const cachePct = totals && totals.prompt_tokens > 0 ? Math.round((totals.reused / totals.prompt_tokens) * 100) : 0;
  const prices = view?.prices;
  const nowSec = Date.now() / 1000;
  // average power over the time the collectors actually measured (measured_sec):
  // the wall-clock width of the window would understate the power
  const measuredH = (totals?.measured_sec ?? 0) / 3600;
  const avgW = totals && measuredH > 0 ? (totals.energy_wh.gpu + totals.energy_wh.cpu) / measuredH : 0;
  const noData = view !== null && view.first_ts === null;
  // explicit loading state: never print «журнал пуст» while the request for
  // the current period is still in flight (or failed). `stale` covers the
  // render between a period change and the effect that starts its request.
  const stale = data !== null && dataKey !== currentKey;
  const placeholder = !view
    ? loading || stale
      ? t("common.loading")
      : error
        ? t("stats.unavailable")
        : t("stats.noData")
    : noData
      ? t("stats.noJournal")
      : null;
  // day columns of daily charts open that day hour by hour
  const canDrill = view != null && bucketSec >= 86400;
  const onDayClick = canDrill ? (i: number) => drillDay(view.buckets[i].t) : undefined;
  const today = ymd(nowSec);
  // cumulative mode: running totals instead of per-bucket values
  const maybeCum = (a: number[]): number[] => {
    if (!cum) return a;
    let acc = 0;
    return a.map((v) => (acc += v));
  };
  // speed comes from the rolling last-1000-uses window, not the selected one
  const speedBy = new Map((view?.speeds ?? []).map((s) => [s.model_raw ?? s.model, s]));
  // cost recomputed client-side so the «reused» toggle can drop cached tokens:
  // mirrors _usd_for on the server, so with the toggle on the numbers match
  const costUsd = (fresh: number, reused: number, out: number) =>
    (fresh * (prices?.price_in_usd ?? 0) +
      (reusedOn ? reused * (prices?.price_cached_usd ?? 0) : 0) +
      out * (prices?.price_out_usd ?? 0)) /
      1e6;

  return (
    <div className="stats-view">
      {error && <div className="hint tone-err">{error}</div>}

      <div className="dash-toolbar">
        <span className="dash-toolbar-label">{t("stats.period")}</span>
        {WINDOWS.map((w) => (
          <button
            key={w.id}
            type="button"
            className={`chip${win === w.id ? " chip-active" : ""}`}
            onClick={() => selectWindow(w.id)}
          >
            {t(w.labelKey)}
          </button>
        ))}
        <button
          type="button"
          className={`chip${win === "custom" ? " chip-active" : ""}`}
          onClick={() => selectWindow("custom")}
        >
          {t("stats.range")}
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
                {"← "}{t("stats.back")}
              </button>
            )}
          </span>
        )}
        <button
          type="button"
          className={`chip${cum ? " chip-active" : ""}`}
          onClick={() => setCum((c) => !c)}
          data-tip={t("stats.cumTip")}
        >
          {t("stats.cum")}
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
          {t("stats.reusedSwitch")}
        </label>
      </div>

      <div className="stats-grid">
        <Card title={t("stats.cardUsage")}>
          <StatRow
            items={[
              { label: t("stats.statRequests"), value: totals ? plain.format(totals.requests) : "—" },
              { label: "prompt fresh", value: totals ? compact.format(totals.fresh) : "—", tone: "accent" },
              ...(reusedOn
                ? [{ label: "prompt reused", value: totals ? `${compact.format(totals.reused)} · ${cachePct} %` : "—" }]
                : []),
              { label: t("stats.statOutputToks"), value: totals ? compact.format(totals.output_tokens) : "—" },
              { label: t("stats.statGeneration"), value: fmtHours(totals?.decode_ms) },
            ]}
          />
          {placeholder ? (
            <div className="hint">{placeholder}</div>
          ) : (
            <Bars
              labels={labels}
              fmt={(v) => compact.format(v)}
              onBarClick={onDayClick}
              clickHint={t("stats.drillHint")}
              showAvg={!cum}
              extra={(i) => {
                const b = buckets?.buckets[i];
                if (!b) return [];
                return [t("stats.tipRequests", { n: plain.format(b.requests) })];
              }}
              // series colors are palette constants, not the CSS accents:
              // --accent and --green are the same emerald, and fresh+output
              // stacked in one color read as a single series
              series={[
                ...(reusedOn
                  ? [{ label: t("stats.sReused"), color: C.dim, values: maybeCum(buckets?.buckets.map((b) => b.reused) ?? []) }]
                  : []),
                { label: "prompt fresh", color: C.blue, values: maybeCum(buckets?.buckets.map((b) => b.fresh) ?? []) },
                { label: t("stats.sOutput"), color: C.green, values: maybeCum(buckets?.buckets.map((b) => b.output) ?? []) },
              ]}
            />
          )}
        </Card>

        <Card title={t("stats.cardCost")}>
          <StatRow
            items={[
              { label: t("stats.statApiEq"), value: totals ? fmtUsd(costUsd(totals.fresh, totals.reused, totals.output_tokens)) : "—", tone: "accent" },
              {
                label: t("stats.statRub"),
                value: totals && prices ? fmtRub(costUsd(totals.fresh, totals.reused, totals.output_tokens) * prices.usd_rub) : "—",
              },
              { label: t("stats.statElectricity"), value: fmtRub(totals?.energy_rub), tone: "warn" },
            ]}
          />
          {placeholder ? (
            <div className="hint">{placeholder}</div>
          ) : (
            <Bars
              labels={labels}
              fmt={fmtRub}
              onBarClick={onDayClick}
              clickHint={t("stats.drillHint")}
              showAvg={!cum}
              series={[
                {
                  label: "API ₽",
                  color: "var(--violet)",
                  values: maybeCum(buckets?.buckets.map((b) => costUsd(b.fresh, b.reused, b.output) * (prices?.usd_rub ?? 0)) ?? []),
                },
                {
                  label: t("stats.sLightRub"),
                  color: "var(--amber)",
                  values: maybeCum(buckets?.buckets.map((b) => ((b.gpu_wh + b.cpu_wh) / 1000) * (prices?.tariff_rub_kwh ?? 0)) ?? []),
                },
              ]}
            />
          )}
        </Card>

        <Card title={t("stats.cardEnergy")}>
          <StatRow
            items={[
              { label: "GPU", value: fmtWh(totals?.energy_wh.gpu) },
              { label: "CPU", value: fmtWh(totals?.energy_wh.cpu) },
              { label: t("stats.statAvgPower"), value: avgW > 0 ? `${avgW.toFixed(0)} ${t("unit.w")}` : "—" },
            ]}
          />
          {placeholder ? (
            <div className="hint">{placeholder}</div>
          ) : (
            <Bars
              labels={labels}
              fmt={(v) => fmtWh(v)}
              // two-line Y-axis labels (value over unit): the single-line
              // label would overflow the fixed 44px axis gutter
              yLines={(v) => {
                const p = fmtWhParts(v);
                return p.unit ? [p.value, p.unit] : [p.value];
              }}
              onBarClick={onDayClick}
              clickHint={t("stats.drillHint")}
              showAvg={!cum}
              extra={(i) => {
                const b = buckets?.buckets[i];
                if (!b) return [];
                const wh = b.gpu_wh + b.cpu_wh;
                return wh > 0 && b.measured_sec > 0
                  ? [t("stats.tipAvgPower", { w: (wh / (b.measured_sec / 3600)).toFixed(0), pct: ((b.gpu_wh / wh) * 100).toFixed(0) })]
                  : [];
              }}
              series={[
                { label: "GPU", color: "var(--violet)", values: maybeCum(buckets?.buckets.map((b) => b.gpu_wh) ?? []) },
                { label: "CPU", color: "var(--accent)", values: maybeCum(buckets?.buckets.map((b) => b.cpu_wh) ?? []) },
              ]}
            />
          )}
        </Card>

        <Card title={t("stats.cardByModel")} className="stats-wide">
          {view && view.by_model.length > 0 ? (
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>{t("stats.colModel")}</th>
                    <th className="num">{t("stats.statRequests")}</th>
                    <th className="num">prompt fresh</th>
                    {reusedOn && <th className="num">prompt reused</th>}
                    <th className="num">{t("stats.sOutput")}</th>
                    <th className="num">{t("stats.statGeneration")}</th>
                    <th className="num" data-tip={t("stats.tipSolo")}>{t("stats.colSolo")}</th>
                    <th className="num" data-tip={t("stats.tipMulti")}>{t("stats.colMulti")}</th>
                    <th className="num">API</th>
                    <th className="num">{t("stats.colLast")}</th>
                    <th></th>
                  </tr>
                </thead>
                <tbody>
                  {view.by_model.map((m) => {
                    // An old backend may omit model_raw. Never let that fall
                    // through to resetStats(undefined) — a FULL journal wipe.
                    const raw = typeof m.model_raw === "string" ? m.model_raw : null;
                    const sp = speedBy.get(raw ?? "");
                    // the config's starter is gone from the rig: the journal
                    // row stays, but reads as archived (dimmed + badge)
                    const inactive = m.active === false;
                    return (
                    <tr key={raw ?? m.model} className={inactive ? "row-inactive" : undefined}>
                      <td className={inactive ? "cmd cmd-cell" : "cmd"}>
                        {inactive ? (
                          <>
                            <span className="cmd-name" data-tip={m.model}>{m.model}</span>
                            <Badge tone="warn" title={t("stats.inactiveTip")}>
                              {t("stats.inactive")}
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
                        data-tip={sp && sp.tps_stream > 0 ? t("stats.tipGenPath", { n: sp.solo_requests }) : undefined}
                      >
                        {sp && sp.tps_stream > 0 ? `${sp.tps_stream.toFixed(0)} t/s` : "—"}
                      </td>
                      <td
                        className="num"
                        data-tip={sp && sp.tps > 0 ? t("stats.tipSlotsPath", { n: sp.multi_requests }) : undefined}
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
                            ? t("stats.modelKeyMissing")
                            : undefined}
                          onClick={() => {
                            if (raw === null) return;
                            if (confirmRow === raw) onResetModel(raw, m.model);
                            else setConfirmRow(raw);
                          }}
                          onBlur={() => setConfirmRow((c) => (c === raw ? null : c))}
                        >
                          {raw !== null && confirmRow === raw ? t("stats.sure") : t("stats.reset")}
                        </button>
                      </td>
                    </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          ) : (
            <div className="hint">{placeholder ?? t("stats.noJournal")}</div>
          )}
        </Card>

        <Card title={t("stats.cardPrices")} className="stats-wide">
          <div className="price-form">
            <label className="field-wrap">
              {t("stats.preset")}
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
                <option value="__manual">{t("stats.manual")}</option>
              </select>
            </label>
            {FIELDS.map((f) => (
              <label className="field-wrap" key={f.key}>
                {fieldLabel(f)}
                <input
                  className="field"
                  type="number"
                  step={f.step}
                  value={form?.[f.key] ?? ""}
                  onChange={(e) => {
                    dirty.current = true;
                    formRev.current += 1;
                    setForm((prev) => (prev ? { ...prev, [f.key]: e.target.value } : prev));
                  }}
                />
              </label>
            ))}
            <button type="button" className="btn btn-primary" onClick={onSave} disabled={saving || !form}>
              {saving ? "…" : t("stats.save")}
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
                  {t("stats.resetAllSure")}
                </button>{" "}
                <button type="button" className="btn" onClick={resetArm.disarm}>
                  {t("stats.cancel")}
                </button>
              </>
            ) : (
              <button type="button" className="btn btn-danger" onClick={() => resetArm.press("reset")}>
                {t("stats.resetMetrics")}
              </button>
            )}
            {msg && <span className="price-msg">{msg}</span>}
          </div>
        </Card>
      </div>
    </div>
  );
});
