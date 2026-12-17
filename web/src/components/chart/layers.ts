// The painting layer: sample collection (windowed slice + anchors), causal
// smoothing, per-segment decimation, the Path2D layer cache and the overlay
// paint. One factory per chart instance — it closes over the uPlot instance,
// the overlay canvas and the refs the cache signature is built from.

import type uPlot from "uplot";
import { getTheme } from "../../theme";
import { heatColor } from "../heat";
import { gradAlongX, traceSmooth } from "../spline";
import { resolveColor } from "./plot";
import type { SeriesSpec } from "./types";

type RawPoint = { x: number; y: number; value: number; ts: number };
type Segment = { pts: Array<[number, number]>; vals: number[] };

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

export interface OverlayPainterDeps {
  /** the chart wrap: the overlay canvas is appended to it and both its axes
   *  are measured from it (paint + the decimation bucket floor) */
  el: HTMLDivElement;
  chart: uPlot;
  /** fill mode: the overlay follows the measured wrap height, not the prop */
  fill: boolean;
  /** design height in px (fill mode ignores it) */
  height: number;
  /** rolling window in seconds — read through the ref so the smoothing
   *  follows the toolbar instead of freezing at the mount-time value */
  windowSecRef: { current: number | null };
  /** series styling — read through the ref on every paint, its hash is part
   *  of the cache signature */
  specsRef: { current: SeriesSpec[] };
  /** revision of the data/host geometry: the layer cache rebuilds when it
   *  changes (setData and ResizeObserver bump it) */
  dataRevRef: { current: number };
}

export function createOverlayPainter({
  el,
  chart,
  fill,
  height,
  windowSecRef,
  specsRef,
  dataRevRef,
}: OverlayPainterDeps) {
  // overlay canvas above uPlot: every line and area is hand-painted here as
  // a smooth spline (the GPU-util look). uPlot keeps scales/data/cursor but
  // strokes and fills nothing of its own.
  const overlay = document.createElement("canvas");
  overlay.className = "chart-heat-overlay";
  el.appendChild(overlay);
  let ox = 0;
  let oy = 0;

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
    // lowerBound is trusted as-is: xs is time-ordered by contract (the
    // buffer merges the server history by ts, the live stream only
    // appends), and for any start it returns the invariant
    // xs[start - 1] < xMin - m holds — the old «timestamps jumped
    // backwards» fallback for an unsorted buffer was unreachable.
    let start = lowerBound(xs, xMin - m);
    const indices: number[] = [];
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

  return { overlay, paintOverlay };
}
