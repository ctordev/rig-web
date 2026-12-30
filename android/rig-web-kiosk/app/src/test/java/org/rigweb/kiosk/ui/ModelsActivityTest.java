package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Physical-consistency contract of the Models screen row unit (K35-class
 * fix, user report): ModelsActivity.computeURow() used to measure the
 * screen in RAW PIXELS (uRow = min(w/1024, h/600) clamped [0.9, 2.4])
 * while every Models-screen size is SP text and DP padding/margins — both
 * already density-scaled — so on a high-density phone the pixel-inflated
 * uRow compounded with density. The fix routes the row scale through the
 * same density-aware ThemedDialogs.unitFor(w, h, density) contract as the
 * dialogs (K35, 2026-12-28). Values are exact in binary floating point,
 * so the assertions use delta 0.
 */
public class ModelsActivityTest {

    /**
     * Reference tablet anchor: 1024x600 px at density 1.0 (the SM-T210,
     * px == dp) gives min(1024/1/1024, 600/1/600) = 1.0 exactly — the
     * reference tablet stays bit-identical to the pre-fix screen.
     */
    @Test
    public void referenceTabletRowUnitUnchanged() {
        assertEquals(1.0f, ModelsActivity.rowUnitFor(1024, 600, 1.0f), 0f);
    }

    /**
     * Redmi Note 14-class phone in LANDSCAPE (2400x1080 px, density 2.75):
     * width leg 2400/2.75/1024 = 0.8523, height leg 1080/2.75/600 = 0.6545
     * — both below the floor, so the row unit is 0.9 exactly. The pre-fix
     * pixel formula gave min(2400/1024, 1080/600) = min(2.34375, 1.8) = 1.8
     * (double the designed size) — see legacyPixelFormulaDemonstratesBug.
     */
    @Test
    public void redmiLandscapeCollapsesToFloor() {
        float u = ModelsActivity.rowUnitFor(2400, 1080, 2.75f);
        assertEquals(0.9f, u, 0f);
        assertTrue("floor is below the reference size", u < 1.0f);
    }

    /**
     * The same phone rotated to portrait (1080x2400 px, density 2.75):
     * width leg 1080/2.75/1024 = 0.3835 binds the floor — 0.9 exactly.
     */
    @Test
    public void phonePortraitFloorsToo() {
        assertEquals(0.9f, ModelsActivity.rowUnitFor(1080, 2400, 2.75f), 0f);
    }

    /**
     * Density ordering: at the SAME pixel size (2048x1200), density 2.0
     * gives min(1.0, 1.0) = 1.0 while density 1.0 gives min(2.0, 2.0) =
     * 2.0 — doubling density halves u, keeping the physical size constant.
     */
    @Test
    public void higherDensityGivesSmallerRowUnit() {
        float dense = ModelsActivity.rowUnitFor(2048, 1200, 2.0f);
        float sparse = ModelsActivity.rowUnitFor(2048, 1200, 1.0f);
        assertEquals(1.0f, dense, 0f);
        assertEquals(2.0f, sparse, 0f);
        assertTrue("density-2 unit below density-1 unit", dense < sparse);
    }

    /**
     * Scaling intact: 1600x1000 px at density 1.0 gives min(1.5625,
     * 1.6667) = 1.5625 (25/16, exact).
     */
    @Test
    public void densityOneLargeScreenStillScales() {
        assertEquals(1.5625f, ModelsActivity.rowUnitFor(1600, 1000, 1.0f), 0f);
    }

    /**
     * Upper clamp still binds: 4096x4096 px at density 1.0 gives 4.0,
     * clamped to 2.4 exactly.
     */
    @Test
    public void upperClampStillBinds() {
        assertEquals(2.4f, ModelsActivity.rowUnitFor(4096, 4096, 1.0f), 0f);
    }

    /**
     * A/B documentation of the bug this fix removes: the old raw-pixel
     * formula for the Redmi landscape case (2400x1080 @ 2.75) yields
     * u = min(2400/1024, 1080/600) = 1.8, whereas the new dp-based
     * rowUnitFor yields 0.9 (see redmiLandscapeCollapsesToFloor) — a 2x
     * physical inflation before the fix.
     */
    @Test
    public void legacyPixelFormulaDemonstratesBug() {
        float legacy = Math.min(2400 / 1024f, 1080 / 600f);
        assertEquals(1.8f, legacy, 0f);
        float fixed = ModelsActivity.rowUnitFor(2400, 1080, 2.75f);
        assertEquals(0.9f, fixed, 0f);
        assertEquals(2.0f, legacy / fixed, 0f);
    }
}
