package org.rigweb.android.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The shared ramp mechanics (R2 phase 1.4): the LUT builder output is
 * byte-identical to the builder the rig-web kiosk Theme carried before
 * the consolidation, the bucket rules pin to an end stop, and the
 * ChartEngine heat anchors are the same standard stops.
 */
public class HeatRampTest {

    @Test
    public void loadLutEndsAndRisesTowardRed() {
        int[] lut = HeatRamp.buildLut(HeatRamp.LOAD_STOPS,
                HeatRamp.LOAD_RGB_DARK, 0f, 100f);
        assertEquals(HeatRamp.LUT_STEPS, lut.length);
        // bucket 0 = the green end, the last bucket = the red end.
        assertEquals(0xFF4ADE80, lut[0]);
        assertEquals(0xFFF87171, lut[HeatRamp.LUT_STEPS - 1]);
        // every entry is opaque, and the green channel never rises
        // (green → amber → red: the heat reads hotter bucket by bucket).
        int prevGreen = 0x100;
        for (int color : lut) {
            assertEquals(0xFF, (color >>> 24) & 0xFF);
            int green = (color >> 8) & 0xFF;
            assertTrue(green <= prevGreen);
            prevGreen = green;
        }
    }

    @Test
    public void lightLutSwapsInDeeperStops() {
        int[] dark = HeatRamp.buildLut(HeatRamp.LOAD_STOPS,
                HeatRamp.LOAD_RGB_DARK, 0f, 100f);
        int[] light = HeatRamp.buildLut(HeatRamp.LOAD_STOPS,
                HeatRamp.LOAD_RGB_LIGHT, 0f, 100f);
        assertEquals(dark.length, light.length);
        assertNotEquals(dark[0], light[0]);
        assertNotEquals(dark[HeatRamp.LUT_STEPS - 1],
                light[HeatRamp.LUT_STEPS - 1]);
        assertEquals(0xFF15803D, light[0]);
        assertEquals(0xFFB91C1C, light[HeatRamp.LUT_STEPS - 1]);
    }

    @Test
    public void heatBucketClampsToTheRamp() {
        assertEquals(0, HeatRamp.heatBucket(0f));
        assertEquals(0, HeatRamp.heatBucket(-5f));
        assertEquals(HeatRamp.LUT_STEPS - 1, HeatRamp.heatBucket(100f));
        assertEquals(HeatRamp.LUT_STEPS - 1, HeatRamp.heatBucket(150f));
    }

    @Test
    public void tempBucketPinsToTheCalibrationRange() {
        assertEquals(0, HeatRamp.tempBucket(10));   // cold pins to the low end
        assertEquals(0, HeatRamp.tempBucket(40));
        assertEquals(HeatRamp.LUT_STEPS - 1, HeatRamp.tempBucket(100)); // scorched
        assertEquals(HeatRamp.LUT_STEPS - 1, HeatRamp.tempBucket(80));
        int mid = HeatRamp.tempBucket(60);
        assertTrue(mid > 0 && mid < HeatRamp.LUT_STEPS - 1);
    }

    @Test
    public void chartEngineAnchorsAreTheStandardStops() {
        // R2 phase 1.4: the ChartEngine heat constants derive from the
        // HeatRamp anchors — the two must not drift apart.
        assertEquals(0xFF000000 | HeatRamp.LOAD_RGB_DARK[0],
                ChartEngine.HEAT_GREEN);
        assertEquals(0xFF000000 | HeatRamp.LOAD_RGB_DARK[1],
                ChartEngine.HEAT_AMBER);
        assertEquals(0xFF000000 | HeatRamp.LOAD_RGB_DARK[2],
                ChartEngine.HEAT_RED);
        assertEquals(0xFF000000 | HeatRamp.LOAD_RGB_LIGHT[0],
                ChartEngine.HEAT_GREEN_LIGHT);
        assertEquals(0xFF000000 | HeatRamp.LOAD_RGB_LIGHT[1],
                ChartEngine.HEAT_AMBER_LIGHT);
        assertEquals(0xFF000000 | HeatRamp.LOAD_RGB_LIGHT[2],
                ChartEngine.HEAT_RED_LIGHT);
        // The visual-standard §1 anchors, spelled out.
        assertEquals(0xFF4ADE80, ChartEngine.HEAT_GREEN);
        assertEquals(0xFFFBBF24, ChartEngine.HEAT_AMBER);
        assertEquals(0xFFF87171, ChartEngine.HEAT_RED);
        assertEquals(0xFF15803D, ChartEngine.HEAT_GREEN_LIGHT);
        assertEquals(0xFFB45309, ChartEngine.HEAT_AMBER_LIGHT);
        assertEquals(0xFFB91C1C, ChartEngine.HEAT_RED_LIGHT);
    }
}
