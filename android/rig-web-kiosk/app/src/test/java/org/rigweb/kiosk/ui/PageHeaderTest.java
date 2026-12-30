package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import android.graphics.Paint;
import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;

/**
 * Geometry regression for the shared custom page header (K6, user report
 * 2026-12-25: the standard back control + title eat the screen on phones;
 * «Отрисовать самим. Выбивается из дизайна» — and the K7 redesign of the
 * back control, user feedback 2026-12-26: «Кнопка назад слишком незаметная,
 * сделай текстом, выдели другим цветом, чтобы отличалась от остальных
 * кнопок на странице»). Five invariants:
 *
 * <ul>
 * <li>TABLET IDENTITY — at the reference grid (1024 dp wide, density 1.0,
 * the SM-T210-class device) the control scale resolves 1.0, the label
 * keeps its reference 13 dp physical size, the pill is 30 dp tall and
 * {@link PageHeader#PILL_H_DP} wide for the measured label, and the title
 * keeps the reference 20 sp.</li>
 * <li>PHONE COMPACT — the control scale follows the physical width in dp
 * (uC = clamp((w/density)/1024, CONTROL_FLOOR, 1), the K3/K4 mechanism):
 * 720-dp and 800-dp phone landscape resolve their compact values, a
 * 360-dp portrait resolves the 0.7 floor — while the LABEL sits at the
 * K1 physical floor (13 x max(density, w/1024) px): the control scale
 * never shrinks text below its reference physical size (the K1 lesson —
 * a width-only text scale rendered the settings label at 4.6 dp).</li>
 * <li>TEXT-DRIVEN PILL (K7) — the pill width derives from the label
 * measured with the drawing Paint (+ chevron prefix + gap) plus the uC-
 * scaled padding; the height stays in the compact header band
 * (PILL_H_DP x uC, never below the label ink clearance or the touch
 * floor). Both dictionary labels are pinned on the reference grid and
 * the phone cases.</li>
 * <li>TOUCH FLOOR — the hit area never falls below the physical 24 dp
 * (SettingsSections.TOUCH_MIN_DP precedent) in EITHER axis: the view
 * measures to the hit size and draws the smaller pill centered. On
 * phones the height floor binds (30 x 0.7 = 21 dp drawn); the
 * text-driven width (~55 dp) stays above it.</li>
 * <li>NO HEADER OVERFLOW — at 360 dp width (720 px @ density 2) with the
 * floor scale and the padded-header recipe, the back pill + gap + side
 * padding leave a wide single-line band for the title; the longest
 * localized title («Настройки») fits inside it without even ellipsising.</li>
 * </ul>
 *
 * The android.jar in unit tests is stubbed, so {@link WidthPaint} stands
 * in for the real metrics with the length-proportional width model of
 * SettingsSectionsTest.WidthPaint; ascent/descent stay at the stub
 * defaults (0), which makes {@link Draw#chipH} deterministic
 * (chipH = 2 x (padV + borderW)) — the assertions are about the geometry
 * logic given a measurement, not about exact device pixels (the real
 * rendering is the device check). ScreenFonts is never ensured in JVM
 * tests, so bold() returns null — irrelevant here: the test never
 * constructs a view, it exercises the pure static math only.
 */
public class PageHeaderTest {

    /**
     * Paint stub with a length-proportional width model: digits 0.62,
     * spaces 0.30, other glyphs 0.50 (per em), scaled by the current
     * text size like the real Paint.measureText (the model the settings
     * geometry tests pin against). ascent/descent stay at the stub
     * defaults (0) — Draw.chipH then reduces to 2 x (padV + borderW).
     */
    private static final class WidthPaint extends Paint {
        private float size;

        @Override
        public void setTextSize(float size) {
            this.size = size;
        }

        @Override
        public float measureText(CharSequence text, int start, int end) {
            float w = 0f;
            for (int i = start; i < end; i++) {
                char c = text.charAt(i);
                if (c >= '0' && c <= '9') {
                    w += 0.62f;
                } else if (c == ' ') {
                    w += 0.30f;
                } else {
                    w += 0.50f;
                }
            }
            return w * size;
        }

        @Override
        public float measureText(String text, int start, int end) {
            return measureText((CharSequence) text, start, end);
        }
    }

    // The dictionary labels the builder passes (no new keys in K7):
    // settings_back («Назад» RU / "Back" EN) and back ("Back" both);
    // the widest localized title is «Настройки» (settings_title RU).
    private static final String BACK_RU = "Назад";
    private static final String BACK_EN = "Back";
    private static final String TITLE_RU = "Настройки";

    /** A label Paint at the reference label size for (density, widthPx). */
    private static WidthPaint labelPaint(float density, float widthPx) {
        WidthPaint p = new WidthPaint();
        p.setTextSize(PageHeader.labelPx(density, widthPx));
        return p;
    }

    // ---------------------------------------------------- scale (K3/K4)

    @Test
    public void referenceTabletIsIdentity() {
        // 1024 px at density 1.0 = the 1024-dp reference grid
        assertEquals(1f, PageHeader.controlScale(1024f, 1f), 1e-6f);
        assertEquals(20f, PageHeader.TITLE_SP, 1e-6f);
        assertEquals(13f, PageHeader.LABEL_DP, 1e-6f);
        assertEquals(30f, PageHeader.PILL_H_DP, 1e-6f);
        assertEquals(11f, PageHeader.PAD_X_DP, 1e-6f);
        assertEquals(8f, PageHeader.GAP_DP, 1e-6f);
        // the label keeps its reference physical size on the tablet
        assertEquals(1f, PageHeader.labelScale(1f, 1024f), 1e-6f);
        assertEquals(13f, PageHeader.labelPx(1f, 1024f), 1e-6f);
        // reference pill: 30 dp tall (the band binds over the stub chipH
        // 2 x (3 + 1) = 8 and the 24 dp floor), width from the label:
        // 2 x 11 pad + (0.33 + 0.26) x 13 chevron+gap + 2.5 em x 13 text
        WidthPaint p = labelPaint(1f, 1024f);
        assertEquals(30f, PageHeader.pillH(1f, 1f, 1024f, p), 1e-6f);
        assertEquals(62.17f,
                PageHeader.pillW(1f, 1f, 1024f, p, BACK_RU), 1e-3f);
        assertEquals(55.67f,
                PageHeader.pillW(1f, 1f, 1024f, p, BACK_EN), 1e-3f);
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

    // ------------------------------------------- label text floor (K1)

    @Test
    public void labelKeepsPhysicalFloorSize() {
        // the K1 rule: the label renders at 13 x max(density, w/1024) px —
        // its reference physical size on every device; the control scale
        // never touches text sizes (the old width-only scale rendered the
        // settings label at 4.6 dp on phones — this prevents the repeat)
        assertEquals(26f, PageHeader.labelPx(2f, 720f), 1e-6f);   // 360-dp portrait
        assertEquals(26f, PageHeader.labelPx(2f, 1440f), 1e-6f);  // HONOR landscape
        assertEquals(26f, PageHeader.labelPx(2f, 1600f), 1e-6f);  // Redmi landscape
        assertEquals(39f, PageHeader.labelPx(3f, 1080f), 1e-6f);  // density-3 floor case
        // the width term binds only above 1024 dp (the settings u rule)
        assertEquals(2f, PageHeader.labelScale(1f, 2048f), 1e-6f);
        assertEquals(26f, PageHeader.labelPx(1f, 2048f), 1e-6f);
        // physical identity across densities: 13 dp everywhere up to
        // 1024 dp wide (tablet 1x == phone 2x at half the px)
        assertEquals(2f * PageHeader.labelPx(1f, 1024f),
                PageHeader.labelPx(2f, 720f), 1e-6f);
    }

    // ------------------------------------------------- pill geometry K7

    @Test
    public void pillHeightBands() {
        // tablet: the reference band binds (stub chipH = 2 x (3 + 1) = 8)
        assertEquals(30f,
                PageHeader.pillH(1f, 1f, 1024f, labelPaint(1f, 1024f)), 1e-6f);
        // HONOR landscape (uC = 720/1024): band 30 x 0.703 x 2 = 42.2 <
        // the 48 px floor -> the floor binds
        assertEquals(48f, PageHeader.pillH(720f / 1024f, 2f, 1440f,
                labelPaint(2f, 1440f)), 1e-6f);
        // 360-dp portrait floor: band 42 < floor 48
        assertEquals(48f, PageHeader.pillH(0.7f, 2f, 720f,
                labelPaint(2f, 720f)), 1e-6f);
        // density-3 floor case: band 63 < floor 72
        assertEquals(72f, PageHeader.pillH(0.7f, 3f, 1080f,
                labelPaint(3f, 1080f)), 1e-6f);
        // a 1024-dp-wide density-2 screen keeps the reference 30 dp
        // (band 60 px = 30 dp; floor 48 below it)
        assertEquals(60f, PageHeader.pillH(1f, 2f, 2048f,
                labelPaint(2f, 2048f)), 1e-6f);
    }

    @Test
    public void pillWidthFromMeasuredLabel() {
        // HONOR landscape (uC = 720/1024, density 2, label 26 px):
        // 2 x (11 x 0.703 x 2) + 0.59 x 26 + 2.5 x 26
        float uC = 720f / 1024f;
        assertEquals(111.2775f, PageHeader.pillW(uC, 2f, 1440f,
                labelPaint(2f, 1440f), BACK_RU), 1e-3f);
        // Redmi landscape (uC = 800/1024): wider padX -> wider pill
        assertEquals(114.715f, PageHeader.pillW(800f / 1024f, 2f, 1600f,
                labelPaint(2f, 1600f), BACK_RU), 1e-3f);
        // 360-dp portrait floor (uC = 0.7): 2 x 15.4 + 15.34 + 65
        assertEquals(111.14f, PageHeader.pillW(0.7f, 2f, 720f,
                labelPaint(2f, 720f), BACK_RU), 1e-3f);
        // the width is text-driven: the wider RU label beats EN on the
        // same grid, and the pill scales with the label size (K7: the
        // text is the prominent element, the pill wraps the dictionary)
        WidthPaint p = labelPaint(1f, 1024f);
        assertTrue(PageHeader.pillW(1f, 1f, 1024f, p, BACK_RU)
                > PageHeader.pillW(1f, 1f, 1024f, p, BACK_EN));
        // physical identity across densities: the phone pill at density 2
        // is exactly the tablet pill at density 1, doubled in px
        assertEquals(2f * PageHeader.pillW(0.7f, 1f, 360f,
                labelPaint(1f, 360f), BACK_RU),
                PageHeader.pillW(0.7f, 2f, 720f,
                        labelPaint(2f, 720f), BACK_RU), 1e-3f);
    }

    @Test
    public void pillWidthNeverBelowTouchFloor() {
        // even the shortest dictionary label clears the 24 dp floor: the
        // padding + chevron alone (~30 dp) already do
        float[] ucs = {0.7f, 0.703125f, 0.78125f, 0.85f, 1f};
        float[] densities = {1f, 2f, 2.75f, 3f};
        for (float uC : ucs) {
            for (float density : densities) {
                float widthPx = uC * 1024f * density;
                assertTrue("pillW " + uC + "@" + density,
                        PageHeader.pillW(uC, density, widthPx,
                                labelPaint(density, widthPx), BACK_EN)
                                >= 24f * density - 1e-3f);
            }
        }
    }

    // --------------------------------------------- touch merge (K6 pattern)

    @Test
    public void hitAreaNeverBelowTouchFloor() {
        // both axes of the hit area stay >= the physical 24 dp floor:
        // pillH already carries the floor internally, touchSize merges
        // the drawn size up to it (the measured-size/drawn-size pattern)
        float[] ucs = {0.7f, 0.703125f, 0.78125f, 0.85f, 1f};
        float[] densities = {1f, 2f, 2.75f, 3f};
        for (float uC : ucs) {
            for (float density : densities) {
                float widthPx = uC * 1024f * density;
                WidthPaint p = labelPaint(density, widthPx);
                float ph = PageHeader.pillH(uC, density, widthPx, p);
                float pw = PageHeader.pillW(uC, density, widthPx,
                        p, BACK_RU);
                assertTrue("hitH " + uC + "@" + density,
                        PageHeader.touchSize(ph, density)
                                >= 24f * density - 1e-3f);
                assertTrue("hitW " + uC + "@" + density,
                        PageHeader.touchSize(pw, density)
                                >= 24f * density - 1e-3f);
            }
        }
    }

    @Test
    public void tabletHitEqualsDrawn() {
        // reference grid: the pill (62.17 x 30 dp) sits above the 24 dp
        // floor on both axes -> hit == drawn
        WidthPaint p = labelPaint(1f, 1024f);
        float pw = PageHeader.pillW(1f, 1f, 1024f, p, BACK_RU);
        assertEquals(pw, PageHeader.touchSize(pw, 1f), 1e-6f);
        assertEquals(30f, PageHeader.touchSize(
                PageHeader.pillH(1f, 1f, 1024f, p), 1f), 1e-6f);
        // and a 1024-dp-wide density-2 screen: 60 px drawn > 48 px floor
        assertEquals(60f, PageHeader.touchSize(
                PageHeader.pillH(1f, 2f, 2048f,
                        labelPaint(2f, 2048f)), 2f), 1e-6f);
    }

    @Test
    public void phoneHitMergesToFloor() {
        // 0.7 x 30 dp = 21 dp drawn height < 24 dp floor -> the height
        // hit is the floor (the drawn pill centers inside it)
        assertEquals(48f, PageHeader.touchSize(30f * 0.7f * 2f, 2f), 1e-6f);
        // the text-driven width (~55.6 dp) stays above the floor -> the
        // drawn width wins (the pill is naturally wider than the square)
        WidthPaint p = labelPaint(2f, 720f);
        float pw = PageHeader.pillW(0.7f, 2f, 720f, p, BACK_RU);
        assertEquals(pw, PageHeader.touchSize(pw, 2f), 1e-6f);
        assertTrue(pw / 2f >= 24f);
    }

    // ------------------------------------------------- no header overflow

    @Test
    public void phoneHeaderFitsWithLongestTitle() {
        // 360-dp phone portrait (720 px @ density 2), floor scale, the
        // padded-header recipe (12 x uC side padding + 8 x uC gap): the
        // back pill leaves a wide single-line band for the title, and the
        // longest localized title «Настройки» fits without ellipsising
        float uC = PageHeader.CONTROL_FLOOR;
        float density = 2f;
        float widthPx = 720f;
        WidthPaint p = labelPaint(density, widthPx);
        float pill = PageHeader.pillW(uC, density, widthPx, p, BACK_RU);
        float gap = PageHeader.GAP_DP * uC * density;          // 11.2 px
        float sidePad = 2f * 12f * uC * density;               // 33.6 px
        float titleBand = widthPx - sidePad - pill - gap;      // ~564 px
        assertTrue("title band " + titleBand, titleBand >= 200f);
        // the title at the phone size (20 x uC sp = 28 px): «Настройки»
        // = 4.5 em -> 126 px, inside the band
        WidthPaint t = new WidthPaint();
        t.setTextSize(PageHeader.TITLE_SP * uC * density);
        float titleW = t.measureText(TITLE_RU, 0, TITLE_RU.length());
        assertTrue("title " + titleW + " vs band " + titleBand,
                titleW <= titleBand);
    }
}
