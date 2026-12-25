package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Geometry regression for the shared custom page header (K6, user report
 * 2026-12-25: the standard back control + title eat the screen on phones;
 * «Отрисовать самим. Выбивается из дизайна»). Three invariants:
 *
 * <ul>
 * <li>TABLET IDENTITY — at the reference grid (1024 dp wide, density 1.0,
 * the SM-T210-class device) the control scale resolves 1.0 and the drawn
 * button / title keep the reference sizes (30 dp / 20 sp).</li>
 * <li>PHONE COMPACT — the scale follows the physical width in dp
 * (uC = clamp((w/density)/1024, CONTROL_FLOOR, 1), the K3/K4 mechanism):
 * 720-dp and 800-dp phone landscape resolve their compact values, a
 * 360-dp portrait resolves the 0.7 floor.</li>
 * <li>TOUCH FLOOR — the hit area never falls below the physical 24 dp
 * (SettingsSections.TOUCH_MIN_DP precedent) even where the drawn glyph
 * shrinks under the floor.</li>
 * </ul>
 *
 * Pure static math only — no View, no Android runtime (the drawing itself
 * is the device check).
 */
public class PageHeaderTest {

    @Test
    public void referenceTabletIsIdentity() {
        // 1024 px at density 1.0 = the 1024-dp reference grid
        assertEquals(1f, PageHeader.controlScale(1024f, 1f), 1e-6f);
        assertEquals(30f, PageHeader.drawnPx(1f, 1f), 1e-6f);
        assertEquals(20f, PageHeader.TITLE_SP, 1e-6f);
    }

    @Test
    public void phoneLandscapeResolvesCompactScale() {
        // HONOR DUA-L22 landscape: 1440 px at density 2.0 = 720 dp wide
        assertEquals(720f / 1024f,
                PageHeader.controlScale(1440f, 2f), 1e-6f);
        // Redmi 2305EPCC4G landscape: 1600 px at density 2.0 = 800 dp
        assertEquals(800f / 1024f,
                PageHeader.controlScale(1600f, 2f), 1e-6f);
    }

    @Test
    public void phonePortraitHitsTheFloor() {
        // 360-dp phone: 360/1024 = 0.35 clamps up to the floor; the
        // tablet SM-T210 portrait (600 dp) lands on the same floor
        assertEquals(PageHeader.CONTROL_FLOOR,
                PageHeader.controlScale(1080f, 3f), 1e-6f);
        assertEquals(0.7f, PageHeader.CONTROL_FLOOR, 1e-6f);
        assertEquals(PageHeader.CONTROL_FLOOR,
                PageHeader.controlScale(600f, 1f), 1e-6f);
    }

    @Test
    public void wideScreensCapAtOne() {
        assertEquals(1f, PageHeader.controlScale(2560f, 1f), 1e-6f);
    }

    @Test
    public void brokenDensityFallsBackToOne() {
        assertEquals(1f, PageHeader.controlScale(1000f, 0f), 1e-6f);
    }

    @Test
    public void drawnButtonScalesWithuC() {
        assertEquals(42f, PageHeader.drawnPx(0.7f, 2f), 1e-6f);
        assertEquals(60f, PageHeader.drawnPx(1f, 2f), 1e-6f);
    }

    @Test
    public void hitAreaNeverBelowTouchFloor() {
        // the drawn glyph may shrink below 24 dp with uC (0.7 x 30 = 21),
        // the hit area never does
        float[] ucs = {0.7f, 0.703125f, 0.78125f, 0.85f, 1f};
        float[] densities = {1f, 2f, 2.75f, 3f};
        for (float uC : ucs) {
            for (float density : densities) {
                assertTrue("hit " + uC + "@" + density,
                        PageHeader.hitPx(uC, density)
                                >= 24f * density - 1e-3f);
            }
        }
    }

    @Test
    public void hitAreaIsDrawnSizeWhenDrawnIsBigger() {
        // reference grid: 30 dp drawn > 24 dp floor -> hit == drawn
        assertEquals(30f, PageHeader.hitPx(1f, 1f), 1e-6f);
        assertEquals(60f, PageHeader.hitPx(1f, 2f), 1e-6f);
    }

    @Test
    public void phoneHitAreaIsTheFloorNotTheGlyph() {
        // 0.7 x 30 dp = 21 dp drawn -> the 24 dp floor binds
        assertEquals(48f, PageHeader.hitPx(0.7f, 2f), 1e-6f);
    }
}