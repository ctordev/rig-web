package org.rigweb.kiosk.ui.settings;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import android.graphics.Paint;
import android.graphics.Typeface;

/**
 * Geometry regression for the settings screen scale (user report
 * 2026-12-25: phone portrait unusable — the body scale was
 * width-only, u = w/1024, with no floor and no density term, so a
 * 720 px portrait phone at density 2.0 rendered the 13 px label at
 * 9.1 px = 4.6 dp physical). Three invariants, one per test group:
 *
 * <ul>
 * <li>TABLET IDENTITY — at the reference grid (1024x600, density 1.0,
 * the SM-T210-class AVD) every resolved size equals the pre-fix
 * value; the constants below are the old formulas evaluated at u = 1
 * (pillH = max(30u, chipH) with the stub's chipH = 2*3 = 6 < 30, the
 * old display-card formula 11 x (rowGap + pillH), etc.).</li>
 * <li>PHONE FLOORS — at a 720 px density-2.0 layout every glyph sits
 * at its reference-grid physical size (design px x density) and the
 * pill/input/slider controls meet the 40 dp touch floors.</li>
 * <li>NO OVERFLOW — with the actual RU dictionary strings the fixed-
 * count rows either fit beside their label or stack (label on its own
 * line, pills wrap below); they never overlap each other, the label
 * band or the card edges.</li>
 * </ul>
 *
 * The android.jar in unit tests is stubbed, so {@link WidthPaint}
 * stands in for the real metrics with the length-proportional width
 * model of InstancePanelTest.WidthPaint, extended with the text-size
 * scaling the settings layout depends on; the assertions are about the
 * placement logic given a measurement, not about exact device pixels
 * (the real rendering is the emulator/device check). ScreenFonts is
 * never ensured in JVM tests, so bold()/regular() return null — the
 * stub typeface setter absorbs it, as it absorbs the real faces.
 */
public class SettingsSectionsTest {

    /**
     * Paint stub with a length-proportional width model: digits 0.62,
     * spaces 0.30, other glyphs 0.50 (per em), scaled by the current
     * text size like the real Paint.measureText (the settings layout
     * depends on that scaling — the InstancePanelTest stub ignores the
     * size because it only compares strings against each other).
     * ascent/descent stay at the stub defaults (0), which makes
     * Draw.chipH deterministic: chipH = 2 * padV.
     */
    private static final class WidthPaint extends Paint {
        private float size;

        @Override
        public Typeface setTypeface(Typeface tf) {
            return tf;
        }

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

    // ---------------------------------------------------- RU dictionary
    // Mirrored from res/values-ru/strings_settings.xml and the
    // dash_win_* keys of res/values-ru/strings.xml (the widest strings
    // on the rows; key-set equality with values/ is a pre-build check,
    // the test only needs the RU widths).

    private static final String L_THEME = "Тема";
    private static final String L_LANG = "Язык";
    private static final String L_WIN = "Окно графиков";
    private static final String L_SOFF = "Экран без связи";
    private static final String L_IDLE = "Гасить яркость при простое движка";
    private static final String L_IDIM = "Уровень затемнения";
    private static final String L_ORIENT = "Ориентация";
    private static final String L_DRAW = "Частота кадров";
    private static final String L_SERIES = "Отрисовка серий";
    private static final String L_SIDES = "Стороны";
    private static final String L_SAFE = "Безопасные края";

    /** The eleven labelled pill rows of the display card: pill ids
     *  (visual order, left to right) + the row label. */
    private static final int[][] ROW_IDS = {
        {SettingsSections.ID_THEME_DARK, SettingsSections.ID_THEME_LIGHT},
        {SettingsSections.ID_LANG_EN, SettingsSections.ID_LANG_RU},
        {SettingsSections.ID_WIN_0, SettingsSections.ID_WIN_1,
            SettingsSections.ID_WIN_2},
        {SettingsSections.ID_SOFF_0, SettingsSections.ID_SOFF_1,
            SettingsSections.ID_SOFF_2, SettingsSections.ID_SOFF_3,
            SettingsSections.ID_SOFF_4},
        {SettingsSections.ID_IDLE_DIM_ON, SettingsSections.ID_IDLE_DIM_OFF},
        {SettingsSections.ID_IDIM_0, SettingsSections.ID_IDIM_1,
            SettingsSections.ID_IDIM_2, SettingsSections.ID_IDIM_3,
            SettingsSections.ID_IDIM_4},
        {SettingsSections.ID_ORIENT_AUTO,
            SettingsSections.ID_ORIENT_LANDSCAPE,
            SettingsSections.ID_ORIENT_LANDSCAPE_REV,
            SettingsSections.ID_ORIENT_PORTRAIT,
            SettingsSections.ID_ORIENT_PORTRAIT_REV},
        {SettingsSections.ID_DRAW_AUTO, SettingsSections.ID_DRAW_10,
            SettingsSections.ID_DRAW_30},
        {SettingsSections.ID_SERIES_AUTO, SettingsSections.ID_SERIES_VECTOR,
            SettingsSections.ID_SERIES_BLIT},
        {SettingsSections.ID_SAFE_TOP, SettingsSections.ID_SAFE_BOTTOM,
            SettingsSections.ID_SAFE_LEFT, SettingsSections.ID_SAFE_RIGHT},
        {SettingsSections.ID_SAFE_0, SettingsSections.ID_SAFE_1,
            SettingsSections.ID_SAFE_2, SettingsSections.ID_SAFE_3,
            SettingsSections.ID_SAFE_4},
    };
    private static final String[] ROW_LABELS = {
        L_THEME, L_LANG, L_WIN, L_SOFF, L_IDLE, L_IDIM, L_ORIENT, L_DRAW,
        L_SERIES, L_SIDES, L_SAFE,
    };

    private static final float EPS = 0.01f;

    /** The RU dictionary as computeLayout measures it. */
    private static SettingsSections.In ruIn() {
        SettingsSections.In in = new SettingsSections.In();
        in.sMsUnit = "мс";
        in.sBrightLabel = "Яркость";
        in.sBrightValue = "87 %";
        in.sThemeDark = "Тёмная";
        in.sThemeLight = "Светлая";
        in.sThemeLabel = L_THEME;
        in.sLangEn = "English";
        in.sLangRu = "Русский";
        in.sLangLabel = L_LANG;
        in.sWin0 = "1 мин";
        in.sWin1 = "5 мин";
        in.sWin2 = "15 мин";
        in.sWinLabel = L_WIN;
        in.sSoff0 = "Выкл";
        in.sSoff1 = "30 с";
        in.sSoff2 = "1 мин";
        in.sSoff3 = "2 мин";
        in.sSoff4 = "5 мин";
        in.sScreenOffLabel = L_SOFF;
        in.sIdleDimOn = "Вкл";
        in.sIdleDimOff = "Выкл";
        in.sIdleDimLabel = L_IDLE;
        in.sIdim0 = "5 %";
        in.sIdim1 = "10 %";
        in.sIdim2 = "15 %";
        in.sIdim3 = "20 %";
        in.sIdim4 = "30 %";
        in.sIdleDimLevelLabel = L_IDIM;
        in.sOrient0 = "Авто";
        in.sOrient1 = "Ландшафт";
        in.sOrient2 = "Ландшафт 180°";
        in.sOrient3 = "Портрет";
        in.sOrient4 = "Портрет 180°";
        in.sOrientLabel = L_ORIENT;
        in.sDraw0 = "Авто";
        in.sDraw1 = "10 Гц";
        in.sDraw2 = "30 Гц";
        in.sDrawLabel = L_DRAW;
        in.sSeries0 = "Авто";
        in.sSeries1 = "Вектор";
        in.sSeries2 = "Битмап";
        in.sSeriesLabel = L_SERIES;
        in.sSide0 = "Верх";
        in.sSide1 = "Низ";
        in.sSide2 = "Лево";
        in.sSide3 = "Право";
        in.sSidesLabel = L_SIDES;
        in.sSafe0 = "Выкл";
        in.sSafe1 = "12";
        in.sSafe2 = "24";
        in.sSafe3 = "36";
        in.sSafe4 = "48";
        in.sSafeLabel = L_SAFE;
        in.sSave = "Сохранить";
        in.sOpenWifi = "Открыть настройки Wi-Fi";
        in.sUpdateCheck = "Проверить обновления";
        in.sKioskEnable = "Включить режим киоска";
        in.sKioskExit = "Выйти из режима киоска";
        in.kioskActive = false;
        in.powerVisible = false;
        return in;
    }

    private static SettingsSections layout(int w, float density,
                                           WidthPaint pPillTx, WidthPaint pTx,
                                           SettingsSections.In in) {
        SettingsSections s = new SettingsSections();
        s.computeLayout(w, density, pPillTx, pTx, in);
        return s;
    }

    // ------------------------------------------------- tablet identity

    /**
     * The reference grid (1024x600, density 1.0 — the SM-T210-class
     * AVD) must resolve EXACTLY the pre-fix geometry: every constant
     * below is the old width-only formula (u = w/1024 = 1) with the
     * touch floors inactive (density 1.0 freezes the reference design;
     * its inputH is 34 px, below any physical 40 dp floor). The card
     * heights follow the old fixed formulas (display: 11 x (rowGap +
     * pillH) pairs); contentH = the old accumulation 12 + (192+10) +
     * (494+10) + (108+10) + (76+10) + (140+10) - 10 + 12 = 1074.
     */
    @Test
    public void tabletReferenceGridIdentity() {
        WidthPaint pPillTx = new WidthPaint();
        WidthPaint pTx = new WidthPaint();
        SettingsSections s = layout(1024, 1.0f, pPillTx, pTx, ruIn());

        // scale and design constants (u = 1: every literal as-is)
        assertEquals(1.0f, s.u, EPS);
        assertEquals(12f, s.fTitle, EPS);
        assertEquals(13f, s.fLabel, EPS);
        assertEquals(12f, s.margin, EPS);
        assertEquals(10f, s.gap, EPS);
        assertEquals(12f, s.pad, EPS);
        assertEquals(22f, s.titleH, EPS);
        assertEquals(34f, s.inputH, EPS);
        assertEquals(30f, s.pillH, EPS);   // max(30, chipH=6, floor=0)
        assertEquals(8f, s.rowGap, EPS);
        assertEquals(24f, s.statusH, EPS);
        assertEquals(30f, s.sliderRowH, EPS);
        assertEquals(24f, s.x0, EPS);
        assertEquals(976f, s.innerW, EPS);

        // chrome primitives (the draw path reads these now)
        assertEquals(10f, s.cardR, EPS);
        assertEquals(1f, s.borderW, EPS);
        assertEquals(8f, s.slotR, EPS);
        assertEquals(3f, s.statusDotR, EPS);
        assertEquals(12f, s.statusTextGap, EPS);
        assertEquals(10f, s.pollLabelGap, EPS);
        assertEquals(5f, s.sliderTrackH, EPS);
        assertEquals(7f, s.thumbR, EPS);
        assertEquals(2f, s.thumbRingW, EPS);
        assertEquals(8f, s.sliderHitH, EPS);
        assertEquals(12f, s.sliderHitV, EPS);

        // cards: tops, heights, count, content height
        assertEquals(5, s.sectionCount);
        assertEquals(12f, s.cardTop(0), EPS);
        assertEquals(214f, s.cardTop(1), EPS);
        assertEquals(718f, s.cardTop(2), EPS);
        assertEquals(836f, s.cardTop(3), EPS);
        assertEquals(922f, s.cardTop(4), EPS);
        assertEquals(192f, s.cardH(0), EPS);
        assertEquals(494f, s.cardH(1), EPS);
        assertEquals(108f, s.cardH(2), EPS);
        assertEquals(76f, s.cardH(3), EPS);
        assertEquals(140f, s.cardH(4), EPS);
        assertEquals(1074, s.contentH);

        // row anchors and the slider span
        assertEquals(130f, s.wifiRowY, EPS);
        assertEquals(752f, s.kioskRowY, EPS);
        assertEquals(956f, s.buildRowY, EPS);
        assertEquals(988f, s.verRowY, EPS);
        assertEquals(1020f, s.updRowY, EPS);
        assertEquals(263f, s.sliderCy, EPS);
        // stub widths: «Яркость» 3.5 em, «87 %» 2.04 em, «Сохранить»
        // 4.5 em, «Тёмная»/«Светлая» 3/3.5 em, «1 мин» 2.42 em
        assertEquals(81.5f, s.sliderX, EPS);
        assertEquals(879.98f, s.sliderW, EPS);

        // connection card rects (old slot formulas at u = 1)
        SettingsSections.Rect4 url = s.rect(SettingsSections.ID_URL);
        assertEquals(24f, url.x, EPS);
        assertEquals(46f, url.y, EPS);
        assertEquals(887.5f, url.w, EPS);   // 976 - 80.5 - 8
        assertEquals(34f, url.h, EPS);
        SettingsSections.Rect4 save = s.rect(SettingsSections.ID_SAVE);
        assertEquals(919.5f, save.x, EPS);  // x0 + slotW + 8
        assertEquals(80.5f, save.w, EPS);

        // display card rows at their old single-line positions
        // (theme 286, lang 324, win 362, soff 400, idle 438, idim 476,
        // orient 514, draw 552, series 590, sides 628, safe 666)
        SettingsSections.Rect4 dark =
                s.rect(SettingsSections.ID_THEME_DARK);
        assertEquals(857f, dark.x, EPS);    // 1000 - 2*67.5 - 8
        assertEquals(286f, dark.y, EPS);
        assertEquals(67.5f, dark.w, EPS);
        assertEquals(30f, dark.h, EPS);
        assertEquals(932.5f,
                s.rect(SettingsSections.ID_THEME_LIGHT).x, EPS);
        assertEquals(400f,
                s.rect(SettingsSections.ID_SOFF_0).y, EPS);
        assertEquals(700.7f,
                s.rect(SettingsSections.ID_SOFF_0).x, EPS); // 1000-5*53.46-32
        assertEquals(666f, s.rect(SettingsSections.ID_SAFE_0).y, EPS);

        // every labelled row stays single-line at the reference grid:
        // the resolved label centre equals what the old draw code
        // derived from the rect (rect.y + pillH/2) — draw and layout
        // read the same number as before
        for (int[] ids : ROW_IDS) {
            SettingsSections.Rect4 anchor = s.rect(ids[0]);
            assertEquals("row " + ids[0] + " single-line label centre",
                    anchor.y + s.pillH / 2f, s.labelCy(ids[0]), EPS);
        }
    }

    // ---------------------------------------------------- phone floors

    /**
     * The reported bug case: a 720 px-wide portrait phone at density
     * 2.0. The old width-only scale gave u = 0.70 (fLabel 9.1 px =
     * 4.6 dp physical — illegible); the density-normalised scale gives
     * u = 2.0, so every glyph renders at its reference-grid physical
     * size and the controls meet the 40 dp touch floors.
     */
    @Test
    public void phonePortraitMeetsPhysicalMinimums() {
        WidthPaint pPillTx = new WidthPaint();
        WidthPaint pTx = new WidthPaint();
        SettingsSections s = layout(720, 2.0f, pPillTx, pTx, ruIn());

        assertEquals(2.0f, s.u, EPS);   // max(density, 720/1024)
        // discriminating: the old width-only scale gave 13 * 0.703
        assertTrue("label must outgrow the old width-only size",
                s.fLabel > 13f * (720f / 1024f));
        // physical size of every glyph >= the reference-grid design
        assertTrue("fLabel physical dp", s.fLabel / 2.0f >= 13f);
        assertTrue("fTitle physical dp", s.fTitle / 2.0f >= 12f);
        assertEquals(26f, s.fLabel, EPS);
        assertEquals(24f, s.fTitle, EPS);
        // touch floors: 40 dp physical on the controls
        assertEquals(80f, s.inputH, EPS);
        assertEquals(80f, s.pillH, EPS);
        assertEquals(80f, s.sliderRowH, EPS);
        assertTrue("inputH dp", s.inputH / 2.0f >= 40f);
        assertTrue("pillH dp", s.pillH / 2.0f >= 40f);
        assertTrue("sliderRowH dp", s.sliderRowH / 2.0f >= 40f);
        // slider: thumb never below the design diameter, hit band >= 40 dp
        assertEquals(20f, s.thumbR, EPS);
        assertTrue("thumb physical diameter dp",
                2f * s.thumbR / 2.0f >= 14f);
        assertEquals(40f, s.sliderHitV, EPS);
        assertTrue("slider band dp", 2f * s.sliderHitV / 2.0f >= 40f);
        assertTrue("band covers the thumb overhang",
                s.sliderHitH >= s.thumbR);
        assertEquals(48f, s.x0, EPS);
        assertEquals(624f, s.innerW, EPS);
    }

    /**
     * The density-1 freeze: px == dp on a density-1 display, so the
     * reference design stays authoritative there — the width ratio
     * still scales (u >= w/1024, never below the old value), but the
     * physical touch floors do not fire (their dp values would exceed
     * the frozen design sizes, e.g. inputH 34 < 40).
     */
    @Test
    public void densityOneKeepsDesignSizes() {
        WidthPaint pPillTx = new WidthPaint();
        WidthPaint pTx = new WidthPaint();
        SettingsSections s = layout(720, 1.0f, pPillTx, pTx, ruIn());

        assertEquals(1.0f, s.u, EPS);   // max(1, 0.703): the floor lifts
        assertEquals(13f, s.fLabel, EPS);
        assertEquals(34f, s.inputH, EPS);
        assertEquals(30f, s.pillH, EPS);
        assertEquals(30f, s.sliderRowH, EPS);
        assertEquals(7f, s.thumbR, EPS);
        assertEquals(12f, s.sliderHitV, EPS);
        assertEquals(8f, s.sliderHitH, EPS);
    }

    // ---------------------------------------------------- no overflow

    /**
     * The narrow-portrait rows: with the physical sizes the fixed-count
     * groups no longer fit beside their labels (RU «Ориентация» quint
     * ~1150 px of pills at 720/2.0 against innerW 624). Every row must
     * either fit on the label's line (clear of the label band) or
     * stack — and in both cases the pills stay inside the card and
     * never overlap each other.
     */
    @Test
    public void phonePortraitRowsNeverOverflow() {
        assertRowsContain("720@2.0", layout(720, 2.0f, new WidthPaint(),
                new WidthPaint(), ruIn()));
        // a realistic 360 dp-wide portrait phone (1080 px @ 3x)
        assertRowsContain("1080@3.0", layout(1080, 3.0f, new WidthPaint(),
                new WidthPaint(), ruIn()));
    }

    private void assertRowsContain(String tag, SettingsSections s) {
        WidthPaint p = new WidthPaint();
        p.setTextSize(s.fLabel);   // the row labels measure at fLabel
        float cardTop = s.cardTop(1);
        float cardBottom = cardTop + s.cardH(1);
        float left = s.x0;
        float right = s.x0 + s.innerW;
        int stacked = 0;
        for (int r = 0; r < ROW_IDS.length; r++) {
            int[] ids = ROW_IDS[r];
            // every pill inside the card, horizontally and vertically
            for (int id : ids) {
                SettingsSections.Rect4 rect = s.rect(id);
                assertTrue(tag + " pill " + id + " left edge",
                        rect.x >= left - EPS);
                assertTrue(tag + " pill " + id + " right edge",
                        rect.x + rect.w <= right + EPS);
                assertTrue(tag + " pill " + id + " top edge",
                        rect.y >= cardTop - EPS);
                assertTrue(tag + " pill " + id + " bottom edge",
                        rect.y + rect.h <= cardBottom + EPS);
            }
            // pills sharing a visual line never overlap
            for (int i = 0; i < ids.length; i++) {
                for (int j = i + 1; j < ids.length; j++) {
                    SettingsSections.Rect4 a = s.rect(ids[i]);
                    SettingsSections.Rect4 b = s.rect(ids[j]);
                    boolean sameLine = a.y < b.y + b.h && b.y < a.y + a.h;
                    if (sameLine) {
                        assertTrue(tag + " row " + r + " pills disjoint",
                                a.x + a.w <= b.x + EPS
                                        || b.x + b.w <= a.x + EPS);
                    }
                }
            }
            // the label either shares the anchor's line — clear of the
            // pill band — or sits on its own line above every pill
            float lcy = s.labelCy(ids[0]);
            boolean sameLine = lcy >= s.rect(ids[0]).y - EPS
                    && lcy <= s.rect(ids[0]).y + s.pillH + EPS;
            if (sameLine) {
                float labelW = p.measureText(ROW_LABELS[r], 0,
                        ROW_LABELS[r].length());
                assertTrue(tag + " row " + r + " label clears the pills",
                        s.x0 + labelW + 12f * s.u <= s.rect(ids[0]).x
                                + EPS);
            } else {
                stacked++;
                float minY = Float.MAX_VALUE;
                for (int id : ids) {
                    minY = Math.min(minY, s.rect(id).y);
                }
                assertTrue(tag + " row " + r + " stacked label above pills",
                        lcy + s.fLabel <= minY + EPS);
            }
        }
        // discriminating: at these sizes the RU strings force both
        // paths — the orientation quint stacks, the theme pair fits
        assertTrue(tag + " orientation quint must stack",
                s.labelCy(SettingsSections.ID_ORIENT_AUTO)
                        < s.rect(SettingsSections.ID_ORIENT_AUTO).y);
        assertEquals(tag + " theme pair must stay single-line",
                s.rect(SettingsSections.ID_THEME_DARK).y
                        + s.pillH / 2f,
                s.labelCy(SettingsSections.ID_THEME_DARK), EPS);
        assertTrue(tag + " at least one row stacks", stacked >= 1);
    }
}
