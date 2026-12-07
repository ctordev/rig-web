// btop-style per-core CPU grid: one canvas, every logical core is a cell with
// a scrolling history strip (newest at the right, WINDOW_SEC across the cell)
// coloured by load. Redraws on every SSE tick (500 ms), on resize and on hover.

import { useEffect, useMemo, useRef, useState } from "react";
import type { MouseEvent as ReactMouseEvent } from "react";
import type { StateSnapshot } from "../api";

const WINDOW_SEC = 10;      // history depth of one cell
const CELL_H = 36;          // cell height incl. padding, css px
const GAP = 6;              // gap between cells
const PAD = 4;              // inner padding
const LABEL_H = 10;         // top row inside a cell (index / current value)
const ROWS = 6;             // fixed row count: the canvas height must not
                            // depend on the container width, or every zoom
                            // step reflows the grid and the card jumps

const COLD = [91, 157, 255];   // #5b9dff — idle
const MID = [251, 191, 36];    // #fbbf24 — busy
const HOT = [248, 113, 113];   // #f87171 — hot

/** load % -> colour: blue (calm) -> amber (70 %) -> red (100 %) */
function heat(pct: number): string {
  const p = Math.max(0, Math.min(100, pct));
  const [a, b, t] = p < 70 ? [COLD, MID, p / 70] : [MID, HOT, (p - 70) / 30];
  const r = Math.round(a[0] + (b[0] - a[0]) * t);
  const g = Math.round(a[1] + (b[1] - a[1]) * t);
  const bl = Math.round(a[2] + (b[2] - a[2]) * t);
  return `rgb(${r},${g},${bl})`;
}

function lastFinite(arr: number[]): number | null {
  for (let i = arr.length - 1; i >= 0; i--) {
    const v = arr[i];
    if (!Number.isNaN(v)) return v;
  }
  return null;
}

/** mean of the last k samples (NaN gaps skipped); 4 samples = 2 s at 500 ms */
function avgTail(arr: number[], k: number): number | null {
  let sum = 0;
  let cnt = 0;
  for (let i = arr.length - 1; i >= 0 && cnt < k; i--) {
    const v = arr[i];
    if (!Number.isNaN(v)) {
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
  nCores: number;
}

export function CpuCores({ points }: { points: StateSnapshot[] }) {
  const wrapRef = useRef<HTMLDivElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const [width, setWidth] = useState(0);
  const [hover, setHover] = useState<number | null>(null);

  // rolling WINDOW_SEC of per-core values, oldest first
  const hist: Hist = useMemo(() => {
    if (points.length === 0) return { cores: [], nCores: 0 };
    const t0 = points[points.length - 1].ts - WINDOW_SEC;
    let i = points.length - 1;
    while (i >= 0 && points[i].ts >= t0) i--;
    const win = points.slice(i + 1);
    const nCores = win.length > 0 ? (win[win.length - 1].cpu?.cores_pct?.length ?? 0) : 0;
    if (!nCores) return { cores: [], nCores: 0 };
    const cores: number[][] = Array.from({ length: nCores }, () => []);
    for (const p of win) {
      const cp = p.cpu?.cores_pct;
      const ok = cp !== undefined && cp.length === nCores;
      for (let c = 0; c < nCores; c++) cores[c].push(ok ? cp[c] : NaN);
    }
    return { cores, nCores };
  }, [points]);

  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;
    const ro = new ResizeObserver(() => setWidth(el.clientWidth));
    ro.observe(el);
    setWidth(el.clientWidth);
    return () => ro.disconnect();
  }, []);

  // fixed rows, variable cell width: height stays constant across widths
  const cols = hist.nCores > 0 ? Math.max(1, Math.ceil(hist.nCores / ROWS)) : 1;
  const colStep = width / cols;
  const cellW = Math.max(24, colStep - GAP);
  const rows = hist.nCores > 0 ? Math.ceil(hist.nCores / cols) : 0;
  const canvasH = rows > 0 ? rows * (CELL_H + GAP) - GAP : 0;

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas || width === 0 || hist.nCores === 0) return;
    const dpr = window.devicePixelRatio || 1;
    canvas.width = Math.round(width * dpr);
    canvas.height = Math.round(canvasH * dpr);
    canvas.style.width = `${width}px`;
    canvas.style.height = `${canvasH}px`;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, width, canvasH);
    ctx.font = "10px ui-monospace, SFMono-Regular, Menlo, Consolas, monospace";
    ctx.textBaseline = "alphabetic";

    const gw = cellW - 2 * PAD;              // history strip width (1 sample = 1 px)
    const stripTop = PAD + LABEL_H;           // strip top inside a cell
    const gh = CELL_H - PAD - stripTop;       // strip height

    for (let i = 0; i < hist.nCores; i++) {
      const cx = (i % cols) * colStep;
      const cy = Math.floor(i / cols) * (CELL_H + GAP);

      const arr = hist.cores[i];
      const lastV = lastFinite(arr);

      // cell background + border; the border glows in the core's load colour
      // averaged over the last 2 s, so busy cores stand out at a glance
      cellPath(ctx, cx + 0.5, cy + 0.5, cellW - 1, CELL_H - 1);
      ctx.fillStyle = "#0d131f";
      ctx.fill();
      const avg2s = avgTail(arr, 4);
      ctx.strokeStyle = avg2s !== null ? heat(avg2s) : hover === i ? "#3d4d6b" : "#1f2735";
      ctx.lineWidth = hover === i ? 1.6 : 1;
      ctx.stroke();
      // core index (top-left), current value (top-right); dark shadow keeps
      // the glyphs readable over the coloured load bars
      ctx.shadowColor = "rgba(0, 0, 0, 0.85)";
      ctx.shadowBlur = 3;
      ctx.fillStyle = "#98a2b3";
      ctx.textAlign = "left";
      ctx.fillText(String(i), cx + PAD + 1, cy + PAD + 9);
      if (lastV !== null) {
        ctx.fillStyle = heat(lastV);
        ctx.textAlign = "right";
        ctx.fillText(`${Math.round(lastV)}%`, cx + cellW - PAD - 1, cy + PAD + 9);
      }
      ctx.shadowBlur = 0;

      // history: newest at the right, fixed density WINDOW_SEC*2 samples
      // across the cell (bars scale with cell width, so the whole window
      // always fills the cell instead of a thin stub on the right)
      const pxW = gw / (WINDOW_SEC * 2); // px per 500 ms sample
      for (let j = 0; j < arr.length; j++) {
        const v = arr[j];
        if (Number.isNaN(v)) continue;
        const x = cx + PAD + gw - (arr.length - j) * pxW;
        const hh = (Math.max(0, Math.min(100, v)) / 100) * gh;
        ctx.fillStyle = heat(v);
        ctx.fillRect(x, cy + CELL_H - PAD - hh, Math.max(1, pxW), hh);
      }
    }
    ctx.textAlign = "left";
  }, [hist, width, cols, colStep, cellW, canvasH, hover]);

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

  const hoverV = hover !== null ? lastFinite(hist.cores[hover]) : null;
  const hoverAvg = hover !== null ? avgTail(hist.cores[hover], 4) : null;

  // the wrapper (and its ResizeObserver) must exist from the first render —
  // before the first SSE point arrives — otherwise width stays 0 and the
  // canvas is never sized
  return (
    <div className="cpu-cores" ref={wrapRef}>
      {hist.nCores === 0 ? (
        <div className="cpu-cores-hint">нет данных о ядрах</div>
      ) : (
        <>
          <div className="cpu-cores-hint">
            загрузка каждого ядра, % · история 10 с · обновление 500 мс · рамка — средняя за 2 с
          </div>
          <div className="cpu-cores-plot" onMouseMove={onMove} onMouseLeave={() => setHover(null)}>
            <canvas ref={canvasRef} />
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
        </>
      )}
    </div>
  );
}
