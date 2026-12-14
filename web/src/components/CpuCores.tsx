// btop-style per-core CPU grid: one canvas, every logical core is a cell with
// a scrolling history LINE (newest at the right, WINDOW_SEC across the cell)
// coloured by load. The line's x-position comes from a wall-clock edge clock
// (same mechanism as Chart.tsx), so it scrolls smoothly between the 500 ms
// data ticks instead of stepping one sample at a time. Redraws on every tick,
// on resize and on the 100 ms ticker; the hover highlight lives on a separate
// overlay canvas, so moving the pointer never repaints the grid behind it.

import { useEffect, useMemo, useRef, useState } from "react";
import type { MouseEvent as ReactMouseEvent } from "react";
import { lastValue, type StateSnapshot } from "../api";
import { heatColor, heatRgba } from "./heat";
import { getTheme } from "../theme";
import { gradAlongX, traceThrough } from "./spline";

// The per-core grid is an instrument panel painted on a canvas, which cannot
// use CSS var(); it carries its own cell palette per theme. The heat ramp in
// heat.ts is theme-aware too, so a light cell gets a deep load line and the
// two never clash. The grid redraws at 10 Hz, so a theme swap repaints it
// live without subscribing to the theme store here.
const CELL_DARK = {
  bg: "#0d131f",
  idle: "#1f2735",
  label: "#98a2b3",
  halo: "rgba(0, 0, 0, 0.85)",
  hover: "#3d4d6b",
};
const CELL_LIGHT = {
  bg: "#f7f9fb",
  idle: "#d8e0e8",
  label: "#5b6472",
  halo: "rgba(255, 255, 255, 0.85)",
  hover: "#94a3b8",
};
function cellPalette() {
  return getTheme() === "light" ? CELL_LIGHT : CELL_DARK;
}

const WINDOW_SEC = 10;      // history depth of one cell
// extra history kept LEFT of the window: the slice boundary steps with each
// 500 ms sample, and when the oldest sample drops out the leftmost segment
// changes abruptly — the line's left end jumped. A lead keeps samples older
// than the window (clipped by the cell) so the curve stays continuous
const LEAD_SEC = 3;
const CELL_H = 36;          // cell height incl. padding, css px
const GAP = 6;              // gap between cells
const PAD = 4;              // inner padding
const LABEL_H = 10;         // top row inside a cell (index / current value)
const TOP_PAD = 6;          // gap between the label row and the history strip
const CELL_W = 44;          // minimum cell width: what does not fit wraps
                            // downward into new rows (the way the Strata
                            // task chips wrap) instead of squeezing into
                            // overlapping cells
const ROWS = 6;             // design row count at full width (48 cores ->
                            // 8 columns); when the cells would squeeze under
                            // CELL_W the grid keeps the width and grows rows
const STEP_MS = 100;        // ticker step, matches Chart.tsx
const SNAP_AHEAD = 5;       // long data gap (hidden tab): snap, not crawl

// the load-heat ramp (green -> amber -> red) is shared with Chart.tsx's
// heat line: heat.ts, one definition for line colour and area fill

/** mean of the last k samples (NaN gaps skipped); 4 samples = 2 s at 500 ms */
function avgTail(arr: number[] | undefined, k: number): number | null {
  if (!Array.isArray(arr)) return null;
  let sum = 0;
  let cnt = 0;
  for (let i = arr.length - 1; i >= 0 && cnt < k; i--) {
    const v = arr[i];
    if (Number.isFinite(v)) {
      sum += v;
      cnt += 1;
    }
  }
  return cnt > 0 ? sum / cnt : null;
}

function cellPath(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number) {
  ctx.beginPath();
  // roundRect is not in every TS lib version — feature-detect it
  const rr = (ctx as unknown as { roundRect?: (...a: number[]) => void }).roundRect;
  if (typeof rr === "function") rr.call(ctx, x, y, w, h, 5);
  else ctx.rect(x, y, w, h);
}

interface Hist {
  /** per core: values, oldest first (NaN = gap) */
  cores: number[][];
  /** sample timestamps, aligned with the cores arrays */
  ts: number[];
  nCores: number;
}

export function CpuCores({ points }: { points: StateSnapshot[] }) {
  const wrapRef = useRef<HTMLDivElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const overlayRef = useRef<HTMLCanvasElement | null>(null);
  const [width, setWidth] = useState(0);
  const [hover, setHover] = useState<number | null>(null);

  // rolling WINDOW_SEC of per-core values, oldest first
  const hist: Hist = useMemo(() => {
    if (points.length === 0) return { cores: [], ts: [], nCores: 0 };
    const t0 = points[points.length - 1].ts - WINDOW_SEC - LEAD_SEC;
    let i = points.length - 1;
    while (i >= 0 && points[i].ts >= t0) i--;
    const win = points.slice(i + 1);
    // the last NON-EMPTY probe: a single failed CPU sample (cores_pct: [])
    // must not blank the whole 13 s grid while valid history exists
    let nCores = 0;
    for (let k = win.length - 1; k >= 0; k--) {
      const n = win[k].cpu?.cores_pct?.length ?? 0;
      if (n > 0) {
        nCores = n;
        break;
      }
    }
    if (!nCores) return { cores: [], ts: [], nCores: 0 };
    const cores: number[][] = Array.from({ length: nCores }, () => []);
    const ts: number[] = [];
    for (const p of win) {
      const cp = p.cpu?.cores_pct;
      const ok = cp !== undefined && cp.length === nCores;
      for (let c = 0; c < nCores; c++) {
        // null (not just NaN) is a gap too; keep the sample SLOT so the curve
        // breaks instead of sliding the later samples one position left
        const v = ok && cp !== undefined ? cp[c] : null;
        cores[c].push(typeof v === "number" ? v : NaN);
      }
      ts.push(p.ts);
    }
    return { cores, ts, nCores };
  }, [points]);

  // viewport clock in data-time seconds: advances with wall clock only,
  // capped at the newest sample (never runs ahead of real data, never steps
  // backward) — the line scrolls smoothly between ticks
  const edgeRef = useRef({ edge: 0, at: 0 });
  const histRef = useRef(hist);
  histRef.current = hist;
  const drawRef = useRef<(() => void) | null>(null);

  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;
    const ro = new ResizeObserver(() => setWidth(el.clientWidth));
    ro.observe(el);
    setWidth(el.clientWidth);
    return () => ro.disconnect();
  }, []);

  // design grid: ROWS rows (48 cores -> 8 columns), cells fill the width.
  // When the cells would squeeze under CELL_W the column count steps down
  // and the grid grows rows downward instead — chips-wrap style, cells keep
  // their minimum size and never overlap
  const maxCols = width > 0
    ? Math.max(1, Math.floor((width + GAP) / (CELL_W + GAP)))
    : 1;
  const designCols = hist.nCores > 0 ? Math.ceil(hist.nCores / ROWS) : 1;
  const cols = Math.max(1, Math.min(designCols, maxCols, hist.nCores || 1));
  const colStep = width / cols;
  const cellW = Math.max(CELL_W, colStep - GAP);
  const rows = hist.nCores > 0 ? Math.ceil(hist.nCores / cols) : 0;
  const canvasH = rows > 0 ? rows * (CELL_H + GAP) - GAP : 0;

  const draw = () => {
    const canvas = canvasRef.current;
    if (!canvas || width === 0 || hist.nCores === 0) return;
    const dpr = window.devicePixelRatio || 1;
    // assigning width/height resets the bitmap and reallocates the backing
    // buffer, so at the 10 Hz ticker it must only happen on a real size change
    const pxW = Math.round(width * dpr);
    const pxH = Math.round(canvasH * dpr);
    if (canvas.width !== pxW) canvas.width = pxW;
    if (canvas.height !== pxH) canvas.height = pxH;
    const cssW = `${width}px`;
    const cssH = `${canvasH}px`;
    if (canvas.style.width !== cssW) canvas.style.width = cssW;
    if (canvas.style.height !== cssH) canvas.style.height = cssH;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, width, canvasH);
    ctx.font = "10px ui-monospace, SFMono-Regular, Menlo, Consolas, monospace";
    ctx.textBaseline = "alphabetic";
    const pal = cellPalette();
    // on a white cell the dark theme's 22 % heat wash reads as a dirty
    // olive; thin it in the light theme so the load colour stays a hint
    const fillA = getTheme() === "light" ? 0.1 : 0.22;

    const gw = cellW - 2 * PAD;              // history strip width
    // the strip sits below the label row with a gap, so a 100 % line never
    // touches the "%" glyphs above it
    const stripTop = PAD + LABEL_H + TOP_PAD; // strip top inside a cell
    const gh = CELL_H - PAD - stripTop;       // strip height

    for (let i = 0; i < hist.nCores; i++) {
      const cx = (i % cols) * colStep;
      const cy = Math.floor(i / cols) * (CELL_H + GAP);

      const arr = hist.cores[i];
      if (!arr) continue; // cores_pct went missing — skip the cell, never throw
      const lastV = lastValue(arr);

      // cell background + border; the border glows in the core's load colour
      // averaged over the last 4 samples (~2 s at the 2 Hz tick, longer when
      // the feed stalls — a sample count, not a clock), so busy cores stand
      // out at a glance.
      // The hover highlight is painted by the overlay canvas (drawHover)
      cellPath(ctx, cx + 0.5, cy + 0.5, cellW - 1, CELL_H - 1);
      ctx.fillStyle = pal.bg;
      ctx.fill();
      const avg2s = avgTail(arr, 4);
      ctx.strokeStyle = avg2s !== null ? heatColor(avg2s) : pal.idle;
      ctx.lineWidth = 1;
      ctx.stroke();
      // core index (top-left), current value (top-right); the shadow keeps
      // the glyphs readable over the coloured load line
      ctx.shadowColor = pal.halo;
      ctx.shadowBlur = 3;
      ctx.fillStyle = pal.label;
      ctx.textAlign = "left";
      ctx.fillText(String(i), cx + PAD + 1, cy + PAD + 9);
      if (lastV !== null) {
        ctx.fillStyle = heatColor(lastV);
        ctx.textAlign = "right";
        ctx.fillText(`${Math.round(lastV)}%`, cx + cellW - PAD - 1, cy + PAD + 9);
      }
      ctx.shadowBlur = 0;

      // history: a load-coloured Catmull-Rom curve through every FINITE sample
      // (spikes keep their height), newest at the right. NaN/null samples keep
      // their slot and split the curve into separate segments — no line is
      // drawn through a probe outage. x comes from the edge clock, so the line
      // glides between ticks; points older than the window fall outside the
      // clip and are cut at the cell edge
      const right = cx + PAD + gw;
      const pxSec = gw / WINDOW_SEC;
      // lazy init: if the rAF ticker never ran (hidden/throttled tab), start
      // from the newest sample instead of 0 — otherwise every x lands ~1e10
      // px away and the clip hides the whole line
      let edge = edgeRef.current.edge;
      if (edge === 0) edge = edgeRef.current.edge = hist.ts[hist.ts.length - 1];
      // One segment per contiguous finite run: a NaN/null sample breaks the
      // curve instead of being dropped (which would slide later samples left
      // and draw a line through the outage).
      type CoreSegment = { pts: Array<[number, number]>; vals: number[] };
      const segments: CoreSegment[] = [];
      let pts: Array<[number, number]> = [];
      let vals: number[] = [];
      const flush = () => {
        if (pts.length > 0) segments.push({ pts, vals });
        pts = [];
        vals = [];
      };
      for (let j = 0; j < arr.length; j++) {
        const v = arr[j];
        if (!Number.isFinite(v)) {
          flush();
          continue;
        }
        const x = right - (edge - hist.ts[j]) * pxSec;
        const y = cy + CELL_H - PAD - (Math.max(0, Math.min(100, v)) / 100) * gh;
        if (!Number.isFinite(x) || !Number.isFinite(y)) {
          flush();
          continue;
        }
        pts.push([x, y]);
        vals.push(v);
      }
      flush();
      if (segments.some((seg) => seg.pts.length > 1)) {
        ctx.save();
        // clip to the STRIP rect, not the whole cell: the newest samples run
        // slightly past the strip's right end (the edge clock caps at the
        // newest sample), and clipping at the cell border made the line stick
        // to it; clipping at the strip keeps a padding from every border
        ctx.beginPath();
        ctx.rect(cx + PAD, cy + stripTop - 2, gw, gh + 4);
        ctx.clip();
        ctx.lineWidth = 1.3;
        ctx.lineJoin = "round";
        const bottom = cy + CELL_H - PAD;
        // strata-style area: fill everything under each segment down to 0 %
        for (const seg of segments) {
          if (seg.pts.length < 2) continue;
          const fillPath = new Path2D();
          traceThrough(fillPath, seg.pts);
          fillPath.lineTo(seg.pts[seg.pts.length - 1][0], bottom);
          fillPath.lineTo(seg.pts[0][0], bottom);
          fillPath.closePath();
          ctx.fillStyle = gradAlongX(ctx, seg.pts, (i) => heatRgba(seg.vals[i], fillA));
          ctx.fill(fillPath);
        }
        // clip() leaves the rect subpath in the current path — without a
        // fresh beginPath() the stroke would paint the clip rect as a
        // coloured "frame" around the line
        for (const seg of segments) {
          if (seg.pts.length < 2) continue;
          ctx.beginPath();
          traceThrough(ctx, seg.pts);
          ctx.strokeStyle = gradAlongX(ctx, seg.pts, (i) => heatColor(seg.vals[i]));
          ctx.stroke();
        }
        ctx.restore();
      }
    }
    ctx.textAlign = "left";
  };
  drawRef.current = draw;

  // The hover highlight sits on its own canvas: setHover fires whenever the
  // pointer crosses a cell, and repainting all 48 cells (two Path2D and a
  // gradient each) per pointer event is wasted work — here only one border
  // is stroked. The slow ticker keeps redrawing the grid underneath, the
  // overlay is untouched by it.
  const drawHover = () => {
    const canvas = overlayRef.current;
    if (!canvas) return; // no cores -> the overlay is not rendered at all
    const dpr = window.devicePixelRatio || 1;
    const pxW = Math.round(width * dpr);
    const pxH = Math.round(canvasH * dpr);
    if (canvas.width !== pxW) canvas.width = pxW;
    if (canvas.height !== pxH) canvas.height = pxH;
    const cssW = `${width}px`;
    const cssH = `${canvasH}px`;
    if (canvas.style.width !== cssW) canvas.style.width = cssW;
    if (canvas.style.height !== cssH) canvas.style.height = cssH;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, width, canvasH);
    // a stale index (the core list shrank) is simply not painted; the effect
    // below resets the state itself
    if (hover === null || hover < 0 || hover >= hist.nCores) return;
    const cx = (hover % cols) * colStep;
    const cy = Math.floor(hover / cols) * (CELL_H + GAP);
    const avg2s = avgTail(hist.cores[hover], 4);
    cellPath(ctx, cx + 0.5, cy + 0.5, cellW - 1, CELL_H - 1);
    // the grid already painted the thin border: a thicker stroke in the load
    // colour (grey when the core has no history yet) reads as "this one"
    ctx.strokeStyle = avg2s !== null ? heatColor(avg2s) : cellPalette().hover;
    ctx.lineWidth = 1.6;
    ctx.stroke();
  };

  // draw on data / size changes…
  useEffect(() => {
    // спрятанная вкладка — не рисуем (см. Chart.tsx): следующие точки
    // дорисуют сетку, когда вкладка вернётся
    if (document.hidden) return;
    try {
      draw();
    } catch (e) {
      console.warn("cpu cores draw failed", e);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [hist, width, cols, colStep, cellW, canvasH]);

  // …and the hover layer on its own, without touching the grid
  useEffect(() => {
    try {
      drawHover();
    } catch (e) {
      console.warn("cpu cores hover draw failed", e);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [hover, hist, width, cols, colStep, cellW, canvasH]);

  // …and on the 100 ms ticker, advancing the edge clock between ticks
  useEffect(() => {
    let raf = 0;
    let lastStep = 0;
    const loop = (now: number) => {
      raf = requestAnimationFrame(loop);
      // спрятанная вкладка — не перерисовывать (см. Chart.tsx)
      if (document.hidden) return;
      if (now - lastStep < STEP_MS) return;
      lastStep = now;
      const h = histRef.current;
      const s = edgeRef.current;
      if (h.ts.length === 0) return;
      const target = h.ts[h.ts.length - 1];
      if (target < s.edge - SNAP_AHEAD) {
        // clock step backwards (engine restart, replaced buffer): the old
        // edge would sit ahead of the data forever and the line would
        // freeze with an empty strip on the right — re-anchor, as Chart
        // does in its own data effect
        s.edge = target;
        s.at = now;
      } else if (s.edge === 0 || target - s.edge > SNAP_AHEAD) {
        s.edge = target; // first sync, or long data gap (hidden tab): snap
        s.at = now;
      } else {
        if (s.at === 0) s.at = now;
        const dt = Math.min((now - s.at) / 1000, 0.5);
        s.at = now;
        if (s.edge < target) s.edge = Math.min(s.edge + dt, target);
      }
      try {
        drawRef.current?.();
      } catch (e) {
        console.warn("cpu cores draw failed", e);
      }
    };
    raf = requestAnimationFrame(loop);
    return () => cancelAnimationFrame(raf);
  }, []);

  const onMove = (e: ReactMouseEvent<HTMLDivElement>) => {
    const rect = e.currentTarget.getBoundingClientRect();
    const x = e.clientX - rect.left;
    const y = e.clientY - rect.top;
    const col = Math.floor(x / colStep);
    const row = Math.floor(y / (CELL_H + GAP));
    const inCellX = x - col * colStep <= cellW;
    const inCellY = y - row * (CELL_H + GAP) <= CELL_H;
    const i = row * cols + col;
    const next = inCellX && inCellY && i >= 0 && i < hist.nCores ? i : null;
    if (next !== hover) setHover(next);
  };

  // The CPU collector falls back to `cores_pct: []` when its probe fails: the
  // core list can shrink under a resting pointer, and a stale index would read
  // past the end. Drop the hover instead of keeping a broken cell.
  useEffect(() => {
    if (hover === null) return;
    if (hist.nCores === 0 || hover >= hist.nCores) setHover(null);
  }, [hover, hist.nCores]);

  const hoverV = hover !== null ? lastValue(hist.cores[hover]) : null;
  const hoverAvg = hover !== null ? avgTail(hist.cores[hover], 4) : null;

  // the wrapper (and its ResizeObserver) must exist from the first render —
  // before the first SSE point arrives — otherwise width stays 0 and the
  // canvas is never sized
  return (
    <div className="cpu-cores" ref={wrapRef}>
      {hist.nCores === 0 ? (
        <div className="cpu-cores-hint">нет данных о ядрах</div>
      ) : (
        <div className="cpu-cores-plot" onMouseMove={onMove} onMouseLeave={() => setHover(null)}>
          <canvas ref={canvasRef} />
          {/* hover layer: absolutely positioned over the grid, never in the
              hit-test path (pointer-events: none) so onMouseMove keeps working */}
          <canvas
            ref={overlayRef}
            style={{ position: "absolute", left: 0, top: 0, pointerEvents: "none" }}
          />
          {hover !== null && hoverV !== null && (
            <div
              className="cpu-cores-tip"
              style={{
                left: (hover % cols) * colStep + cellW / 2,
                top: Math.floor(hover / cols) * (CELL_H + GAP),
              }}
            >
              ядро {hover} · {hoverV.toFixed(0)} % · 2 с: {hoverAvg?.toFixed(0) ?? "—"} %
            </div>
          )}
        </div>
      )}
    </div>
  );
}
