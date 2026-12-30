package org.rigweb.kiosk.ui.dash;

import org.rigweb.kiosk.net.HistoryPoint;

/**
 * The dashboard's server-ring chart state (batch-K2, charts unification
 * remainder 2026-12-30): the eight speed series and the three per-GPU series
 * of the Strata dashboard live HERE and only here — one server ring slice for
 * every device instead of a per-device accumulation buffer (the divergence
 * source the recheck screenshots caught). Pure JVM (no android.* imports):
 * the divergence regression test feeds the same point sequence to two
 * independent instances and pins identical series AND identical y ceilings.
 *
 * Threading contract as {@link Ring}: the main thread is the only writer
 * (MonitorView.replaceRing / seedHistory), the bake worker reads without a
 * lock; head/count are volatile so an advanced head publishes the ts/v
 * writes that preceded it.
 *
 * The per-point mapping is the one {@code MonitorView.seedPoint} used to
 * carry for these series (speedHist zero-fill on a verified-up point with a
 * monitor, gaps anywhere else, server 30 s means passed through), with one
 * deliberate change: the OVERALL PCIe sum mirrors the web mapping
 * (web/src/hooks/useRingHistory.ts mapRingPoints + api/derive.ts pcieSum) —
 * each side summed over the engine device set (whole host when the set is
 * empty), a card missing one side still contributes the other, and a point
 * without a monitor stays a gap — instead of the old both-or-gap per-card
 * sum. The per-card PCIe series keeps the kiosk both-or-gap contract
 * (HistoryPoint.gpuPcie).
 */
public final class DashRingChart {

    /** Temperature chart clamps (plot.ts yLowerAt/yMaxAtLeast), the single
     *  source: MonitorView.computeCeilings reads them through its private
     *  aliases and the divergence regression test pins them here. */
    public static final double TEMP_YMIN = 20.0;
    public static final double TEMP_YMAX_AT_LEAST = 75.0;

    /** The speed series (plotted values + server means). */
    public final Ring rAnsPlot;
    public final Ring rAnsMean;
    public final Ring rPrePlot;
    public final Ring rPcie;
    public final Ring rPcieMean;
    /** The per-GPU series, by buffer position (= the server gpus[] position
     *  of the point; consumers address GPUs by host idx through
     *  HistoryPoint.gpuIdx when they need the idx). */
    public final Ring[] rGpuUtil = new Ring[DashState.GPU_SERIES];
    public final Ring[] rGpuTemp = new Ring[DashState.GPU_SERIES];
    public final Ring[] rGpuPcie = new Ring[DashState.GPU_SERIES];

    public DashRingChart(int cap) {
        rAnsPlot = new Ring(cap);
        rAnsMean = new Ring(cap);
        rPrePlot = new Ring(cap);
        rPcie = new Ring(cap);
        rPcieMean = new Ring(cap);
        for (int i = 0; i < DashState.GPU_SERIES; i++) {
            rGpuUtil[i] = new Ring(cap);
            rGpuTemp[i] = new Ring(cap);
            rGpuPcie[i] = new Ring(cap);
        }
    }

    /** Clears every series this chart owns (the replace path: one ring
     *  slice in, atomically, for all of them). */
    public void clear() {
        rAnsPlot.clear();
        rAnsMean.clear();
        rPrePlot.clear();
        rPcie.clear();
        rPcieMean.clear();
        for (int i = 0; i < DashState.GPU_SERIES; i++) {
            rGpuUtil[i].clear();
            rGpuTemp[i].clear();
            rGpuPcie[i].clear();
        }
    }

    /** One server ring point into every owned series (oldest first). */
    public void pushPoint(HistoryPoint p) {
        // speedHist zero-fill rule (derive.ts): only a point where the
        // engine is CONFIRMED up AND the monitor is present zero-fills a
        // missing rate (an idle engine genuinely generates nothing); a
        // down or unproven point stays a gap everywhere.
        boolean measured = p.engineUp && p.hasMonitor;
        double ans = measured
                ? (Double.isNaN(p.ansTokS) ? 0 : p.ansTokS) : Double.NaN;
        double pre = measured
                ? (Double.isNaN(p.prefillTokS) ? 0 : p.prefillTokS) : Double.NaN;
        rAnsPlot.add(p.ts, ans);
        // the 30 s means ride the server ring: gap point -> gap mean
        rAnsMean.add(p.ts, p.answerMean30s);
        rPrePlot.add(p.ts, pre);

        // overall PCIe, web mapping (see class javadoc): a point without a
        // monitor draws no traffic at all; with one, each side sums over the
        // engine device set (whole host when the set is empty) and a missing
        // side on every card makes the point a gap.
        double pcie = Double.NaN;
        if (p.hasMonitor) {
            double rx = 0;
            double tx = 0;
            boolean rxAny = false;
            boolean txAny = false;
            int[] devs = p.engineDevs;
            int ng = p.gpuIdx.length;
            if (devs.length > 0) {
                for (int j = 0; j < devs.length; j++) {
                    for (int i = 0; i < ng; i++) {
                        if (p.gpuIdx[i] == devs[j]) {
                            if (!Double.isNaN(p.gpuPcieRx[i])) {
                                rx += p.gpuPcieRx[i];
                                rxAny = true;
                            }
                            if (!Double.isNaN(p.gpuPcieTx[i])) {
                                tx += p.gpuPcieTx[i];
                                txAny = true;
                            }
                            break;
                        }
                    }
                }
            } else {
                for (int i = 0; i < ng; i++) {
                    if (!Double.isNaN(p.gpuPcieRx[i])) {
                        rx += p.gpuPcieRx[i];
                        rxAny = true;
                    }
                    if (!Double.isNaN(p.gpuPcieTx[i])) {
                        tx += p.gpuPcieTx[i];
                        txAny = true;
                    }
                }
            }
            if (rxAny || txAny) {
                pcie = (rxAny ? rx : 0) + (txAny ? tx : 0);
            }
        }
        rPcie.add(p.ts, pcie);
        rPcieMean.add(p.ts, p.pcieMean30s);

        int n = Math.min(p.gpuUtil.length, DashState.GPU_SERIES);
        for (int i = 0; i < n; i++) {
            rGpuUtil[i].add(p.ts, p.gpuUtil[i]);
            rGpuTemp[i].add(p.ts,
                    i < p.gpuTemp.length ? p.gpuTemp[i] : Double.NaN);
            rGpuPcie[i].add(p.ts,
                    i < p.gpuPcie.length ? p.gpuPcie[i] : Double.NaN);
        }
    }

    /** The newest ring ts (the viewport edge's data frontier), 0 when the
     *  chart holds no points yet. */
    public double lastTs() {
        if (rAnsPlot.count == 0) {
            return 0;
        }
        int idx = rAnsPlot.head - 1;
        if (idx < 0) {
            idx += rAnsPlot.ts.length;
        }
        return rAnsPlot.ts[idx];
    }

    /** Top of a zero-based axis (plot.ts buildScales, yMinFixed branch):
     *  the bottom is pinned at 0, the top is the window max plus the ~10 %
     *  headroom uPlot's snapNumY would pad; an empty or all-zero window
     *  gets a 1-unit top so the axis never collapses. */
    public static double zeroBasedTop(double m) {
        return m > 0 ? m * 1.1 : 1.0;
    }

    /** Clamped range for the temperature charts (plot.ts buildScales,
     *  yMaxAtLeast/yLowerAt branch): the bottom never shows above TEMP_YMIN
     *  and the top never below TEMP_YMAX_AT_LEAST, each clamp only grows
     *  into the data by the 10 % headroom; an empty side falls back to the
     *  clamp itself. Idempotent, recomputed on data change only. */
    public static double tempLo(double clamp, double lo, double delta) {
        if (Double.isNaN(lo)) {
            return clamp;
        }
        return Math.min(clamp, lo - delta * 0.1);
    }

    public static double tempHi(double clamp, double hi, double delta) {
        if (Double.isNaN(hi)) {
            return clamp;
        }
        return Math.max(clamp, hi + delta * 0.1);
    }

    /** Max over the window slice: the scan starts at the window edge
     *  (firstInWindow), not at the oldest sample — the ring can hold far
     *  more history than the visible window (audit B.1). */
    public static double windowMax(Ring ring, double minTs) {
        double m = 0;
        int st = ring.firstInWindow(minTs);
        int cap = ring.ts.length;
        for (int idx = st; idx != ring.head; ) {
            double v = ring.v[idx];
            if (!Double.isNaN(v) && v > m) {
                m = v;
            }
            idx++;
            if (idx == cap) {
                idx = 0;
            }
        }
        return m;
    }

    /** Min over the window slice (the temperature charts' lower clamp);
     *  NaN when the slice holds no finite value. */
    public static double windowMin(Ring ring, double minTs, double fb) {
        double m = Double.NaN;
        int st = ring.firstInWindow(minTs);
        int cap = ring.ts.length;
        for (int idx = st; idx != ring.head; ) {
            double v = ring.v[idx];
            if (!Double.isNaN(v) && (Double.isNaN(m) || v < m)) {
                m = v;
            }
            idx++;
            if (idx == cap) {
                idx = 0;
            }
        }
        return Double.isNaN(m) ? fb : m;
    }
}
