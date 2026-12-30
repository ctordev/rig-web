package org.rigweb.kiosk.ui.dash;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.SnapshotParser;

/**
 * batch-K2 (charts unification remainder, 2026-12-30): the dashboard's
 * speed + per-GPU chart state lives in {@link DashRingChart} and is fed
 * ONLY by the server ring — the headline pin is the divergence regression
 * the recheck-2 screenshots caught: two devices used to accumulate their
 * own poll points and drew different series under different y ceilings.
 * The regression below feeds the SAME parsed point sequence to two
 * INDEPENDENT parser + chart-state instances (the two-device pipeline:
 * parseHistory is stateless, each device owns its chart state) and pins
 * identical series values AND identical y ceilings — the ceiling formulas
 * live in DashRingChart and MonitorView.computeCeilings delegates to
 * them, so one computation serves every device.
 *
 * The mapping pins around it carry the web reference semantics
 * (useRingHistory.ts mapRingPoints + derive.ts pcieSum): the speedHist
 * zero-fill (engine verifiably up AND monitor present), the web-mapped
 * OVERALL PCIe sum (each side summed over the engine device set, a card
 * missing one side still contributes the other) against the kiosk
 * both-or-gap per-card contract, and the server means pass-through.
 */
public class DashRingChartTest {

    private static final double EPS = 1e-9;
    /** Ring capacity for the tests: larger than any fixture below. */
    private static final int CAP = 4096;
    /** The chart window the ceiling comparison uses (the 60 s setting). */
    private static final double WINDOW_SEC = 60.0;

    // ------------------------------------------------- divergence regression

    /**
     * The headline pin: two independent devices — each its own parse of
     * the SAME server ring answer, each its own chart state — must end
     * up with identical series values AND identical y ceilings. Every
     * value the charts draw (and every ceiling they frame) reads from
     * here; any per-device state leaking into the mapping breaks it.
     */
    @Test
    public void twoDevicesSameRingIdenticalSeriesAndCeilings()
            throws Exception {
        String json = ringJson(120);
        // device A and device B: independent parses of one ring answer
        HistoryPoint[] a = SnapshotParser.parseHistory(json);
        HistoryPoint[] b = SnapshotParser.parseHistory(json);
        DashRingChart ca = new DashRingChart(CAP);
        DashRingChart cb = new DashRingChart(CAP);
        for (HistoryPoint p : a) {
            ca.pushPoint(p);
        }
        for (HistoryPoint p : b) {
            cb.pushPoint(p);
        }

        // identical series, value for value, across all fourteen rings
        assertRingEquals(ca.rAnsPlot, cb.rAnsPlot, "ansPlot");
        assertRingEquals(ca.rAnsMean, cb.rAnsMean, "ansMean");
        assertRingEquals(ca.rPrePlot, cb.rPrePlot, "prePlot");
        assertRingEquals(ca.rPcie, cb.rPcie, "pcie");
        assertRingEquals(ca.rPcieMean, cb.rPcieMean, "pcieMean");
        for (int i = 0; i < DashState.GPU_SERIES; i++) {
            assertRingEquals(ca.rGpuUtil[i], cb.rGpuUtil[i],
                    "gpuUtil" + i);
            assertRingEquals(ca.rGpuTemp[i], cb.rGpuTemp[i],
                    "gpuTemp" + i);
            assertRingEquals(ca.rGpuPcie[i], cb.rGpuPcie[i],
                    "gpuPcie" + i);
        }

        // identical ceilings for one viewport window (the bake worker's
        // computation, through the shared pure formulas)
        double minTs = ca.lastTs() - WINDOW_SEC;
        double[] ceilA = ceilings(ca, minTs);
        double[] ceilB = ceilings(cb, minTs);
        for (int i = 0; i < ceilA.length; i++) {
            assertTrue("ceiling[" + i + "]",
                    numEquals(ceilA[i], ceilB[i]));
        }
        // non-trivial: the fixtures carry real traffic, the speed ceilings
        // sit above the empty-window floor and the temp charts keep their
        // bottom clamp
        assertTrue("ans ceiling tracks the data", ceilA[0] > 1.0);
        assertTrue("pcie ceiling tracks the data", ceilA[2] > 1.0);
        assertEquals("temp bottom clamp",
                DashRingChart.TEMP_YMIN, ceilA[4], EPS);
    }

    /** The comparison above is not vacuous: a DIFFERENT ring answer moves
     *  the ceilings (the old per-device accumulation could drift exactly
     *  this way). */
    @Test
    public void differentRingAnswerDiverges() throws Exception {
        String jsonA = ringJson(120);
        String jsonB = ringJsonScaled(120);   // same shape, double rates
        HistoryPoint[] a = SnapshotParser.parseHistory(jsonA);
        HistoryPoint[] b = SnapshotParser.parseHistory(jsonB);
        DashRingChart ca = new DashRingChart(CAP);
        DashRingChart cb = new DashRingChart(CAP);
        for (HistoryPoint p : a) {
            ca.pushPoint(p);
        }
        for (HistoryPoint p : b) {
            cb.pushPoint(p);
        }
        double minTs = ca.lastTs() - WINDOW_SEC;
        double[] ceilA = ceilings(ca, minTs);
        double[] ceilB = ceilings(cb, minTs);
        boolean anyDiff = false;
        for (int i = 0; i < ceilA.length; i++) {
            if (!numEquals(ceilA[i], ceilB[i])) {
                anyDiff = true;
                break;
            }
        }
        assertTrue("a different ring answer must move the ceilings",
                anyDiff);
    }

    // ------------------------------------------------------- mapping pins

    /** speedHist zero-fill (derive.ts): a point where the engine is
     *  verifiably up AND the monitor is present zero-fills a missing
     *  rate; anywhere else the point stays a gap. The means ride the
     *  server ring untouched — the client never re-derives them. */
    @Test
    public void zeroFillRuleAndMeansPassThrough() throws Exception {
        // measured point with missing rates -> zero, not a gap; the mean
        // rides the server ring untouched
        DashRingChart c = new DashRingChart(CAP);
        c.pushPoint(parse1(point(100.0, true, true, true,
                262144.0, null, null, 40.0, 150.0, 1.0,
                new int[] {0},
                new double[] {100.0}, new double[] {50.0},
                new double[] {55.0}, new double[] {65.0},
                new int[] {0}, new String[] {"decoding"})));
        assertEquals(0.0, value(c.rAnsPlot, 0), EPS);
        assertEquals(0.0, value(c.rPrePlot, 0), EPS);
        assertEquals(40.0, value(c.rAnsMean, 0), EPS);
        assertEquals(150.0, value(c.rPcieMean, 0), EPS);

        // engine down -> the same missing rates stay a gap; the means are
        // gaps too (the server blanks a mean whose raw is a gap)
        DashRingChart down = new DashRingChart(CAP);
        down.pushPoint(parse1(point(100.0, false, true, true,
                262144.0, null, null, null, null, 1.0,
                new int[] {0},
                new double[] {100.0}, new double[] {50.0},
                new double[] {55.0}, new double[] {65.0},
                new int[] {0}, new String[] {"decoding"})));
        assertTrue(Double.isNaN(value(down.rAnsPlot, 0)));
        assertTrue(Double.isNaN(value(down.rPrePlot, 0)));
        assertTrue(Double.isNaN(value(down.rAnsMean, 0)));

        // no monitor -> unproven: gap everywhere (even with the engine up)
        DashRingChart noMon = new DashRingChart(CAP);
        noMon.pushPoint(parse1(pointNoMonitor(100.0)));
        assertTrue(Double.isNaN(value(noMon.rAnsPlot, 0)));
        assertTrue(Double.isNaN(value(noMon.rPcie, 0)));
    }

    /** The web-mapped OVERALL PCIe sum (derive.ts pcieSum): each side
     *  summed over the engine device set (whole host when the set is
     *  empty), a card missing one side still contributes the other, a
     *  point without a monitor is a gap. The per-card series keeps the
     *  kiosk both-or-gap contract. */
    @Test
    public void overallPcieWebMapping() throws Exception {
        // two cards: idx 0 carries both sides, idx 1 only rx; empty
        // engine set -> whole host: rx 100+200, tx 50 -> 350
        DashRingChart whole = new DashRingChart(CAP);
        whole.pushPoint(parse1(pciePoint(100.0, 50.0, 200.0, null,
                new int[0])));
        assertEquals(350.0, value(whole.rPcie, 0), EPS);

        // device set [0]: only card 0 counts -> 100 + 50
        DashRingChart dev0 = new DashRingChart(CAP);
        dev0.pushPoint(parse1(pciePoint(100.0, 50.0, 200.0, null,
                new int[] {0})));
        assertEquals(150.0, value(dev0.rPcie, 0), EPS);

        // device set [1]: card 1 carries rx only -> the one-sided card
        // still contributes its side (200); the missing tx is not
        // zero traffic and does not gap the other side (web pcieSum)
        DashRingChart dev1 = new DashRingChart(CAP);
        dev1.pushPoint(parse1(pciePoint(100.0, 50.0, 200.0, null,
                new int[] {1})));
        assertEquals(200.0, value(dev1.rPcie, 0), EPS);

        // the per-card contract stays both-or-gap: the rx-only card's
        // gpuPcie is a gap while the raw sides carry what it reported
        HistoryPoint h = parse1(pciePoint(100.0, 50.0, 200.0, null,
                new int[0]));
        assertEquals(150.0, h.gpuPcie[0], EPS);
        assertTrue(Double.isNaN(h.gpuPcie[1]));
        assertEquals(200.0, h.gpuPcieRx[1], EPS);
        assertTrue(Double.isNaN(h.gpuPcieTx[1]));

        // the per-card series reads gpuPcie (both-or-gap): card 1 gaps
        DashRingChart cards = new DashRingChart(CAP);
        cards.pushPoint(h);
        assertEquals(150.0, value(cards.rGpuPcie[0], 0), EPS);
        assertTrue(Double.isNaN(value(cards.rGpuPcie[1], 0)));
    }

    /** The per-GPU series align with the point's gpus[] positions, the
     *  header fields parse alongside them, lastTs tracks the newest
     *  sample and clear() empties every owned ring. */
    @Test
    public void gpuSeriesAlignmentAndClear() throws Exception {
        HistoryPoint h = parse1(point(100.0, true, true, true,
                262144.0, 42.1, 1800.0, 40.0, 150.0, 2.0,
                new int[] {0, 1},
                new double[] {100.0, 200.0}, new double[] {50.0, 70.0},
                new double[] {55.0, 48.0}, new double[] {65.0, 62.0},
                new int[] {0}, new String[] {"reading", "decoding"}));
        // header mapping alongside the series
        assertEquals(262144.0, h.ctxTokens, EPS);
        assertEquals(1, h.slotReadCount);
        assertEquals(1, h.slotGenCount);
        assertEquals(0, h.slotThinkCount);
        assertEquals(2, h.slotBusyCount);
        assertTrue(h.engineKnown);

        DashRingChart c = new DashRingChart(CAP);
        c.pushPoint(h);
        // position alignment: gpus[i] feeds series position i
        assertEquals(55.0, value(c.rGpuUtil[0], 0), EPS);
        assertEquals(48.0, value(c.rGpuUtil[1], 0), EPS);
        assertEquals(65.0, value(c.rGpuTemp[0], 0), EPS);
        assertEquals(62.0, value(c.rGpuTemp[1], 0), EPS);
        assertEquals(150.0, value(c.rGpuPcie[0], 0), EPS);
        assertEquals(270.0, value(c.rGpuPcie[1], 0), EPS);
        // the overall sum over the engine device set [0]: card 0 only
        assertEquals(150.0, value(c.rPcie, 0), EPS);

        assertEquals(100.0, c.lastTs(), EPS);
        c.clear();
        assertEquals(0, c.rAnsPlot.count);
        assertEquals(0, c.rGpuTemp[0].count);
        assertEquals(0.0, c.lastTs(), EPS);
    }

    // ------------------------------------------------------------- fixtures

    /** A multi-point ring answer exercising every mapping branch: 2 Hz
     *  server ticks, engine down stretches, dropped monitor points, a
     *  card the collector drops, a one-sided PCIe card, flipping engine
     *  device sets and rotating slot states. Deterministic — the same
     *  string every time. */
    private static String ringJson(int n) {
        return ringJsonImpl(n, 1.0);
    }

    /** The same shape with every rate doubled (the non-vacuity control). */
    private static String ringJsonScaled(int n) {
        return ringJsonImpl(n, 2.0);
    }

    private static String ringJsonImpl(int n, double scale) {
        StringBuilder sb = new StringBuilder("{\"points\": [");
        for (int i = 0; i < n; i++) {
            boolean up = i % 40 != 39;
            boolean mon = i % 37 != 36;
            boolean card1 = i % 29 != 28;
            int[] devs = i % 3 == 0 ? new int[] {0} : new int[0];
            boolean measured = up && mon;
            double ans = measured ? (10.0 + i % 7) * scale : 0;
            double pre = measured ? (1000.0 + i % 11) * scale : 0;
            Double ansMean = measured
                    ? Double.valueOf((9.0 + i % 5) * scale) : null;
            Double pcieMean = mon
                    ? Double.valueOf((120.0 + i % 9) * scale) : null;
            int active = i % 5;
            String[] states = new String[] {
                    SLOT_STATES[i % 4], SLOT_STATES[(i + 1) % 4]};
            sb.append(i == 0 ? "" : ",")
                    .append(pointJson(i, up, true, mon, 262144.0,
                            ans, pre, ansMean, pcieMean, active, card1,
                            devs, states));
        }
        return sb.append("]}").toString();
    }

    private static final String[] SLOT_STATES = {
            "reading", "decoding", "thinking", "idle"};

    /** One point's JSON: the full compact shape with the knobs above.
     *  {@code i} is the point index — the fixture value patterns read
     *  it (the generators stay deterministic, no RNG anywhere). */
    private static String pointJson(int i, boolean up, boolean known,
                                    boolean mon, double context,
                                    double ans, double pre,
                                    Double ansMean, Double pcieMean,
                                    int active, boolean card1,
                                    int[] devs, String[] states) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ts\": ").append(1734690000.0 + i * 0.5);
        sb.append(", \"gpus\": [");
        // card 0: both PCIe sides on even ticks (one-sided on odd), finite
        // sensors
        sb.append("{\"idx\": 0, \"util_pct\": ").append(20.0 + i % 50)
                .append(", \"temp_c\": ").append(40.0 + i % 30)
                .append(", \"mem_used_mib\": 16000")
                .append(", \"mem_total_mib\": 32768")
                .append(", \"power_w\": 180.0")
                .append(", \"power_limit\": 300")
                .append(", \"pcie_rx_mib_s\": ").append(100.0 + i % 13)
                .append(", \"pcie_tx_mib_s\": ")
                .append(i % 2 == 0 ? "50.0" : "null");
        sb.append("}");
        if (card1) {
            // card 1: rx-only (the one-sided card), finite sensors
            sb.append(", {\"idx\": 1, \"util_pct\": ")
                    .append(30.0 + i % 40)
                    .append(", \"temp_c\": ").append(45.0 + i % 25)
                    .append(", \"mem_used_mib\": 15000")
                    .append(", \"mem_total_mib\": 32768")
                    .append(", \"power_w\": 170.0")
                    .append(", \"power_limit\": 300")
                    .append(", \"pcie_rx_mib_s\": 200.0")
                    .append(", \"pcie_tx_mib_s\": null}");
        }
        sb.append("],");
        sb.append("\"strata\": {\"engine\": {\"up\": ").append(up)
                .append(", \"known\": ").append(known)
                .append(", \"context\": ").append((long) context)
                .append("},");
        if (mon) {
            sb.append("\"monitor\": {\"engine_devs\": [");
            for (int j = 0; j < devs.length; j++) {
                sb.append(j == 0 ? "" : ", ").append(devs[j]);
            }
            sb.append("],");
            sb.append("\"rates\": {\"answer_tok_s\": ")
                    .append(ans > 0 ? String.valueOf(ans) : "null")
                    .append(", \"prefill_tok_s\": ")
                    .append(pre > 0 ? String.valueOf(pre) : "null")
                    .append(", \"answer_mean_30s\": ")
                    .append(ansMean == null ? "null"
                            : String.valueOf(ansMean))
                    .append(", \"pcie_mean_30s\": ")
                    .append(pcieMean == null ? "null"
                            : String.valueOf(pcieMean))
                    .append("},");
            sb.append("\"work\": {\"active\": ").append(active)
                    .append(", \"slots\": [");
            for (int j = 0; j < states.length; j++) {
                sb.append(j == 0 ? "" : ",")
                        .append("{\"slot\": ").append(j)
                        .append(", \"state\": \"").append(states[j])
                        .append("\"}");
            }
            sb.append("]}}");
        } else {
            sb.append("\"monitor\": null");
        }
        sb.append("}}");
        return sb.toString();
    }

    /** A minimal single point with the header/series knobs explicit. */
    private static String point(double ts, boolean up, boolean known,
                                boolean mon, Double context, Double ans,
                                Double pre, Double ansMean,
                                Double pcieMean, Double active,
                                int[] gpusIdx, double[] rx, double[] tx,
                                double[] util, double[] temp,
                                int[] devs, String[] states) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ts\": ").append(ts).append(", \"gpus\": [");
        for (int i = 0; i < gpusIdx.length; i++) {
            sb.append(i == 0 ? "" : ",")
                    .append("{\"idx\": ").append(gpusIdx[i])
                    .append(", \"util_pct\": ").append(util[i])
                    .append(", \"temp_c\": ").append(temp[i])
                    .append(", \"pcie_rx_mib_s\": ").append(rx[i])
                    .append(", \"pcie_tx_mib_s\": ").append(tx[i])
                    .append("}");
        }
        sb.append("], \"strata\": {\"engine\": {\"up\": ").append(up)
                .append(", \"known\": ").append(known);
        if (context != null) {
            sb.append(", \"context\": ").append(context.longValue());
        }
        sb.append("},");
        if (mon) {
            sb.append("\"monitor\": {\"engine_devs\": [");
            for (int i = 0; i < devs.length; i++) {
                sb.append(i == 0 ? "" : ", ").append(devs[i]);
            }
            sb.append("], \"rates\": {");
            boolean first = true;
            if (ans != null) {
                sb.append("\"answer_tok_s\": ").append(ans);
                first = false;
            }
            if (pre != null) {
                sb.append(first ? "" : ", ")
                        .append("\"prefill_tok_s\": ").append(pre);
                first = false;
            }
            if (ansMean != null) {
                sb.append(first ? "" : ", ")
                        .append("\"answer_mean_30s\": ").append(ansMean);
                first = false;
            }
            if (pcieMean != null) {
                sb.append(first ? "" : ", ")
                        .append("\"pcie_mean_30s\": ").append(pcieMean);
            }
            sb.append("}, \"work\": {\"active\": ")
                    .append(active == null ? "null"
                            : String.valueOf(active.intValue()))
                    .append(", \"slots\": [");
            for (int i = 0; i < states.length; i++) {
                sb.append(i == 0 ? "" : ",")
                        .append("{\"slot\": ").append(i)
                        .append(", \"state\": \"").append(states[i])
                        .append("\"}");
            }
            sb.append("]}}");
        } else {
            sb.append("\"monitor\": null");
        }
        sb.append("}}");
        return sb.toString();
    }

    /** A point without a monitor (unproven: gaps everywhere). */
    private static String pointNoMonitor(double ts) {
        return "{\"ts\": " + ts
                + ", \"gpus\": [{\"idx\": 0, \"util_pct\": 50.0,"
                + " \"pcie_rx_mib_s\": 100.0, \"pcie_tx_mib_s\": 50.0}],"
                + " \"strata\": {\"engine\": {\"up\": true,"
                + " \"known\": true}, \"monitor\": null}}";
    }

    /** The overall-PCIe mapping fixture: card 0 both sides (tx may be
     *  null), card 1 rx-only, explicit device set. */
    private static String pciePoint(double rx0, Double tx0, double rx1,
                                    Double tx1, int[] devs) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ts\": 100.0, \"gpus\": [")
                .append("{\"idx\": 0, \"pcie_rx_mib_s\": ").append(rx0)
                .append(", \"pcie_tx_mib_s\": ").append(num(tx0))
                .append("}")
                .append(", {\"idx\": 1, \"pcie_rx_mib_s\": ").append(rx1)
                .append(", \"pcie_tx_mib_s\": ").append(num(tx1))
                .append("}],");
        sb.append("\"strata\": {\"engine\": {\"up\": true,"
                + " \"known\": true}, \"monitor\": {\"engine_devs\": [");
        for (int j = 0; j < devs.length; j++) {
            sb.append(j == 0 ? "" : ", ").append(devs[j]);
        }
        sb.append("], \"rates\": {}, \"work\": {\"active\": 0,"
                + " \"slots\": []}}}}");
        return sb.toString();
    }

    private static String num(Double v) {
        return v == null ? "null" : String.valueOf(v);
    }

    /** Parse a one-point history body. */
    private static HistoryPoint parse1(String pointJson) throws Exception {
        HistoryPoint[] p = SnapshotParser.parseHistory(
                "{\"points\": [" + pointJson + "]}");
        assertEquals(1, p.length);
        return p[0];
    }

    // ------------------------------------------------------------- helpers

    /** The ring's value at logical index i (NaN when out of range). */
    private static double value(Ring r, int i) {
        if (i >= r.count) {
            return Double.NaN;
        }
        int idx = r.start() + i;
        if (idx >= r.ts.length) {
            idx -= r.ts.length;
        }
        return r.v[idx];
    }

    private static void assertRingEquals(Ring a, Ring b, String label) {
        assertEquals(label + " head", a.head, b.head);
        assertEquals(label + " count", a.count, b.count);
        for (int i = 0; i < a.ts.length; i++) {
            assertTrue(label + " ts@" + i,
                    a.ts[i] == b.ts[i]
                    || (Double.isNaN(a.ts[i]) && Double.isNaN(b.ts[i])));
            assertTrue(label + " v@" + i,
                    a.v[i] == b.v[i]
                    || (Double.isNaN(a.v[i]) && Double.isNaN(b.v[i])));
        }
    }

    private static boolean numEquals(double a, double b) {
        return a == b || (Double.isNaN(a) && Double.isNaN(b));
    }

    /** The bake worker's ceiling computation (MonitorView.computeCeilings
     *  delegates every formula here): [ansYMax, preYMax, pcieYMax, then
     *  per GPU position (tempYMax, tempYMin, pcieYMax)]. */
    private static double[] ceilings(DashRingChart c, double minTs) {
        double[] out = new double[3 + 3 * DashState.GPU_SERIES];
        out[0] = DashRingChart.zeroBasedTop(
                DashRingChart.windowMax(c.rAnsPlot, minTs));
        out[1] = DashRingChart.zeroBasedTop(
                DashRingChart.windowMax(c.rPrePlot, minTs));
        out[2] = DashRingChart.zeroBasedTop(
                DashRingChart.windowMax(c.rPcie, minTs));
        for (int k = 0; k < DashState.GPU_SERIES; k++) {
            double hi = DashRingChart.windowMax(c.rGpuTemp[k], minTs);
            double tlo = DashRingChart.windowMin(c.rGpuTemp[k], minTs,
                    Double.NaN);
            double delta = Double.isNaN(hi) || Double.isNaN(tlo) ? 0
                    : hi - tlo;
            out[3 + k * 3] = DashRingChart.tempHi(
                    DashRingChart.TEMP_YMAX_AT_LEAST, hi, delta);
            out[3 + k * 3 + 1] = DashRingChart.tempLo(
                    DashRingChart.TEMP_YMIN, tlo, delta);
            out[3 + k * 3 + 2] = DashRingChart.zeroBasedTop(
                    DashRingChart.windowMax(c.rGpuPcie[k], minTs));
        }
        return out;
    }
}