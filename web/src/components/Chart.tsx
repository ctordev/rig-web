// Thin React wrapper around uPlot: one component for full charts and
// compact sparklines. Data flows in as aligned arrays; the chart instance
// is created once and updated with setData() on every tick.
//
// The heavy layers live in ./chart/: ticker.ts (the shared rAF clock and its
// constants), types.ts (SeriesSpec/ChartProps), plot.ts (uPlot construction:
// axes, scales and the custom range functions), layers.ts (sample collection,
// smoothing, decimation and the cached overlay painter) and legend.tsx (the
// legend chips). This file keeps the React wiring: refs, the three effects
// and the rendered DOM.

import { useEffect, useMemo, useRef, useState, type CSSProperties } from "react";
import uPlot from "uplot";
import "uplot/dist/uPlot.min.css";
import { useTheme } from "../theme";
import { SNAP_AHEAD, STEP_MS, VIEW_DELAY, subscribeTick } from "./chart/ticker";
import type { ChartProps, SeriesSpec } from "./chart/types";
import { buildAxes, buildScales, toAligned } from "./chart/plot";
import { createOverlayPainter } from "./chart/layers";
import { ChartLegend } from "./chart/legend";

export type { ChartProps, SeriesSpec } from "./chart/types";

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
  emptyHint = "нет данных",
}: ChartProps) {
  const theme = useTheme();
  const wrapRef = useRef<HTMLDivElement | null>(null);
  // the y axis is a fixed 46 px column — a third of a 146 px mini chart.
  // Narrow containers rebuild the chart with a slimmer axis (the uPlot
  // axis size is a construction option, so it cannot be swapped in place)
  const [narrowAxis, setNarrowAxis] = useState(false);
  const chartRef = useRef<uPlot | null>(null);
  const heatPaintRef = useRef<(() => void) | null>(null);
  // viewport clock in data-time seconds: advances with wall clock only,
  // corrected FORWARD and gradually (never snaps to a sample timestamp)
  const slideRef = useRef({ edge: 0, target: 0, at: 0 });
  // revision of the data/host geometry: the overlay caches its paths and
  // gradients per revision (see paintOverlay), so the 10 Hz ticker reuses
  // them and only rebuilds when a new buffer arrives (~2 Hz) or the layout
  // changes (resize)
  const dataRevRef = useRef(0);
  const dataRef = useRef({ times, values });
  dataRef.current = { times, values };
  // collect() runs inside the chart-creation effect, which does not re-run
  // on window changes; read windowSec through a ref so the smoothing
  // follows the toolbar instead of freezing at the mount-time value
  const windowSecRef = useRef(windowSec);
  windowSecRef.current = windowSec;
  // same rule for the series styling: it is captured by the chart-creation
  // effect, whose key below is structural — a style-only change (color,
  // width, dash, fill) must repaint without a rebuild, so the overlay reads
  // the specs through this ref instead of the creation-time snapshot
  const specsRef = useRef(specs);
  specsRef.current = specs;

  const yKey = yRange ? yRange.join(":") : `cap:${yMaxAtLeast ?? ""}|${yLowerAt ?? ""}|${yMinFixed ?? ""}|${yMaxFixed ?? ""}`;
  const y2Key = y2Range ? y2Range.join(":") : "";
  const hasY2 = specs.some((s) => s.scale === "y2");
  // structural fingerprint of the series list: identity of a rebuild.
  // Style fields are deliberately NOT part of it — they flow through
  // specsRef on every paint
  const specsKey = specs.map((s) => `${s.label}|${s.scale ?? "y"}|${s.heat ? 1 : 0}`).join(",");
  const empty = times.length === 0;

  // create / recreate the chart when its structure changes
  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;

    const axes = buildAxes({ compact, narrowAxis, hasY2 });
    const scales = buildScales({ yRange, yMinFixed, yMaxFixed, yMaxAtLeast, yLowerAt, y2Range });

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
          // their x-gap passes ~7 px — which the hub's stalled ticks during
          // a model load produce (snapshots every few seconds), leaving a
          // row of dots over the smoothed spline the overlay paints. The
          // overlay draws every visible pixel; raw markers are never wanted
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
      // height cap: a chart is never taller than 9/16 of its width (16:9) —
      // narrow cards get short charts instead of tall thin columns. The cap
      // pins both flex bounds: max-height stops the stretch into leftover row
      // space (a wrapped legend's extra line would grow the wrap past it),
      // and min-height only when the cap bites — otherwise the stylesheet's
      // floor (var(--fill-min), or the low 120 px one in the dashboard's
      // two-column row) keeps its say and wide screens stay as designed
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
    // Спрятанная вкладка браузера: canvas никто не видит, rAF-тикер браузер
    // и так поставил на паузу — не тратим кадры на setData и перекраску
    // overlay. Вкладка вернулась — ближайший снапшот (≤TICK_SEC) дорисует
    // актуальное окно, а SNAP_AHEAD ниже щёлкнет к фронту данных вместо
    // прокрутки пропущенного интервала.
    if (document.hidden) return;
    const chart = chartRef.current;
    if (!chart) return;
    // new buffers: the overlay layer cache must rebuild (paths, gradients)
    dataRevRef.current++;
    if (empty) {
      // non-empty -> empty: drop the last drawing instead of leaving it on
      // screen under the transparent "нет данных" hint. setData gets the
      // empty form — an empty x plus one empty array per series, a bare
      // [[]] would leave uPlot iterating undefined series data — and
      // safePaint clears the overlay (collect() returns no points for
      // empty data, but its clearRect still runs)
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
        // a clock step): target used to be monotone, so a single such event
        // parked the window ahead of the data for good and the chart froze.
        // Re-anchor the whole clock on the new frontier.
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
      // windowSec went from a number to null: nothing re-pins the x scale,
      // and setData's resetScales path (default on) auto-ranges it again on
      // the next tick — dropping the slide clock is all the release there is
      // (the prop docs null as «show everything passed in»)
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
      // спрятанная вкладка: окно не двигать и overlay не перекрашивать.
      // Браузер обычно сам ставит rAF на паузу — это страховка для сред,
      // где он этого не делает; nextFire сбрасывается, чтобы при возврате
      // график не догонял пропущенное серией срабатываний.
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
      if (s.at === 0) s.at = now;
      const dt = Math.min((now - s.at) / 1000, 0.5);
      s.at = now;
      // wall-clock advance capped at the data frontier (t1 - VIEW_DELAY):
      // the edge never runs ahead of real data (no point is ever cut off at
      // the right edge), and a stalled stream simply pauses it (invisible,
      // one step is 0.4 px)
      const moved = s.edge < s.target;
      if (moved) s.edge = Math.min(s.edge + dt, s.target);
      // a stalled stream leaves the edge parked at the target: setScale and
      // the overlay repaint would be a no-op redraw on every step
      if (!moved) return;
      chart.setScale("x", { min: (s.edge - windowSec) * 1000, max: s.edge * 1000 });
      heatPaintRef.current?.();
    });
  }, [windowSec]);

  const legend = useMemo(() => {
    if (compact || !showLegend) return null;
    return <ChartLegend specs={specs} values={values} fmt={fmt} />;
  }, [specs, values, fmt, showLegend, compact]);

  return (
    <div className={compact ? "chart chart-compact" : fill ? "chart chart-fill" : "chart"}>
      {legend}
      <div
        className="chart-canvas-wrap"
        ref={wrapRef}
        style={fill ? ({ "--fill-min": `${height}px` } as CSSProperties) : undefined}
      >
        {empty && <div className="chart-empty">{emptyHint}</div>}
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
