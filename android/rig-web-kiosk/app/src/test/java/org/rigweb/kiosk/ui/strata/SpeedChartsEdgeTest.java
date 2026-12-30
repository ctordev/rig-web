package org.rigweb.kiosk.ui.strata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.rigweb.kiosk.net.HistoryPoint;

/**
 * C2 pins (charts unification 2026-12-30): the viewport edge rides the
 * DATA frontier — the newest ring ts minus the constant poll-aware delay —
 * instead of the device wall clock, so every device draws the same window
 * for the same ring and a skewed device clock cannot shift it (the
 * ClockSkew correction is gone; the wall clock remains only as the
 * elapsed-time source of the crawl).
 *
 * <p>Two layers are pinned: the static decision ({@link SpeedCharts#stepEdge}
 * and {@link SpeedCharts#viewDelaySec} — snap/re-anchor thresholds, the
 * capped catch-up crawl, the delay formula) and the instance state machine
 * through the explicit-delay seam (first-sync snap, frontier jump snap,
 * backward re-anchor, no-data hold, backward-clock hold). The headline
 * pin is the clock-offset invariance: the SAME frontier series stepped on
 * two differently-skewed devices (different absolute clock bases, identical
 * elapsed deltas) yields BYTE-IDENTICAL edge sequences — the property the
 * C2 rewrite exists for.</p>
 */
public class SpeedChartsEdgeTest {

    private static final double EPS = 1e-9;
    /** The snap threshold (SpeedCharts.SNAP_AHEAD_SEC, private — pinned
     *  here by construction: a gap strictly above this snaps). */
    private static final double SNAP = 5.0;
    /** The crawl lag unit (SpeedCharts.LAG_CATCHUP_SEC, private). */
    private static final double LAG = 0.25;

    // -------------------------------------------------------- point fixture

    /** A history point carrying only the ts the edge reads. */
    private static HistoryPoint pt(double ts) {
        return new HistoryPoint(ts,
                Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                new float[0],
                new double[0], new double[0], new double[0],
                new int[0],
                new double[0], new double[0],
                new double[0], new double[0],
                new double[0], new double[0],
                Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                Double.NaN,
                true, Double.NaN,
                0, 0, 0, 0,
                new int[0],
                true, true,
                Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN);
    }

    private static SpeedCharts charts() {
        return new SpeedCharts(null, null, null, null, null, null);
    }

    // ---------------------------------------------------- delay formula pin

    /** The constant poll-aware delay (kiosk-perf 0.6.18): poll/2 + 0.25 s
     *  clamped to [0.4, 1.0] — the target advances at exactly 1x the
     *  frontier speed inside the clamp band. */
    @Test
    public void viewDelayIsTheClampedPollFormula() {
        assertEquals(0.4, SpeedCharts.viewDelaySec(0.0), EPS);
        assertEquals(0.4, SpeedCharts.viewDelaySec(0.2), EPS);   // floor
        assertEquals(0.4, SpeedCharts.viewDelaySec(0.3), EPS);   // 0.4 edge
        assertEquals(0.75, SpeedCharts.viewDelaySec(1.0), EPS);  // 1 s poll
        assertEquals(1.0, SpeedCharts.viewDelaySec(2.0), EPS);   // 2 s eco
        assertEquals(1.0, SpeedCharts.viewDelaySec(3.0), EPS);   // ceiling
        assertEquals(1.0, SpeedCharts.viewDelaySec(200.0), EPS);
    }

    // ------------------------------------------------- static step decision

    /** First sync: an unsynced edge (0) takes the target as-is. */
    @Test
    public void firstStepSnapsToTheTarget() {
        assertEquals(42.0, SpeedCharts.stepEdge(0.0, 42.0, 0.2), EPS);
        assertEquals(0.0, SpeedCharts.stepEdge(0.0, 0.0, 0.2), EPS);
    }

    /** A gap strictly above SNAP_AHEAD snaps (both directions): a frozen
     *  screen catching up, or a frontier that jumped. */
    @Test
    public void gapAboveSnapThresholdSnaps() {
        assertEquals(105.5, SpeedCharts.stepEdge(100.0, 105.5, 0.2), EPS);
        assertEquals(94.0, SpeedCharts.stepEdge(100.0, 94.0, 0.2), EPS);
        // exactly at the threshold: NOT above it — the crawl branch takes
        // over (lag 5 -> mult 2 -> dt 0.4, capped)
        assertEquals(100.4, SpeedCharts.stepEdge(100.0, 105.0, 0.2), EPS);
        // exactly at the backward threshold: hold (edge past target)
        assertEquals(100.0, SpeedCharts.stepEdge(100.0, 95.0, 0.2), EPS);
    }

    /** The catch-up crawl: the multiplier scales with the lag (1x at zero,
     *  2x at LAG_CATCHUP_SEC, capped) and the step never exceeds 0.5 s —
     *  nor the target itself (one tick never overshoots the frontier). */
    @Test
    public void crawlCatchesUpCapped() {
        // lag bigger than one tick's travel: mult 1 + 0.5/0.25 capped at
        // 2 -> dt 0.2 (< the 0.5 cap), the edge lands short of the target
        assertEquals(100.2, SpeedCharts.stepEdge(100.0, 100.5, 0.1), EPS);
        // small lag, proportional mult: 1 + 0.2/0.25 = 1.8 -> dt 0.18
        assertEquals(100.18, SpeedCharts.stepEdge(100.0, 100.2, 0.1), EPS);
        // big lag: mult capped at 2 -> dt capped at 0.5 regardless
        assertEquals(100.5, SpeedCharts.stepEdge(100.0, 101.0, 10.0), EPS);
        // a lag smaller than one tick's travel: the edge lands exactly on
        // the target, never past it
        assertEquals(100.1, SpeedCharts.stepEdge(100.0, 100.1, 0.2), EPS);
        // zero lag: dt = 0 -> the edge never runs past target
        assertEquals(100.0, SpeedCharts.stepEdge(100.0, 100.0, 5.0), EPS);
    }

    /** The edge never runs backwards on its own and never past the target:
     *  at or beyond the target (within the snap band) it holds. */
    @Test
    public void holdsAtOrPastTheTarget() {
        assertEquals(100.0, SpeedCharts.stepEdge(100.0, 100.0, 0.2), EPS);
        assertEquals(100.0, SpeedCharts.stepEdge(100.0, 99.9, 0.2), EPS);
        // a zero elapsed step moves nothing even with a lag
        assertEquals(100.0, SpeedCharts.stepEdge(100.0, 103.0, 0.0), EPS);
    }

    // --------------------------------------------- instance: snap & holds

    /** First sync snaps the unsynced edge straight onto the target; a
     *  frontier jump beyond the snap threshold snaps again; a frontier
     *  fall beyond it re-anchors (the backwards frontier case). */
    @Test
    public void instanceSnapsAndReanchors() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {pt(1000.0)});
        c.stepViewEdge(5000L, 0.6);
        assertEquals(999.4, c.viewEdge(), EPS);   // first sync: snap

        c.replaceRing(new HistoryPoint[] {pt(1010.0)});
        c.stepViewEdge(5200L, 0.6);
        assertEquals(1009.4, c.viewEdge(), EPS);  // +10 s jump: snap

        c.replaceRing(new HistoryPoint[] {pt(1000.0)});
        c.stepViewEdge(5400L, 0.6);
        assertEquals(999.4, c.viewEdge(), EPS);   // -10 s fall: re-anchor
    }

    /** Without data the edge holds: before the first point it stays
     *  unsynced (0), and clearing the ring freezes it at its last value
     *  (the frontier went NaN — there is nothing to crawl toward). */
    @Test
    public void noDataHoldsTheEdge() {
        SpeedCharts c = charts();
        c.stepViewEdge(5000L, 0.6);
        assertEquals(0.0, c.viewEdge(), EPS);     // unsynced: hold

        c.replaceRing(new HistoryPoint[] {pt(1000.0)});
        c.stepViewEdge(5200L, 0.6);
        assertEquals(999.4, c.viewEdge(), EPS);

        c.replaceRing(new HistoryPoint[0]);
        c.stepViewEdge(9000L, 0.6);
        assertEquals(999.4, c.viewEdge(), EPS);   // cleared: frozen
    }

    /** A device clock step backwards holds the edge for the tick (the
     *  elapsed time clamps to 0) and re-syncs the stamp — the next
     *  forward tick crawls normally again. */
    @Test
    public void backwardClockStepHoldsForOneTick() {
        SpeedCharts c = charts();
        c.replaceRing(new HistoryPoint[] {pt(1000.0)});
        c.stepViewEdge(5000L, 0.6);
        assertEquals(999.4, c.viewEdge(), EPS);

        // frontier advances (target moves ahead) AND the clock steps back:
        // without the clamp the edge would jump; it must hold
        c.replaceRing(new HistoryPoint[] {pt(1001.0)});
        c.stepViewEdge(2000L, 0.6);
        assertEquals(999.4, c.viewEdge(), EPS);

        // the stamp re-synced at 2000: a normal 200 ms tick crawls on
        c.stepViewEdge(2200L, 0.6);
        assertTrue("crawl resumed after the backward step",
                c.viewEdge() > 999.4);
    }

    // --------------------------------------- clock-offset invariance (C2)

    /**
     * The headline C2 pin: two devices whose wall clocks differ by a
     * constant offset (here +37 s and -12 s against a third reference)
     * draw the same frontier series — the same replaceRing payloads at
     * the same moments, ticking at the same rate — and must produce
     * identical edge sequences. The offset cancels because the crawl reads
     * only ELAPSED time (nowMs deltas) and the target reads only the
     * frontier; any reintroduced wall-clock dependency breaks this.
     */
    @Test
    public void clockOffsetInvariance() {
        final int steps = 30;
        final long delta = 200L;          // 5 Hz tick, identical on all
        final double delay = 0.6;
        long[] bases = {1_000_000L,                 // reference device
                1_000_000L + 37_000L,               // +37 s skew
                1_000_000L - 12_000L};              // -12 s skew
        SpeedCharts[] devs = new SpeedCharts[bases.length];
        double[][] edges = new double[bases.length][steps];
        for (int d = 0; d < devs.length; d++) {
            devs[d] = charts();
        }

        for (int i = 0; i < steps; i++) {
            // the frontier advances 1 s per tick on every device alike
            HistoryPoint[] ring = new HistoryPoint[i + 1];
            for (int j = 0; j <= i; j++) {
                ring[j] = pt(1000.0 + j);
            }
            for (int d = 0; d < devs.length; d++) {
                devs[d].replaceRing(ring);
                devs[d].stepViewEdge(bases[d] + i * delta, delay);
                edges[d][i] = devs[d].viewEdge();
            }
        }

        // identical frontier + identical elapsed deltas -> identical edges
        for (int i = 0; i < steps; i++) {
            assertEquals("step " + i + ": device 1 matches the reference",
                    edges[0][i], edges[1][i], 0.0);
            assertEquals("step " + i + ": device 2 matches the reference",
                    edges[0][i], edges[2][i], 0.0);
        }
        // the sequences are non-trivial: the edge synced, crawled and
        // stayed near the target (frontier - delay), never unsynced
        double frontier = 1000.0 + steps - 1;
        for (int i = 0; i < steps; i++) {
            assertTrue("edge synced by step " + i, edges[0][i] != 0.0);
        }
        double last = edges[0][steps - 1];
        assertTrue("edge tracks the frontier",
                Math.abs(last - (frontier - delay)) <= SNAP + 0.5);
    }

    /** The crawl multiplier reacts to the lag continuously (the 0.6.17
     *  proportional catch-up): a bigger lag on the same elapsed step moves
     *  the edge further — the static decision reads nothing but its
     *  arguments (no hidden clock, no hidden state). */
    @Test
    public void crawlSpeedScalesWithTheLag() {
        // both lags exceed one tick's travel, so neither result clamps
        // at the target and the multiplier difference shows through
        double small = SpeedCharts.stepEdge(100.0, 100.2, 0.1);
        double big = SpeedCharts.stepEdge(100.0, 100.4, 0.1);
        assertTrue("bigger lag -> bigger step", big > small);
        assertEquals(100.0 + 0.1 * (1.0 + 0.2 / LAG), small, EPS);
        // repeat calls with identical arguments are identical (stateless)
        assertEquals(small, SpeedCharts.stepEdge(100.0, 100.2, 0.1), EPS);
    }
}
