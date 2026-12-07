// Thin React wrapper around uPlot: one component for full charts and
// compact sparklines. Data flows in as aligned arrays; the chart instance
// is created once and updated with setData() on every tick.

import { useEffect, useMemo, useRef } from "react";
import uPlot from "uplot";
import "uplot/dist/uPlot.min.css";
import { fmtNum } from "../api";

// ------------------------------------------------------------- ticker
// Data arrives every 500 ms, and pinning the x-window to the newest sample
// makes every chart jump by a whole step twice a second. Between ticks a
// shared rAF loop slides the window forward in time (extrapolating from the
// last sample), so scrolling looks continuous. One loop for all charts; a
// chart throttles itself to STEP_MS (0.4 px per step at a 60 s window).
const STEP_MS = 100;
const LEAD_CAP_SEC = 2; // never run past the last sample further than this
const ticker = new Set<(now: number) => void>();
let tickerRaf = 0;
function tickAll(now: number) {
  ticker.forEach((fn) => fn(now));
  tickerRaf = ticker.size ? requestAnimationFrame(tickAll) : 0;
}
function subscribeTick(fn: (now: number) => void): () => void {
  ticker.add(fn);
  if (!tickerRaf) tickerRaf = requestAnimationFrame(tickAll);
  return () => {
    ticker.delete(fn);
    if (ticker.size === 0 && tickerRaf !== 0) {
      cancelAnimationFrame(tickerRaf);
      tickerRaf = 0;
    }
  };
}

export interface SeriesSpec {
  label: string;
  color: string;
  /** area fill color (rgba string); omit for a plain line */
  fill?: string | null;
  /** line width in CSS px (default 1.5) */
  width?: number;
  /** scale key: "y" (default, left) or "y2" (right) */
  scale?: "y" | "y2";
  dash?: number[];
  /** colour the line by value instead of a fixed color (0=green -> 100=red) */
  heat?: boolean;
}

export interface ChartProps {
  /** epoch seconds, ascending */
  times: number[];
  /** one array per series, same length as times (null = gap) */
  values: (number | null)[][];
  specs: SeriesSpec[];
  /** canvas height in px (default 150) */
  height?: number;
  /** rolling window in seconds; null = show everything passed in */
  windowSec?: number | null;
  /** fixed left-axis range, e.g. [0, 100] for percent charts */
  yRange?: [number, number] | null;
  /** fixed right-axis range */
  y2Range?: [number, number] | null;
  /** format tick values on the left axis */
  yTickFmt?: (v: number) => string;
  /** format legend values (default: fmtNum) */
  fmt?: (v: number | null) => string;
  /** sparkline mode: no axes, grid, legend or cursor */
  compact?: boolean;
  /** placeholder shown while there is no data */
  emptyHint?: string;
}

function cssVar(name: string, fallback: string): string {
  if (typeof window === "undefined") return fallback;
  const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return v || fallback;
}

const AXIS_FONT = '11px system-ui, -apple-system, "Segoe UI", Roboto, sans-serif';

function toAligned(times: number[], values: (number | null)[][]): uPlot.AlignedData {
  const ms = times.map((t) => t * 1000);
  return [ms, ...values] as uPlot.AlignedData;
}

function lastNonNull(arr: (number | null)[] | undefined): number | null {
  if (!arr) return null;
  for (let i = arr.length - 1; i >= 0; i--) {
    const v = arr[i];
    if (v !== null && v !== undefined && !Number.isNaN(v)) return v;
  }
  return null;
}

// ---------------------------------------------------------------- heat line
// per-segment line colour by value: 0 % green -> 55 % amber -> 100 % red
const HEAT_STOPS: [number, [number, number, number]][] = [
  [0, [74, 222, 128]],
  [55, [251, 191, 36]],
  [100, [248, 113, 113]],
];

function heatColor(v: number): string {
  const p = Math.max(0, Math.min(100, v));
  let a = HEAT_STOPS[0];
  let b = HEAT_STOPS[HEAT_STOPS.length - 1];
  for (let i = 0; i < HEAT_STOPS.length - 1; i++) {
    if (p >= HEAT_STOPS[i][0] && p <= HEAT_STOPS[i + 1][0]) {
      a = HEAT_STOPS[i];
      b = HEAT_STOPS[i + 1];
      break;
    }
  }
  const t = b[0] === a[0] ? 0 : (p - a[0]) / (b[0] - a[0]);
  const c = a[1].map((av, i) => Math.round(av + (b[1][i] - av) * t));
  return `rgb(${c[0]},${c[1]},${c[2]})`;
}

/** Paint one heat series onto ctx: strokes the line in load-dependent
 *  colours (0 % green -> 55 % amber -> 100 % red). Used for the overlay
 *  canvas above a uPlot chart whose own heat series is stroked transparent.
 *  valToPos gives CSS-px coordinates, matching an overlay aligned with the
 *  chart canvas; left/top/width/height exist at runtime but not in typings. */
function heatStroke(ctx: CanvasRenderingContext2D, u: uPlot, si: number) {
  const data = u.data[si];
  const xs = u.data[0];
  if (!data || !xs) return;
  const s = u.series[si];
  // u.bbox holds the plot rect in DEVICE pixels (uPlot has no left/top fields).
  // uPlot 1.6 valToPos returns positions RELATIVE TO THE PLOT RECT, so the
  // axis gutters (bbox offsets) must be added — without them the line sat
  // ~17 px above and ~46 px left of the axes, and a 100 % value (y = 0)
  // fell entirely outside the clip
  const bbox = (u as unknown as { bbox: { left: number; top: number; width: number; height: number } }).bbox;
  const dpr = window.devicePixelRatio || 1;
  const ox = bbox.left / dpr;
  const oy = bbox.top / dpr;
  ctx.save();
  ctx.beginPath();
  // a few px of headroom around the plot rect for strokes at the very edge
  ctx.rect(ox - 2, oy - 4, bbox.width / dpr + 4, bbox.height / dpr + 8);
  ctx.clip();
  ctx.lineWidth = s.width ?? 1.6;
  ctx.lineJoin = "round";
  let px: number | null = null;
  let py = 0;
  let pv = 0;
  for (let i = 0; i < data.length; i++) {
    const v = data[i] as number | null;
    if (v == null || Number.isNaN(v)) {
      px = null;
      continue;
    }
    const x = u.valToPos(xs[i], "x") + ox;
    const y = u.valToPos(v, (s.scale ?? "y") as string) + oy;
    if (px !== null) {
      ctx.beginPath();
      ctx.moveTo(px, py);
      ctx.lineTo(x, y);
      ctx.strokeStyle = heatColor((v + pv) / 2);
      ctx.stroke();
    }
    px = x;
    py = y;
    pv = v;
  }
  ctx.restore();
}

export function Chart({
  times,
  values,
  specs,
  height = 150,
  windowSec = null,
  yRange = null,
  y2Range = null,
  yTickFmt,
  fmt,
  compact = false,
  emptyHint = "нет данных",
}: ChartProps) {
  const wrapRef = useRef<HTMLDivElement | null>(null);
  const chartRef = useRef<uPlot | null>(null);
  const heatPaintRef = useRef<(() => void) | null>(null);
  // last data tick: newest sample time + when it arrived (for the slide)
  const slideRef = useRef<{ t1: number; at: number }>({ t1: 0, at: 0 });
  const dataRef = useRef({ times, values });
  dataRef.current = { times, values };

  const yKey = yRange ? yRange.join(":") : "";
  const y2Key = y2Range ? y2Range.join(":") : "";
  const hasY2 = specs.some((s) => s.scale === "y2");
  const specsKey = specs.map((s) => `${s.label}|${s.scale ?? "y"}|${s.heat ? 1 : 0}`).join(",");
  const empty = times.length === 0;

  // create / recreate the chart when its structure changes
  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;

    const gridColor = cssVar("--chart-grid", "#1c2330");
    const axisColor = cssVar("--chart-axis", "#626c7d");

    const axes: uPlot.Axis[] = compact
      ? [{ show: false }, { show: false }]
      : [
          {
            stroke: axisColor,
            font: AXIS_FONT,
            size: 26,
            grid: { show: true, stroke: gridColor, width: 1 },
          },
          {
            stroke: axisColor,
            font: AXIS_FONT,
            size: 46,
            grid: { show: true, stroke: gridColor, width: 1 },
            values: yTickFmt
              ? (_self: uPlot, splits: number[]) => splits.map((v) => yTickFmt(v))
              : undefined,
          },
          // uPlot's default side for the third axis is LEFT (side: 3), which
          // drew a second column of ticks next to the y axis; only create it
          // when a series actually uses the y2 scale, and pin it to the right
          ...(hasY2
            ? [
                {
                  stroke: axisColor,
                  font: AXIS_FONT,
                  size: 46,
                  scale: "y2",
                  side: 1,
                  grid: { show: false },
                },
              ]
            : []),
        ];

    const scales: Record<string, uPlot.Scale> = { x: { time: true } };
    if (yRange) scales.y = { range: yRange };
    if (y2Range) scales.y2 = { range: y2Range };

    // series are 1-based in uPlot (0 = x); paint heat ones after the draw pass
    const heatIdx = specs.map((s, i) => (s.heat ? i + 1 : 0)).filter((i) => i > 0);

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
        ...specs.map((s) => ({
          label: s.label,
          stroke: s.heat ? "transparent" : s.color,
          fill: s.fill ?? undefined,
          width: s.width ?? 1.6,
          scale: s.scale ?? "y",
          dash: s.dash,
          spanGaps: true,
          pxAlign: 0,
        })),
      ],
    };

    const chart = new uPlot(opts, toAligned(dataRef.current.times, dataRef.current.values), el);
    chartRef.current = chart;

    // heat overlay: a transparent canvas over the plot painting the line in
    // load-dependent colours (uPlot strokes heat series transparent and cannot
    // vary stroke colour per segment)
    let overlay: HTMLCanvasElement | null = null;
    if (heatIdx.length) {
      overlay = document.createElement("canvas");
      overlay.className = "chart-heat-overlay";
      el.appendChild(overlay);
    }
    const paintHeat = () => {
      const c = overlay;
      if (!c) return;
      const w = el.clientWidth;
      if (w === 0) return;
      const dpr = window.devicePixelRatio || 1;
      const pw = Math.round(w * dpr);
      const ph = Math.round(height * dpr);
      if (c.width !== pw || c.height !== ph) {
        c.width = pw;
        c.height = ph;
        c.style.width = `${w}px`;
        c.style.height = `${height}px`;
      }
      const ctx = c.getContext("2d");
      if (!ctx) return;
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.clearRect(0, 0, w, height);
      for (const si of heatIdx) heatStroke(ctx, chart, si);
    };
    heatPaintRef.current = paintHeat;
    requestAnimationFrame(paintHeat); // once laid out

    const ro = new ResizeObserver(() => {
      const w = wrapRef.current?.clientWidth ?? 0;
      if (w > 0) {
        chart.setSize({ width: w, height });
        paintHeat();
      }
    });
    ro.observe(el);

    return () => {
      ro.disconnect();
      if (heatPaintRef.current === paintHeat) heatPaintRef.current = null;
      overlay?.remove();
      chart.destroy();
      chartRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [compact, height, specsKey, yKey, y2Key]);

  // push new data on every tick
  useEffect(() => {
    const chart = chartRef.current;
    if (!chart || empty) return;
    chart.setData(toAligned(times, values));
    if (windowSec != null) {
      const t1 = times[times.length - 1];
      chart.setScale("x", { min: (t1 - windowSec) * 1000, max: t1 * 1000 });
      slideRef.current = { t1, at: performance.now() };
    }
    heatPaintRef.current?.();
  }, [times, values, windowSec, empty]);

  // slide the x-window between ticks so scrolling is smooth (see ticker)
  useEffect(() => {
    if (windowSec == null) return;
    let lastStep = 0;
    return subscribeTick((now) => {
      if (now - lastStep < STEP_MS) return;
      lastStep = now;
      const chart = chartRef.current;
      const s = slideRef.current;
      if (!chart || !s.t1) return;
      const lead = Math.min((now - s.at) / 1000, LEAD_CAP_SEC);
      const max = (s.t1 + lead) * 1000;
      chart.setScale("x", { min: max - windowSec * 1000, max });
      heatPaintRef.current?.();
    });
  }, [windowSec]);

  const legend = useMemo(() => {
    if (compact) return null;
    return (
      <div className="chart-legend">
        {specs.map((s, i) => {
          const v = lastNonNull(values[i]);
          return (
            <span className="legend-chip" key={s.label}>
              <i style={{ background: s.color }} />
              {s.label}
              <b>{fmt ? fmt(v) : fmtNum(v, 1)}</b>
            </span>
          );
        })}
      </div>
    );
  }, [specs, values, fmt, compact]);

  return (
    <div className={compact ? "chart chart-compact" : "chart"}>
      {legend}
      <div className="chart-canvas-wrap" ref={wrapRef}>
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
}: {
  times: number[];
  values: (number | null)[][];
  color: string;
  fill?: string;
  height?: number;
}) {
  const specs = useMemo<SeriesSpec[]>(() => [{ label: "", color, fill: fill ?? null }], [color, fill]);
  return (
    <Chart
      compact
      times={times}
      values={values}
      specs={specs}
      height={height}
      emptyHint=""
    />
  );
}
