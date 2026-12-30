package org.rigweb.android.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * JVM tests of the chart math and the ring storage (§13.4, §12.2,
 * §17.13 step 5): ring wrap/eviction/revision, the causal moving
 * average, bucket decimation, run splitting (gaps, NaN nulls, backwards
 * time), the viewport edge rules, the y scale, the heat ramp, the time
 * tick ladder and the relative-time labels.
 */
public class ChartEngineTest {

    private static final double EPS = 1e-9;

    // ---- ring storage ---------------------------------------------------------

    @Test
    public void ringWrapsAndEvictsOldest() {
        ChartEngine engine = new ChartEngine(4);
        int series = engine.addSeries(0xFF4FC3F7, "gw-a", false, 0.0, 0);
        for (double ts = 10; ts < 16; ts++) {
            engine.addPoint(series, ts, ts);
        }
        ChartEngine.RingSeries ring = engine.series(series).ring;
        assertEquals(4, ring.size());
        assertEquals(12.0, ring.tsAt(0), EPS); // 10, 11 evicted
        assertEquals(15.0, ring.tsAt(3), EPS);
        assertEquals(12.0, ring.valAt(0), EPS);
        assertEquals(15.0, ring.latestTs(), EPS);
        assertEquals(15.0, ring.latestValue(), EPS);
        assertEquals(6L, ring.revision());
        assertEquals(15.0, engine.frontierSec(), EPS);
    }

    @Test
    public void ringClearAndRevision() {
        ChartEngine engine = new ChartEngine();
        int series = engine.addSeries(0xFF4FC3F7, "s", false, 0.0, 0);
        engine.addPoint(series, 1.0, 2.0);
        engine.addPoint(series, 2.0, 3.0);
        long revBefore = engine.revision();
        engine.clearAll();
        ChartEngine.RingSeries ring = engine.series(series).ring;
        assertEquals(0, ring.size());
        assertEquals(0.0, ring.latestTs(), EPS);
        assertTrue(Double.isNaN(ring.latestValue()));
        assertTrue(engine.revision() > revBefore);
        assertEquals(0.0, engine.frontierSec(), EPS);
        assertEquals(3600, engine.capacity());
    }

    @Test
    public void ringKeepsNaNAsExplicitNull() {
        ChartEngine engine = new ChartEngine(8);
        int series = engine.addSeries(0xFF4FC3F7, "s", false, 0.0, 0);
        engine.addPoint(series, 1.0, Double.NaN);
        assertTrue(Double.isNaN(engine.series(series).ring.latestValue()));
        assertEquals(1, engine.series(series).ring.size());
    }

    @Test(expected = IllegalArgumentException.class)
    public void engineRejectsTinyCapacity() {
        new ChartEngine(1);
    }

    @Test(expected = IllegalArgumentException.class)
    public void engineRejectsNonPositiveWindow() {
        new ChartEngine().setWindowSeconds(0);
    }

    @Test
    public void windowSecondsDefaultAndSet() {
        ChartEngine engine = new ChartEngine();
        assertEquals(ChartEngine.DEFAULT_WINDOW_S, engine.windowSeconds(), EPS);
        engine.setWindowSeconds(60);
        assertEquals(60.0, engine.windowSeconds(), EPS);
    }

    // ---- §12.2 smoothing pipeline ----------------------------------------------

    @Test
    public void causalMovingAverage() {
        // Values 1..10 at ts 0..9, window 3 s: the mean of the finite
        // values with ts in (ts - w, ts] — causal, never ahead.
        int n = 10;
        double[] ts = new double[n];
        double[] val = new double[n];
        for (int i = 0; i < n; i++) {
            ts[i] = i;
            val[i] = i + 1;
        }
        double[] outTs = new double[n];
        double[] outVal = new double[n];
        int out = ChartEngine.smoothAndDecimate(ts, val, 0, n,
                3.0, 0.5, outTs, outVal); // 0.5 s buckets: one point each
        assertEquals(n, out);
        double[] expected = {1.0, 1.5, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0};
        for (int i = 0; i < n; i++) {
            assertEquals(ts[i], outTs[i], EPS);
            assertEquals(expected[i], outVal[i], 1e-9);
        }
    }

    @Test
    public void movingAverageSkipsNaN() {
        int n = 5;
        double[] ts = {0, 1, 2, 3, 4};
        double[] val = {1, Double.NaN, 3, 4, 5};
        double[] outTs = new double[n];
        double[] outVal = new double[n];
        int out = ChartEngine.smoothAndDecimate(ts, val, 0, n,
                10.0, 1.0, outTs, outVal);
        assertEquals(n, out);
        assertEquals(1.0, outVal[0], EPS);
        assertEquals(1.0, outVal[1], EPS); // NaN adds nothing to the window
        assertEquals(2.0, outVal[2], EPS); // (1 + 3) / 2
        assertEquals(8.0 / 3.0, outVal[3], 1e-9);
        assertEquals(13.0 / 4.0, outVal[4], 1e-9);
    }

    @Test
    public void bucketDecimationEmitsMeanTsAndMeanValue() {
        // Window 1 s over 1 s-spaced samples makes stage 1 the identity;
        // 2 s buckets then pair the points: mean ts + mean value.
        int n = 8;
        double[] ts = new double[n];
        double[] val = new double[n];
        for (int i = 0; i < n; i++) {
            ts[i] = i;
            val[i] = i + 1;
        }
        double[] outTs = new double[n];
        double[] outVal = new double[n];
        int out = ChartEngine.smoothAndDecimate(ts, val, 0, n,
                1.0, 2.0, outTs, outVal);
        assertEquals(4, out);
        assertEquals(0.5, outTs[0], EPS);
        assertEquals(1.5, outVal[0], EPS);
        assertEquals(2.5, outTs[1], EPS);
        assertEquals(3.5, outVal[1], EPS);
        assertEquals(6.5, outTs[3], EPS);
        assertEquals(7.5, outVal[3], EPS);
    }

    @Test
    public void emptyRunEmitsNothing() {
        double[] ts = {0, 1};
        double[] val = {1, 2};
        double[] outTs = new double[2];
        double[] outVal = new double[2];
        assertEquals(0, ChartEngine.smoothAndDecimate(ts, val, 1, 1,
                5.0, 1.0, outTs, outVal));
    }

    @Test
    public void decimationStepFromCanvasWidth() {
        assertEquals(1.0, ChartEngine.decimationStep(1024, 300), EPS); // floor 1 s
        assertEquals(12.0, ChartEngine.decimationStep(100, 600), EPS);
        assertEquals(1.0, ChartEngine.decimationStep(0, 300), EPS);
        assertEquals(1.0, ChartEngine.decimationStep(500, 0), EPS);
    }

    // ---- run splitting ------------------------------------------------------------

    @Test
    public void splitRunsOnGapAndNaNAndBackwards() {
        // Gap beyond BREAK_GAP_S splits.
        double[] ts = {0, 1, 2, 10, 11};
        double[] val = {1, 2, 3, 4, 5};
        int[] start = new int[5];
        int[] end = new int[5];
        int runs = ChartEngine.splitRuns(ts, val, 5, start, end);
        assertEquals(2, runs);
        assertEquals(0, start[0]);
        assertEquals(3, end[0]);
        assertEquals(3, start[1]);
        assertEquals(5, end[1]);

        // NaN is a null marker: it ends a run and is skipped.
        double[] ts2 = {0, 1, 2};
        double[] val2 = {1, Double.NaN, 3};
        runs = ChartEngine.splitRuns(ts2, val2, 3, start, end);
        assertEquals(2, runs);
        assertEquals(0, start[0]);
        assertEquals(1, end[0]);
        assertEquals(2, start[1]);
        assertEquals(3, end[1]);

        // A backwards ts step starts a new run.
        double[] ts3 = {0, 3, 2};
        double[] val3 = {1, 2, 3};
        runs = ChartEngine.splitRuns(ts3, val3, 3, start, end);
        assertEquals(2, runs);
        assertEquals(0, start[0]);
        assertEquals(2, end[0]);
        assertEquals(2, start[1]);
        assertEquals(3, end[1]);
    }

    // ---- viewport edge (§12.2) ------------------------------------------------------

    @Test
    public void edgeFirstFrameClampsToFrontier() {
        // now - 1.2 s = 8800 > frontier 8000: the edge never passes data.
        assertEquals(8000.0,
                ChartEngine.edgeMs(10000, 8000, 0, true), EPS);
    }

    @Test
    public void edgeAdvancesAtMostHalfASecond() {
        // The frontier stays within the re-anchor gap of the previous
        // edge, so the edge crawls: prev + MAX_EDGE_STEP_S, not the target.
        assertEquals(10500.0,
                ChartEngine.edgeMs(20000, 14000, 10000, false), EPS);
    }

    @Test
    public void edgeParksAtTheFrontier() {
        // No new data: the edge stays put (prev + step beyond the clamp).
        assertEquals(8800.0,
                ChartEngine.edgeMs(10000, 8800, 8800, false), EPS);
    }

    @Test
    public void edgeReAnchorsOnBackwardStep() {
        assertEquals(5000.0,
                ChartEngine.edgeMs(10000, 5000, 8800, false), EPS);
    }

    @Test
    public void edgeReAnchorsOnFrontierJump() {
        // The frontier jumped >= REANCHOR_GAP_S: the edge follows at once
        // instead of crawling (without the jump rule it would be 10500).
        assertEquals(55000.0,
                ChartEngine.edgeMs(60000, 55000, 10000, false), EPS);
    }

    // ---- y scale (§12.2) ----------------------------------------------------------------

    @Test
    public void yRangeMaxNiceCeilingAndHeadroom() {
        assertEquals(10.0, ChartEngine.yRangeMax(
                new double[]{5}, 1, 0, 0), EPS); // 5.5 -> nice 10
        assertEquals(200.0, ChartEngine.yRangeMax(
                new double[]{100}, 1, 0, 0), EPS); // 110 -> nice 200
        assertEquals(0.0, ChartEngine.yRangeMax(
                new double[0], 0, 0, 0), EPS);
    }

    @Test
    public void yRangeMaxSkipsNaNAndInfinity() {
        assertEquals(10.0, ChartEngine.yRangeMax(
                new double[]{Double.NaN, 5, Double.POSITIVE_INFINITY},
                3, 0, 0), EPS);
    }

    @Test
    public void yRangeFloorAndCeiling() {
        // The floor is a hard minimum ("not below X").
        assertEquals(10.0, ChartEngine.yRangeMax(
                new double[]{0.1}, 1, 10, 0), EPS);
        // A positive ceiling caps the result.
        assertEquals(100.0, ChartEngine.yRangeMax(
                new double[]{1000}, 1, 0, 100), EPS);
    }

    // ---- heat ramp (§12.2) ----------------------------------------------------------------

    @Test
    public void heatColorEndsAndGuards() {
        // Dark theme (the default): the standard ramp ends and guards.
        assertEquals(ChartEngine.HEAT_GREEN, ChartEngine.heatColor(0, 8));
        assertEquals(ChartEngine.HEAT_RED, ChartEngine.heatColor(8, 8));
        assertEquals(ChartEngine.HEAT_RED, ChartEngine.heatColor(16, 8));
        assertEquals(ChartEngine.HEAT_GREEN,
                ChartEngine.heatColor(Double.NaN, 8));
        assertEquals(ChartEngine.HEAT_GREEN, ChartEngine.heatColor(4, 0));
        assertEquals(ChartEngine.HEAT_GREEN, ChartEngine.heatColor(-2, 8));
        // The amber knee: exactly HEAT_AMBER_AT of the reference.
        assertEquals(ChartEngine.HEAT_AMBER,
                ChartEngine.heatColor(ChartEngine.HEAT_AMBER_AT * 8, 8));
        // The light theme swaps in the deeper stops of the same family;
        // the guards and the knee behave identically.
        assertEquals(ChartEngine.HEAT_GREEN_LIGHT,
                ChartEngine.heatColor(0, 8, true));
        assertEquals(ChartEngine.HEAT_RED_LIGHT,
                ChartEngine.heatColor(8, 8, true));
        assertEquals(ChartEngine.HEAT_RED_LIGHT,
                ChartEngine.heatColor(16, 8, true));
        assertEquals(ChartEngine.HEAT_GREEN_LIGHT,
                ChartEngine.heatColor(Double.NaN, 8, true));
        assertEquals(ChartEngine.HEAT_GREEN_LIGHT,
                ChartEngine.heatColor(4, 0, true));
        assertEquals(ChartEngine.HEAT_GREEN_LIGHT,
                ChartEngine.heatColor(-2, 8, true));
        assertEquals(ChartEngine.HEAT_AMBER_LIGHT,
                ChartEngine.heatColor(ChartEngine.HEAT_AMBER_AT * 8, 8, true));
    }

    @Test
    public void heatColorMidRampStaysBetweenTheEnds() {
        // Dark stops (#4ADE80 → #FBBF24): the half-knee midpoint stays
        // between the two ends on every channel.
        int mid = ChartEngine.heatColor(0.275 * 8, 8);
        int a = (mid >> 24) & 0xFF;
        int r = (mid >> 16) & 0xFF;
        int g = (mid >> 8) & 0xFF;
        int b = mid & 0xFF;
        assertEquals(0xFF, a);
        assertTrue("red between green and amber: " + Integer.toHexString(mid),
                r > 0x4A && r < 0xFB);
        assertTrue("green between green and amber", g > 0xBF && g < 0xDE);
        assertTrue("blue between green and amber", b > 0x24 && b < 0x80);
        // Light stops (#15803D → #B45309): the same property.
        int midLight = ChartEngine.heatColor(0.275 * 8, 8, true);
        int al = (midLight >> 24) & 0xFF;
        int rl = (midLight >> 16) & 0xFF;
        int gl = (midLight >> 8) & 0xFF;
        int bl = midLight & 0xFF;
        assertEquals(0xFF, al);
        assertTrue("light red between green and amber: "
                        + Integer.toHexString(midLight),
                rl > 0x15 && rl < 0xB4);
        assertTrue("light green between green and amber",
                gl > 0x53 && gl < 0x80);
        assertTrue("light blue between green and amber",
                bl > 0x09 && bl < 0x3D);
    }

    // ---- axes ------------------------------------------------------------------------

    @Test
    public void timeTickStepLadder() {
        assertEquals(10, ChartEngine.timeTickStep(60));   // 60/10 = 6 ticks
        assertEquals(60, ChartEngine.timeTickStep(300));  // 300/60 = 5
        assertEquals(600, ChartEngine.timeTickStep(3600)); // 3600/600 = 6
        assertEquals(3600, ChartEngine.timeTickStep(36000)); // ladder exhausted
    }

    @Test
    public void timeTickStepKeepsAtMostEightTicks() {
        double[] windows = {30, 60, 120, 300, 600, 900, 1800, 3600, 7200};
        for (double window : windows) {
            int step = ChartEngine.timeTickStep(window);
            assertTrue("window " + window + " step " + step,
                    window / step <= 8);
        }
    }

    @Test
    public void formatRelativeSeconds() {
        assertEquals("0", ChartEngine.formatRelativeSeconds(0));
        assertEquals("0", ChartEngine.formatRelativeSeconds(-10));
        assertEquals("-15s", ChartEngine.formatRelativeSeconds(15));
        assertEquals("-59s", ChartEngine.formatRelativeSeconds(59));
        assertEquals("-1m", ChartEngine.formatRelativeSeconds(60));
        assertEquals("-5m", ChartEngine.formatRelativeSeconds(300));
        assertEquals("-90m", ChartEngine.formatRelativeSeconds(5400));
        assertEquals("-1h", ChartEngine.formatRelativeSeconds(3600));
        assertEquals("-2h", ChartEngine.formatRelativeSeconds(7200));
    }
}
