// Thin React wrapper around uPlot: one component for full charts and
// compact sparklines. Data flows in as aligned arrays; the chart instance
// is created once and updated with setData() on every tick.

import { useEffect, useMemo, useRef, type CSSProperties } from "react";
import uPlot from "uplot";
import "uplot/dist/uPlot.min.css";
import { fmtNum } from "../api";
import { heatColor } from "./heat";
import { gradAlongX, traceSmooth } from "./spline";

// ------------------------------------------------------------- ticker
// Data arrives every 500 ms, and pinning the x-window to the newest sample
// makes every chart jump twice a second (the sample ts trails its arrival
// by the poll + network latency, so "max = newest" steps BACK at each
// tick). Instead the viewport advances purely on wall-clock time and data
// is rendered with a deliberate delay: the freshest ~1.2 s of samples stay
// out of frame (they are still in memory), so the newest point enters the
// right edge smoothly and the window NEVER snaps to a sample timestamp.
// A shared rAF loop drives all charts; each chart throttles itself to
// STEP_MS (0.4 px per step at a 60 s window).
const STEP_MS = 100;
const VIEW_DELAY = 1.2;          // render delay, s (>= 2 tick intervals)
const SNAP_AHEAD = 5;            // tab was hidden long: snap, not fast-forward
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
  /** per-value stroke colour (gradient along the line); e.g. temperature */
  colorAt?: (v: number) => string;
  /** ask for the standard area fill (line colour at 22 % alpha) even when
   *  the series has no explicit fill — GPU power / memory use it */
  fillAuto?: boolean;
}

export interface ChartProps {
  /** epoch seconds, ascending */
  times: number[];
  /** one array per series, same length as times (null = gap) */
  values: (number | null)[][];
  specs: SeriesSpec[];
  /** canvas height in px (default 150) */
  height?: number;
  /** stretch to the flex container instead of a fixed pixel height: the wrap
   *  takes flex:1 (floored at `height` px) and the uPlot canvas plus overlay
   *  follow the measured wrap height. For cards the grid stretches, where the
   *  charts should eat the free height instead of leaving a gap below them */
  fill?: boolean;
  /** lower bound for the flex wrap in fill mode (defaults to `height`). The
   *  floor is exposed as the --fill-min custom property so a stylesheet can
   *  lower it per layout: the dashboard speed block shrinks its floor in the
   *  two-column row (the CPU card must anchor the row height) and keeps the
   *  design height in the single-column stack */
  fillMin?: number;
  /** rolling window in seconds; null = show everything passed in */
  windowSec?: number | null;
  /** fixed left-axis range, e.g. [0, 100] for percent charts */
  yRange?: [number, number] | null;
  /** keep the auto range at least this wide on top: the axis never shows
   *  less than `yMaxAtLeast` at the top, and follows the data above it */
  yMaxAtLeast?: number | null;
  /** pin the bottom edge at this value; the axis only grows below it if the
   *  data does — the temperature chart pins the floor at 20 °C */
  yLowerAt?: number | null;
  /** hard-pin the axis bottom at this value regardless of the data or the
   *  auto-range padding: uPlot pads a zero-based counter into negative
   *  territory, so the active-requests chart pins the bottom at exactly 0
   *  while the top keeps auto-ranging */
  yMinFixed?: number | null;
  /** fixed right-axis range */
  y2Range?: [number, number] | null;
  /** format tick values on the left axis */
  yTickFmt?: (v: number) => string;
  /** format legend values (default: fmtNum) */
  fmt?: (v: number | null) => string;
  /** hide the latest values in the legend (when the card's own Stats row
   *  already shows them — otherwise the numbers read twice) */
  legendValues?: boolean;
  /** per-series parenthesised note right after the label in the legend:
   *  live context from the snapshot (GPU memory used/free GiB). It is
   *  deliberately NOT part of the series definition — a label change
   *  feeds specsKey and rebuilds the uPlot instance, while the note only
   *  re-renders the chip */
  legendNote?: (seriesIdx: number) => string | null;
  /** drop the legend entirely (the card labels its series elsewhere) */
  legend?: boolean;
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
// the per-value load ramp (0 % green -> 55 % amber -> 100 % red) lives in
// heat.ts, shared with the per-core grid

/** "rgb(...)" / "#rrggbb" -> "rgba(...,a)": the area fills reuse the line
 *  colours at 22 % alpha, same rule as the core cells */
function withAlpha(color: string, a: number): string {
  if (color.startsWith("rgba")) return color;
  if (color.startsWith("rgb(")) return color.replace("rgb(", "rgba(").replace(")", `,${a})`);
  const m = /^#([0-9a-f]{6})$/i.exec(color);
  if (m) {
    const n = parseInt(m[1], 16);
    return `rgba(${(n >> 16) & 255},${(n >> 8) & 255},${n & 255},${a})`;
  }
  return color;
}

export function Chart({
  times,
  values,
  specs,
  height = 150,
  fill = false,
  fillMin,
  windowSec = null,
  yRange = null,
  yMaxAtLeast = null,
  yLowerAt = null,
  yMinFixed = null,
  y2Range = null,
  yTickFmt,
  fmt,
  legendValues = true,
  legendNote,
  legend: showLegend = true,
  compact = false,
  emptyHint = "нет данных",
}: ChartProps) {
  const wrapRef = useRef<HTMLDivElement | null>(null);
  const chartRef = useRef<uPlot | null>(null);
  const heatPaintRef = useRef<(() => void) | null>(null);
  // viewport clock in data-time seconds: advances with wall clock only,
  // corrected FORWARD and gradually (never snaps to a sample timestamp)
  const slideRef = useRef({ edge: 0, target: 0, at: 0 });
  const dataRef = useRef({ times, values });
  dataRef.current = { times, values };
  // collect() runs inside the chart-creation effect, which does not re-run
  // on window changes; read windowSec through a ref so the smoothing
  // follows the toolbar instead of freezing at the mount-time value
  const windowSecRef = useRef(windowSec);
  windowSecRef.current = windowSec;
  // same rule for the series styling and the axis formatter: they are
  // captured by the chart-creation effect, whose key below is structural —
  // a style-only change (color, width, dash, fill, a new formatter
  // closure) must repaint without a rebuild, so the overlay and the axis
  // values read them through refs instead of the creation-time snapshot
  const specsRef = useRef(specs);
  specsRef.current = specs;
  const yTickFmtRef = useRef(yTickFmt);
  yTickFmtRef.current = yTickFmt;

  const yKey = yRange ? yRange.join(":") : `cap:${yMaxAtLeast ?? ""}|${yLowerAt ?? ""}|${yMinFixed ?? ""}`;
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

    const gridColor = cssVar("--chart-grid", "#1c2330");
    const axisColor = cssVar("--chart-axis", "#626c7d");

    const axes: uPlot.Axis[] = compact
      ? [{ show: false }, { show: false }]
      : [
          { show: false }, // x: time labels eat a row of space and say little
          {
            stroke: axisColor,
            font: AXIS_FONT,
            size: 46,
            grid: { show: true, stroke: gridColor, width: 1 },
            // the formatter is read through a ref: a new closure (same
            // shape) applies from the next redraw, not only on a rebuild
            values: yTickFmt
              ? (_self: uPlot, splits: number[]) => {
                  const f = yTickFmtRef.current;
                  return splits.map((v) => (f != null ? f(v) : String(v)));
                }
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
    // fixed ranges keep a small absolute margin so 0 % / 100 % lines do not
    // sit exactly on the plot border; dynamic scales use uPlot's native
    // auto-range (which pads by 10 % itself) — a custom range FUNCTION here
    // compounds: uPlot re-invokes it with the already-ranged min/max, so the
    // span grew every draw and squeezed the line into a sliver
    if (yRange) scales.y = { range: [yRange[0] - 2, yRange[1] + 2] };
    else if (yMinFixed != null)
      // hard bottom: uPlot's default snapNumY pads a zero-based counter
      // into negative territory, so pin the bottom exactly and let the
      // top auto-range. A custom range REPLACES snapNumY, headroom and all:
      // uPlot hands raw (unpadded) data min/max to the function, so the ~10 %
      // top headroom has to be added here — without it a plateau at the data
      // max sits exactly on the plot border and the stroke reads as "cut off
      // at the top". Guards: uPlot hands null maxes while the series is
      // empty and 0 for an all-zero one — [yMinFixed, null] or a zero span
      // would NaN every position and kill the axis, so both fall back to a
      // 1-unit top (uPlot's own default maps an all-zero counter to
      // [0, 100]; 1 unit keeps the tick labels sane).
      scales.y = {
        range: (
          _self: uPlot,
          _initMin: number | null,
          initMax: number | null,
        ) => {
          if (!Number.isFinite(initMax as number) || (initMax as number) <= yMinFixed)
            return [yMinFixed, yMinFixed + 1];
          const m = initMax as number;
          return [yMinFixed, m + (m - yMinFixed) * 0.1];
        },
      };
    else if (yMaxAtLeast != null || yLowerAt != null)
      // clamps, idempotent on purpose: uPlot may re-invoke a range function
      // with the already-ranged min/max, and clamps settle instead of growing
      // or shrinking on every call. The caps alone leave no headroom when
      // the data crosses them (a 80 °C series in a 75 °C-capped axis would
      // touch the border), so the data side gets the same ~10 % headroom
      // snapNumY would have padded.
      scales.y = {
        range: (_self: uPlot, initMin: number | null, initMax: number | null) => {
          const lo = Number.isFinite(initMin as number) ? (initMin as number) : null;
          const hi = Number.isFinite(initMax as number) ? (initMax as number) : null;
          const delta = lo != null && hi != null ? hi - lo : 0;
          return [
            yLowerAt != null
              ? lo != null
                ? Math.min(yLowerAt, lo - delta * 0.1)
                : yLowerAt
              : (lo as number),
            yMaxAtLeast != null
              ? hi != null
                ? Math.max(yMaxAtLeast, hi + delta * 0.1)
                : yMaxAtLeast
              : (hi as number),
          ];
        },
      };
    if (y2Range) scales.y2 = { range: [y2Range[0] - 2, y2Range[1] + 2] };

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
          spanGaps: true,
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

    // overlay canvas above uPlot: every line and area is hand-painted here as
    // a smooth spline (the GPU-util look). uPlot keeps scales/data/cursor but
    // strokes and fills nothing of its own.
    const overlay = document.createElement("canvas");
    overlay.className = "chart-heat-overlay";
    el.appendChild(overlay);
    let ox = 0;
    let oy = 0;

    const collect = (si: number): { pts: Array<[number, number]>; vals: number[] } => {
      const xs = chart.data[0];
      const ys = chart.data[si];
      let pts: Array<[number, number]> = [];
      let vals: number[] = [];
      const tsms: number[] = [];
      if (!xs || !ys) return { pts, vals };
      const xMin = chart.scales.x.min ?? -Infinity;
      const xMax = chart.scales.x.max ?? Infinity;
      const span = Number.isFinite(xMin) && Number.isFinite(xMax) ? xMax - xMin : 0;
      const m = span * 0.05;
      const scale = (chart.series[si].scale ?? "y") as string;
      // Off-window samples are dropped to keep the slice small, but two of
      // them must survive as anchors: the nearest point LEFT of the margin
      // and the nearest RIGHT of it. Without the left anchor a sparse series
      // (per-request charts: one point per completed request) starts mid-plot
      // with a hard vertical edge, because the segment that enters the view
      // from the left border loses its first vertex; dense 2 Hz series never
      // showed it — a sample always sat inside the margin. The anchors are
      // farther than m from any kept point, hence outside every moving-
      // average window, so in-view values stay bit-identical.
      const keep: number[] = [];
      let anchorL = -1;
      let anchorR = -1;
      for (let i = 0; i < xs.length; i++) {
        const v = ys[i];
        if (v == null || Number.isNaN(v)) continue; // spanGaps: skip, keep line
        if (xs[i] < xMin - m) {
          anchorL = i; // keep overwriting: xs is time-ordered, so the last
          continue; // left-out point is the one closest to xMin
        }
        if (xs[i] > xMax + m) {
          if (anchorR < 0) anchorR = i; // first right-out point is closest to xMax
          continue;
        }
        keep.push(i);
      }
      if (anchorL >= 0) keep.unshift(anchorL);
      if (anchorR >= 0) keep.push(anchorR);
      for (const i of keep) {
        const v = ys[i];
        if (v == null || Number.isNaN(v)) continue;
        const x = chart.valToPos(xs[i], "x") + ox;
        const y = chart.valToPos(v, scale) + oy;
        if (!Number.isFinite(x) || !Number.isFinite(y)) continue;
        pts.push([x, y]);
        vals.push(v);
        tsms.push(xs[i]);
      }
      // Two-stage smoothing, both stable against new arrivals:
      //
      // 1) causal moving average: value(t) = mean of the samples in
      //    [t-W, t], W = max(1, windowSec/120) s — light by design: the
      //    user asked for the smoothing to be less aggressive, so W only
      //    takes the edge off the 1 Hz monitor steps. It depends only on
      //    PAST samples, so a point's smoothed value is final the moment
      //    its last sample arrives and never changes afterwards — the
      //    curve behind the tip is frozen by construction in every phase
      //    of history. The old bucket grid that followed the live data
      //    span re-partitioned on every tick while the history was young:
      //    the "jumps when points start appearing" on the 1 min window.
      // 2) decimation on an epoch grid (multiples of b): finished buckets
      //    hold fixed samples, so the warm curve stays frame-stable. While
      //    the slice has <= 240 samples the raw smoothed points are drawn
      //    instead — few enough for the spline, and the grid never has to
      //    chase the growing data.
      const winSec = windowSecRef.current;
      const wMs = (winSec != null ? Math.max(1, winSec / 120) : 1) * 1000;
      const pre: number[] = new Array(vals.length + 1);
      pre[0] = 0;
      for (let i = 0; i < vals.length; i++) pre[i + 1] = pre[i] + vals[i];
      let lo = 0;
      for (let i = 0; i < vals.length; i++) {
        while (tsms[i] - tsms[lo] > wMs) lo++;
        vals[i] = (pre[i + 1] - pre[lo]) / (i + 1 - lo);
        pts[i][1] = chart.valToPos(vals[i], scale) + oy;
      }
      const spanSec = span / 1000;
      if (pts.length > 240 && spanSec > 0) {
        let b = winSec != null ? Math.max(0.5, winSec / 240) : 0.5;
        b = Math.max(b, spanSec / Math.max(48, (el.clientWidth || 320) / 8));
        const bms = b * 1000;
        const mp: Array<[number, number]> = [];
        const mv: number[] = [];
        let cur = NaN;
        let st = 0;
        let sv = 0;
        let sc = 0;
        const flush = () => {
          if (sc === 0) return;
          const t = st / sc;
          const v = sv / sc;
          const x = chart.valToPos(t, "x") + ox;
          const y = chart.valToPos(v, scale) + oy;
          if (Number.isFinite(x) && Number.isFinite(y)) {
            mp.push([x, y]);
            mv.push(v);
          }
        };
        for (let i = 0; i < tsms.length; i++) {
          const key = Math.floor(tsms[i] / bms);
          if (key !== cur) {
            flush();
            cur = key;
            st = 0;
            sv = 0;
            sc = 0;
          }
          st += tsms[i];
          sv += vals[i];
          sc++;
        }
        flush();
        pts = mp;
        vals = mv;
      }
      return { pts, vals };
    };

    const paintOverlay = () => {
      const c = overlay;
      const w = el.clientWidth;
      // fill mode: the wrap's height comes from the flex allocation, not the
      // prop — measure it so the overlay canvas matches the uPlot canvas
      const h = fill ? el.clientHeight : height;
      if (!c || w === 0 || h === 0) return;
      const dpr = window.devicePixelRatio || 1;
      const pw = Math.round(w * dpr);
      const ph = Math.round(h * dpr);
      if (c.width !== pw || c.height !== ph) {
        c.width = pw;
        c.height = ph;
        c.style.width = `${w}px`;
        c.style.height = `${h}px`;
      }
      const ctx = c.getContext("2d");
      if (!ctx) return;
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.clearRect(0, 0, w, h);
      const bbox = (chart as unknown as { bbox: { left: number; top: number; width: number; height: number } }).bbox;
      ox = bbox.left / dpr;
      oy = bbox.top / dpr;
      ctx.save();
      // clip() leaves the rect subpath in the current path — beginPath()
      // before tracing, or stroke() paints the clip rect as a "frame"
      ctx.beginPath();
      ctx.rect(ox, oy, bbox.width / dpr, bbox.height / dpr);
      ctx.clip();
      const collected: { pts: Array<[number, number]>; vals: number[] }[] = [];
      for (let si = 1; si < chart.series.length; si++) collected.push(collect(si));
      const bottom = oy + bbox.height / dpr;
      // pass 1: area fills under the splines — every series gets one, by the
      // same rule as the core cells: the line colour at 22 % alpha, as a
      // gradient where the line colour varies along x; explicit spec.fill wins
      for (let k = 0; k < collected.length; k++) {
        const spec = specsRef.current[k];
        const { pts, vals } = collected[k];
        if (!spec || pts.length < 2) continue;
        const wants = spec.fill || spec.heat || spec.colorAt || spec.fillAuto;
        if (!wants) continue;
        const plain = spec.fill && !spec.heat && !spec.colorAt;
        const colorAt = (i: number): string => {
          if (spec.heat) return withAlpha(heatColor(vals[i]), 0.22);
          if (spec.colorAt) return withAlpha(spec.colorAt(vals[i]), 0.22);
          return withAlpha(spec.color, 0.22);
        };
        const fill = new Path2D();
        traceSmooth(fill, pts);
        fill.lineTo(pts[pts.length - 1][0], bottom);
        fill.lineTo(pts[0][0], bottom);
        fill.closePath();
        ctx.fillStyle = plain ? (spec.fill as string) : gradAlongX(ctx, pts, colorAt);
        ctx.fill(fill);
      }
      // pass 2: the splines themselves; heat series get a load-coloured
      // gradient stroke, the rest their solid colour
      for (let k = 0; k < collected.length; k++) {
        const spec = specsRef.current[k];
        const { pts, vals } = collected[k];
        if (!spec || pts.length < 2) continue;
        const path = new Path2D();
        traceSmooth(path, pts);
        ctx.lineWidth = spec.width ?? 1.6;
        ctx.lineJoin = "round";
        ctx.setLineDash(spec.dash ?? []);
        ctx.strokeStyle = spec.heat
          ? gradAlongX(ctx, pts, (i) => heatColor(vals[i]))
          : spec.colorAt
            ? gradAlongX(ctx, pts, (i) => spec.colorAt!(vals[i]))
            : spec.color;
        ctx.stroke(path);
        ctx.setLineDash([]);
      }
      ctx.restore();
    };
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
      const h = fill ? (wrapRef.current?.clientHeight ?? 0) : height;
      if (w > 0 && h > 0) {
        chart.setSize({ width: w, height: h });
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
  }, [compact, height, fill, specsKey, yKey, y2Key]);

  // push new data on every tick
  useEffect(() => {
    const chart = chartRef.current;
    if (!chart) return;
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
      if (s.edge === 0 || target - s.edge > SNAP_AHEAD) {
        s.edge = target; // first sync, or long data gap (hidden tab): snap
      }
      s.target = Math.max(s.target, target);
      chart.setScale("x", { min: (s.edge - windowSec) * 1000, max: s.edge * 1000 });
    }
    heatPaintRef.current?.();
  }, [times, values, windowSec, empty]);

  // advance the x-window on wall clock between ticks (see ticker)
  useEffect(() => {
    if (windowSec == null) return;
    let lastStep = 0;
    return subscribeTick((now) => {
      if (now - lastStep < STEP_MS) return;
      lastStep = now;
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
      if (s.edge < s.target) s.edge = Math.min(s.edge + dt, s.target);
      chart.setScale("x", { min: (s.edge - windowSec) * 1000, max: s.edge * 1000 });
      heatPaintRef.current?.();
    });
  }, [windowSec]);

  const legend = useMemo(() => {
    if (compact || !showLegend) return null;
    return (
      <div className="chart-legend">
        {specs.map((s, i) => {
          const v = lastNonNull(values[i]);
          const note = legendNote?.(i);
          return (
            <span className="legend-chip" key={s.label}>
              <i style={{ background: s.colorAt && v != null ? s.colorAt(v) : s.color }} />
              {s.label}
              {note != null && ` (${note})`}
              {legendValues && <b>{fmt ? fmt(v) : fmtNum(v, 1)}</b>}
            </span>
          );
        })}
      </div>
    );
  }, [specs, values, fmt, legendValues, legendNote, showLegend, compact]);

  return (
    <div className={compact ? "chart chart-compact" : fill ? "chart chart-fill" : "chart"}>
      {legend}
      <div
        className="chart-canvas-wrap"
        ref={wrapRef}
        style={fill ? ({ "--fill-min": `${fillMin ?? height}px` } as CSSProperties) : undefined}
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
