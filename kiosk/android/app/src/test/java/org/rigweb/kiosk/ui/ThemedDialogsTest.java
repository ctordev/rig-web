package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Physical-consistency contract of the dialog resolution unit (batch
 * K35 — user report 2026-12-28): ThemedDialogs.unit() used to measure
 * the screen in RAW PIXELS (u = min(w/1024, h/600)) while the dialog
 * text is SP and the widths DP — both already density-scaled — so on a
 * high-density phone the pixel-inflated u compounded with density and
 * the exit-confirmation panel rendered physically huge and overflowed
 * the screen (Redmi Note 14, 1080x2400 @ 2.75, landscape: the old
 * formula gave u = min(2400/1024, 1080/600) = 1.8, a ~27 dp title
 * instead of the designed 15 dp). The fix measures in dp via the pure
 * unitFor(w, h, density) core — the same dpi-aware px-to-dp conversion
 * (w/density, density = dpi/160) the settings screen and popup panels
 * already use. These pins lock the contract; every expected value is
 * exact in binary floating point (the clamp bounds are literals, 1.5625
 * is 25/16), so the assertions use delta 0.
 *
 * <ul>
 * <li>TABLET IDENTITY — the reference grid (1024x600, density 1.0, the
 * SM-T210 where px == dp) still resolves u = 1.0 exactly: the dialogs
 * on the reference tablet are bit-for-bit unchanged.</li>
 * <li>PHONE FLOOR — both orientations of a Redmi Note 14-class phone
 * collapse to the 0.9 floor: the dialog keeps the reference physical
 * size (slightly shrunk) instead of inflating with density.</li>
 * <li>SCALING INTACT — a density-1 screen larger than the reference
 * grid still scales up (u = 1.5625 at 1600x1000), and the 2.4 upper
 * clamp still binds on a 4096x4096 grid.</li>
 * <li>DENSITY ORDERING — the whole point of K35: at equal pixel size a
 * density-2 screen yields a SMALLER u than density-1, so the physical
 * size stays constant across densities.</li>
 * </ul>
 */
public class ThemedDialogsTest {

    /**
     * The reference grid is the anchor: 1024x600 px at density 1.0
     * (the SM-T210) gives min(1024/1/1024, 600/1/600) = min(1.0, 1.0)
     * = 1.0 exactly — the dp conversion divides by 1.0, so the tablet
     * behaviour cannot drift.
     */
    @Test
    public void referenceTabletUnitUnchanged() {
        assertEquals(1.0f, ThemedDialogs.unitFor(1024, 600, 1.0f), 0f);
    }

    /**
     * The reported bug case: a Redmi Note 14 (2400x1080 px, density
     * 2.75) in LANDSCAPE. Width leg 2400/2.75/1024 = 0.8523, height
     * leg 1080/2.75/600 = 0.6545 — both below the floor, so u = 0.9
     * exactly (the floor is a literal assignment). The old pixel
     * formula gave min(2400/1024, 1080/600) = min(2.34375, 1.8) = 1.8
     * — double the designed size — and the panel overflowed the screen.
     */
    @Test
    public void redmiLandscapeCollapsesToFloor() {
        float u = ThemedDialogs.unitFor(2400, 1080, 2.75f);
        assertEquals(0.9f, u, 0f);
        assertTrue("floor is below the reference size", u < 1.0f);
    }

    /**
     * The same phone rotated: 1080x2400 px at density 2.75. The width
     * leg 1080/2.75/1024 = 0.3835 binds the floor even harder (the
     * height leg 2400/2.75/600 = 1.4545 is free) — portrait collapses
     * to the same 0.9 floor.
     */
    @Test
    public void phonePortraitFloorsToo() {
        assertEquals(0.9f, ThemedDialogs.unitFor(1080, 2400, 2.75f), 0f);
    }

    /**
     * The scaling must not collapse on low-density large screens:
     * 1600x1000 px at density 1.0 gives min(1600/1024, 1000/600) =
     * min(1.5625, 1.6667) = 1.5625 — exactly representable (25/16),
     * between the floor and the clamp, the design region.
     */
    @Test
    public void densityOneLargeScreenStillScales() {
        assertEquals(1.5625f, ThemedDialogs.unitFor(1600, 1000, 1.0f), 0f);
    }

    /**
     * The upper clamp still binds: 4096x4096 px at density 1.0 gives
     * min(4.0, 6.8267) = 4.0 > 2.4, so u = 2.4 exactly (clamp literal)
     * — a huge density-1 screen cannot inflate the dialogs beyond the
     * reference clamp either.
     */
    @Test
    public void upperClampStillBinds() {
        assertEquals(2.4f, ThemedDialogs.unitFor(4096, 4096, 1.0f), 0f);
    }

    /**
     * The K35 invariant itself: at the SAME pixel size (2048x1200),
     * density 2.0 gives min(2048/2/1024, 1200/2/600) = min(1.0, 1.0)
     * = 1.0 while density 1.0 gives min(2.0, 2.0) = 2.0 — doubling the
     * density halves u, keeping the physical size constant. Under the
     * old pixel formula both were 2.0 (the density-2 device rendered
     * everything twice as large physically).
     */
    @Test
    public void higherDensityGivesSmallerUnit() {
        float dense = ThemedDialogs.unitFor(2048, 1200, 2.0f);
        float sparse = ThemedDialogs.unitFor(2048, 1200, 1.0f);
        assertEquals(1.0f, dense, 0f);
        assertEquals(2.0f, sparse, 0f);
        assertTrue("density-2 unit below density-1 unit", dense < sparse);
    }
}
