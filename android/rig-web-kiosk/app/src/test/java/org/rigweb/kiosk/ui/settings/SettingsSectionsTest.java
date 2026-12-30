package org.rigweb.kiosk.ui.settings;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import android.graphics.Paint;
import android.graphics.Typeface;
import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;

/**
 * Geometry regression for the settings screen scale (user report
 * 2026-12-25: phone portrait unusable — first K1: the body scale was
 * width-only, u = w/1024, with no floor and no density term, so a
 * 720 px portrait phone at density 2.0 rendered the 13 px label at
 * 9.1 px = 4.6 dp physical; then variant A of the same user decision,
 * dpi-proportional controls: the controls followed the tablet's
 * physical sizes and felt ~3x too large on a 360-dp phone). Four
 * invariants:
 *
 * <ul>
 * <li>TABLET IDENTITY — at the reference grid (1024x600, density 1.0,
 * the SM-T210-class AVD) every resolved size equals the pre-fix
 * value; the constants below are the old formulas evaluated at u = 1
 * and uC = 1 (uC = clamp((w/density)/1024, 0.7, 1) = 1 there, so the
 * control geometry is bit-identical to K1). Pinned, never edited.</li>
 * <li>TEXT FLOOR (K1) — every glyph sits at its reference-grid
 * physical size (design px x density, u = max(density, w/1024)) on
 * phones too; the control scale never touches the text sizes.</li>
 * <li>CONTROL SCALE (variant A) — the control geometry follows the
 * physical screen width in dp: uC = clamp((w/density)/1024, 0.7, 1);
 * on the 360-dp phones the 0.7 floor binds (the -30% for the big
 * controls), the touch floors scale with it but keep the absolute
 * 24 dp minimum; the clamp bounds and the landscape case are tested
 * separately (no misfire).</li>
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
        in.sScanQr = "Сканировать QR";
        in.sUpdateCheck = "Проверить обновления";
        in.sKioskEnable = "Включить режим киоска";
        in.sKioskExit = "Выйти из режима киоска";
        in.sWakePermOk = "Можно";
        in.sWakePermNeed = "Разрешить";
        in.kioskActive = false;
        in.wakePermGranted = false;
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
     * pillH) pairs); the ONE deliberate exception is the connection
     * card, which grew four rows: the device-secret slot (Auth + TLS
     * milestone, batch V1) added inputH + rowGap = 42 (cardH(0)
     * 192 -> 234), the QR provisioning pill (K13b, user requirement
     * 2026-12-26) added pillH + rowGap = 38 (cardH(0) 234 -> 272), the
     * relay token slot (hub relay plan 2026-12-27 section 8.1) added
     * inputH + rowGap = 42 (cardH(0) 272 -> 314) and the «Режим» row
     * (K22, user requirement 2026-12-26) added statusH + rowGap = 32
     * (cardH(0) 314 -> 346), so everything below shifts by 74 against
     * the K13b pins; the K34 wake-permission pill added rowGap + pillH
     * = 38 to the kiosk card (cardH(2) 108 -> 146, 2026-12-28), so
     * everything below it shifts by 38 against the K22 pins. contentH =
     * the accumulation 12 + (346+10) + (494+10) + (146+10) + (76+10) +
     * (140+10) - 10 + 12 = 1266.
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

        // cards: tops, heights, count, content height (the connection
        // card carries the device-secret row since batch V1 (+42), the
        // QR provisioning pill since K13b (+38), the relay token row
        // since the hub relay plan (+42) and the «Режим» row since K22
        // (+32); the kiosk card carries the wake-permission pill since
        // K34 (+38))
        assertEquals(5, s.sectionCount);
        assertEquals(12f, s.cardTop(0), EPS);
        assertEquals(368f, s.cardTop(1), EPS);
        assertEquals(872f, s.cardTop(2), EPS);
        assertEquals(1028f, s.cardTop(3), EPS);
        assertEquals(1114f, s.cardTop(4), EPS);
        assertEquals(346f, s.cardH(0), EPS);
        assertEquals(494f, s.cardH(1), EPS);
        assertEquals(146f, s.cardH(2), EPS);
        assertEquals(76f, s.cardH(3), EPS);
        assertEquals(140f, s.cardH(4), EPS);
        assertEquals(1266, s.contentH);

        // row anchors and the slider span
        assertEquals(284f, s.wifiRowY, EPS);
        assertEquals(906f, s.kioskRowY, EPS);
        assertEquals(1148f, s.buildRowY, EPS);
        assertEquals(1180f, s.verRowY, EPS);
        assertEquals(1212f, s.updRowY, EPS);
        assertEquals(417f, s.sliderCy, EPS);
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
        // device secret slot (Auth + TLS milestone, batch V1): the
        // full-width row under the URL row (y = 46 + 34 + 8)
        SettingsSections.Rect4 auth =
                s.rect(SettingsSections.ID_AUTH_SECRET);
        assertEquals(24f, auth.x, EPS);
        assertEquals(88f, auth.y, EPS);
        assertEquals(976f, auth.w, EPS);    // the full inner width
        assertEquals(34f, auth.h, EPS);
        // K22 row anchors: the marker band sits right under the URL
        // row (drawn only while pending — the identity runs without
        // it), the always-visible «Режим» row right under the relay
        // slot (y = 130 + 34 + 8)
        assertEquals(88f, s.connMarkerRowY, EPS);
        assertEquals(172f, s.authModeRowY, EPS);

        // relay token slot (hub relay plan 2026-12-27 section 8.1): the
        // full-width row under the device-secret slot (y = 88 + 34 + 8),
        // same shape as the secret slot above
        SettingsSections.Rect4 relay =
                s.rect(SettingsSections.ID_RELAY_TOKEN);
        assertEquals(24f, relay.x, EPS);
        assertEquals(130f, relay.y, EPS);
        assertEquals(976f, relay.w, EPS);
        assertEquals(34f, relay.h, EPS);

        // QR provisioning pill (K13b): right-aligned under the «Режим»
        // row; the stub measures «Сканировать QR» as 13*0.5 em + 1
        // space = 6.8 em * fLabel 13 = 88.4, plus the 22 pill padding
        // (u = uC = 1) -> w 110.4 at x = 24 + 976 - 110.4
        SettingsSections.Rect4 scanQr =
                s.rect(SettingsSections.ID_SCAN_QR);
        assertEquals(889.6f, scanQr.x, EPS);
        assertEquals(204f, scanQr.y, EPS);  // 172 + 24 + 8 («Режим» row)
        assertEquals(110.4f, scanQr.w, EPS);
        assertEquals(30f, scanQr.h, EPS);   // pillH

        // display card rows at their old single-line positions
        // (theme 440, lang 478, win 516, soff 554, idle 592, idim 630,
        // orient 668, draw 706, series 744, sides 782, safe 820 — all
        // shifted +42 by the secret row, +38 by the QR pill row, +42 by
        // the relay token row and +32 by the «Режим» row)
        SettingsSections.Rect4 dark =
                s.rect(SettingsSections.ID_THEME_DARK);
        assertEquals(857f, dark.x, EPS);    // 1000 - 2*67.5 - 8
        assertEquals(440f, dark.y, EPS);
        assertEquals(67.5f, dark.w, EPS);
        assertEquals(30f, dark.h, EPS);
        assertEquals(932.5f,
                s.rect(SettingsSections.ID_THEME_LIGHT).x, EPS);
        assertEquals(554f,
                s.rect(SettingsSections.ID_SOFF_0).y, EPS);
        assertEquals(700.7f,
                s.rect(SettingsSections.ID_SOFF_0).x, EPS); // 1000-5*53.46-32
        assertEquals(820f, s.rect(SettingsSections.ID_SAFE_0).y, EPS);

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

    /**
     * K22 A: the transient «connection changed» marker grows the
     * connection card by exactly one status band (statusH + rowGap =
     * 32 at the reference grid) between the URL row and the secret
     * slot, and every row below shifts with it; spending the flag
     * (Save) returns the card to its identity geometry — the marker
     * never leaves a hole behind.
     */
    @Test
    public void connectionChangedMarkerGrowsCard() {
        WidthPaint pPillTx = new WidthPaint();
        WidthPaint pTx = new WidthPaint();
        SettingsSections.In in = ruIn();
        in.connChanged = true;
        SettingsSections s = layout(1024, 1.0f, pPillTx, pTx, in);

        // the card and everything below it grew by one band
        assertEquals(378f, s.cardH(0), EPS);
        assertEquals(400f, s.cardTop(1), EPS);
        assertEquals(1298, s.contentH);
        // the marker band sits right under the URL row (46 + 34 + 8),
        // the secret slot moved down by the band
        assertEquals(88f, s.connMarkerRowY, EPS);
        assertEquals(120f,
                s.rect(SettingsSections.ID_AUTH_SECRET).y, EPS);
        // the relay slot, the «Режим» row and the QR pill follow the
        // shifted stack
        assertEquals(162f,
                s.rect(SettingsSections.ID_RELAY_TOKEN).y, EPS);
        assertEquals(204f, s.authModeRowY, EPS);
        assertEquals(236f, s.rect(SettingsSections.ID_SCAN_QR).y, EPS);
        assertEquals(316f, s.wifiRowY, EPS);

        // Save spends the flag: the same instance re-resolves to the
        // identity geometry — no leftover band
        in.connChanged = false;
        s.computeLayout(1024, 1.0f, pPillTx, pTx, in);
        assertEquals(346f, s.cardH(0), EPS);
        assertEquals(368f, s.cardTop(1), EPS);
        assertEquals(88f,
                s.rect(SettingsSections.ID_AUTH_SECRET).y, EPS);
        assertEquals(172f, s.authModeRowY, EPS);
    }

    // ---------------------------------------------------- phone floors

    /**
     * The reported bug case under variant A (user decision 2026-12-25,
     * dpi-proportional controls first): a 720 px-wide portrait phone at
     * density 2.0 — 360 dp physical. The TEXT keeps the K1
     * density-normalised scale (u = 2.0: fLabel 26 px = 13 dp — no
     * regression to the old 4.6 dp width-only bug), while the control
     * geometry follows the physical width: uC = clamp(360/1024, 0.7,
     * 1.0) = 0.7 — the floor binds (360/1024 = 0.35), which lands
     * exactly on the -30% for the big controls: the 40 dp floors
     * shrink to max(40 x 0.7, 24) = 28 dp and every control dimension
     * scales by 0.7.
     */
    @Test
    public void phonePortraitControlsScaleDown() {
        WidthPaint pPillTx = new WidthPaint();
        WidthPaint pTx = new WidthPaint();
        SettingsSections s = layout(720, 2.0f, pPillTx, pTx, ruIn());

        assertEquals(2.0f, s.u, EPS);   // text scale: max(density, 0.703)
        assertEquals(0.7f, s.uC, EPS);  // floor binds: 360/1024 < 0.7
        // text sizes unchanged vs the K1 density path
        assertTrue("label must outgrow the old width-only size",
                s.fLabel > 13f * (720f / 1024f));
        assertTrue("fLabel physical dp", s.fLabel / 2.0f >= 13f);
        assertTrue("fTitle physical dp", s.fTitle / 2.0f >= 12f);
        assertEquals(26f, s.fLabel, EPS);
        assertEquals(24f, s.fTitle, EPS);
        assertEquals(44f, s.titleH, EPS);
        assertEquals(48f, s.statusH, EPS);
        // big controls: reference floors x 0.7 = 28 dp, absolute 24 dp
        // minimum respected (the design terms stay below: 34/30 x u x
        // uC = 47.6/42 px < 56 px)
        assertEquals(56f, s.inputH, EPS);
        assertEquals(56f, s.pillH, EPS);
        assertEquals(56f, s.sliderRowH, EPS);
        assertTrue("inputH dp", s.inputH / 2.0f >= 24f);
        assertTrue("pillH dp", s.pillH / 2.0f >= 24f);
        assertTrue("sliderRowH dp", s.sliderRowH / 2.0f >= 24f);
        // thumb + hit band shrink with the control; the band stays
        // >= 24 dp and covers the thumb overhang
        assertEquals(14f, s.thumbR, EPS);
        assertTrue("thumb physical diameter dp",
                2f * s.thumbR / 2.0f >= 14f);
        assertEquals(28f, s.sliderHitV, EPS);
        assertTrue("slider band dp", 2f * s.sliderHitV / 2.0f >= 24f);
        assertTrue("band covers the thumb overhang",
                s.sliderHitH >= s.thumbR);
        // page rhythm stays on the text scale; the card padding and the
        // row gap are control geometry and carry uC
        assertEquals(24f, s.margin, EPS);
        assertEquals(20f, s.gap, EPS);
        assertEquals(16.8f, s.pad, EPS);
        assertEquals(11.2f, s.rowGap, EPS);
        assertEquals(40.8f, s.x0, EPS);
        assertEquals(638.4f, s.innerW, EPS);
    }

    /**
     * The density-1 case under variant A: px == dp on a density-1
     * display, so the TEXT keeps the frozen reference design (u = 1,
     * fLabel 13) — but the controls no longer copy it blindly: they
     * follow the physical width in dp (uC = 720/1024 = 0.703, above
     * the 0.7 floor). The touch floors stay inactive exactly as in K1
     * (the density > 1 gate that keeps the pinned tablet design
     * authoritative — its inputH is 34 px, below any physical floor).
     */
    @Test
    public void densityOneControlsFollowWidthDp() {
        WidthPaint pPillTx = new WidthPaint();
        WidthPaint pTx = new WidthPaint();
        SettingsSections s = layout(720, 1.0f, pPillTx, pTx, ruIn());

        assertEquals(1.0f, s.u, EPS);   // max(1, 0.703): the floor lifts
        assertEquals(720f / 1024f, s.uC, EPS);   // 0.703: above the floor
        assertEquals(13f, s.fLabel, EPS);        // text frozen at design
        assertEquals(23.90625f, s.inputH, EPS);  // 34 x 0.703125
        assertEquals(21.09375f, s.pillH, EPS);  // 30 x 0.703125
        assertEquals(21.09375f, s.sliderRowH, EPS);
        assertEquals(4.921875f, s.thumbR, EPS);
        assertEquals(8.4375f, s.sliderHitV, EPS);
        assertEquals(5.625f, s.sliderHitH, EPS);
    }

    /**
     * The clamp bounds of the control scale (the two tuning knobs): a
     * hypothetical 512-dp-wide device sits below the floor (uC = 0.7 —
     * the controls stop shrinking there and the touch targets stay
     * >= 24 dp); a 1280-dp device sits above the cap (uC = 1.0 — the
     * controls equal the K1 u-only values, wider screens keep the
     * reference proportions).
     */
    @Test
    public void controlScaleClampBounds() {
        // 512 dp wide: 1024 px at density 2.0
        SettingsSections narrow = layout(1024, 2.0f, new WidthPaint(),
                new WidthPaint(), ruIn());
        assertEquals(0.7f, narrow.uC, EPS);
        assertEquals(56f, narrow.inputH, EPS);   // max(28, 24) x 2
        assertEquals(56f, narrow.pillH, EPS);
        assertEquals(56f, narrow.sliderRowH, EPS);
        assertTrue("narrow inputH dp", narrow.inputH / 2.0f >= 24f);

        // 1280 dp wide: 2560 px at density 2.0 — u = max(2, 2.5) = 2.5
        SettingsSections wide = layout(2560, 2.0f, new WidthPaint(),
                new WidthPaint(), ruIn());
        assertEquals(1.0f, wide.uC, EPS);
        assertEquals(2.5f, wide.u, EPS);
        assertEquals(85f, wide.inputH, EPS);   // 34 x 2.5 design dominates
        assertEquals(80f, wide.pillH, EPS);    // floor max(40, 24) x 2
        assertEquals(80f, wide.sliderRowH, EPS);
        assertEquals(20f, wide.thumbR, EPS);
        assertEquals(40f, wide.sliderHitV, EPS);
    }

    /**
     * Landscape sanity (the reduction must never misfire): the same
     * phone rotated — 1440 px wide at density 2.0 — gives uC = 720/1024
     * = 0.703, between the floor and the cap: the controls follow the
     * wider physical screen proportionally, the text stays at the K1
     * scale and every target stays >= 24 dp. No separate portrait gate
     * exists: the formula degrades to uC = 1.0 as the screen approaches
     * the 1024-dp reference width (the landscape tablet).
     */
    @Test
    public void phoneLandscapeScalesProportionally() {
        WidthPaint pPillTx = new WidthPaint();
        WidthPaint pTx = new WidthPaint();
        SettingsSections s = layout(1440, 2.0f, pPillTx, pTx, ruIn());

        assertEquals(720f / 1024f, s.uC, EPS);   // 0.703125
        assertEquals(2.0f, s.u, EPS);            // max(2, 1.40625)
        assertEquals(26f, s.fLabel, EPS);        // text unchanged
        assertEquals(24f, s.fTitle, EPS);
        // floor = max(40 x 0.703125, 24) x 2 = 56.25 px = 28.125 dp;
        // the design terms (34 x 2 x 0.703 = 47.8 px) stay below it
        assertEquals(56.25f, s.inputH, EPS);
        assertEquals(56.25f, s.pillH, EPS);
        assertEquals(56.25f, s.sliderRowH, EPS);
        assertTrue("inputH dp", s.inputH / 2.0f >= 24f);
        assertEquals(14.0625f, s.thumbR, EPS);   // max(9.84, 14.06)
        assertEquals(28.125f, s.sliderHitV, EPS);
        assertTrue("slider band dp", 2f * s.sliderHitV / 2.0f >= 24f);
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
                // the single-line gutter is control geometry: 12 x u x
                // uC (variant A), the same number pillRow resolved
                assertTrue(tag + " row " + r + " label clears the pills",
                        s.x0 + labelW + 12f * s.u * s.uC <= s.rect(ids[0]).x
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
