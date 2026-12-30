// Thin React wrapper around uPlot: one component for full charts and
// compact sparklines. Data flows in as aligned arrays; the chart instance
// is created once and updated with setData() on every tick.
// The heavy layers live in ./chart/ (ticker, types, plot, layers, legend);
// this file keeps the React wiring: refs, the three effects and the DOM.

import { useEffect, useMemo, useRef, useState, type CSSProperties } from "react";
import uPlot from "uplot";
import "uplot/dist/uPlot.min.css";
import { useTheme } from "../theme";
import { t, useLang } from "../i18n";
import { SNAP_AHEAD, STEP_MS, VIEW_DELAY, stepEdge, subscribeTick } from "./chart/ticker";
import type { ChartProps, SeriesSpec } from "./chart/types";
import { buildAxes, buildScales, toAligned } from "./chart/plot";
import { createOverlayPainter } from "./chart/layers";
import { ChartLegend } from "./chart/legend";

export type { ChartProps, SeriesSpec } from "./chart/types";

// ---------------------------------------------------------------------------
// C3 — y-scale hysteresis (web half of the charts-unification contract,
// 2026-12-30). The auto ceiling used to refit on every redraw: a spike
// entering the visible window snapped the axis up at once and its exit let
// the axis drop at once — the «scale jumps» of the fleet screenshots. The
// ceiling now has momentum: it RISES immediately (a spike is visible at
// once) and FALLS at a bounded rate, settling in a few seconds without
// oscillating per spike. The constants are identical to the kiosk batch
// (SpeedCharts) so the same data yields the same ceiling on every client.
// ---------------------------------------------------------------------------

/** the proportional term of the fall rate — identical to the kiosk batch */
export const HYST_FALL_K = 0.35;

/** the 1/2/5 nice tick step (kiosk SpeedCharts.niceStep, identical constants) */
export function niceStep(raw: number): number {
  if (raw <= 0) return 1;
  const p10 = Math.pow(10, Math.floor(Math.log(raw) / Math.log(10)));
  const err = raw / p10;
  return p10 * (err < 1.5 ? 1 : err < 3 ? 2 : err < 7 ? 5 : 10);
}

/** The quantized ceiling target of the visible data max — the same
 *  ceil(max/step)*step on the 1/2/5 grid the kiosk draws with, so identical
 *  data yields identical ceilings on both platforms. An empty or all-zero
 *  window gets 1: the floor both platforms already agree on (the kiosk's
 *  yMax=1; plot.ts's yMinFixed fallback top of +1). */
export function yMaxTarget(visibleMax: number): number {
  if (!Number.isFinite(visibleMax) || visibleMax <= 0) return 1;
  const step = niceStep(visibleMax / 3);
  return Math.ceil(visibleMax / step) * step;
}

/** One adjustment of the displayed ceiling, pure. A rise (target >= displayed)
 *  lands at once; a fall decays toward the target at a rate proportional to
 *  the displayed ceiling and the axis step. dt is the seconds since the
 *  previous adjustment: dt = 0 makes a repeated call a no-op, which keeps the
 *  adjustment idempotent — uPlot may re-invoke a range function within one
 *  frame (plot.ts documents the compounding), and the decay must depend on
 *  wall time, not on the call count. */
export function adjustYMax(
  displayed: number | null,
  target: number,
  step: number,
  dt: number,
): number {
  if (displayed == null || target >= displayed) return target;
  return Math.max(target, displayed - dt * (HYST_FALL_K * displayed + step));
}

/** the displayed ceiling + the last-adjustment stamp (ms) of one chart */
export interface YMaxHystState {
  displayed: number | null;
  at: number;
}

/** One chart's adjustment on its render-tick clock: dt comes from the same
 *  performance.now timebase the ticker's rAF stamps ride on. A backwards
 *  clock step cannot add negative decay. */
export function stepYMax(
  s: YMaxHystState,
  target: number,
  step: number,
  nowMs: number,
): number {
  const dt = s.at > 0 ? Math.max(0, (nowMs - s.at) / 1000) : 0;
  s.at = nowMs;
  s.displayed = adjustYMax(s.displayed, target, step, dt);
  return s.displayed;
}

/** Install the hysteresis wrapper on the y scale — ONLY for a data-driven
 *  ceiling (no yRange array, no yMaxFixed): a fixed ceiling is data-
 *  independent and keeps its byte-identical current behaviour. The FLOOR
 *  side stays whatever buildScales computed (the yMinFixed pin, the yLowerAt
 *  clamp) or the raw data min on a fully dynamic axis; only the ceiling is
 *  damped. The wrapper rides the range function because that is the one
 *  chokepoint every re-range passes through: uPlot re-ranges an auto scale
 *  on every setData AND on every ticker setScale("x") step (a non-array
 *  range keeps the scale auto), so the decay advances on the render-tick
 *  clock even between data arrivals. */
export function installYHysteresis(
  scales: Record<string, uPlot.Scale>,
  yMaxAtLeast: number | null,
  state: { current: YMaxHystState },
): void {
  const existing = scales.y;
  const inner = existing?.range;
  const innerFn = typeof inner === "function" ? inner : null;
  scales.y = {
    ...existing,
    range: (
      _self: uPlot,
      mn: number | null,
      mx: number | null,
    ): [number | null, number | null] => {
      // no visible data: pass the empty range through (uPlot's own contract)
      if (mn == null || mx == null) return [mn ?? null, null];
      let lo: number | null = mn;
      if (innerFn) {
        const base = innerFn(_self, mn, mx, "y");
        if (base[0] != null) lo = base[0];
      }
      let target = yMaxTarget(mx);
      // the yMaxAtLeast clamp survives the quantization: the temperature
      // charts never show less than their floor at the top
      if (yMaxAtLeast != null && target < yMaxAtLeast) target = yMaxAtLeast;
      const hi = stepYMax(state.current, target, niceStep(mx / 3), performance.now());
      return [lo, hi];
    },
  };
}

export function Chart({
  times,
  values,
  specs,
  height = 150,
  fill = false,
  windowSec = null,
  yRange = null,
  yMaxAtLeast = null,
  yLowerAt = null,
  yMinFixed = null,
  yMaxFixed = null,
  y2Range = null,
  fmt,
  legend: showLegend = true,
  compact = false,
  // optional now: omitted resolves to the localized chart.noData dictionary
  // entry below (callers that pass an explicit hint — Comfy.tsx, Sparkline —
  // are unaffected; "" stays "" so sparklines keep their silent empty state)
  emptyHint,
}: ChartProps) {
  const theme = useTheme();
  // language subscription: the empty-state hint re-renders on a switch
  useLang();
  const wrapRef = useRef<HTMLDivElement | null>(null);
  // the y axis is a fixed 46 px column; narrow containers rebuild the chart
  // with a slimmer axis (axis size is a construction option, no in-place swap)
  const [narrowAxis, setNarrowAxis] = useState(false);
  const chartRef = useRef<uPlot | null>(null);
  const heatPaintRef = useRef<(() => void) | null>(null);
  // viewport clock in data-time seconds: advances with wall clock only,
  // corrected FORWARD and gradually (never snaps to a sample timestamp)
  const slideRef = useRef({ edge: 0, target: 0, at: 0 });
  // revision of the data/host geometry: the overlay caches its paths and
  // gradients per revision, so the 10 Hz ticker only rebuilds on new data
  // or layout changes
  const dataRevRef = useRef(0);
  const dataRef = useRef({ times, values });
  dataRef.current = { times, values };
  // collect() runs inside the chart-creation effect, which does not re-run
  // on window changes: read windowSec through a ref
  const windowSecRef = useRef(windowSec);
  windowSecRef.current = windowSec;
  // same rule for the series styling: a style-only change must repaint
  // without a rebuild, so the overlay reads the specs through this ref
  const specsRef = useRef(specs);
  specsRef.current = specs;
  // C3: the displayed y ceiling of THIS chart + the last-adjust stamp. A ref,
  // not state: the range wrapper mutates it inside uPlot's draw cycle, and
  // the value survives chart rebuilds (a theme or key change must not snap
  // the axis back to a bare auto-fit)
  const yHystRef = useRef<YMaxHystState>({ displayed: null, at: 0 });

  const yKey = yRange ? yRange.join(":") : `cap:${yMaxAtLeast ?? ""}|${yLowerAt ?? ""}|${yMinFixed ?? ""}|${yMaxFixed ?? ""}`;
  const y2Key = y2Range ? y2Range.join(":") : "";
  const hasY2 = specs.some((s) => s.scale === "y2");
  // structural fingerprint of the series list: identity of a rebuild.
  // Style fields are deliberately NOT part of it — they flow through specsRef
  const specsKey = specs.map((s) => `${s.label}|${s.scale ?? "y"}|${s.heat ? 1 : 0}`).join(",");
  const empty = times.length === 0;

  // create / recreate the chart when its structure changes
  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;

    const axes = buildAxes({ compact, narrowAxis, hasY2 });
    const scales = buildScales({ yRange, yMinFixed, yMaxFixed, yMaxAtLeast, yLowerAt, y2Range });
    // C3: damp the data-driven ceiling; a fixed ceiling (yRange array or
    // yMaxFixed) keeps the exact buildScales behaviour — nothing to damp
    if (yRange == null && yMaxFixed == null) {
      installYHysteresis(scales, yMaxAtLeast, yHystRef);
    }

    const opts: uPlot.Options = {
      width: el.clientWidth || 320,
      height,
      ms: 1,
      legend: { show: false },
      cursor: compact ? { show: false } : { drag: { x: false, y: false } },
      scales,
      axes,
      series: [
        {},
        // uPlot keeps the series for scales/data/cursor but paints nothing:
        // the overlay canvas draws every line and area as a smooth spline
        ...specs.map((s) => ({
          label: s.label,
          stroke: "transparent",
          width: s.width ?? 1.6,
          scale: s.scale ?? "y",
          // null is a real gap: never let uPlot join the samples around it
          spanGaps: false,
          pxAlign: 0,
          // uPlot's built-in rule shows a white marker at every sample once
          // their x-gap passes ~7 px — which stalled ticks during a model load
          // produce. The overlay paints every pixel; raw markers are never wanted
          points: { show: false },
        })),
      ],
    };

    const chart = new uPlot(opts, toAligned(dataRef.current.times, dataRef.current.values), el);
    chartRef.current = chart;

    const { overlay, paintOverlay } = createOverlayPainter({
      el,
      chart,
      fill,
      height,
      windowSecRef,
      specsRef,
      dataRevRef,
    });
    // an exception inside an effect unmounts the whole React root, so a paint
    // failure must degrade to a console warning, not a blank dashboard
    const safePaint = () => {
      try {
        paintOverlay();
      } catch (e) {
        console.warn("chart paint failed", e);
      }
    };
    heatPaintRef.current = safePaint;
    const firstPaint = requestAnimationFrame(safePaint); // once laid out

    const ro = new ResizeObserver(() => {
      const w = wrapRef.current?.clientWidth ?? 0;
      // only a threshold crossing re-renders; React bails on the same value
      setNarrowAxis(w > 0 && w < 260);
      // height cap: a chart is never taller than 9/16 of its width (16:9).
      // max-height stops the stretch into leftover row space; min-height
      // only when the cap bites — otherwise the stylesheet's floor keeps its say
      const cap = Math.round(w * (9 / 16));
      const wrap = wrapRef.current;
      if (wrap && fill) {
        wrap.style.maxHeight = `${cap}px`;
        wrap.style.minHeight = cap < height ? `${cap}px` : "";
      }
      const h = fill
        ? Math.min(wrap?.clientHeight ?? 0, cap)
        : Math.min(height, cap);
      if (w > 0 && h > 0) {
        chart.setSize({ width: w, height: h });
        // the size/plot box already sits in the cache signature; the bump is
        // belt and braces so a resize can never reuse a stale layer
        dataRevRef.current++;
        safePaint();
      }
    });
    ro.observe(el);

    return () => {
      // the frame may still be pending if the chart unmounted immediately
      cancelAnimationFrame(firstPaint);
      ro.disconnect();
      if (heatPaintRef.current === safePaint) heatPaintRef.current = null;
      overlay.remove();
      chart.destroy();
      chartRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [compact, height, fill, specsKey, yKey, y2Key, narrowAxis, theme]);

  // push new data on every tick
  useEffect(() => {
    // hidden tab: nobody sees the canvas and the browser has already paused
    // rAF — skip setData and the overlay repaint; the next snapshot after the
    // tab returns draws the current window
    if (document.hidden) return;
    const chart = chartRef.current;
    if (!chart) return;
    // new buffers: the overlay layer cache must rebuild (paths, gradients)
    dataRevRef.current++;
    if (empty) {
      // non-empty -> empty: drop the last drawing instead of leaving it under
      // the no-data hint. setData gets the empty form (an empty x plus
      // one empty array per series); safePaint clears the overlay
      const blank: (number | null)[][] = Array.from({ length: chart.series.length - 1 }, () => []);
      chart.setData(toAligned([], blank));
      heatPaintRef.current?.();
      return;
    }
    chart.setData(toAligned(times, values));
    if (windowSec != null) {
      const s = slideRef.current;
      const target = times[times.length - 1] - VIEW_DELAY;
      if (target < s.edge - SNAP_AHEAD) {
        // the sample time went BACKWARDS (engine restart, a replaced buffer,
        // a clock step): re-anchor the whole clock on the new frontier
        s.edge = target;
        s.target = target;
      } else {
        if (s.edge === 0 || target - s.edge > SNAP_AHEAD) {
          s.edge = target; // first sync, or long data gap (hidden tab): snap
        }
        s.target = Math.max(s.target, target);
      }
      chart.setScale("x", { min: (s.edge - windowSec) * 1000, max: s.edge * 1000 });
    } else {
      // windowSec went to null: setData's resetScales path auto-ranges the x
      // scale again on the next tick — dropping the slide clock is enough
      slideRef.current = { edge: 0, target: 0, at: 0 };
    }
    heatPaintRef.current?.();
  }, [times, values, windowSec, empty]);

  // advance the x-window on wall clock between ticks (see ticker)
  useEffect(() => {
    if (windowSec == null) return;
    // per-chart phase: every chart stepping on the same frame made ~19 uPlot
    // redraws land in one frame; a random offset spreads them across the step
    let nextFire = -1;
    return subscribeTick((now) => {
      // hidden tab: don't move the window and don't repaint the overlay;
      // nextFire resets so the chart does not catch up on missed steps
      // when the tab returns
      if (document.hidden) {
        nextFire = -1;
        return;
      }
      if (nextFire < 0) nextFire = now + Math.random() * STEP_MS;
      if (now < nextFire) return;
      nextFire += STEP_MS;
      const chart = chartRef.current;
      const s = slideRef.current;
      if (!chart || s.edge === 0) return;
      // wall-clock advance capped at the data frontier (t1 - VIEW_DELAY): the
      // edge never runs ahead of real data; a stalled stream parks it at the
      // target and stepEdge reports that — setScale and the overlay repaint
      // would be a no-op redraw on every step
      if (!stepEdge(s, s.target, now)) return;
      chart.setScale("x", { min: (s.edge - windowSec) * 1000, max: s.edge * 1000 });
      heatPaintRef.current?.();
    });
  }, [windowSec]);

  return (
    <div className={compact ? "chart chart-compact" : fill ? "chart chart-fill" : "chart"}>
      {/* no useMemo around the legend: the callers hand fresh arrays and
          builders on every 2 Hz tick, so a memo gate would always miss */}
      {!compact && showLegend && (
        <ChartLegend specs={specs} values={values} fmt={fmt} />
      )}
      <div
        className="chart-canvas-wrap"
        ref={wrapRef}
        style={fill ? ({ "--fill-min": `${height}px` } as CSSProperties) : undefined}
      >
        {empty && <div className="chart-empty">{emptyHint ?? t("chart.noData")}</div>}
      </div>
    </div>
  );
}

export function Sparkline({
  times,
  values,
  color,
  fill,
  height = 36,
  windowSec = null,
}: {
  times: number[];
  values: (number | null)[][];
  color: string;
  fill?: string;
  height?: number;
  /** pin the viewport like a full chart: without it the x-scale re-snaps to
   *  the newest sample on every tick and the whole sparkline jitters */
  windowSec?: number | null;
}) {
  const specs = useMemo<SeriesSpec[]>(() => [{ label: "", color, fill: fill ?? null }], [color, fill]);
  return (
    <Chart
      compact
      times={times}
      values={values}
      specs={specs}
      height={height}
      windowSec={windowSec}
      emptyHint=""
    />
  );
}
