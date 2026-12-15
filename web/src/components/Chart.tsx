// Thin React wrapper around uPlot: one component for full charts and
// compact sparklines. Data flows in as aligned arrays; the chart instance
// is created once and updated with setData() on every tick.

import { useEffect, useMemo, useRef, useState, type CSSProperties } from "react";
import uPlot from "uplot";
import "uplot/dist/uPlot.min.css";
import { fmtNum } from "../api";
import { useTheme, getTheme } from "../theme";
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
   *  charts should eat the free height instead of leaving a gap below them.
   *  The floor is exposed to the stylesheet as the --fill-min custom property
   *  (value: `height`), so a layout can lower it per context: the dashboard
   *  speed block shrinks its floor in the two-column row (the CPU card must
   *  anchor the row height) and keeps the design height in the stack. There
   *  is no separate prop: no caller ever passed one */
  fill?: boolean;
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
  /** hard-pin the axis top at this value regardless of the data or the
   *  auto-range padding: the RAM chart caps the axis at the system's total
   *  memory, so the fill heights always read against the whole machine */
  yMaxFixed?: number | null;
  /** fixed right-axis range */
  y2Range?: [number, number] | null;
  /** format legend values (default: fmtNum) */
  fmt?: (v: number | null) => string;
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

// Series colours arrive as CSS variable references ("var(--green)") so a theme
// swap re-colours them; the canvas cannot paint a var(), so resolve it to the
// concrete colour the computed style reports before any stroke/fill/alpha math.
// Plain hex / rgb / gradient strings pass through untouched.
function resolveColor(c: string): string {
  if (typeof c !== "string") return c;
  const m = /^var\(\s*(--[\w-]+)\s*\)$/.exec(c.trim());
  return m ? cssVar(m[1], "#888888") : c;
}

const AXIS_FONT = '11px system-ui, -apple-system, "Segoe UI", Roboto, sans-serif';

function toAligned(times: number[], values: (number | null)[][]): uPlot.AlignedData {
  const ms = times.map((t) => t * 1000);
  return [ms, ...values] as uPlot.AlignedData;
}

/** Current legend value: the LAST slot only. A trailing null is the honest
 *  "no reading now" state; scanning backwards would present an old sample as
 *  current (the bug this helper replaces). */
function lastShownValue(arr: (number | null)[] | undefined): number | null {
  if (!arr || arr.length === 0) return null;
  const v = arr[arr.length - 1];
  return v !== null && v !== undefined && Number.isFinite(v) ? v : null;
}

// ---------------------------------------------------------------- heat line
// the per-value load ramp (0 % green -> 55 % amber -> 100 % red) lives in
// heat.ts, shared with the per-core grid

/** "rgb(...)" / "rgba(...)" / "#rrggbb" / "#rgb" -> "rgba(...,a)": the area
 *  fills reuse the line colours at 22 % alpha, same rule as the core cells.
 *  rgba() is REWRITTEN (the channel is replaced): the old version returned it
 *  untouched, so an already-translucent colour kept its own alpha instead of
 *  getting the fill's 22 %. Both the legacy comma form and the modern
 *  space/slash form are parsed; the alpha component is always replaced. */
function withAlpha(color: string, a: number): string {
  const c = color.trim();
  const fn = /^rgba?\(([^)]*)\)$/i.exec(c);
  if (fn) {
    const parts = fn[1].split(/[\s,/]+/).filter((p) => p.length > 0);
    if (parts.length < 3) return c;
    return `rgba(${parts[0]},${parts[1]},${parts[2]},${a})`;
  }
  const hex = /^#([0-9a-f]{3}|[0-9a-f]{6})$/i.exec(c);
  if (hex) {
    const h = hex[1].length === 3
      ? hex[1].split("").map((ch) => ch + ch).join("")
      : hex[1];
    const n = parseInt(h, 16);
    return `rgba(${(n >> 16) & 255},${(n >> 8) & 255},${n & 255},${a})`;
  }
  return color;
}

// identity ids for the spec callbacks (colorAt): the overlay cache signature
// has to notice a new closure, and a function cannot be stringified
const fnIds = new WeakMap<object, number>();
let fnSeq = 0;
function fnId(f: unknown): number {
  if (typeof f !== "function") return 0;
  let id = fnIds.get(f);
  if (id === undefined) {
    id = ++fnSeq;
    fnIds.set(f, id);
  }
  return id;
}

/** first index i with xs[i] >= target — xs is time-ordered, so the sample
 *  window is a contiguous slice and can be located in log(n) instead of
 *  walking the whole buffer (see collect) */
function lowerBound(xs: ArrayLike<number>, target: number): number {
  let lo = 0;
  let hi = xs.length;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (xs[mid] < target) lo = mid + 1;
    else hi = mid;
  }
  return lo;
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

    const gridColor = cssVar("--chart-grid", "#1c2330");
    const axisColor = cssVar("--chart-axis", "#5d6879");

    const axes: uPlot.Axis[] = compact
      ? [{ show: false }, { show: false }]
      : [
          { show: false }, // x: time labels eat a row of space and say little
          {
            stroke: axisColor,
            font: AXIS_FONT,
            size: narrowAxis ? 34 : 46,
            grid: { show: true, stroke: gridColor, width: 1 },
            // adaptive decimals: an axis spanning a tiny range (idle after a
            // burst: ~0.05 tok/s) rounded every tick to the same «0», and a
            // chart whose whole axis reads «0 0 0 0 0» looks like it lies
            // about where its lines are; scale the decimals to the tick step
            values: (u: uPlot, vs: number[]) => {
              const r = u.scales.y;
              const span = (r?.max ?? 0) - (r?.min ?? 0);
              const dec = span > 0 ? Math.max(0, Math.min(6, Math.ceil(-Math.log10(span / 4)))) : 0;
              return vs.map((v) => fmtNum(v, dec));
            },
          },
          // uPlot's default side for the third axis is LEFT (side: 3), which
          // drew a second column of ticks next to the y axis; only create it
          // when a series actually uses the y2 scale, and pin it to the right
          ...(hasY2
            ? [
                {
                  stroke: axisColor,
                  font: AXIS_FONT,
                  size: narrowAxis ? 34 : 46,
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
      // With yMaxFixed too, the scale is fully fixed: bottom and top both
      // pinned, the fill height reads against the pinned top (VRAM chart:
      // max = the card's memory).
      scales.y = {
        range: (
          _self: uPlot,
          _initMin: number | null,
          initMax: number | null,
        ) => {
          if (yMaxFixed != null) return [yMinFixed, yMaxFixed];
          if (!Number.isFinite(initMax as number) || (initMax as number) <= yMinFixed)
            return [yMinFixed, yMinFixed + 1];
          const m = initMax as number;
          return [yMinFixed, m + (m - yMinFixed) * 0.1];
        },
      };
    else if (yMaxFixed != null)
      // hard top: the axis never climbs past this value (the RAM chart caps
      // it at the system's total memory, so the fills read against the whole
      // machine); the bottom keeps auto-ranging with the usual ~10 % padding.
      // Clamped and idempotent, like the clamps below.
      scales.y = {
        range: (_self: uPlot, initMin: number | null, initMax: number | null) => {
          const lo = Number.isFinite(initMin as number) ? (initMin as number) : 0;
          const hi = Number.isFinite(initMax as number) ? (initMax as number) : lo;
          return [lo - Math.max(hi - lo, 1) * 0.1, yMaxFixed];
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

    // overlay canvas above uPlot: every line and area is hand-painted here as
    // a smooth spline (the GPU-util look). uPlot keeps scales/data/cursor but
    // strokes and fills nothing of its own.
    const overlay = document.createElement("canvas");
    overlay.className = "chart-heat-overlay";
    el.appendChild(overlay);
    let ox = 0;
    let oy = 0;

    type RawPoint = { x: number; y: number; value: number; ts: number };
    type Segment = { pts: Array<[number, number]>; vals: number[] };

    const collect = (si: number): Segment[] => {
      const xs = chart.data[0];
      const ys = chart.data[si];
      if (!xs || !ys) return [];
      const xMin = chart.scales.x.min ?? -Infinity;
      const xMax = chart.scales.x.max ?? Infinity;
      const span = Number.isFinite(xMin) && Number.isFinite(xMax) ? xMax - xMin : 0;
      const m = span * 0.05;
      const scale = (chart.series[si].scale ?? "y") as string;
      // Off-window samples are dropped to keep the slice small, but the
      // nearest samples on both sides survive as anchors. Crucially the
      // scan keeps NULL SLOTS: compacting them away would join the finite
      // samples on either side into a line through a real outage.
      let start = lowerBound(xs, xMin - m);
      const ordered = !(start > 0 && start < xs.length && xs[start - 1] >= xMin - m);
      const indices: number[] = [];
      if (!ordered) {
        // timestamp jumped back after an engine restart: binary search is
        // meaningless. Keep the extended window plus one finite anchor on
        // each side, and every slot between them (nulls included).
        let anchorL = -1;
        let anchorR = -1;
        let first = -1;
        let last = -1;
        for (let i = 0; i < xs.length; i++) {
          const v = ys[i];
          const finite = v != null && Number.isFinite(v);
          if (xs[i] < xMin - m) {
            if (finite) anchorL = i;
          } else if (xs[i] > xMax + m) {
            if (finite && anchorR < 0) anchorR = i;
          } else {
            if (first < 0) first = i;
            last = i;
          }
        }
        const edges = [first, last, anchorL, anchorR].filter((i) => i >= 0);
        if (edges.length > 0) {
          const from = Math.min(...edges);
          const to = Math.max(...edges);
          for (let i = from; i <= to; i++) indices.push(i);
        }
      } else {
        let anchorL = -1;
        for (let i = start - 1; i >= 0; i--) {
          const v = ys[i];
          if (v != null && Number.isFinite(v)) {
            anchorL = i;
            break;
          }
        }
        const from = anchorL >= 0 ? anchorL : start;
        for (let i = from; i < xs.length; i++) {
          indices.push(i);
          // first sample past the right margin is the anchor (or, when it is
          // a null, proof that the line must stop here)
          if (xs[i] > xMax + m) break;
        }
      }

      // Keep one entry per source position, including nulls, then split into
      // contiguous finite runs. A separate run is a separate Path2D below, so
      // neither the stroke nor the fill can bridge a gap.
      const samples: Array<RawPoint | null> = [];
      for (const i of indices) {
        const v = ys[i];
        if (v == null || !Number.isFinite(v)) {
          samples.push(null);
          continue;
        }
        const x = chart.valToPos(xs[i], "x") + ox;
        const y = chart.valToPos(v, scale) + oy;
        if (!Number.isFinite(x) || !Number.isFinite(y)) {
          samples.push(null);
          continue;
        }
        samples.push({ x, y, value: v, ts: xs[i] });
      }
      const rawSegments: RawPoint[][] = [];
      let current: RawPoint[] = [];
      for (const sample of samples) {
        if (sample === null) {
          if (current.length > 0) {
            rawSegments.push(current);
            current = [];
          }
          continue;
        }
        current.push(sample);
      }
      if (current.length > 0) rawSegments.push(current);

      const spanSec = span / 1000;
      const winSec = windowSecRef.current;
      const wMs = (winSec != null ? Math.max(1, winSec / 120) : 1) * 1000;
      const out: Segment[] = [];
      for (const raw of rawSegments) {
        let pts: Array<[number, number]> = raw.map((r) => [r.x, r.y]);
        let vals: number[] = raw.map((r) => r.value);
        const tsms: number[] = raw.map((r) => r.ts);
        // causal moving average, reset at every gap: smoothing must never
        // borrow samples from the other side of a null
        const pre: number[] = new Array(vals.length + 1);
        pre[0] = 0;
        for (let i = 0; i < vals.length; i++) pre[i + 1] = pre[i] + vals[i];
        let lo = 0;
        for (let i = 0; i < vals.length; i++) {
          while (tsms[i] - tsms[lo] > wMs) lo++;
          vals[i] = (pre[i + 1] - pre[lo]) / (i + 1 - lo);
          pts[i][1] = chart.valToPos(vals[i], scale) + oy;
        }
        // decimation is also per segment: a bucket must not average across a
        // gap and recreate the line the null just removed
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
        out.push({ pts, vals });
      }
      return out;
    };

    // One cached layer per series: the traced Path2D outline (stroke) and
    // area (fill) plus the paint styles. Building these costs the whole
    // collect()/smoothing/decimation pass plus, for heat series, a gradient
    // with one stop per point — several hundred stops. Nothing in them
    // depends on the wall clock, only on the data revision, the y scales, the
    // plot box and the styles; a sliding x-window of constant span is a pure
    // translation of the same pixels, so between data ticks (data ~2 Hz,
    // ticker 10 Hz) the ticker just shifts the cached paths. That is the
    // whole point: 19 charts x 4 series were re-tessellated 10 times a
    // second for data that changes twice a second.
    type PaintedSegment = {
      stroke: Path2D;
      fill: Path2D | null;
      strokeStyle: string | CanvasGradient;
      fillStyle: string | CanvasGradient | null;
    };
    type Layer = {
      /** one entry per contiguous finite run — never a path across a null */
      paths: PaintedSegment[];
      width: number;
      dash: number[];
    };
    let layers: Layer[] = [];
    let hasCache = false;
    let layerSig = "";
    let layerXMin = 0;
    let layerSpan = 0;

    /** styles are read through specsRef on every paint, so hash them into the
     *  cache signature: a colour/width/dash/fill change repaints the cached
     *  paths instead of being ignored until the next data tick */
    const styleKey = (): string =>
      specsRef.current
        .map((s) =>
          [
            s.color,
            s.width ?? 1.6,
            s.dash ? s.dash.join(",") : "",
            s.fill ?? "",
            s.heat ? 1 : 0,
            s.scale ?? "y",
            fnId(s.colorAt),
          ].join("~"),
        )
        .join(";");

    const rebuildLayers = (ctx: CanvasRenderingContext2D, bottom: number) => {
      const collected: Segment[][] = [];
      for (let si = 1; si < chart.series.length; si++) collected.push(collect(si));
      layers = [];
      for (let k = 0; k < collected.length; k++) {
        const spec = specsRef.current[k];
        if (!spec) continue;
        // series colours are var() references; the canvas needs concrete ones
        const color = resolveColor(spec.color);
        const fillColor = spec.fill ? resolveColor(spec.fill as string) : null;
        const paths: PaintedSegment[] = [];
        for (const { pts, vals } of collected[k]) {
          if (pts.length < 2) continue;
          // area fill under the spline — an explicit fill wins; heat/colorAt
          // series use a gradient in their own colour. Each segment is closed
          // separately, so the fill cannot bridge a gap either.
          let fillPath: Path2D | null = null;
          let fillStyle: string | CanvasGradient | null = null;
          const wants = spec.fill || spec.heat || spec.colorAt;
          if (wants) {
            const plain = spec.fill && !spec.heat && !spec.colorAt;
            // on a white card the dark theme's 22 % wash reads as a dirty
            // olive; thin the fill in the light theme so the load colour
            // stays a hint instead of a stain
            const fillA = getTheme() === "light" ? 0.1 : 0.22;
            const colorAt = (i: number): string => {
              if (spec.heat) return withAlpha(heatColor(vals[i]), fillA);
              if (spec.colorAt) return withAlpha(spec.colorAt(vals[i]), fillA);
              return withAlpha(color, fillA);
            };
            fillPath = new Path2D();
            traceSmooth(fillPath, pts);
            fillPath.lineTo(pts[pts.length - 1][0], bottom);
            fillPath.lineTo(pts[0][0], bottom);
            fillPath.closePath();
            fillStyle = plain ? (fillColor as string) : gradAlongX(ctx, pts, colorAt);
          }
          // the spline itself: heat series get a load-coloured gradient
          // stroke, the rest their solid colour
          const path = new Path2D();
          traceSmooth(path, pts);
          const strokeStyle: string | CanvasGradient = spec.heat
            ? gradAlongX(ctx, pts, (i) => heatColor(vals[i]))
            : spec.colorAt
              ? gradAlongX(ctx, pts, (i) => spec.colorAt!(vals[i]))
              : color;
          paths.push({ stroke: path, fill: fillPath, strokeStyle, fillStyle });
        }
        if (paths.length > 0) {
          layers.push({ paths, width: spec.width ?? 1.6, dash: spec.dash ?? [] });
        }
      }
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
      const plotW = bbox.width / dpr;
      const plotH = bbox.height / dpr;
      const bottom = oy + plotH;
      const xMin = chart.scales.x.min ?? 0;
      const xMax = chart.scales.x.max ?? 0;
      const span = xMax - xMin;
      // Everything a cached path depends on EXCEPT the x-window offset: the
      // y scales (uPlot re-ranges them with the data), the plot box (axis
      // labels change the left/top inset), the canvas size and dpr (a window
      // move to another screen), the styles, and the data revision (bumped by
      // setData and by the ResizeObserver). Any of them => rebuild.
      const sig = [
        w,
        h,
        dpr,
        bbox.left,
        bbox.top,
        bbox.width,
        bbox.height,
        chart.scales.y?.min,
        chart.scales.y?.max,
        chart.scales.y2?.min,
        chart.scales.y2?.max,
        dataRevRef.current,
        styleKey(),
      ].join("|");
      if (!hasCache || sig !== layerSig || !(span > 0) || Math.abs(span - layerSpan) > 1e-6) {
        rebuildLayers(ctx, bottom);
        hasCache = true;
        layerSig = sig;
        layerXMin = xMin;
        layerSpan = span;
      }
      // the window slid by d(edge) at a constant span: the same pixels move
      // dx to the left, so the cached paths (and their gradients, which are
      // painted in user space) are only translated
      const dx = span > 0 && layerSpan > 0 ? -((xMin - layerXMin) / layerSpan) * plotW : 0;
      ctx.save();
      // clip() leaves the rect subpath in the current path — beginPath()
      // before tracing, or stroke() paints the clip rect as a "frame".
      // Clipped BEFORE the translate so the frame stays the plot box.
      ctx.beginPath();
      ctx.rect(ox, oy, plotW, plotH);
      ctx.clip();
      if (dx !== 0) ctx.translate(dx, 0);
      // pass 1: the area fills
      for (const L of layers) {
        for (const P of L.paths) {
          if (!P.fill || P.fillStyle == null) continue;
          ctx.fillStyle = P.fillStyle;
          ctx.fill(P.fill);
        }
      }
      // pass 2: the splines (one Path2D per contiguous segment)
      for (const L of layers) {
        ctx.lineWidth = L.width;
        ctx.lineJoin = "round";
        ctx.setLineDash(L.dash);
        for (const P of L.paths) {
          ctx.strokeStyle = P.strokeStyle;
          ctx.stroke(P.stroke);
        }
      }
      ctx.setLineDash([]);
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
    return (
      <div className="chart-legend">
        {specs.map((s, i) => {
          // last element only: a trailing null must read «—», not resurrect
          // the previous finite sample as if it were current
          const v = lastShownValue(values[i]);
          return (
            <span className="legend-chip" key={s.label}>
              <i style={{ background: s.colorAt && v != null ? s.colorAt(v) : s.color }} />
              {s.label}
              <b>{fmt ? fmt(v) : fmtNum(v, 1)}</b>
            </span>
          );
        })}
      </div>
    );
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
