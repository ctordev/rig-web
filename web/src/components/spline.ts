// Smooth polylines: every sample becomes the CONTROL point of a quadratic
// curve whose ends are the midpoints of the neighbouring segments, so the
// result is C1-continuous — no visible corners where straight segments used
// to meet. At the 500 ms sampling the old polylines looked stepped /
// column-like; splines render the same samples as a flowing curve.

export interface PathLike {
  moveTo(x: number, y: number): void;
  quadraticCurveTo(cx: number, cy: number, x: number, y: number): void;
  bezierCurveTo(cx1: number, cy1: number, cx2: number, cy2: number, x: number, y: number): void;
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
 * A faithful smooth curve: a Catmull-Rom spline converted to cubic Béziers.
 * Unlike traceSmooth — which runs through segment MIDPOINTS and keeps the
 * samples only as control points, so a one-sample spike renders at about half
 * its height — this curve passes through EVERY sample: 500 ms load spikes
 * keep their height and only the transitions between samples are rounded.
 *
 * The parameterisation is CENTRIPETAL (knots t[k+1] = t[k] + |ΔP|^0.5), not
 * uniform. The x step here is not even: the monitor stream jitters, NaN gaps
 * are skipped and the slice is decimated, so a uniform spline gives a far-away
 * sample the same tangent magnitude as a near one and the control points
 * overshoot into visible loops. Centripetal knots keep every segment between
 * its two endpoints. For evenly spaced points the knots are evenly spaced too
 * and the curve is IDENTICAL to the uniform one (tangents reduce to
 * (P2-P0)/2, i.e. the previous 1/6 Bézier handle), so even sampling — the
 * normal case — renders exactly as before.
 */
export function traceThrough(p: PathLike, pts: Array<[number, number]>): void {
  const n = pts.length;
  if (n === 0) return;
  p.moveTo(pts[0][0], pts[0][1]);
  if (n <= 2) {
    for (let i = 1; i < n; i++) p.lineTo(pts[i][0], pts[i][1]);
    return;
  }
  const t = new Float64Array(n);
  for (let k = 1; k < n; k++) {
    const d = Math.sqrt(Math.hypot(pts[k][0] - pts[k - 1][0], pts[k][1] - pts[k - 1][1]));
    // duplicate / NaN neighbours: keep the parameter strictly increasing
    t[k] = t[k - 1] + (Number.isFinite(d) && d > 1e-6 ? d : 1e-6);
  }
  const clamped = (k: number): [number, number] => pts[k < 0 ? 0 : k > n - 1 ? n - 1 : k];
  for (let i = 0; i < n - 1; i++) {
    const t1 = t[i];
    const t2 = t[i + 1];
    // the missing outer neighbour is clamped AND its knot is mirrored: that
    // pair reproduces the old "duplicate the end point" tangent exactly
    const t0 = i > 0 ? t[i - 1] : t1 - (t2 - t1);
    const t3 = i + 2 < n ? t[i + 2] : t2 + (t2 - t1);
    const [x0, y0] = clamped(i - 1);
    const [x1, y1] = pts[i];
    const [x2, y2] = pts[i + 1];
    const [x3, y3] = clamped(i + 2);
    // a non-finite vertex (valToPos on a broken scale) would poison every
    // tangent of the path: degrade that segment to a straight line
    if (!Number.isFinite(x0 + y0 + x1 + y1 + x2 + y2 + x3 + y3)) {
      p.lineTo(x2, y2);
      continue;
    }
    const d1 = t1 - t0;
    const d2 = t2 - t1;
    const d3 = t3 - t2;
    // non-uniform Catmull-Rom tangents in Hermite form
    const m1x = d2 * ((x1 - x0) / d1 - (x2 - x0) / (d1 + d2) + (x2 - x1) / d2);
    const m1y = d2 * ((y1 - y0) / d1 - (y2 - y0) / (d1 + d2) + (y2 - y1) / d2);
    const m2x = d2 * ((x2 - x1) / d2 - (x3 - x1) / (d2 + d3) + (x3 - x2) / d3);
    const m2y = d2 * ((y2 - y1) / d2 - (y3 - y1) / (d2 + d3) + (y3 - y2) / d3);
    // the time axis must not fold: keep both handles inside the segment's own
    // x span, so the Bézier x interpolates monotonically between x1 and x2
    // (with sane spacing this is a sub-pixel nudge; it only bites where the
    // old uniform spline produced a visible backwards hook)
    const xa = Math.min(x1, x2);
    const xb = Math.max(x1, x2);
    const c1x = Math.min(xb, Math.max(xa, x1 + m1x / 3));
    const c2x = Math.min(xb, Math.max(xa, x2 - m2x / 3));
    p.bezierCurveTo(c1x, y1 + m1y / 3, c2x, y2 - m2y / 3, x2, y2);
  }
}

/**
 * Linear gradient along x with a colour stop per point — used by the heat
 * lines: the smooth curve is stroked once, the colour still follows the load
 * (a blend between samples instead of per-segment flat steps).
 *
 * Runs of EQUAL colours are collapsed to their first and last position: a
 * 240-point slice used to add 240 stops, while the heat ramp spends whole
 * stretches on the same clamped colour (0 % / 100 %) and the temperature ramp
 * quantises to the same rgb. Dropping the stops in between changes nothing —
 * a gradient interpolates linearly between consecutive stops, so A…A…B is
 * A at the run's end then A→B, exactly what the first&last pair gives. A
 * colour that changes at every sample (the live case) still gets one stop per
 * point, so the curve looks the same.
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
  let runColor: string | null = null;
  let runT0 = 0;
  let runT1 = 0;
  const flush = () => {
    if (runColor === null) return;
    g.addColorStop(runT0, runColor);
    if (runT1 > runT0) g.addColorStop(runT1, runColor);
    runColor = null;
  };
  for (let i = 0; i < pts.length; i++) {
    const t = (pts[i][0] - x0) / (x1 - x0);
    if (!Number.isFinite(t)) continue;
    const tc = Math.max(0, Math.min(1, t));
    const c = colorAt(i);
    if (c === runColor) {
      runT1 = tc;
      continue;
    }
    flush();
    runColor = c;
    runT0 = tc;
    runT1 = tc;
  }
  flush();
  return g;
}
