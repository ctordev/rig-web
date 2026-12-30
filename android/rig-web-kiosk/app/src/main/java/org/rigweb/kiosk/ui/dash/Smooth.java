package org.rigweb.kiosk.ui.dash;

import android.graphics.Path;

import org.rigweb.kiosk.ui.Theme;

/**
 * The chart series machinery: ring -> Path builders (line + area fill)
 * and the heat/temp ramp equivalent, plus the web smoothing pipeline
 * (layers.ts collect / spline.ts traceSmooth). Moved verbatim from
 * MonitorView (refactor plan §4.2, wave A step 2): the scratch arrays
 * and the traced-run pointers are the owner state of this class, so the
 * whole pipeline lives here and the facade only calls buildSeries /
 * buildRamp from its rebuildChartPaths orchestrator.
 *
 * The scratch arrays are sized for the history cap (CAP) and reused
 * forever: no allocation in the build path.
 */
public final class Smooth {

    /** History cap the scratch arrays are sized for (== the facade's
     *  HIST_CAP, one source of truth). */
    public static final int CAP = 3700;

    // Web smoothing pipeline scratch (layers.ts collect: causal moving
    // average + per-segment decimation). Allocated ONCE and reused by every
    // buildSeries/buildRamp call — they run sequentially inside
    // rebuildChartPaths, so one shared set is enough. smPre carries the
    // prefix sums (n+1 slots); smTs2/smV2 hold the decimated run.
    private final double[] smTs = new double[CAP];
    private final double[] smV = new double[CAP];
    private final double[] smPre = new double[CAP + 1];
    private final double[] smTs2 = new double[CAP];
    private final double[] smV2 = new double[CAP];
    // The run being traced: smOutTs/smOutV point at its final (post-
    // smoothing) arrays — a reference swap, never an allocation — and
    // smOutN is its count.
    private double[] smOutTs = smTs;
    private double[] smOutV = smV;
    private int smOutN;

    /** Chart window in seconds; the facade keeps it in sync with its own
     *  windowSec (smoothRun keys the moving average and the decimation
     *  bucket on it). Default == WINDOW_SEC[0]. */
    public double windowSec = 60.0;

    /**
     * Fills one line Path (and optionally the area-fill Path) from a ring:
     * x = (ts - anchor) * pxPerSec, y scaled into [0, plotH]. NaN values and
     * time gaps break the line (moveTo at the next valid point) — never
     * drawn as zero. The scan starts at the window edge (Ring.firstInWindow)
     * instead of the oldest sample.
     *
     * Smoothing pipeline (layers.ts collect, ported): each contiguous run is
     * collected into the scratch arrays and — when smooth — passes the
     * causal moving average and the per-segment decimation (smoothRun)
     * before the trace. smooth=false keeps the run raw (the trailing-mean
     * series stay as they are — user decision). The stroke is the web spline
     * (spline.ts traceSmooth): every sample is the CONTROL point of a
     * quadratic curve whose end is the midpoint of the neighbouring
     * segment, so the line is C1-continuous instead of a chain of straight
     * segments; the second point of a run is held until the third arrives
     * (the first quad needs the midpoint of pts[1] and pts[2]), and a
     * two-point run stays a straight line, exactly as the web. The area
     * fill traces the same curve and closes down to the plot floor per run
     * (layers.ts), never bridging a gap.
     */
    public void buildSeries(Ring ring, Path line, Path fill, boolean filled,
                            double anchor, double left, double vScale,
                            float pxPerSec, float plotH,
                            double yMin, double yMax,
                            boolean smooth, float plotWpx) {
        line.reset();
        fill.reset();
        double minTs = left - 5.0;
        int cap = ring.ts.length;
        int head = ring.head;
        int idx = ring.firstInWindow(minTs);
        int runN = 0;
        for (; idx != head; ) {
            double t = ring.ts[idx];
            double v = ring.v[idx];
            if (Double.isNaN(t) || Double.isNaN(v) || t < minTs) {
                if (runN > 0) {
                    smoothRun(runN, plotWpx, smooth);
                    traceSmoothRun(line, fill, filled, anchor, pxPerSec,
                            plotH, yMin, yMax, vScale);
                }
                runN = 0;
            } else {
                smTs[runN] = t;
                smV[runN] = v;
                runN++;
            }
            idx++;
            if (idx == cap) {
                idx = 0;
            }
        }
        if (runN > 0) {
            smoothRun(runN, plotWpx, smooth);
            traceSmoothRun(line, fill, filled, anchor, pxPerSec,
                    plotH, yMin, yMax, vScale);
        }
    }

    /**
     * The web smoothing pipeline (layers.ts collect) for one run collected
     * in smTs/smV: causal moving average in place (prefix sums in smPre +
     * lo pointer, window wSec = max(1, winSec/120) s — the run never
     * crosses a gap, so the average can never borrow across a null), then —
     * only when the run is dense (n > 240) — per-segment decimation into
     * smTs2/smV2 (bucket key floor(ts / b), b = max(0.5, winSec/240),
     * max(b, spanSec / max(48, plotWpx / 8)); each bucket keeps the mean ts
     * and the mean smoothed value). smooth=false leaves the run raw. The
     * final (ts, value) arrays and count land in smOutTs/smOutV/smOutN —
     * reference swaps, never an allocation.
     */
    private void smoothRun(int n, float plotWpx, boolean smooth) {
        smOutTs = smTs;
        smOutV = smV;
        smOutN = n;
        if (!smooth) {
            return;
        }
        double wSec = Math.max(1.0, windowSec / 120.0);
        smPre[0] = 0;
        for (int i = 0; i < n; i++) {
            smPre[i + 1] = smPre[i] + smV[i];
        }
        int lo = 0;
        for (int i = 0; i < n; i++) {
            while (smTs[i] - smTs[lo] > wSec) {
                lo++;
            }
            smV[i] = (smPre[i + 1] - smPre[lo]) / (i + 1 - lo);
        }
        if (n > 240) {
            double spanSec = smTs[n - 1] - smTs[0];
            if (spanSec > 0) {
                double b = Math.max(0.5, windowSec / 240.0);
                b = Math.max(b, spanSec / Math.max(48.0, plotWpx / 8.0));
                int m = 0;
                double st = 0;
                double sv = 0;
                int sc = 0;
                double key = Double.NaN;
                for (int i = 0; i < n; i++) {
                    double k = Math.floor(smTs[i] / b);
                    if (k != key) {
                        if (sc > 0) {
                            smTs2[m] = st / sc;
                            smV2[m] = sv / sc;
                            m++;
                        }
                        key = k;
                        st = 0;
                        sv = 0;
                        sc = 0;
                    }
                    st += smTs[i];
                    sv += smV[i];
                    sc++;
                }
                if (sc > 0) {
                    smTs2[m] = st / sc;
                    smV2[m] = sv / sc;
                    m++;
                }
                smOutTs = smTs2;
                smOutV = smV2;
                smOutN = m;
            }
        }
    }

    /** Traces one smoothed run (smOutTs/smOutV/smOutN) as the web spline:
     *  moveTo the first point, hold the second, quadTo midpoints from the
     *  third; closeSeriesRun ends the stroke with the straight segment into
     *  the last sample (traceSmooth, spline.ts) and closes the fill. */
    private void traceSmoothRun(Path line, Path fill, boolean filled,
                                double anchor, float pxPerSec, float plotH,
                                double yMin, double yMax, double vScale) {
        double[] ts = smOutTs;
        double[] vs = smOutV;
        int m = smOutN;
        boolean pen = false;
        int runCount = 0;
        float startX = 0f;
        float lastX = 0f;
        float lastY = 0f;
        for (int i = 0; i < m; i++) {
            float x = (float) ((ts[i] - anchor) * pxPerSec);
            float y = yOf(vs[i] * vScale, plotH, yMin, yMax);
            if (!pen) {
                line.moveTo(x, y);
                if (filled) {
                    fill.moveTo(x, y);
                }
                startX = x;
                pen = true;
                runCount = 1;
            } else if (runCount == 1) {
                runCount = 2;   // held: the first quad needs the next point
            } else {
                float mx = (lastX + x) * 0.5f;
                float my = (lastY + y) * 0.5f;
                line.quadTo(lastX, lastY, mx, my);
                if (filled) {
                    fill.quadTo(lastX, lastY, mx, my);
                }
            }
            lastX = x;
            lastY = y;
        }
        if (pen) {
            closeSeriesRun(line, fill, filled, runCount,
                    startX, lastX, lastY, plotH);
        }
    }

    /** Ends one run: the trailing straight segment into the last sample,
     *  then the area fill closed down to the plot floor. */
    private static void closeSeriesRun(Path line, Path fill, boolean filled,
                                       int runCount, float startX, float endX,
                                       float endY, float plotH) {
        if (runCount < 1) {
            return;
        }
        line.lineTo(endX, endY);
        if (filled) {
            fill.lineTo(endX, endY);
            fill.lineTo(endX, plotH);
            fill.lineTo(startX, plotH);
            fill.close();
        }
    }

    /**
     * Ramp (heat / temperature) line: every finite segment lands in the Path
     * of its LUT bucket, so the draw pass strokes at most LUT_STEPS solid
     * paths instead of building a gradient per segment (the HW-canvas
     * alternative to layers.ts gradAlongX).
     *
     * The run first goes through the smoothing pipeline (smoothRun — always
     * on for the ramp: GPU util/temp, queue item 8b), then is traced per
     * bucket RUN (queue item 8b): consecutive segments whose midpoint
     * bucket agrees form ONE quadTo spline (the same hold logic as
     * buildSeries); on a bucket change the current run is flushed with the
     * trailing lineTo into its last point and the fill closes down to the
     * plot floor (closeRampFill), so the wash follows the line colour
     * without a gradient shader.
     */
    public void buildRamp(Ring ring, RampLine ramp, double anchor, double left,
                          float pxPerSec, float plotH, double yMin, double yMax,
                          boolean tempRamp, float plotWpx) {
        ramp.reset();
        double minTs = left - 5.0;
        int cap = ring.ts.length;
        int head = ring.head;
        int idx = ring.firstInWindow(minTs);
        int runN = 0;
        for (; idx != head; ) {
            double t = ring.ts[idx];
            double v = ring.v[idx];
            if (Double.isNaN(t) || Double.isNaN(v) || t < minTs) {
                if (runN > 0) {
                    smoothRun(runN, plotWpx, true);
                    traceRampRun(ramp, anchor, pxPerSec, plotH, yMin, yMax,
                            tempRamp);
                }
                runN = 0;
            } else {
                smTs[runN] = t;
                smV[runN] = v;
                runN++;
            }
            idx++;
            if (idx == cap) {
                idx = 0;
            }
        }
        if (runN > 0) {
            smoothRun(runN, plotWpx, true);
            traceRampRun(ramp, anchor, pxPerSec, plotH, yMin, yMax, tempRamp);
        }
    }

    /** Traces one smoothed ramp run as bucket runs of quadTo splines: a run
     *  of consecutive segments with the same midpoint bucket is one spline
     *  (moveTo / hold / quadTo, as traceSmooth); a bucket change flushes the
     *  old run and starts a new one at the shared boundary sample. */
    private void traceRampRun(RampLine ramp, double anchor, float pxPerSec,
                              float plotH, double yMin, double yMax,
                              boolean tempRamp) {
        double[] ts = smOutTs;
        double[] vs = smOutV;
        int m = smOutN;
        if (m < 2) {
            return;   // a lone sample draws no segment (nor a fill)
        }
        int cur = -1;
        int hold = 0;
        float startX = 0f;
        float lastX = 0f;
        float lastY = 0f;
        float prevX = 0f;
        float prevY = 0f;
        for (int i = 0; i < m; i++) {
            float x = (float) ((ts[i] - anchor) * pxPerSec);
            float y = yOf(vs[i], plotH, yMin, yMax);
            if (i > 0) {
                int b = bucketOf((vs[i - 1] + vs[i]) * 0.5, tempRamp);
                if (cur < 0 || b != cur) {
                    if (cur >= 0) {
                        flushRampRun(ramp, cur, startX, lastX, lastY, plotH);
                    }
                    cur = b;
                    ramp.paths[b].moveTo(prevX, prevY);
                    ramp.fills[b].moveTo(prevX, prevY);
                    startX = prevX;
                    hold = 1;
                }
                if (hold == 1) {
                    hold = 2;   // held: the first quad needs the next point
                } else {
                    float mx = (lastX + x) * 0.5f;
                    float my = (lastY + y) * 0.5f;
                    ramp.paths[cur].quadTo(lastX, lastY, mx, my);
                    ramp.fills[cur].quadTo(lastX, lastY, mx, my);
                }
            }
            prevX = x;
            prevY = y;
            lastX = x;
            lastY = y;
        }
        if (cur >= 0) {
            flushRampRun(ramp, cur, startX, lastX, lastY, plotH);
        }
    }

    /** Finishes one bucket run: the trailing straight segment into the
     *  run's last point (traceSmooth's ending), then the fill closed down
     *  to the plot floor. */
    private static void flushRampRun(RampLine ramp, int bucket, float startX,
                                     float endX, float endY, float plotH) {
        ramp.paths[bucket].lineTo(endX, endY);
        closeRampFill(ramp.fills[bucket], startX, endX, endY, plotH);
    }

    /** Closes one bucketed ramp fill down to the plot floor. */
    private static void closeRampFill(Path fill, float startX, float endX,
                                      float endY, float plotH) {
        fill.lineTo(endX, endY);
        fill.lineTo(endX, plotH);
        fill.lineTo(startX, plotH);
        fill.close();
    }

    /** LUT bucket of a value: the heat ramp keys on 0..100 %, the temp ramp
     *  on 40..80 °C (the two Theme LUTs share the bucket count). */
    private static int bucketOf(double v, boolean tempRamp) {
        return tempRamp ? Theme.tempBucket(v) : Theme.heatBucket((float) v);
    }

    private static float yOf(double v, float plotH, double yMin, double yMax) {
        double span = yMax - yMin;
        if (span <= 0.0) {
            return plotH;
        }
        double y = plotH * (1.0 - (v - yMin) / span);
        if (y < 0) {
            y = 0;
        } else if (y > plotH) {
            y = plotH;
        }
        return (float) y;
    }
}