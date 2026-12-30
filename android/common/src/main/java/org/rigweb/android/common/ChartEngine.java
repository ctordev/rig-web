package org.rigweb.android.common;

import java.util.ArrayList;

/**
 * Chart math and ring storage for the monitor charts (plan §13.4, the
 * §12.2 smoothing pipeline). Pure JVM — no Android classes — so the
 * whole pipeline is unit-testable without a device (§17.13 step 5).
 *
 * <p>Pipeline, in the order of §12.2 (per continuous run; a break never
 * carries over):</p>
 * <ol>
 *   <li>causal moving average, window = max(1 s, chart window / 120);</li>
 *   <li>per-segment decimation for dense runs: absolute-time buckets,
 *       mean ts + mean value per bucket, the bucket step derived from
 *       the chart window and the canvas width;</li>
 *   <li>a quadratic spline over the mean points (drawn by
 *       {@link ChartView});</li>
 *   <li>the fill is the same curve closed to the run floor at the
 *       theme's fill alpha (~22 % dark / ~10 % light, applied by
 *       {@link ChartView}); heat ramp green → amber (~55 %) → red for
 *       load/error series, the standard stops per theme
 *       ({@link #heatColor(double, double, boolean)}).</li>
 * </ol>
 *
 * <p>Storage: {@link RingSeries} — fixed-capacity {@code double[]}
 * arrays, head/count without shifting, allocated once. The UI thread is
 * the single writer; publication is volatile ({@code head} is written
 * last), readers work without locks; a racy duplicate slot self-heals
 * on the next frame (the next write overwrites it).</p>
 *
 * <p>Viewport: the right edge slides along real time, right edge =
 * now − {@link #VIEW_DELAY_S}; per step the edge advances at most
 * {@link #MAX_EDGE_STEP_S}; first frame, a data step backwards or a
 * gap longer than {@link #REANCHOR_GAP_S} re-anchor immediately; with
 * no new data the edge parks at the frontier (see
 * {@link #edgeMs}). Null values and time breaks break the line — a
 * value is never drawn as zero.</p>
 */
public final class ChartEngine {

    // ---- viewport constants (§12.2) ----------------------------------------

    /** The right edge trails the newest data point by this many seconds. */
    public static final double VIEW_DELAY_S = 1.2;
    /** The edge advances at most this many seconds per render step. */
    public static final double MAX_EDGE_STEP_S = 0.5;
    /** A frontier jump of at least this many seconds re-anchors the edge. */
    public static final double REANCHOR_GAP_S = 5.0;
    /** A ts gap longer than this (or a NaN value) breaks the line. */
    public static final double BREAK_GAP_S = 4.0;

    /** Default chart window, seconds (switchable per §13.4). */
    public static final double DEFAULT_WINDOW_S = 300.0;
    /** Default ring capacity, points (the server writes ~one per 2 s). */
    public static final int DEFAULT_CAPACITY = 3600;

    // ---- heat ramp constants (§12.2 load color) -----------------------------
    //
    // The standard ramp anchors (the stops the 12-step load LUT is
    // built from): 0 % green → 55 % amber → 100 % red. The light theme
    // swaps in deeper stops of the same hue family. The ramp stays an
    // analytic three-stop interpolation: the view colors one color per
    // series per rebuild (never per segment), so a quantized LUT would
    // only lose fidelity — interpretation in the batch report.
    //
    // The anchors live in common's HeatRamp (R2 phase 1.4 — the
    // visual-standard §1 stops, one source for both apps); the values
    // here are the same numbers, opaque ARGB.

    /** Green end of the heat ramp, dark theme (idle load). */
    public static final int HEAT_GREEN = 0xFF000000 | HeatRamp.LOAD_RGB_DARK[0];
    /** Amber end of the heat ramp, dark theme (~55 % of the reference). */
    public static final int HEAT_AMBER = 0xFF000000 | HeatRamp.LOAD_RGB_DARK[1];
    /** Red end of the heat ramp, dark theme (full load / errors). */
    public static final int HEAT_RED = 0xFF000000 | HeatRamp.LOAD_RGB_DARK[2];
    /** Green end of the heat ramp, light theme. */
    public static final int HEAT_GREEN_LIGHT = 0xFF000000 | HeatRamp.LOAD_RGB_LIGHT[0];
    /** Amber end of the heat ramp, light theme. */
    public static final int HEAT_AMBER_LIGHT = 0xFF000000 | HeatRamp.LOAD_RGB_LIGHT[1];
    /** Red end of the heat ramp, light theme. */
    public static final int HEAT_RED_LIGHT = 0xFF000000 | HeatRamp.LOAD_RGB_LIGHT[2];
    /** The amber knee position on the 0..1 ramp (= HeatRamp.LOAD_STOPS[1] / 100). */
    public static final double HEAT_AMBER_AT = 0.55;

    private final ArrayList<SeriesState> series = new ArrayList<SeriesState>();
    private final int capacity;
    private double windowS = DEFAULT_WINDOW_S;

    public ChartEngine() {
        this(DEFAULT_CAPACITY);
    }

    public ChartEngine(int capacity) {
        if (capacity < 2) {
            throw new IllegalArgumentException("capacity must be >= 2");
        }
        this.capacity = capacity;
    }

    /** The ring capacity every series of this engine is created with. */
    public int capacity() {
        return capacity;
    }

    /**
     * Register one series.
     *
     * @param colorRgb 0x00RRGGBB line color (the view applies its own alpha)
     * @param label     legend/title label (hub-provided data — the view
     *                  binds it as plain text, never markup)
     * @param heat      true for load/error series drawn with the heat ramp
     * @param heatRef   the value that maps to full red on the heat ramp
     * @param axis      0 = the primary y axis, 1 = the secondary y2 axis
     */
    public int addSeries(int colorRgb, String label, boolean heat, double heatRef, int axis) {
        series.add(new SeriesState(capacity, colorRgb, label, heat, heatRef, axis));
        return series.size() - 1;
    }

    /** The registered series (read-only use by the view). */
    public SeriesState series(int index) {
        return series.get(index);
    }

    public int seriesCount() {
        return series.size();
    }

    /** Append one ring record; NaN value = an explicit null marker. */
    public void addPoint(int seriesIndex, double tsSec, double value) {
        series.get(seriesIndex).ring.add(tsSec, value);
    }

    /** Drop every record of every series (history re-seed). */
    public void clearAll() {
        for (int i = 0; i < series.size(); i++) {
            series.get(i).ring.clear();
        }
    }

    /** The data revision: increases on every add and every clear. */
    public long revision() {
        long rev = 0;
        for (int i = 0; i < series.size(); i++) {
            rev = Math.max(rev, series.get(i).ring.revision());
        }
        return rev;
    }

    /** The newest ts across all series in seconds, or 0 when empty. */
    public double frontierSec() {
        double frontier = 0;
        for (int i = 0; i < series.size(); i++) {
            frontier = Math.max(frontier, series.get(i).ring.latestTs());
        }
        return frontier;
    }

    public double windowSeconds() {
        return windowS;
    }

    /** Switch the chart window (§13.4); the view re-bakes on the change. */
    public void setWindowSeconds(double seconds) {
        if (seconds <= 0) {
            throw new IllegalArgumentException("window must be positive");
        }
        this.windowS = seconds;
    }

    // ---- one series ring ----------------------------------------------------

    /**
     * A fixed-capacity circular buffer of (ts, value) records, allocated
     * once; head/count without array shifting (§13.4). The single-writer
     * discipline comes from the UI thread (every ring write is posted to
     * the main thread); the volatile {@code head} — written last in
     * {@link #add} — publishes the record to any reader without locks.
     */
    public static final class RingSeries {
        private final double[] ts;
        private final double[] val;
        private final int capacity;
        private volatile int head;
        private volatile int count;
        private volatile long revision;

        RingSeries(int capacity) {
            this.ts = new double[capacity];
            this.val = new double[capacity];
            this.capacity = capacity;
        }

        /** Append one record; overwrites the oldest when full. */
        public void add(double tsSec, double value) {
            val[head] = value;
            ts[head] = tsSec;
            // Publish last: a reader that sees the new head sees the record.
            head = head + 1 == capacity ? 0 : head + 1;
            count = count < capacity ? count + 1 : capacity;
            revision++;
        }

        /** The number of retained records (≤ capacity). */
        public int size() {
            return count;
        }

        /** The record at logical index 0 (oldest retained) .. count-1. */
        public double tsAt(int logicalIndex) {
            return ts[slot(logicalIndex)];
        }

        public double valAt(int logicalIndex) {
            return val[slot(logicalIndex)];
        }

        /** The newest ts in seconds, or 0 when empty. */
        public double latestTs() {
            int n = count;
            return n == 0 ? 0.0 : tsAt(n - 1);
        }

        /** The newest value (may be NaN — an explicit null marker). */
        public double latestValue() {
            int n = count;
            return n == 0 ? Double.NaN : valAt(n - 1);
        }

        /** Increase on every add and every clear (rebuild decisions). */
        public long revision() {
            return revision;
        }

        /** Drop every record; the revision still increases. */
        public void clear() {
            head = 0;
            count = 0;
            revision++;
        }

        private int slot(int logicalIndex) {
            int n = count;
            int h = head;
            int idx = h - n + logicalIndex;
            if (idx < 0) {
                idx += capacity;
            }
            return idx;
        }
    }

    /** One registered series: its ring, color, heat flags and y axis. */
    public static final class SeriesState {
        public final RingSeries ring;
        public final int colorRgb;
        public final String label;
        public final boolean heat;
        public final double heatRef;
        public final int axis;

        SeriesState(int capacity, int colorRgb, String label, boolean heat,
                    double heatRef, int axis) {
            this.ring = new RingSeries(capacity);
            this.colorRgb = colorRgb;
            this.label = label;
            this.heat = heat;
            this.heatRef = heatRef;
            this.axis = axis;
        }
    }

    // ---- pure math (JVM-testable, §17.13 step 5) ----------------------------

    /**
     * The viewport edge in milliseconds (§12.2). {@code nowMs} is the
     * wall clock, {@code frontierMs} the newest data point,
     * {@code prevEdgeMs} the edge of the previous frame. Rules: the edge
     * trails {@code now} by {@link #VIEW_DELAY_S}; it never passes the
     * frontier (it parks there when there is no new data); per step it
     * advances at most {@link #MAX_EDGE_STEP_S}; the first frame, a data
     * step backwards and a frontier jump of at least
     * {@link #REANCHOR_GAP_S} re-anchor immediately.
     */
    public static double edgeMs(double nowMs, double frontierMs,
                                double prevEdgeMs, boolean firstFrame) {
        double target = nowMs - VIEW_DELAY_S * 1000.0;
        double clamped = Math.min(target, frontierMs);
        if (firstFrame || frontierMs < prevEdgeMs
                || frontierMs - prevEdgeMs >= REANCHOR_GAP_S * 1000.0) {
            return clamped;
        }
        return Math.min(prevEdgeMs + MAX_EDGE_STEP_S * 1000.0, clamped);
    }

    /**
     * Split a time-ordered record array into continuous runs: consecutive
     * finite points, non-decreasing ts, gaps up to {@link #BREAK_GAP_S}.
     * A NaN value is a null marker — it ends the current run and is
     * skipped. Returns the run count; {@code runStart}/{@code runEnd}
     * receive the half-open index ranges (the caller sizes them to
     * {@code n}).
     */
    public static int splitRuns(double[] ts, double[] val, int n,
                                int[] runStart, int[] runEnd) {
        int runs = 0;
        int i = 0;
        while (i < n) {
            if (Double.isNaN(val[i])) {
                i++;
                continue;
            }
            int start = i;
            i++;
            while (i < n && !Double.isNaN(val[i])
                    && ts[i] >= ts[i - 1]
                    && ts[i] - ts[i - 1] <= BREAK_GAP_S) {
                i++;
            }
            runStart[runs] = start;
            runEnd[runs] = i;
            runs++;
        }
        return runs;
    }

    /**
     * The §12.2 pipeline over ONE run: causal moving average plus bucket
     * decimation. Stage 1 writes the causal means into
     * {@code outVal} (window {@code maWindowS}: the mean of the finite
     * values with ts in (ts − w, ts]); stage 2 decimates into absolute
     * time buckets of {@code bucketStepS} seconds, emitting the mean ts
     * and mean value per bucket (a bucket without a finite value emits
     * NaN, preserving the break). The transform is in-place safe: the
     * write index never passes the read index.
     *
     * @param from the first source index (inclusive), {@code to} the
     *             last (exclusive) — one run at a time
     * @return the number of emitted mean points
     */
    public static int smoothAndDecimate(double[] srcTs, double[] srcVal,
                                        int from, int to,
                                        double maWindowS, double bucketStepS,
                                        double[] outTs, double[] outVal) {
        int n = to - from;
        if (n <= 0) {
            return 0;
        }
        double w = Math.max(maWindowS, 1.0);
        double step = bucketStepS > 0 ? bucketStepS : 1.0;

        // Stage 1: causal moving average (sliding window, NaN skipped).
        int left = from;
        double sum = 0.0;
        int cnt = 0;
        for (int i = from; i < to; i++) {
            double v = srcVal[i];
            if (!Double.isNaN(v)) {
                sum += v;
                cnt++;
            }
            double cutoff = srcTs[i] - w;
            while (left <= i && srcTs[left] <= cutoff) {
                double lv = srcVal[left];
                if (!Double.isNaN(lv)) {
                    sum -= lv;
                    cnt--;
                }
                left++;
            }
            outTs[i - from] = srcTs[i];
            outVal[i - from] = cnt > 0 ? sum / cnt : Double.NaN;
        }

        // Stage 2: absolute-time bucket decimation (mean ts + mean value).
        int out = 0;
        long curBucket = Long.MIN_VALUE;
        double bucketTs = 0.0;
        double bucketVal = 0.0;
        int bucketTotal = 0;
        int bucketFinite = 0;
        for (int i = 0; i < n; i++) {
            double t = outTs[i];
            double v = outVal[i];
            long b = (long) Math.floor(t / step);
            if (bucketTotal == 0 || b != curBucket) {
                if (bucketTotal > 0) {
                    outVal[out] = bucketFinite > 0 ? bucketVal / bucketFinite : Double.NaN;
                    outTs[out] = bucketTs / bucketTotal;
                    out++;
                }
                curBucket = b;
                bucketTs = 0.0;
                bucketVal = 0.0;
                bucketTotal = 0;
                bucketFinite = 0;
            }
            bucketTs += t;
            bucketTotal++;
            if (!Double.isNaN(v)) {
                bucketVal += v;
                bucketFinite++;
            }
        }
        if (bucketTotal > 0) {
            outVal[out] = bucketFinite > 0 ? bucketVal / bucketFinite : Double.NaN;
            outTs[out] = bucketTs / bucketTotal;
            out++;
        }
        return out;
    }

    /**
     * The decimation bucket step in seconds for a canvas of {@code widthPx}
     * pixels showing {@code windowS} seconds: about one mean point per two
     * pixels, never below one second (§12.2: derived from the chart window
     * and the canvas width).
     */
    public static double decimationStep(double widthPx, double windowS) {
        if (widthPx <= 0 || windowS <= 0) {
            return 1.0;
        }
        return Math.max(1.0, 2.0 * windowS / widthPx);
    }

    /**
     * The y axis maximum for a run of values: the largest finite value
     * with 10 % headroom, rounded up to a nice 1/2/2.5/5/10 step, clamped
     * to {@code floorMin} ("a ceiling not below X") and to {@code ceiling}
     * when positive (§12.2 Y scale). Values are assumed non-negative; the
     * range always starts at 0.
     */
    public static double yRangeMax(double[] val, int n, double floorMin, double ceiling) {
        double max = 0.0;
        for (int i = 0; i < n; i++) {
            double v = val[i];
            if (!Double.isNaN(v) && !Double.isInfinite(v) && v > max) {
                max = v;
            }
        }
        return niceYMax(max, floorMin, ceiling);
    }

    /**
     * The same nice-ceiling rule as {@link #yRangeMax} for a maximum the
     * caller already computed (the view scans the rings inline and never
     * materialises a values array).
     */
    public static double niceYMax(double max, double floorMin, double ceiling) {
        double y = Math.max(floorMin, max * 1.1);
        if (y > floorMin) {
            y = niceCeil(y);
        }
        if (ceiling > 0) {
            y = Math.min(y, ceiling);
        }
        return y;
    }

    private static double niceCeil(double v) {
        double exp = Math.floor(Math.log10(v));
        double pow = Math.pow(10.0, exp);
        double frac = v / pow;
        double nice;
        if (frac <= 1.0) {
            nice = 1.0;
        } else if (frac <= 2.0) {
            nice = 2.0;
        } else if (frac <= 2.5) {
            nice = 2.5;
        } else if (frac <= 5.0) {
            nice = 5.0;
        } else {
            nice = 10.0;
        }
        return nice * pow;
    }

    /**
     * The heat ramp color (ARGB) for a load value against its reference,
     * dark theme: green at 0, amber at {@link #HEAT_AMBER_AT}, red at the
     * reference and above (§12.2 load color). NaN maps to green
     * (neutral).
     */
    public static int heatColor(double value, double ref) {
        return heatColor(value, ref, false);
    }

    /**
     * The same ramp for an explicit theme: the light theme swaps in the
     * deeper stops of the same family ({@link #HEAT_GREEN_LIGHT} →
     * {@link #HEAT_AMBER_LIGHT} → {@link #HEAT_RED_LIGHT}); the guards
     * and the knee are identical.
     */
    public static int heatColor(double value, double ref, boolean lightTheme) {
        int green = lightTheme ? HEAT_GREEN_LIGHT : HEAT_GREEN;
        int amber = lightTheme ? HEAT_AMBER_LIGHT : HEAT_AMBER;
        int red = lightTheme ? HEAT_RED_LIGHT : HEAT_RED;
        if (ref <= 0 || Double.isNaN(value)) {
            return green;
        }
        double t = value / ref;
        if (t <= 0) {
            return green;
        }
        if (t >= 1.0) {
            return red;
        }
        if (t < HEAT_AMBER_AT) {
            return lerpColor(green, amber, t / HEAT_AMBER_AT);
        }
        return lerpColor(amber, red, (t - HEAT_AMBER_AT) / (1.0 - HEAT_AMBER_AT));
    }

    private static int lerpColor(int from, int to, double k) {
        int a = (int) (((from >>> 24) & 0xFF)
                + (((to >>> 24) & 0xFF) - ((from >>> 24) & 0xFF)) * k);
        int r = (int) (((from >>> 16) & 0xFF)
                + (((to >>> 16) & 0xFF) - ((from >>> 16) & 0xFF)) * k);
        int g = (int) (((from >>> 8) & 0xFF)
                + (((to >>> 8) & 0xFF) - ((from >>> 8) & 0xFF)) * k);
        int b = (int) ((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * k);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /**
     * The x grid tick step in seconds for a chart window: the first step
     * from a fixed ladder that keeps at most 8 ticks (§12.2 proportions).
     */
    public static int timeTickStep(double windowS) {
        int[] ladder = {5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600};
        for (int i = 0; i < ladder.length; i++) {
            if (windowS / ladder[i] <= 8) {
                return ladder[i];
            }
        }
        return 3600;
    }

    /**
     * A relative-time axis label for the offset {@code sec} left of the
     * right edge ("0", "-15s", "-5m", "-2h"). The tick ladder guarantees
     * whole minutes/hours beyond the second unit, so the label is exact.
     * The units s/m/h stay English in both languages (language-neutral
     * shorthand; interpretation in the batch report).
     */
    public static String formatRelativeSeconds(long sec) {
        if (sec <= 0) {
            return "0";
        }
        if (sec < 60) {
            return "-" + sec + "s";
        }
        if (sec % 3600 == 0) {
            return "-" + (sec / 3600) + "h";
        }
        return "-" + (sec / 60) + "m";
    }
}
