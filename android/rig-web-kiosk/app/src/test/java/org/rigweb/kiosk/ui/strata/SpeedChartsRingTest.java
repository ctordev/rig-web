package org.rigweb.kiosk.ui.strata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.rigweb.kiosk.net.HistoryPoint;

/**
 * C1 pins (charts unification 2026-12-30): the chart ring is the SERVER
 * ring — {@link SpeedCharts#replaceRing(HistoryPoint[])} swaps every
 * series atomically on each 1 s refresh instead of accumulating live
 * polls. The tests below pin the swap contract off-device (pure JVM, no
 * android.* in the tested logic): null is a no-op (a failed refresh keeps
 * the last good ring), an empty payload clears it (the server ring really
 * is empty), the SP_CAP guard keeps the NEWEST points (an old server
 * ignoring window_s answers the full ring), the value mapping follows the
 * seed rules (measured = engine up AND monitor present; missing rates on
 * a measured point are zero, anywhere else a gap), the means break with
 * their raw series, the active series passes work.active through and the
 * data version bumps exactly once per refresh (the eco frame-skip reads
 * it).
 *
 * <p>Construction pattern as SpeedPanelGridTest: the draw-path references
 * stay null — replaceRing and the test seams touch neither canvas nor
 * paints, only the preallocated series arrays.</p>
 */
public class SpeedChartsRingTest {

    private static final double EPS = 1e-9;
    /** The ring capacity (SpeedCharts.SP_CAP, private — pinned here by
     *  construction: a full replace lands exactly this many points). */
    private static final int CAP = 720;

    // -------------------------------------------------------- point fixture

    /** A history point with the ring-relevant knobs set, everything else
     *  NaN/empty (the ring never reads the rest). */
    private static HistoryPoint hp(double ts, boolean engineUp,
                                   boolean hasMonitor,
                                   double ansTokS, double prefillTokS,
                                   double answerMean30s, double pcieMean30s,
                                   double activeNow,
                                   double[] gpuPcie, int[] gpuIdx,
                                   int[] engineDevs) {
        return new HistoryPoint(ts,
                Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                new float[0],
                new double[0], new double[0],
                gpuPcie == null ? new double[0] : gpuPcie,
                gpuIdx == null ? new int[0] : gpuIdx,
                new double[0], new double[0],
                new double[0], new double[0],
                new double[0], new double[0],
                ansTokS, prefillTokS, answerMean30s, pcieMean30s,
                activeNow,
                true, Double.NaN,
                0, 0, 0, 0,
                engineDevs == null ? new int[0] : engineDevs,
                engineUp, hasMonitor,
                Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN);
    }

    /** A measured point with plausible rates and means. */
    private static HistoryPoint measured(double ts, double active) {
        return hp(ts, true, true, 42.0, 1800.0, 40.0, 150.0, active,
                new double[] {150.0}, new int[] {0}, new int[] {0});
    }

    private static SpeedCharts charts() {
        return new SpeedCharts(null, null, null, null, null, null);
    }

    // ------------------------------------------------- null / empty contract

    /** A null payload is a FAILED refresh in disguise: the listener never
     *  delivers failures as points, but the method must still keep the
     *  last good ring untouched (size, frontier and data version alike). */
    @Test
    public void nullRefreshKeepsTheLastGoodRing() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {
                measured(100.0, 1.0), measured(101.0, 2.0)});
        int n = c.ringN();
        double lastTs = c.ringLastTs();
        int version = c.dataVersion();

        c.replaceRing(null);

        assertEquals(n, c.ringN());
        assertEquals(lastTs, c.ringLastTs(), EPS);
        assertEquals(version, c.dataVersion());
    }

    /** An empty payload clears the ring: the server ring really is empty
     *  (fresh rig, wiped journal), so the frontier goes NaN and the edge
     *  holds (the step tests pin the hold). */
    @Test
    public void emptyRefreshClearsTheRing() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {measured(100.0, 1.0)});
        assertEquals(1, c.ringN());

        c.replaceRing(new HistoryPoint[0]);

        assertEquals(0, c.ringN());
        assertTrue("frontier is NaN after a clear",
                Double.isNaN(c.ringLastTs()));
    }

    // ------------------------------------------------------- atomic swap

    /** Every refresh swaps ALL series: no point of the previous ring may
     *  survive into the next one (the old client-side accumulation could
     *  mix two refreshes; the atomic swap must not). */
    @Test
    public void refreshSwapsAllSeriesAtomically() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {
                measured(100.0, 1.0), measured(101.0, 2.0),
                measured(102.0, 3.0)});

        // a different ring: fewer points, different values everywhere
        c.replaceRing(new HistoryPoint[] {
                measured(200.0, 7.0), measured(201.0, 8.0)});

        assertEquals(2, c.ringN());
        assertEquals(200.0, c.spTs[0], EPS);
        assertEquals(201.0, c.spTs[1], EPS);
        assertEquals(201.0, c.ringLastTs(), EPS);
        for (int i = 0; i < 2; i++) {
            assertEquals(42.0, c.spAns[i], EPS);
            assertEquals(1800.0, c.spPre[i], EPS);
            assertEquals(40.0, c.spMean[i], EPS);
            assertEquals(150.0, c.spPcie[i], EPS);
            assertEquals(150.0, c.spPcieMean[i], EPS);
        }
        assertEquals(7.0, c.spAct[0], EPS);
        assertEquals(8.0, c.spAct[1], EPS);
    }

    /** The ts ordering contract: the server slices the ring oldest-first,
     *  the ring keeps that order and the frontier is the newest stamp. */
    @Test
    public void ascendingPayloadKeepsTsOrder() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {
                measured(100.0, 1.0), measured(101.5, 2.0),
                measured(103.0, 3.0), measured(104.2, 0.0)});

        assertEquals(4, c.ringN());
        for (int i = 1; i < 4; i++) {
            assertTrue("ts ascending", c.spTs[i] > c.spTs[i - 1]);
        }
        assertEquals(104.2, c.ringLastTs(), EPS);
    }

    // ---------------------------------------------------------- CAP guard

    /** A payload longer than SP_CAP keeps its NEWEST points: an old server
     *  ignoring window_s answers the full ring, the ring must not overflow
     *  and must not keep stale head points. */
    @Test
    public void capGuardKeepsTheNewestPoints() {
        SpeedCharts c = charts();
        int total = CAP + 80;
        HistoryPoint[] payload = new HistoryPoint[total];
        for (int i = 0; i < total; i++) {
            payload[i] = measured(1000.0 + i, i);
        }

        c.replaceRing(payload);

        assertEquals(CAP, c.ringN());
        // the dropped head: the first 80 points are gone, the ring starts
        // at payload[80] and ends at the newest point
        assertEquals(1080.0, c.spTs[0], EPS);
        assertEquals(1000.0 + total - 1, c.spTs[CAP - 1], EPS);
        assertEquals(1000.0 + total - 1, c.ringLastTs(), EPS);
    }

    // ------------------------------------------------------ value mapping

    /** Zero-fill rule (derive.ts speedHist): a MEASURED point (engine up
     *  AND monitor present) with missing rates is a real idle tick — 0,
     *  never a gap. */
    @Test
    public void measuredPointZeroFillsMissingRates() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {
                hp(100.0, true, true,
                        Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                        Double.NaN, null, null, null)});

        assertEquals(0.0, c.spAns[0], EPS);
        assertEquals(0.0, c.spPre[0], EPS);
    }

    /** An UNMEASURED point is a gap everywhere: no engine confirmation or
     *  no monitor means nothing was measured — the rates stay NaN (never
     *  zero), the PCIe sum stays NaN and both means break with them, even
     *  when the payload carries values for the fields. */
    @Test
    public void unmeasuredPointIsAGapEverywhere() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {
                // engine down, monitor present, rates present
                hp(100.0, false, true,
                        42.0, 1800.0, 40.0, 150.0,
                        1.0, new double[] {150.0}, new int[] {0},
                        new int[] {0}),
                // engine up, monitor absent
                hp(101.0, true, false,
                        42.0, 1800.0, 40.0, 150.0,
                        1.0, new double[] {150.0}, new int[] {0},
                        new int[] {0})});

        for (int i = 0; i < 2; i++) {
            assertTrue("answer gaps", Double.isNaN(c.spAns[i]));
            assertTrue("prefill gaps", Double.isNaN(c.spPre[i]));
            assertTrue("pcie gaps", Double.isNaN(c.spPcie[i]));
            assertTrue("answer mean breaks with the raw series",
                    Double.isNaN(c.spMean[i]));
            assertTrue("pcie mean breaks with the raw series",
                    Double.isNaN(c.spPcieMean[i]));
        }
    }

    /** The active series reads the ring's work.active now (C1): the value
     *  passes through untouched, including the gap (NaN) when the point
     *  carries none. */
    @Test
    public void activeSeriesPassesWorkActiveThrough() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {
                measured(100.0, 3.0),
                measured(101.0, 0.0),
                measured(102.0, Double.NaN)});

        assertEquals(3.0, c.spAct[0], EPS);
        assertEquals(0.0, c.spAct[1], EPS);
        assertTrue("absent work.active is a gap, never a zero",
                Double.isNaN(c.spAct[2]));
    }

    /** The mean lines break with their raw series: a measured point whose
     *  rates are missing zero-fills the raw series but the mean stays the
     *  payload's (a gap there is a gap on the wire, not invented); an
     *  unmeasured point gaps the mean even when the payload carries one.
     *  (The unmeasured half is pinned by unmeasuredPointIsAGapEverywhere;
     *  here the zero-fill interplay.) */
    @Test
    public void meansFollowTheRawSeriesOnZeroFill() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {
                // measured, rates missing (zero-fill), means absent
                hp(100.0, true, true,
                        Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                        Double.NaN, null, null, null),
                // measured, rates missing (zero-fill), means present,
                // pcie series present so the raw pcie is finite and the
                // mean passes through with it
                hp(101.0, true, true,
                        Double.NaN, Double.NaN, 40.0, 150.0,
                        Double.NaN, new double[] {150.0}, new int[] {0},
                        new int[] {0})});

        assertEquals(0.0, c.spAns[0], EPS);
        assertTrue(Double.isNaN(c.spMean[0]));
        assertEquals(0.0, c.spAns[1], EPS);
        assertEquals(40.0, c.spMean[1], EPS);
        assertEquals(150.0, c.spPcieMean[1], EPS);
    }

    // ------------------------------------------------------- PCIe sum path

    /** The ring refresh sums PCIe over the engine device set exactly like
     *  the seed does (historyPcieSum shared): the set resolves by HOST idx
     *  through gpuIdx, an empty set falls back to every GPU, NaN entries
     *  never count as zero traffic. */
    @Test
    public void pcieSumFollowsTheEngineDeviceSet() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {
                // engine set {0}: only idx 0 counts (150), idx 1 ignored
                hp(100.0, true, true, 1.0, 1.0, 1.0, 1.0, 0.0,
                        new double[] {150.0, 999.0}, new int[] {0, 1},
                        new int[] {0}),
                // engine set {1}: resolved by idx, not by position
                hp(101.0, true, true, 1.0, 1.0, 1.0, 1.0, 0.0,
                        new double[] {150.0, 999.0}, new int[] {0, 1},
                        new int[] {1}),
                // empty set: fallback sums every non-NaN entry
                hp(102.0, true, true, 1.0, 1.0, 1.0, 1.0, 0.0,
                        new double[] {Double.NaN, 25.0}, new int[] {0, 1},
                        new int[0]),
                // every entry NaN: a gap, never 0
                hp(103.0, true, true, 1.0, 1.0, 1.0, 1.0, 0.0,
                        new double[] {Double.NaN, Double.NaN},
                        new int[] {0, 1}, new int[0])});

        assertEquals(150.0, c.spPcie[0], EPS);
        assertEquals(999.0, c.spPcie[1], EPS);
        assertEquals(25.0, c.spPcie[2], EPS);
        assertTrue("all-gap pcie is a gap", Double.isNaN(c.spPcie[3]));
    }

    // ------------------------------------------------------- eco contract

    /** The eco frame-skip compares dataVersion against the last drawn
     *  frame: exactly one bump per successful refresh (and none for a
     *  no-op) — a bump per poll would defeat the frame skip the C1
     *  cadence change is meant to preserve. */
    @Test
    public void dataVersionBumpsOncePerRefresh() {
        SpeedCharts c = charts();
        int v0 = c.dataVersion();
        c.replaceRing(new HistoryPoint[] {measured(100.0, 1.0)});
        assertEquals(v0 + 1, c.dataVersion());
        c.replaceRing(new HistoryPoint[] {measured(101.0, 2.0)});
        assertEquals(v0 + 2, c.dataVersion());
        c.replaceRing(null);
        assertEquals(v0 + 2, c.dataVersion());
        c.replaceRing(new HistoryPoint[0]);
        assertEquals(v0 + 3, c.dataVersion());
    }
}
