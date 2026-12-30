package org.rigweb.kiosk.ui.strata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * C3 pins (charts unification 2026-12-30): the displayed y max carries
 * hysteresis — it RISES to the visible-window auto-fit immediately (a
 * spike is visible at once) and FALLS only by the decay rate
 * {@code dt * (0.35 * displayed + step)}, so a falling axis settles in a
 * few seconds instead of jumping per spike (the web Chart component
 * carries the identical constants).
 *
 * <p>{@link SpeedCharts#hysteresisYMax} is static and side-effect free,
 * so the formula is pinned off-device exactly as the ticker drives it:
 * the dt passed by rebuild() is the elapsed time since the previous
 * adjust of that chart (0 on the first adjust — the first fit takes the
 * target as-is).</p>
 */
public class SpeedChartsYScaleTest {

    private static final double EPS = 1e-9;

    /** Uninitialized (0 or negative) displayed max: the first fit takes
     *  the target as-is, whatever the step or dt. */
    @Test
    public void firstFitTakesTheTarget() {
        assertEquals(5.0,
                SpeedCharts.hysteresisYMax(0.0, 5.0, 1.0, 0.2), EPS);
        assertEquals(3.0,
                SpeedCharts.hysteresisYMax(-1.0, 3.0, 1.0, 0.0), EPS);
        // dt is irrelevant on the first fit
        assertEquals(7.0,
                SpeedCharts.hysteresisYMax(0.0, 7.0, 2.0, 99.0), EPS);
    }

    /** The rise is immediate: target >= displayed takes the target at once
     *  (a spike is visible in the very first frame after it enters the
     *  window — no decay delay on the way up). */
    @Test
    public void riseIsImmediate() {
        assertEquals(25.0,
                SpeedCharts.hysteresisYMax(10.0, 25.0, 5.0, 0.2), EPS);
        // equal stays equal (the rise branch, same value)
        assertEquals(10.0,
                SpeedCharts.hysteresisYMax(10.0, 10.0, 1.0, 0.2), EPS);
        // dt cannot slow a rise down
        assertEquals(25.0,
                SpeedCharts.hysteresisYMax(10.0, 25.0, 5.0, 99.0), EPS);
    }

    /** The fall decays by {@code dt * (0.35 * displayed + step)} — the
     *  documented rate: displayed 10, target 2, step 1, dt 1 s gives
     *  10 - (3.5 + 1) = 5.5, never the raw target jump. */
    @Test
    public void fallDecaysAtTheDocumentedRate() {
        assertEquals(5.5,
                SpeedCharts.hysteresisYMax(10.0, 2.0, 1.0, 1.0), EPS);
        // a shorter tick decays less (proportional to dt):
        // 10 - 0.25 * (3.5 + 1) = 8.875
        assertEquals(8.875,
                SpeedCharts.hysteresisYMax(10.0, 2.0, 1.0, 0.25), EPS);
        // zero dt holds the displayed value exactly
        assertEquals(10.0,
                SpeedCharts.hysteresisYMax(10.0, 2.0, 1.0, 0.0), EPS);
    }

    /** The decay never overshoots below the target: however long the tick,
     *  the result floors at the target. */
    @Test
    public void fallNeverOvershootsBelowTheTarget() {
        assertEquals(2.0,
                SpeedCharts.hysteresisYMax(10.0, 2.0, 1.0, 100.0), EPS);
        // sweep: every dt in [0, 50] stays within [target, displayed]
        for (int ms = 0; ms <= 50_000; ms += 137) {
            double dt = ms / 1000.0;
            double y = SpeedCharts.hysteresisYMax(10.0, 2.0, 1.0, dt);
            assertTrue("decay floor at dt=" + dt, y >= 2.0 - EPS);
            assertTrue("decay never rises on a fall", y <= 10.0 + EPS);
        }
    }

    /** The step term is the decay FLOOR contributor: with a large step the
     *  decay is faster (the axis never lingers far above a coarse axis). */
    @Test
    public void stepTermSetsTheDecayFloorRate() {
        // dt 1 s: step 1 -> 10 - 4.5 = 5.5; step 5 -> 10 - 8.5 = 1.5 ->
        // floored at the target 1.0? no: max(1.0, 1.5) = 1.5
        assertEquals(5.5,
                SpeedCharts.hysteresisYMax(10.0, 1.0, 1.0, 1.0), EPS);
        assertEquals(1.5,
                SpeedCharts.hysteresisYMax(10.0, 1.0, 5.0, 1.0), EPS);
    }

    /** The spike-then-settle cycle the hysteresis exists for: a spike
     *  lifts the axis at once, the fall afterwards decays over several
     *  ticks and never undershoots the steady target. */
    @Test
    public void spikeThenSettle() {
        double y = 2.0;                    // steady state
        // spike: the visible-window fit jumps to 20 — immediate rise
        y = SpeedCharts.hysteresisYMax(y, 20.0, 5.0, 0.2);
        assertEquals(20.0, y, EPS);
        // the spike leaves the window: the target is back to 2, the axis
        // decays 20 -> max(2, 20 - 0.2*(7 + 5)) = 17.6 per 0.2 s tick
        y = SpeedCharts.hysteresisYMax(y, 2.0, 5.0, 0.2);
        assertEquals(17.6, y, EPS);
        // ... and keeps decaying, never below the target
        double prev = y;
        for (int i = 0; i < 50; i++) {
            y = SpeedCharts.hysteresisYMax(y, 2.0, 5.0, 0.2);
            assertTrue("monotone decay", y <= prev + EPS);
            assertTrue("never below the target", y >= 2.0 - EPS);
            prev = y;
        }
        assertEquals("settled at the target", 2.0, y, EPS);
    }
}
