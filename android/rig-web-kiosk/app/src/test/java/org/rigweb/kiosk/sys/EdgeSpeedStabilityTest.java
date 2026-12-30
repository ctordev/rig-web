package org.rigweb.kiosk.sys;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Edge-speed stability regression test (kiosk-perf 0.6.18). The crawl
 * architecture after the 0.6.16/0.6.17 wave measurements: a CONSTANT
 * poll-aware offset (clock skew + fixed delay) so the target advances
 * at exactly 1x wall speed, a proportional catch-up for offset
 * transients, and the one-way snap guards. This test replicates that
 * loop and asserts the crawl speed: exactly 1x between skew steps and
 * bounded, short transients after them. The rejected predecessors —
 * age EMA + slew + bang-bang (0.75x/1x/2x plateaus, 0.6.16 probe) and
 * the slowed EMA (0.75-1.26 waves, 0.6.17 probe) — both fail these
 * bands; the measurements are on file in the kiosk-perf iterations.
 */
public class EdgeSpeedStabilityTest {

    private static final double DT_SEC = 0.1;        // 10 Hz ticker
    private static final double LAG_CATCHUP_SEC = 0.25;

    /** One crawl step mirroring the view stepViewEdge crawl branch
     *  (constant offset + proportional catch-up, kiosk-perf 0.6.18). */
    private static double crawl(double edge, double target) {
        double lag = target - edge;
        double mult = 1.0
                + Math.min(Math.max(lag, 0.0) / LAG_CATCHUP_SEC, 1.0);
        double dt = Math.min(DT_SEC * mult, 0.5);
        return edge < target ? Math.min(edge + dt, target) : edge;
    }

    @Test
    public void constantOffsetHoldsSpeedAtExactlyOne() {
        double skew = 0;
        double delay = 0.5;
        double t = 0;
        // first sync snaps the edge onto the target
        double edge = t - (skew + delay);
        for (int i = 1; i <= 1500; i++) {          // 150 s
            t += DT_SEC;
            double prev = edge;
            edge = crawl(edge, t - (skew + delay));
            double speed = (edge - prev) / DT_SEC;
            assertTrue("crawl speed drifted off 1x: " + speed,
                    Math.abs(speed - 1.0) < 0.005);
        }
    }

    @Test
    public void skewStepsShiftPositionNotSpeed() {
        double skew = 0;
        double delay = 0.5;
        double t = 0;
        double edge = t - (skew + delay);
        int sinceStep = 999;
        for (int i = 1; i <= 1200; i++) {          // 120 s
            t += DT_SEC;
            if (i == 500) {
                skew += 0.05;                      // ClockSkew step up
                sinceStep = 0;
            }
            if (i == 800) {
                skew -= 0.05;                      // step back down
                sinceStep = 0;
            }
            sinceStep++;
            double prev = edge;
            edge = crawl(edge, t - (skew + delay));
            double speed = (edge - prev) / DT_SEC;
            // A skew step shifts the target by the step size; the
            // proportional catch-up absorbs it within ONE tick (the
            // worst lag is step + one tick of advance = 0.15 s, so the
            // worst transient is 1 + 0.15/0.25 = 1.6x for a single
            // 100 ms tick — a sub-pixel bump, not a wave). A step up
            // slows that tick to 0.5x; a step down bumps it to 1.5x.
            assertTrue("speed left the transient band: " + speed,
                    speed > 0.0 && speed < 1.7);
            if (sinceStep > 3) {
                assertTrue("never settled back to 1x: " + speed,
                        Math.abs(speed - 1.0) < 0.005);
            }
        }
    }
}
