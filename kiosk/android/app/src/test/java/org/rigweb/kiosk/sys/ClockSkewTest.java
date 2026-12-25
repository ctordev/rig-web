package org.rigweb.kiosk.sys;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * JVM tests for {@link ClockSkew} (kiosk-perf 2026-12-24): the
 * rolling-window minimum age estimator (two-counter scheme: current +
 * previous window bucket, W = 600 s), its garbage filters, the clamp
 * and the window rotation. Ages are device epoch minus the rig stamp;
 * the reported skew is the window minimum minus the assumed smallest
 * phase gap (150 ms).
 */
public class ClockSkewTest {

    /** Window length used by ClockSkew (600 s in ms) — mirrored here. */
    private static final long W = 600_000L;

    /** Feeds an observation whose age is exactly {@code ageMs}. */
    private static void observeAge(ClockSkew cs, long deviceNowMs, double ageMs) {
        cs.observe(deviceNowMs, deviceNowMs / 1000.0 - ageMs / 1000.0);
    }

    @Test
    public void zeroUntilFirstSample() {
        ClockSkew cs = new ClockSkew();
        assertEquals(0.0, cs.skewSec(), 1e-9);
    }

    @Test
    public void basicEstimateSubtractsThePhaseGap() {
        ClockSkew cs = new ClockSkew();
        // age = 500 ms -> skew = (500 - 150) / 1000 = 0.35 s
        observeAge(cs, 1_000_000L, 500.0);
        assertEquals(0.35, cs.skewSec(), 1e-9);
    }

    @Test
    public void deviceFiveSecondsBehindRig() {
        ClockSkew cs = new ClockSkew();
        // device now = 1000.000 s; the rig stamps 5 s ahead -> age
        // = -5000 ms -> skew = (-5000 - 150) / 1000 = -5.15 s
        cs.observe(1_000_000L, 1005.0);
        assertEquals(-5.15, cs.skewSec(), 1e-9);
    }

    @Test
    public void synchronizedClocksEstimateNearZero() {
        ClockSkew cs = new ClockSkew();
        // age = +300 ms (transport + phase) -> est = (300 - 150)/1000
        cs.observe(1_000_000L, 999.7);
        assertEquals(0.15, cs.skewSec(), 1e-9);
    }

    @Test
    public void smallerAgeLowersTheMinimumImmediately() {
        ClockSkew cs = new ClockSkew();
        observeAge(cs, 1_000_000L, 700.0);   // skew 0.55
        assertEquals(0.55, cs.skewSec(), 1e-9);
        // a fresher sample (clock fix, poll change) drops the minimum
        // at once — downward adaptation is immediate
        observeAge(cs, 1_001_000L, 400.0);
        assertEquals(0.25, cs.skewSec(), 1e-9);
        // larger ages never lift the minimum within the window
        observeAge(cs, 1_002_000L, 650.0);
        assertEquals(0.25, cs.skewSec(), 1e-9);
    }

    @Test
    public void minimumKeepsTheFreshestSample() {
        ClockSkew cs = new ClockSkew();
        cs.observe(1_000_000L, 1004.5);   // age = -4500 ms
        cs.observe(1_001_000L, 1006.0);   // age = -5000 ms -> new minimum
        assertEquals(-5.15, cs.skewSec(), 1e-9);
        cs.observe(1_002_000L, 1006.2);   // age = -4200 ms -> ignored
        assertEquals(-5.15, cs.skewSec(), 1e-9);
    }

    @Test
    public void repeatedSameStampDoesNotMoveTheMinimum() {
        ClockSkew cs = new ClockSkew();
        observeAge(cs, 1_000_000L, 500.0);
        // the newest stamp stays while the device clock advances: the
        // age grows but the minimum (and the estimate) hold
        cs.observe(1_000_250L, 999.5);   // age = 750 ms
        assertEquals(0.35, cs.skewSec(), 1e-9);
        cs.observe(1_000_500L, 999.5);   // age = 1000 ms
        assertEquals(0.35, cs.skewSec(), 1e-9);
    }

    @Test
    public void minimumStaysBelowEveryAgeSeenInWindow() {
        ClockSkew cs = new ClockSkew();
        // monotonicity invariant inside one window: the reported minimum
        // never rises above any age observed in the current window
        double[] ages = { 700.0, 400.0, 650.0, 450.0, 550.0 };
        double seen = Double.MAX_VALUE;
        long t = 1_000_000L;
        for (double age : ages) {
            observeAge(cs, t, age);
            seen = Math.min(seen, age);
            assertEquals((seen - 150.0) / 1000.0, cs.skewSec(), 1e-9);
            t += 10_000L;
        }
    }

    @Test
    public void windowRotationRaisesTheMinimumWithData() {
        ClockSkew cs = new ClockSkew();
        long t0 = 1_000_000L;
        // first window (t0 .. t0+W): stable feed, age ~500 ms
        for (long t = t0; t < t0 + W; t += 30_000L) {
            observeAge(cs, t, 500.0);
        }
        assertEquals(0.35, cs.skewSec(), 1e-9);
        // the feed gets older (clock fix / network change): age 1500 ms
        for (long t = t0 + W; t <= t0 + 2 * W; t += 30_000L) {
            observeAge(cs, t, 1500.0);
        }
        // mid second window the previous bucket still holds 500 ms: the
        // two-counter scheme retains the old minimum until its bucket
        // expires at the NEXT rotation (worst-case span 2W)
        // after rotation (t0 + 2W) the minimum is the data-driven 1500,
        // not 500 + blind reseed steps: skew = (1500 - 150) / 1000
        assertEquals(1.35, cs.skewSec(), 1e-9);
    }

    @Test
    public void garbageStampsAreSkipped() {
        ClockSkew cs = new ClockSkew();
        cs.observe(1_000_000L, 0.0);      // no stamp: skipped
        cs.observe(4_000_000L, 1.0);      // age ~ +3999 s: garbage
        cs.observe(1_000_000L, 8200.0);   // age = -7200 s: garbage
        assertEquals(0.0, cs.skewSec(), 1e-9);
    }

    @Test
    public void clampOnExtremeSkew() {
        ClockSkew cs = new ClockSkew();
        cs.observe(1_000_000L, 1131.0);   // age = -131 s -> est -131.15
        assertEquals(-120.0, cs.skewSec(), 1e-9);
        // the other direction: age = +131 s -> est 130.85 -> clamped
        ClockSkew cs2 = new ClockSkew();
        cs2.observe(1_000_000L, 869.0);
        assertEquals(120.0, cs2.skewSec(), 1e-9);
    }
}
