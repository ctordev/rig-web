// Smooth polylines: every sample becomes the CONTROL point of a quadratic
// curve whose ends are the midpoints of the neighbouring segments, so the
// result is C1-continuous — no visible corners where straight segments used
// to meet. At the 500 ms sampling the old polylines looked stepped /
// column-like; splines render the same samples as a flowing curve.

export interface PathLike {
  moveTo(x: number, y: number): void;
  quadraticCurveTo(cx: number, cy: number, x: number, y: number): void;
  lineTo(x: number, y: number): void;
}

/** Trace a smooth curve through pts onto any canvas-like path object */
export function traceSmooth(p: PathLike, pts: Array<[number, number]>): void {
  const n = pts.length;
  if (n === 0) return;
  p.moveTo(pts[0][0], pts[0][1]);
  if (n === 1) return;
  if (n === 2) {
    p.lineTo(pts[1][0], pts[1][1]);
    return;
  }
  for (let i = 1; i < n - 1; i++) {
    const [cx, cy] = pts[i];
    const [nx, ny] = pts[i + 1];
    p.quadraticCurveTo(cx, cy, (cx + nx) / 2, (cy + ny) / 2);
  }
  p.lineTo(pts[n - 1][0], pts[n - 1][1]);
}

/**
 * Linear gradient along x with one colour stop per point — used by the heat
 * lines: the smooth curve is stroked once, the colour still follows the load
 * (a blend between samples instead of per-segment flat steps).
 */
export function gradAlongX(
  ctx: CanvasRenderingContext2D,
  pts: Array<[number, number]>,
  colorAt: (i: number) => string,
): CanvasGradient | string {
  const x0 = pts[0][0];
  const x1 = pts[pts.length - 1][0];
  // a degenerate scale (1-2 samples after a reload) can hand out NaN/Inf
  // positions from valToPos; createLinearGradient throws on those
  if (!Number.isFinite(x0) || !Number.isFinite(x1)) return colorAt(0);
  if (Math.abs(x1 - x0) < 1) return colorAt(0);
  const g = ctx.createLinearGradient(x0, 0, x1, 0);
  for (let i = 0; i < pts.length; i++) {
    const t = (pts[i][0] - x0) / (x1 - x0);
    if (!Number.isFinite(t)) continue;
    g.addColorStop(Math.max(0, Math.min(1, t)), colorAt(i));
  }
  return g;
}
