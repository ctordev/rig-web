package org.rigweb.kiosk.ui.strata;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.Path;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.ui.DebugClock;
import org.rigweb.android.common.Draw;
import org.rigweb.kiosk.ui.Geometry;

/**
 * The «Скорость» mini-chart tracer (web Strata.tsx:437-481, refactor plan
 * §4.2, wave B s9): the chart ring, the viewport-edge crawl and the
 * smoothed-path rebuild. The card layout and the draw live in SpeedPanel
 * — this class owns the series state and the tracer only, and reaches the
 * grid geometry (which SpeedPanel lays out) through the panel reference;
 * the facade calls rebuild(nowMs) at the historical points (ticker,
 * setSnapshot, seedHistory, replaceHistory).
 *
 * <p>Series source (charts unification C1, 2026-12-30): the SERVER ring.
 * RigClient refreshes GET /api/kiosk/history?window_s=60 every second —
 * a cadence independent of the state poll interval — and
 * {@link #replaceRing(HistoryPoint[])} swaps all series atomically, so
 * every device draws the same slice. The state polls no longer
 * accumulate chart samples ({@link #feed(Snapshot)} records the snapshot
 * for the visibility reads only); {@link #seed(HistoryPoint[])} stays as
 * the startup pre-fill from the wide seed window.</p>
 */
public final class SpeedCharts {

    // ---------------------------------------------------------- chart ring

    private static final int SP_CAP = 720;
    /** Ring stamps — package-private like the series arrays below: the
     *  C1 unit tests read them to pin the ts ordering of replaceRing. */
    final double[] spTs = new double[SP_CAP];
    /** Raw series per chart — package-private: the legend chips in
     *  SpeedPanel.draw read the last finite value of each (lastVal). */
    final double[] spAns = new double[SP_CAP];
    final double[] spPre = new double[SP_CAP];
    final double[] spAct = new double[SP_CAP];
    final double[] spMean = new double[SP_CAP];
    /** Raw PCIe link throughput per point (rx+tx MiB/s over the engine
     *  device set, web pcieSum): summed from the point's gpuPcie series at
     *  ring-replace/seed time; NaN = gap. Feeds the fourth mini chart
     *  («Скорость»). */
    final double[] spPcie = new double[SP_CAP];
    /** Server-owned 30 s PCIe mean per point (API.md «GET /api/kiosk/
     *  history» offload wave): stored at ring-replace/seed time, gap
     *  points are NaN; blanked wherever the raw series is a gap (the web
     *  blanks pcieMean with pcieTotal, derive.ts speedHist). */
    final double[] spPcieMean = new double[SP_CAP];
    private int spN;
    private double spLastTs = Double.NaN;

    // --------------------------------------------------- window bookkeeping

    // every rebuild anchors the chart paths at spWinFrom (epoch seconds,
    // = the viewport edge − 60 s). onDraw and the eco frame-skip read the
    // same anchor, so curves and legend chips never mix two clocks inside
    // one frame (single frame tick).
    private double spWinFrom = Double.NaN;
    // viewport right edge (epoch seconds): rides the DATA frontier (C2,
    // charts unification 2026-12-30 — crawl semantics from web ticker.ts):
    // it crawls toward the newest ring ts − delay (constant poll-aware
    // delay, kiosk-perf 0.6.18) instead of freezing between refreshes.
    // The device wall clock remains only the elapsed-time source of the
    // crawl (rate-invariant), so an identical frontier series on two
    // differently-skewed devices yields identical edge sequences.
    // 0 = not synced yet (no data point seen)
    private double viewEdge;
    private long viewEdgeAtMs;        // last edge advance stamp (ms)
    private static final double SNAP_AHEAD_SEC = 5.0;   // ticker.ts SNAP_AHEAD
    /** Lag unit of the proportional catch-up (kiosk-perf 0.6.13/0.6.17,
     *  the MonitorView mirror): the one-way crawl has no restoring
     *  force, so a gap opened by an offset transient would persist
     *  forever; 0.25 s from simulation. */
    private static final double LAG_CATCHUP_SEC = 0.25;
    private float spPxPerSec;          // chart 0 px/s (frame-skip reference)
    // bumped whenever the ring CONTENT changes (replaceRing / seed) —
    // never by feed(): the eco frame-skip must not wake on polls that
    // carry no chart data anymore (C1, charts unification)
    private int spDataVersion;

    // ------------------------------------------------------ tracer results

    // per-chart tracer output: the y ceiling and the axis gutter (both
    // rebuilt at rebuild time, read by the draw); package-private for
    // SpeedPanel.draw. The traced paths are preallocated and reset()
    // reuses their storage, so the zero-alloc rule holds.
    final float[] spYMax = new float[4];
    final float[] spGutter = new float[4];
    /** Per-chart adjust clock of the displayed max (ms, the rebuild tick
      *  clock): the hysteresis decay dt of C3 (charts unification
      *  2026-12-30) — bumped on every rebuild adjust. */
    private final long[] spYMaxAtMs = new long[4];
    private final Path spLine0 = new Path();
    private final Path spFill0 = new Path();
    /** The 30 s mean lines: package-private, SpeedPanel.draw strokes them
     *  over the answer/pcie charts (charts 0 and 3). */
    final Path spMean0 = new Path();
    private final Path spLine1 = new Path();
    private final Path spFill1 = new Path();
    private final Path spLine2 = new Path();
    private final Path spFill2 = new Path();
    private final Path spLine3 = new Path();
    private final Path spFill3 = new Path();
    final Path spMean3 = new Path();
    float spAxisF;

    // ------------------------------------------------------------- wiring

    private final Context context;
    private final Paint pText;
    private final StringBuilder sb3;
    private final Geometry geo;
    private final SlotsPanel slots;
    private final SpeedPanel panel;
    /** The snapshot the ring was last fed with (feed records it): the
     *  rebuild reads solo/pcie visibility from it, exactly the values the
     *  facade field carried before the split. */
    private Snapshot snap;

    public SpeedCharts(Context context, Paint pText, StringBuilder sb3,
                       Geometry geo, SlotsPanel slots, SpeedPanel panel) {
        this.context = context;
        this.pText = pText;
        this.sb3 = sb3;
        this.geo = geo;
        this.slots = slots;
        this.panel = panel;
    }

    /** Facade metrics hook (computeLayout): the mini-chart y tick size. */
    public void setAxisF(float f) {
        spAxisF = f;
    }

    // ------------------------------------------------------ facade getters

    /** The window anchor of the last rebuild (epoch seconds; NaN before
     *  the first one) — the eco frame-skip and the drawn-frame cache
     *  read it through here. */
    public double winFrom() {
        return spWinFrom;
    }

    /** Bumped on every ring-content change (the eco frame-skip compares
     *  it against the last drawn frame). */
    public int dataVersion() {
        return spDataVersion;
    }

    /** Chart 0 px/s of the last rebuild (eco frame-skip reference). */
    public float pxPerSec() {
        return spPxPerSec;
    }

    /** Test seam (C1 pins): the current ring size. */
    int ringN() {
        return spN;
    }

    /** Test seam (C2 pins): the frontier — the newest ring ts (NaN when
     *  the ring is empty). */
    double ringLastTs() {
        return spLastTs;
    }

    /** Web pcieOk (Strata.tsx:108): the PCIe mini chart exists only where a
     *  card has a throughput source (NVML on NVIDIA, RSMI on AMD); elsewhere
     *  it is hidden, not drawn empty. Host-wide like the web: any card with
     *  counters keeps the chart. */
    public static boolean pcieCountersAny(Snapshot s) {
        if (s == null) {
            return false;
        }
        Snapshot.Gpu[] gpus = s.gpus;
        for (int i = 0; i < gpus.length; i++) {
            if (gpus[i].pcieCounters) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------ feed path

    /**
     * One live sample per poll — VISIBILITY ONLY since the charts
     * unification (C1, 2026-12-30): the series themselves come from the
     * server ring ({@link #replaceRing}, a 1 s cadence independent of
     * the poll interval), so feed() no longer accumulates samples into
     * the chart arrays — it records the snapshot the rebuild reads the
     * solo/pcie visibility from. The state polls keep feeding everything
     * else (chips, slots, panels, topology) through their own paths.
     */
    public void feed(Snapshot s) {
        snap = s;
    }

    /**
     * Replaces the whole ring with one server history response (C1,
     * charts unification): every refresh swaps ALL series atomically —
     * the speed answer/prefill/active/pcie series and both 30 s mean
     * series — because the charts read the SERVER ring (one slice for
     * every device), never a local accumulation.
     *
     * <p>Contract: points arrive ASCENDING by ts (the server slices the
     * ring oldest-first, means computed over the FULL ring before the
     * slice). The copy runs on the main thread (the listener posts
     * there — the single-main-thread contract), into the preallocated
     * scratch arrays under the CAP guard: the draw path never
     * allocates. A payload longer than SP_CAP keeps its NEWEST points
     * (an old server ignoring window_s answers the full ring). The
     * value mapping follows the seed rules (derive.ts speedHist):
     * measured = engine confirmed up AND monitor present; missing rates
     * on a measured point are a real idle tick (0), anywhere else a
     * gap (NaN); the means break together with their raw series; the
     * active series reads the point's work.active (a gap when absent).</p>
     *
     * <p>An empty payload clears the ring (the server ring really is
     * empty — the frontier goes NaN and the edge holds); null is a
     * no-op: a FAILED refresh keeps the last good ring (the caller
     * delivers failures as the error callback, never as points — the
     * charts freeze behind the stale banner).</p>
     */
    public void replaceRing(HistoryPoint[] pts) {
        if (pts == null) {
            return;
        }
        int n = pts.length;
        int off = 0;
        if (n > SP_CAP) {
            off = n - SP_CAP;      // CAP guard: keep the newest points
            n = SP_CAP;
        }
        spN = 0;
        for (int i = 0; i < n; i++) {
            HistoryPoint p = pts[off + i];
            spTs[spN] = p.ts;
            boolean measured = p.engineUp && p.hasMonitor;
            double ans = measured
                    ? (Double.isNaN(p.ansTokS) ? 0 : p.ansTokS)
                    : Double.NaN;
            spAns[spN] = ans;
            spPre[spN] = measured
                    ? (Double.isNaN(p.prefillTokS) ? 0 : p.prefillTokS)
                    : Double.NaN;
            // the active series reads the ring's work.active now (C1):
            // the history points carry it, a missing value is a gap
            spAct[spN] = p.activeNow;
            double pc = measured ? historyPcieSum(p) : Double.NaN;
            spPcie[spN] = pc;
            // the mean lines break with their raw series (API.md gap
            // semantics: a gap point yields a gap, never a zero)
            spMean[spN] = Double.isNaN(ans) ? Double.NaN : p.answerMean30s;
            spPcieMean[spN] = Double.isNaN(pc)
                    ? Double.NaN : p.pcieMean30s;
            spN++;
        }
        spLastTs = spN > 0 ? spTs[spN - 1] : Double.NaN;
        spDataVersion++;
    }

    /**
     * Seeds the chart ring from the wide-window history fetch (startup
     * pre-fill; the recurring source is {@link #replaceRing}). Only
     * points OLDER than what the ring already holds are prepended, so a
     * late seed never clobbers fresher points. The zero-fill rule
     * follows derive.ts speedHist: a point is measured when the engine is
     * confirmed up AND the monitor exists; missing rates on a measured
     * point are a real idle tick (0), anywhere else a gap (NaN).
     */
    public void seed(HistoryPoint[] pts) {
        // no snapshot guard here: Strata's history fetch often resolves
        // BEFORE Kiosk's first snapshot lands, and dropping the seed left
        // the ring empty for a whole poll cycle (single-point rings draw
        // nothing). An empty ring seeds on its own (firstLive stays +INF);
        // from then on the ring refresh replaces it wholesale
        // (replaceRing, C1).
        if (pts == null || pts.length == 0) {
            return;
        }
        double firstLive = spN > 0 ? spTs[0] : Double.POSITIVE_INFINITY;
        // only seeds older than the live segment AND inside the drawn 60 s
        // window can ever appear; the rest is noise the ring must not hold
        double from = DebugClock.nowMs() / 1000.0 - 65.0;
        int qual = 0;
        for (int i = 0; i < pts.length; i++) {
            if (pts[i].ts < firstLive - 1e-9 && pts[i].ts >= from) {
                qual++;
            }
        }
        if (qual == 0) {
            return;
        }
        int room = SP_CAP - spN;
        if (room <= 0) {
            return; // the ring is full of live samples: seeds wait for the next one
        }
        int k = Math.min(qual, room);
        // shift the live segment right by k, then fill [0, k) from the end
        System.arraycopy(spTs, 0, spTs, k, spN);
        System.arraycopy(spAns, 0, spAns, k, spN);
        System.arraycopy(spPre, 0, spPre, k, spN);
        System.arraycopy(spAct, 0, spAct, k, spN);
        System.arraycopy(spMean, 0, spMean, k, spN);
        System.arraycopy(spPcie, 0, spPcie, k, spN);
        System.arraycopy(spPcieMean, 0, spPcieMean, k, spN);
        int w = k - 1;
        for (int i = pts.length - 1; i >= 0 && w >= 0; i--) {
            HistoryPoint p = pts[i];
            if (p.ts >= firstLive - 1e-9 || p.ts < from) {
                continue;
            }
            boolean measured = p.engineUp && p.hasMonitor;
            spTs[w] = p.ts;
            spAns[w] = measured ? (Double.isNaN(p.ansTokS) ? 0 : p.ansTokS)
                    : Double.NaN;
            spPre[w] = measured ? (Double.isNaN(p.prefillTokS) ? 0
                    : p.prefillTokS) : Double.NaN;
            // the active series reads the ring's work.active (C1): a
            // point without the field is a gap
            spAct[w] = p.activeNow;
            // PCIe sum (the MonitorView history path mirror): rx+tx summed
            // over the engine device set the point carries (engineDevs);
            // an empty set falls back to every GPU in the point, the same
            // precedence as web pcieSum(used=null). NaN entries are gaps
            // and never count as zero traffic.
            double pc = historyPcieSum(p);
            spPcie[w] = measured ? pc : Double.NaN;
            // server-owned 30 s means (API.md offload wave): a gap point
            // carries a gap mean; blanked where the raw series is a gap so
            // the mean line breaks together with it (NaN when the payload
            // predates the fields)
            spMean[w] = measured ? p.answerMean30s() : Double.NaN;
            spPcieMean[w] = measured && !Double.isNaN(pc)
                    ? p.pcieMean30s() : Double.NaN;
            w--;
        }
        spN += k;
        spLastTs = spN > 0 ? spTs[spN - 1] : Double.NaN;
        spDataVersion++;
        rebuild(DebugClock.nowMs());
    }

    /** History-path PCIe sum over one history point (shared by the seed
     *  and the ring refresh): rx+tx summed over the engine device set the
     *  point carries (engineDevs — the server _compact() applies the
     *  engine_devs -> selected_devices -> stages -> devices chain); an
     *  empty set falls back to every GPU in the point, the same precedence
     *  as web pcieSum(used=null). The set resolves by HOST idx through
     *  gpuIdx — gpus[] positions need not match the idx values. NaN
     *  entries are gaps and never count as zero traffic. */
    private static double historyPcieSum(HistoryPoint p) {
        double pc = 0;
        boolean any = false;
        int[] devs = p.engineDevs;
        if (devs.length > 0) {
            for (int j = 0; j < devs.length; j++) {
                int dev = devs[j];
                for (int i = 0; i < p.gpuIdx.length; i++) {
                    if (p.gpuIdx[i] == dev && i < p.gpuPcie.length
                            && !Double.isNaN(p.gpuPcie[i])) {
                        pc += p.gpuPcie[i];
                        any = true;
                        break;
                    }
                }
            }
        } else {
            for (int i = 0; i < p.gpuPcie.length; i++) {
                if (!Double.isNaN(p.gpuPcie[i])) {
                    pc += p.gpuPcie[i];
                    any = true;
                }
            }
        }
        return any ? pc : Double.NaN;
    }

    // ------------------------------------------------------- rebuild (tick)

    /**
     * Advances the viewport edge toward the crawl target (web ticker.ts
     * stepEdge, the MonitorView.stepViewEdge mirror): capped 0.5 s per
     * call; a gap > SNAP_AHEAD snaps, a backwards frontier re-anchors;
     * without data the edge holds. The delay is a CONSTANT poll-aware
     * formula (kiosk-perf 0.6.18: poll/2 + 0.25 s clamped to
     * [0.4, 1.0]) so the crawl speed is constant by construction.
     *
     * <p>C2 (charts unification 2026-12-30): the target rides the DATA
     * frontier — the newest ring ts minus the delay — instead of the
     * device wall clock, so every device draws the same window for the
     * same ring and a skewed device clock cannot shift it (the ClockSkew
     * correction is gone; the wall clock remains only as the
     * elapsed-time source of the crawl, rate-invariant).</p>
     */
    private void stepViewEdge(long nowMs) {
        stepViewEdge(nowMs, viewDelaySec(Prefs.pollMs(context) / 1000.0));
    }

    /**
     * Test seam (C2 pins): the edge step with an explicit delay, so the
     * clock-offset invariance runs off-device without a Context (the
     * Prefs read above is the only device-dependent input; the delay
     * formula itself is pinned by viewDelaySec's own test). The body is
     * the real crawl state machine — viewEdgeAtMs bookkeeping included —
     * identical to what the ticker drives.
     */
    void stepViewEdge(long nowMs, double delaySec) {
        if (spN == 0 || Double.isNaN(spLastTs)) {
            return;                     // no data: hold the edge
        }
        if (viewEdgeAtMs == 0) {
            viewEdgeAtMs = nowMs;
        }
        long stepMs = nowMs - viewEdgeAtMs;
        if (stepMs < 0) {
            stepMs = 0;   // clock step backwards: hold the edge
        }
        double target = spLastTs - delaySec;
        viewEdge = stepEdge(viewEdge, target, stepMs / 1000.0);
        viewEdgeAtMs = nowMs;
    }

    /** Test seam (C2 pins): the current viewport edge (0 = unsynced). */
    double viewEdge() {
        return viewEdge;
    }

    /**
     * The pure edge-step decision of {@link #stepViewEdge} (C2): snap or
     * crawl one tick. Static and clock-free — identical frontier +
     * identical elapsed time yields identical edges on every device,
     * whatever its wall clock reads (the clock-offset invariance the
     * spec demands).
     */
    static double stepEdge(double edge, double target, double dtSec) {
        if (edge == 0 || target < edge - SNAP_AHEAD_SEC
                || target - edge > SNAP_AHEAD_SEC) {
            return target;             // first sync / re-anchor / snap
        }
        // Catch-up crawl (kiosk-perf 0.6.17, the MonitorView mirror): the
        // multiplier scales linearly with the lag (1x at zero, 2x at
        // LAG_CATCHUP_SEC, capped) so the crawl speed changes
        // continuously — the one-way crawl alone freezes any gap an
        // offset transient opens, and the 0.6.13 bang-bang stepped the
        // speed at the threshold.
        double lag = target - edge;
        double mult = 1.0
                + Math.min(Math.max(lag, 0.0) / LAG_CATCHUP_SEC, 1.0);
        double dt = Math.min(dtSec * mult, 0.5);
        return edge < target ? Math.min(edge + dt, target) : edge;
    }

    /** The constant poll-aware edge delay (kiosk-perf 0.6.18):
     *  poll/2 + 0.25 s clamped to [0.4, 1.0] s — the target advances at
     *  exactly 1x the frontier speed and the crawl speed is constant by
     *  construction. */
    static double viewDelaySec(double pollSec) {
        return Math.min(Math.max(pollSec * 0.5 + 0.25, 0.4), 1.0);
    }

    /** Rebuilds the smoothed paths and the y ceilings. Runs on the ticker
     *  (5 Hz full / 2 Hz eco) and on the snapshot path, never inside
     *  onDraw: the Paths are preallocated fields and reset() reuses their
     *  storage, so the zero-alloc rule holds. The window is anchored at the
     *  viewport edge (viewEdge, data-frontier crawl — stepViewEdge runs
     *  first): points plot by their own ts, so a feed lag shows as the
     *  right-side gap — the trace ends the path at the last point, no
     *  line/fill past it (points newer than the edge are clipped at draw
     *  time). */
    public void rebuild(long nowMs) {
        if (panel.spW <= 0f || snap == null) {
            return;
        }
        stepViewEdge(nowMs);
        int nCharts = 2 + (DevicesPanel.soloEngine(snap) ? 0 : 1)
                + (pcieCountersAny(snap) ? 1 : 0);
        // unsynced edge (no data point yet): anchor at the wall clock so
        // the empty plot keeps its pre-edge behaviour
        double anchor = viewEdge != 0 ? viewEdge : nowMs / 1000.0;
        double from = anchor - 60.0;
        spWinFrom = from;

        // the 30 s means are NOT recomputed here: the server owns the ring
        // mean (API.md «GET /api/kiosk/history» offload wave) and the
        // series are stored at ring-replace/seed time — the rebuild only
        // traces them, no O(n) mean pass per tick.

        for (int i = 0; i < nCharts; i++) {
            double[] vals = seriesOf(i);
            double max = 0;
            boolean any = false;
            for (int j = 0; j < spN; j++) {
                // scale over the VISIBLE window only: points newer than the
                // edge (up to the poll latency) are clipped at draw time and
                // must not distort the y ceiling (web parity)
                if (spTs[j] < from || spTs[j] > anchor
                        || Double.isNaN(vals[j])) {
                    continue;
                }
                any = true;
                if (vals[j] > max) {
                    max = vals[j];
                }
            }
            // target: the visible-window auto-fit, quantized to the same
            // step grid as before (nice ticks over max/3)
            double yTarget;
            double yStep;
            if (!any || max <= 0) {
                yTarget = 1;
                yStep = 1;
            } else {
                yStep = niceStep(max / 3.0);
                yTarget = Math.ceil(max / yStep) * yStep;
            }
            // C3 hysteresis (charts unification 2026-12-30, the same
            // constants as the web Chart component): the displayed max
            // RISES to the target at once (a spike is visible immediately)
            // and FALLS only by the decay rate — dt is the rebuild-tick
            // elapsed since the previous adjust, so a falling axis settles
            // in a few seconds instead of jumping per spike.
            double dtSec = spYMaxAtMs[i] == 0 ? 0
                    : Math.max(0, nowMs - spYMaxAtMs[i]) / 1000.0;
            double yMax = hysteresisYMax(spYMax[i], yTarget, yStep, dtSec);
            spYMax[i] = (float) yMax;
            spYMaxAtMs[i] = nowMs;
            // gutter: room for the widest tick label of this axis
            pText.setTextSize(spAxisF);
            sb3.setLength(0);
            Draw.fmtFixed(sb3, yMax, yMax >= 10 ? 0 : 1);
            spGutter[i] = pText.measureText(sb3, 0, sb3.length()) + 5f * geo.u;

            // per-cell geometry: the chart lives in grid column
            // panel.spChartCol[i] (SpeedPanel.layout laid the cells out)
            float cellX = panel.spX + geo.innerPad
                    + panel.spChartCol[i] * (panel.spChartCellW + panel.spGridGap);
            float left = cellX + spGutter[i];
            float plotW = panel.spChartCellW - spGutter[i];
            float pxPerSec = plotW / 60.0f;
            if (i == 0) {
                spPxPerSec = pxPerSec;   // eco frame-skip reference
            }
            Trace.series(spLine(i), spFill(i), true, spTs, spN, vals, 1, 0,
                    from, pxPerSec, left, panel.spPlotY[i], panel.spPlotH[i],
                    0.0, yMax);
            if (i == 0) {
                Trace.series(spMean0, null, false, spTs, spN, spMean, 1, 0,
                        from, pxPerSec, left, panel.spPlotY[i], panel.spPlotH[i],
                        0.0, yMax);
            } else if (i == 3) {
                // the PCIe mean blanks with its raw series (stored as NaN
                // at ring-replace/seed time), so the line breaks together
                // with it
                Trace.series(spMean3, null, false, spTs, spN, spPcieMean, 1, 0,
                        from, pxPerSec, left, panel.spPlotY[i], panel.spPlotH[i],
                        0.0, yMax);
            }
        }
        slots.traceSparks(from, anchor);
    }

    /** Raw series of chart index i (0 answer / 1 prefill / 2 active / 3 pcie). */
    private double[] seriesOf(int i) {
        return i == 0 ? spAns : (i == 1 ? spPre : (i == 2 ? spAct : spPcie));
    }

    Path spLine(int i) {
        return i == 0 ? spLine0 : (i == 1 ? spLine1 : (i == 2 ? spLine2 : spLine3));
    }

    Path spFill(int i) {
        return i == 0 ? spFill0 : (i == 1 ? spFill1 : (i == 2 ? spFill2 : spFill3));
    }

    /** 1/2/5 nice tick step (web plot.ts buildScales semantics). */
    static double niceStep(double raw) {
        if (raw <= 0) {
            return 1;
        }
        double p10 = Math.pow(10, Math.floor(Math.log(raw) / Math.log(10)));
        double err = raw / p10;
        return p10 * (err < 1.5 ? 1 : err < 3 ? 2 : err < 7 ? 5 : 10);
    }

    /**
     * The y-scale hysteresis decision (C3, charts unification 2026-12-30;
     * the web Chart component carries the identical constants): the
     * displayed max RISES to the target immediately (spikes visible at
     * once); when the target drops, the displayed value decays by
     * {@code dt * (0.35 * displayed + step)} — a fall settles in a few
     * seconds and never overshoots below the target. Static and
     * side-effect free so the JVM tests pin the formula off-device.
     *
     * @param displayed the previous displayed max (<= 0 = uninitialized:
     *                  the first fit takes the target as-is)
     * @param target    the current visible-window auto-fit (step grid)
     * @param step      the target's tick step (the decay floor term)
     * @param dtSec     seconds since the previous adjust (tick clock)
     */
    static double hysteresisYMax(double displayed, double target,
                                 double step, double dtSec) {
        if (displayed <= 0) {
            return target;             // first fit
        }
        if (target >= displayed) {
            return target;             // rise: immediate
        }
        return Math.max(target,
                displayed - dtSec * (0.35 * displayed + step));
    }

    /** Last finite sample of a series inside the drawn 60 s window (legend
     *  value). The anchor is spWinFrom — the same one the paths were
     *  rebuilt at — so the legend never counts a point the chart dropped. */
    double lastVal(double[] vals, double from) {
        if (Double.isNaN(from)) {
            return Double.NaN;
        }
        for (int i = spN - 1; i >= 0; i--) {
            if (spTs[i] < from) {
                break;
            }
            if (!Double.isNaN(vals[i])) {
                return vals[i];
            }
        }
        return Double.NaN;
    }
}
