package org.rigweb.kiosk.ui.strata;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.Path;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.sys.ClockSkew;
import org.rigweb.kiosk.ui.DebugClock;
import org.rigweb.android.common.Draw;
import org.rigweb.kiosk.ui.Geometry;

/**
 * The «Скорость» mini-chart tracer (web Strata.tsx:437-481, refactor plan
 * §4.2, wave B s9): the client-side chart ring, the viewport-edge crawl
 * and the smoothed-path rebuild. The card layout and the draw live in
 * SpeedPanel — this class owns the series state and the tracer only, and
 * reaches the grid geometry (which SpeedPanel lays out) through the panel
 * reference; the facade calls rebuild(nowMs) at the three historical
 * points (ticker, setSnapshot, seedHistory).
 *
 * <p>The kiosk contract has no history endpoint on the Strata page, so
 * the series are fed by the state polls (feed) and seeded from GET
 * /api/history (seed, StrataActivity).</p>
 */
public final class SpeedCharts {

    // ---------------------------------------------------------- chart ring

    private static final int SP_CAP = 720;
    private final double[] spTs = new double[SP_CAP];
    /** Raw series per chart — package-private: the legend chips in
     *  SpeedPanel.draw read the last finite value of each (lastVal). */
    final double[] spAns = new double[SP_CAP];
    final double[] spPre = new double[SP_CAP];
    final double[] spAct = new double[SP_CAP];
    final double[] spMean = new double[SP_CAP];
    /** Raw PCIe link throughput per point (rx+tx MiB/s over the engine
     *  device set, web pcieSum): summed client-side at feed time from the
     *  snapshot gpus block (live) or the point's gpuPcie series (seed);
     *  NaN = gap. Feeds the fourth mini chart («Скорость»). */
    final double[] spPcie = new double[SP_CAP];
    /** Server-owned 30 s PCIe mean per point (API.md «GET /api/kiosk/
     *  history» offload wave): stored at append time, gap points are NaN;
     *  blanked wherever the raw series is a gap (the web blanks pcieMean
     *  with pcieTotal, derive.ts speedHist). */
    final double[] spPcieMean = new double[SP_CAP];
    private int spN;
    private double spLastTs = Double.NaN;

    // --------------------------------------------------- window bookkeeping

    // every rebuild anchors the chart paths at spWinFrom (epoch seconds,
    // = the viewport edge − 60 s). onDraw and the eco frame-skip read the
    // same anchor, so curves and legend chips never mix two clocks inside
    // one frame (single frame tick).
    private double spWinFrom = Double.NaN;
    // viewport right edge (epoch seconds): rides the WALL CLOCK (crawl
    // semantics from web ticker.ts, the MonitorView.stepViewEdge mirror),
    // crawling toward now − delay (constant poll-aware delay, kiosk-perf
    // 0.6.18) instead of freezing between snapshots; 0 = not synced yet
    // (no data point seen)
    private double viewEdge;
    private long viewEdgeAtMs;        // last edge advance stamp (ms)
    /** Device-vs-rig clock offset estimator (kiosk-perf 2026-12-24, the
     *  MonitorView.clockSkew mirror): the edge target is corrected into
     *  the points' rig epoch so a skewed device clock cannot shift the
     *  window. Fed from rebuild(), read by stepViewEdge — main thread. */
    private final ClockSkew clockSkew = new ClockSkew();
    private static final double SNAP_AHEAD_SEC = 5.0;   // ticker.ts SNAP_AHEAD
    /** Lag unit of the proportional catch-up (kiosk-perf 0.6.13/0.6.17,
     *  the MonitorView mirror): the one-way crawl has no restoring
     *  force, so a gap opened by an offset transient would persist
     *  forever; 0.25 s from simulation. */
    private static final double LAG_CATCHUP_SEC = 0.25;
    private float spPxPerSec;          // chart 0 px/s (frame-skip reference)
    private int spDataVersion;         // bumped on every data feed

    // ------------------------------------------------------ tracer results

    // per-chart tracer output: the y ceiling and the axis gutter (both
    // rebuilt at rebuild time, read by the draw); package-private for
    // SpeedPanel.draw. The traced paths are preallocated and reset()
    // reuses their storage, so the zero-alloc rule holds.
    final float[] spYMax = new float[4];
    final float[] spGutter = new float[4];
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

    /** Bumped on every data feed (the eco frame-skip compares it against
     *  the last drawn frame). */
    public int dataVersion() {
        return spDataVersion;
    }

    /** Chart 0 px/s of the last rebuild (eco frame-skip reference). */
    public float pxPerSec() {
        return spPxPerSec;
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

    /** One live sample per poll. Zero-fill rule (derive.ts speedHist): a
     *  measured point (engine confirmed up AND monitor present) with a
     *  missing rate is a real idle tick (0); anywhere else a gap (NaN).
     *  The 30 s means ride the wire (API.md offload wave): stored at
     *  append time, the chart rebuild never recomputes them. The raw PCIe
     *  series is summed client-side over the engine device set (web
     *  pcieSum); the mean blanks wherever the raw series is a gap, like
     *  the web blanks pcieMean with pcieTotal. */
    public void feed(Snapshot s) {
        snap = s;
        if (s == null) {
            return;
        }
        boolean measured = s.engine.up && s.topology != null;
        double ans = Double.NaN;
        double pre = Double.NaN;
        double ansMean = Double.NaN;
        double pcie = Double.NaN;
        double pcieMean = Double.NaN;
        if (measured) {
            Snapshot.Rates r = s.rates;
            ans = r != null && !Double.isNaN(r.answerTokS) ? r.answerTokS : 0;
            pre = r != null && !Double.isNaN(r.prefillTokS) ? r.prefillTokS : 0;
            pcie = enginePcieSum(s);
            if (r != null) {
                ansMean = r.answerMean30s;
                pcieMean = r.pcieMean30s;
            }
        }
        pushSample(s.ts, ans, pre, measured ? s.queue.active : Double.NaN,
                ansMean, pcie, pcieMean);
        spDataVersion++;
    }

    /**
     * Live PCIe sum over the engine's GPUs (web pcieSum +
     * engineDeviceIndices; the MonitorView enginePcieSum mirror): the
     * topology engine_devs set when the wire names it, every GPU otherwise;
     * a GPU with one side missing contributes nothing rather than a partial
     * sum (the same gap contract HistoryPoint.gpuPcie enforces — one rule
     * across the seed/live boundary).
     */
    private static double enginePcieSum(Snapshot s) {
        int[] used = s.topology != null ? s.topology.engineDevs : null;
        boolean filtered = used != null && used.length > 0;
        double sum = 0;
        boolean any = false;
        Snapshot.Gpu[] gpus = s.gpus;
        for (int i = 0; i < gpus.length; i++) {
            if (filtered) {
                boolean mine = false;
                for (int j = 0; j < used.length; j++) {
                    if (used[j] == gpus[i].idx) {
                        mine = true;
                        break;
                    }
                }
                if (!mine) {
                    continue;
                }
            }
            double rx = gpus[i].pcieRxMibS;
            double tx = gpus[i].pcieTxMibS;
            if (!Double.isNaN(rx) && !Double.isNaN(tx)) {
                sum += rx + tx;
                any = true;
            }
        }
        return any ? sum : Double.NaN;
    }

    private void pushSample(double ts, double ans, double pre, double act,
                            double ansMean, double pcie, double pcieMean) {
        if (spN > 0 && ts <= spLastTs) {
            return; // out of order (seed vs live boundary)
        }
        if (spN == SP_CAP) {
            int drop = SP_CAP / 4;
            System.arraycopy(spTs, drop, spTs, 0, spN - drop);
            System.arraycopy(spAns, drop, spAns, 0, spN - drop);
            System.arraycopy(spPre, drop, spPre, 0, spN - drop);
            System.arraycopy(spAct, drop, spAct, 0, spN - drop);
            System.arraycopy(spMean, drop, spMean, 0, spN - drop);
            System.arraycopy(spPcie, drop, spPcie, 0, spN - drop);
            System.arraycopy(spPcieMean, drop, spPcieMean, 0, spN - drop);
            spN -= drop;
        }
        spTs[spN] = ts;
        spAns[spN] = ans;
        spPre[spN] = pre;
        spAct[spN] = act;
        spPcie[spN] = pcie;
        // the mean line breaks with the raw series (API.md gap semantics:
        // a gap point yields a gap, never a zero)
        spMean[spN] = Double.isNaN(ans) ? Double.NaN : ansMean;
        spPcieMean[spN] = Double.isNaN(pcie) ? Double.NaN : pcieMean;
        spN++;
        spLastTs = ts;
    }

    /**
     * Seeds the chart ring from GET /api/history (the Strata page has no
     * history endpoint of its own). Only points OLDER than the live segment
     * are prepended, so a late seed never clobbers fresher polls. The
     * zero-fill rule follows derive.ts speedHist: a point is measured when
     * the engine is confirmed up AND the monitor exists; missing rates on a
     * measured point are a real idle tick (0), anywhere else a gap (NaN).
     */
    public void seed(HistoryPoint[] pts) {
        // no snapshot guard here: Strata's history fetch often resolves
        // BEFORE Kiosk's first snapshot lands, and dropping the seed left
        // the ring empty for a whole poll cycle (single-point rings draw
        // nothing). An empty ring seeds on its own (firstLive stays +INF);
        // the first live poll then continues the ring via pushSample.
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
            // the history points carry no active-request series: gap
            spAct[w] = Double.NaN;
            // PCIe seed (the MonitorView history path mirror): rx+tx summed
            // over the engine device set the point carries (engineDevs —
            // the server _compact() applies the engine_devs ->
            // selected_devices -> stages -> devices chain); an empty set
            // falls back to every GPU in the point, the same precedence as
            // web pcieSum(used=null). The set resolves by HOST idx through
            // gpuIdx — gpus[] positions need not match the idx values. NaN
            // entries are gaps and never count as zero traffic.
            double pc = seedPcieSum(p);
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

    /** Seed-path PCIe sum over one history point (see the seed loop). */
    private static double seedPcieSum(HistoryPoint p) {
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

    /** Advances the viewport edge toward the crawl target (web ticker.ts
     *  stepEdge, the MonitorView.stepViewEdge mirror): capped 0.5 s per
     *  call; a gap > SNAP_AHEAD snaps, a backwards frontier re-anchors;
     *  without data the edge holds. The delay is a CONSTANT poll-aware
     *  formula (kiosk-perf 0.6.18: poll/2 + 0.25 s clamped to
     *  [0.4, 1.0]) so the target advances at exactly 1x wall speed and
     *  the crawl speed is constant by construction — the reactive age
     *  EMA + slew stack of 0.6.12-0.6.17 turned every offset wobble
     *  into a speed wave (0.6.16/0.6.17 probe measurements). */
    private void stepViewEdge(long nowMs) {
        if (spN == 0 || Double.isNaN(spLastTs)) {
            return;                     // no data: hold the edge
        }
        // rig-epoch offset: the estimated clock offset (clockSkew, 0
        // until the first observation) plus the constant delay. Skew
        // steps shift the target POSITION (absorbed by the proportional
        // catch-up below); the speed between steps stays exactly 1x.
        double pollSec = Prefs.pollMs(context) / 1000.0;
        double delaySec = Math.min(Math.max(pollSec * 0.5 + 0.25, 0.4), 1.0);
        double wanted = clockSkew.skewSec() + delaySec;
        if (viewEdgeAtMs == 0) {
            viewEdgeAtMs = nowMs;
        }
        long stepMs = nowMs - viewEdgeAtMs;
        if (stepMs < 0) {
            stepMs = 0;   // clock step backwards: hold the edge
        }
        double target = nowMs / 1000.0 - wanted;
        if (viewEdge == 0 || target < viewEdge - SNAP_AHEAD_SEC
                || target - viewEdge > SNAP_AHEAD_SEC) {
            viewEdge = target;             // first sync / re-anchor / snap
            viewEdgeAtMs = nowMs;
        } else {
            // Catch-up crawl (kiosk-perf 0.6.17, the MonitorView
            // mirror): the multiplier scales linearly with the lag
            // (1x at zero, 2x at LAG_CATCHUP_SEC, capped) so the crawl
            // speed changes continuously — the one-way crawl alone
            // freezes any gap an offset transient opens, and the 0.6.13
            // bang-bang stepped the speed at the threshold.
            double lag = target - viewEdge;
            double mult = 1.0
                    + Math.min(Math.max(lag, 0.0) / LAG_CATCHUP_SEC, 1.0);
            double dt = Math.min(stepMs / 1000.0 * mult, 0.5);
            viewEdgeAtMs = nowMs;
            if (viewEdge < target) {
                viewEdge = Math.min(viewEdge + dt, target);
            }
        }
    }

    /** Rebuilds the smoothed paths and the y ceilings. Runs on the ticker
     *  (5 Hz full / 2 Hz eco) and on the snapshot path, never inside
     *  onDraw: the Paths are preallocated fields and reset() reuses their
     *  storage, so the zero-alloc rule holds. The window is anchored at the
     *  viewport edge (viewEdge, wall-clock crawl — stepViewEdge runs first):
     *  points plot by their own ts, so a feed lag shows as the right-side
     *  gap — the trace ends the path at the last point, no line/fill past
     *  it (points newer than the edge are clipped at draw time). */
    public void rebuild(long nowMs) {
        if (panel.spW <= 0f || snap == null) {
            return;
        }
        // clock-skew estimate feed (the MonitorView.setSnapshot mirror):
        // the newest stamp's age in device time tracks the running minimum
        clockSkew.observe(nowMs, snap.ts);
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
        // series are stored at append time (pushSample / seed) —
        // the rebuild only traces them, no O(n) mean pass per tick.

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
            double yMax;
            if (!any || max <= 0) {
                yMax = 1;
            } else {
                double step = niceStep(max / 3.0);
                yMax = Math.ceil(max / step) * step;
            }
            spYMax[i] = (float) yMax;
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
                // at append/seed time), so the line breaks together with it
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
