package org.rigweb.kiosk.ui.settings;

import android.graphics.Paint;

import org.rigweb.kiosk.ui.Draw;
import org.rigweb.kiosk.ui.ScreenFonts;

/**
 * Section/row model of the settings screen (refactor plan §1.5/§3.4,
 * track S): the control IDs, the resolved hit rects, the card tops and
 * heights, and the layout math that fills them all. Moved out of
 * {@link org.rigweb.kiosk.ui.SettingsView} as-is; the facade keeps the
 * ticker-free orchestration (draw order, input dispatch, theme swap) and
 * reads this model for geometry.
 *
 * <p>computeLayout is the only place geometry is resolved (onMeasure
 * path); onDraw and the touch hit-test read the same cache. Allocation
 * happens once per width here, never in the draw path. API ≤ 19.
 */
public final class SettingsSections {

    /** Control ids; every pill/slot/slider maps to exactly one. */
    public static final int ID_URL = 0;
    public static final int ID_SAVE = 1;
    public static final int ID_POLL = 2;
    public static final int ID_WIFI_OPEN = 3;
    public static final int ID_SLIDER = 4;
    public static final int ID_THEME_DARK = 5;
    public static final int ID_THEME_LIGHT = 6;
    public static final int ID_WIN_0 = 7;
    public static final int ID_WIN_1 = 8;
    public static final int ID_WIN_2 = 9;
    public static final int ID_POWER_REBOOT = 10;
    public static final int ID_POWER_SHUTDOWN = 11;
    public static final int ID_NAV_STRATA = 12;
    public static final int ID_NAV_MODELS = 13;
    public static final int ID_KIOSK = 14;
    public static final int ID_SOFF_0 = 15;
    public static final int ID_SOFF_1 = 16;
    public static final int ID_SOFF_2 = 17;
    public static final int ID_SOFF_3 = 18;
    public static final int ID_SOFF_4 = 19;
    public static final int ID_IDLE_DIM_ON = 20;
    public static final int ID_IDLE_DIM_OFF = 21;
    /** Language row pills (E-2): the pair picks the UI dictionary. */
    public static final int ID_LANG_EN = 22;
    public static final int ID_LANG_RU = 23;
    /** Engine-idle dim level pills (user request 2026-12-23): the
     *  quint picks Prefs.IDLE_DIM_CHOICES[idx]. */
    public static final int ID_IDIM_0 = 24;
    public static final int ID_IDIM_1 = 25;
    public static final int ID_IDIM_2 = 26;
    public static final int ID_IDIM_3 = 27;
    public static final int ID_IDIM_4 = 28;
    /** Orientation row pills (user request 2026-12-23): auto / landscape
     *  / portrait; the picked value carries the accent tint. */
    public static final int ID_ORIENT_AUTO = 29;
    public static final int ID_ORIENT_LANDSCAPE = 30;
    public static final int ID_ORIENT_PORTRAIT = 31;
    /** Safe-edge margin row pills (user request 2026-12-23): the quint
     *  picks Prefs.SAFE_MARGIN_CHOICES_DP[idx] (0 = off). */
    public static final int ID_SAFE_0 = 32;
    public static final int ID_SAFE_1 = 33;
    public static final int ID_SAFE_2 = 34;
    public static final int ID_SAFE_3 = 35;
    public static final int ID_SAFE_4 = 36;
    /** Safe-edge sides row pills (user request 2026-12-23, POCO C51):
     *  four independent check pills, each toggles one Prefs.SIDE_* bit —
     *  the margin applies only to the checked sides. */
    public static final int ID_SAFE_TOP = 37;
    public static final int ID_SAFE_BOTTOM = 38;
    public static final int ID_SAFE_LEFT = 39;
    public static final int ID_SAFE_RIGHT = 40;
    /** Second landscape direction (user request 2026-12-23): the
     *  orientation row offers auto plus the four forced directions —
     *  both landscape and both portrait (the cable side on a mounted
     *  phone is a choice in both axes). */
    public static final int ID_ORIENT_LANDSCAPE_REV = 41;
    public static final int ID_ORIENT_PORTRAIT_REV = 42;
    /** Update row pill (user decision 2026-12-23): «проверить и
     *  установить» — a manual check that opens the installer when the
     *  user-mode path has an update. */
    public static final int ID_UPDATE = 43;
    /** Draw-rate row pills (kiosk-perf 0.7.1): auto / 10 Hz / 30 Hz. */
    public static final int ID_DRAW_AUTO = 44;
    public static final int ID_DRAW_10 = 45;
    public static final int ID_DRAW_30 = 46;
    /** Series draw row pills (kiosk-perf 0.7.1): auto / vector / bitmap. */
    public static final int ID_SERIES_AUTO = 47;
    public static final int ID_SERIES_VECTOR = 48;
    public static final int ID_SERIES_BLIT = 49;
    public static final int ID_COUNT = 50;

    /** Checkmark prefix of an enabled side pill (the user asked for
     *  «галочками»); measured with the prefix so the pill widths stay
     *  stable across toggles. */
    public static final String CHECK_PREFIX = "✓ ";

    /** One resolved rectangle; filled in computeLayout, read in onDraw. */
    public static final class Rect4 {
        public float x;
        public float y;
        public float w;
        public float h;
    }

    /**
     * The strings and flags computeLayout measures against. Owned by the
     * facade (loaded once from resources, refreshed on state change);
     * the facade reads the same holders back when it draws, so there is
     * one source of truth per string.
     */
    public static final class In {
        public CharSequence sMsUnit;
        public CharSequence sBrightLabel;
        public CharSequence sBrightValue;
        public CharSequence sThemeDark;
        public CharSequence sThemeLight;
        public CharSequence sLangEn;
        public CharSequence sLangRu;
        public CharSequence sWin0;
        public CharSequence sWin1;
        public CharSequence sWin2;
        public CharSequence sSoff0;
        public CharSequence sSoff1;
        public CharSequence sSoff2;
        public CharSequence sSoff3;
        public CharSequence sSoff4;
        public CharSequence sIdleDimOn;
        public CharSequence sIdleDimOff;
        public CharSequence sIdim0;
        public CharSequence sIdim1;
        public CharSequence sIdim2;
        public CharSequence sIdim3;
        public CharSequence sIdim4;
        public CharSequence sOrient0;
        public CharSequence sOrient1;
        public CharSequence sOrient2;
        public CharSequence sOrient3;
        public CharSequence sOrient4;
        public CharSequence sSafe0;
        public CharSequence sSafe1;
        public CharSequence sSafe2;
        public CharSequence sSafe3;
        public CharSequence sSafe4;
        /** Draw-rate row pills (kiosk-perf 0.7.1). */
        public CharSequence sDraw0;
        public CharSequence sDraw1;
        public CharSequence sDraw2;
        /** Series draw row pills (kiosk-perf 0.7.1). */
        public CharSequence sSeries0;
        public CharSequence sSeries1;
        public CharSequence sSeries2;
        public CharSequence sSidesLabel;
        public CharSequence sSide0;
        public CharSequence sSide1;
        public CharSequence sSide2;
        public CharSequence sSide3;
        public CharSequence sSave;
        public CharSequence sOpenWifi;
        /** Update row pill label (manual check + install). */
        public CharSequence sUpdateCheck;
        public CharSequence sKioskEnable;
        public CharSequence sKioskExit;
        public boolean kioskActive;
        public boolean powerVisible;
    }

    private final Rect4[] rects = new Rect4[ID_COUNT];
    private final float[] cardTop = new float[6];
    private final float[] cardH = new float[6];

    // scale and row geometry, resolved once per width in computeLayout
    public float u;
    public float fTitle;
    public float fLabel;
    public float x0;
    public float innerW;
    public float sliderX;
    public float sliderW;
    public float sliderCy;
    public float wifiRowY;
    public float kioskRowY;
    public float buildRowY;
    public float verRowY;
    /** Update row top (status text left, check pill right). */
    public float updRowY;
    public int sectionCount;
    public int contentH;

    public SettingsSections() {
        for (int i = 0; i < ID_COUNT; i++) {
            rects[i] = new Rect4();
        }
    }

    /**
     * Resolves every rect from the width; the only place geometry is
     * computed, so onDraw and the touch hit-test read the same cache.
     * The paint fields are the facade's shared caches (measurements
     * happen here, drawing later) — mutated in the same order as before.
     */
    public void computeLayout(int w, Paint pPillTx, Paint pTx, In in) {
        u = w / 1024f;
        fTitle = 12f * u;
        fLabel = 13f * u;
        float margin = 12f * u;
        float gap = 10f * u;
        float pad = 12f * u;
        float titleH = 22f * u;
        float inputH = 34f * u;
        pPillTx.setTextSize(fLabel);
        pPillTx.setTypeface(ScreenFonts.bold());
        float pillH = Math.max(30f * u,
                Draw.chipH(pPillTx, Math.max(3f * u, 3f), 0f));
        float rowGap = 8f * u;
        float statusH = 24f * u;
        float sliderRowH = 30f * u;
        x0 = margin + pad;
        innerW = w - 2f * x0;
        pTx.setTypeface(ScreenFonts.regular());
        pTx.setTextSize(fLabel);
        float msW = pTx.measureText(in.sMsUnit, 0, in.sMsUnit.length());

        // pill widths at their draw sizes (they feed the row layouts)
        pPillTx.setTypeface(ScreenFonts.bold());
        pPillTx.setTextSize(fLabel);
        float saveW = pillWidth(pPillTx, in.sSave);
        float wifiOpenW = pillWidth(pPillTx, in.sOpenWifi);
        float themeW = Math.max(pillWidth(pPillTx, in.sThemeDark),
                pillWidth(pPillTx, in.sThemeLight));
        // language row (E-2): uniform pill width = the wider of the two
        // autonyms (English / Русский)
        float langW = Math.max(pillWidth(pPillTx, in.sLangEn),
                pillWidth(pPillTx, in.sLangRu));
        float winW = Math.max(pillWidth(pPillTx, in.sWin0),
                Math.max(pillWidth(pPillTx, in.sWin1),
                        pillWidth(pPillTx, in.sWin2)));
        // screen-off row: uniform pill width = the widest of the five
        // labels (Выкл / 30 с / 1 мин / 2 мин / 5 мин)
        float soffW = Math.max(pillWidth(pPillTx, in.sSoff0),
                Math.max(pillWidth(pPillTx, in.sSoff1),
                        Math.max(pillWidth(pPillTx, in.sSoff2),
                                Math.max(pillWidth(pPillTx, in.sSoff3),
                                        pillWidth(pPillTx, in.sSoff4)))));
        // engine-idle dim row: uniform pill width = the wider of the two
        // labels (Вкл / Выкл)
        float idleW = Math.max(pillWidth(pPillTx, in.sIdleDimOn),
                pillWidth(pPillTx, in.sIdleDimOff));
        // engine-idle dim level row (user request 2026-12-23): uniform
        // pill width = the widest of the five percentage labels
        float dimW = Math.max(pillWidth(pPillTx, in.sIdim0),
                Math.max(pillWidth(pPillTx, in.sIdim1),
                        Math.max(pillWidth(pPillTx, in.sIdim2),
                                Math.max(pillWidth(pPillTx, in.sIdim3),
                                        pillWidth(pPillTx, in.sIdim4)))));
        // orientation row (user request 2026-12-23): uniform pill width =
        // the widest of the five choices (auto + the four forced
        // directions, the 180° pair per axis for the cable side)
        float orientW = Math.max(pillWidth(pPillTx, in.sOrient0),
                Math.max(pillWidth(pPillTx, in.sOrient1),
                        Math.max(pillWidth(pPillTx, in.sOrient2),
                                Math.max(pillWidth(pPillTx, in.sOrient3),
                                        pillWidth(pPillTx, in.sOrient4)))));
        // draw-rate row (kiosk-perf 0.7.1): uniform pill width = the
        // widest of the three choices (auto / 10 Hz / 30 Hz)
        float drawW = Math.max(pillWidth(pPillTx, in.sDraw0),
                Math.max(pillWidth(pPillTx, in.sDraw1),
                        pillWidth(pPillTx, in.sDraw2)));
        // series draw row (kiosk-perf 0.7.1): uniform pill width = the
        // widest of the three choices (auto / vector / bitmap)
        float seriesW = Math.max(pillWidth(pPillTx, in.sSeries0),
                Math.max(pillWidth(pPillTx, in.sSeries1),
                        pillWidth(pPillTx, in.sSeries2)));
        // safe-edge margin row (user request 2026-12-23): uniform pill
        // width = the widest of the five dp labels (Выкл / 12 / 24 / 36 / 48)
        float safeW = Math.max(pillWidth(pPillTx, in.sSafe0),
                Math.max(pillWidth(pPillTx, in.sSafe1),
                        Math.max(pillWidth(pPillTx, in.sSafe2),
                                Math.max(pillWidth(pPillTx, in.sSafe3),
                                        pillWidth(pPillTx, in.sSafe4)))));
        // safe-edge sides row (user request 2026-12-23): uniform pill
        // width = the widest of the four side labels WITH the check
        // prefix, so toggling a pill never shifts its neighbours
        float sideW = Math.max(pillWidth(pPillTx, CHECK_PREFIX + in.sSide0),
                Math.max(pillWidth(pPillTx, CHECK_PREFIX + in.sSide1),
                        Math.max(pillWidth(pPillTx, CHECK_PREFIX + in.sSide2),
                                pillWidth(pPillTx, CHECK_PREFIX
                                        + in.sSide3))));

        int n = 0;
        float y = margin;

        // ------------------------------------------------- connection card
        float h = pad + titleH + inputH + rowGap + inputH + rowGap
                + statusH + rowGap + pillH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        float ry = y + pad + titleH;
        float slotW = innerW - saveW - 8f * u;
        setRect(ID_URL, x0, ry, slotW, inputH);
        setRect(ID_SAVE, x0 + slotW + 8f * u, ry, saveW, inputH);
        ry += inputH + rowGap;
        float pollSlotW = 110f * u;
        // the «мс» unit keeps its own gutter at the card edge so the slot
        // and the unit never clip against each other
        setRect(ID_POLL, x0 + innerW - msW - 8f * u - pollSlotW, ry,
                pollSlotW, inputH);
        ry += inputH + rowGap;
        wifiRowY = ry;
        ry += statusH + rowGap;
        setRect(ID_WIFI_OPEN, x0, ry, wifiOpenW, pillH);
        n++;
        y += h + gap;

        // ----------------------------------------------------- display card
        // rows: brightness slider, theme pair, language pair (E-2),
        // chart-window trio, screen-off quint, engine-idle dim pair,
        // engine-idle dim level quint (user request 2026-12-23),
        // orientation trio, safe-edge sides quart and safe-edge quint
        // (user request 2026-12-23), draw-rate trio and series-draw
        // trio (kiosk-perf 0.7.1) — eleven pill rows under the slider
        h = pad + titleH + sliderRowH + rowGap + pillH + rowGap + pillH
                + rowGap + pillH + rowGap + pillH + rowGap + pillH
                + rowGap + pillH + rowGap + pillH + rowGap + pillH
                + rowGap + pillH + rowGap + pillH
                + rowGap + pillH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        ry = y + pad + titleH;
        sliderCy = ry + sliderRowH / 2f;
        ry += sliderRowH + rowGap;
        setRect(ID_THEME_DARK, x0 + innerW - 2f * themeW - 8f * u, ry,
                themeW, pillH);
        setRect(ID_THEME_LIGHT, x0 + innerW - themeW, ry, themeW, pillH);
        ry += pillH + rowGap;
        // language row (E-2, user decision 2026-12-21): the same
        // right-aligned pill pair shape as the theme row; the selected
        // language carries the accent tint (drawn below)
        setRect(ID_LANG_EN, x0 + innerW - 2f * langW - 8f * u, ry,
                langW, pillH);
        setRect(ID_LANG_RU, x0 + innerW - langW, ry, langW, pillH);
        ry += pillH + rowGap;
        setRect(ID_WIN_0, x0 + innerW - 3f * winW - 2f * 8f * u, ry, winW,
                pillH);
        setRect(ID_WIN_1, x0 + innerW - 2f * winW - 8f * u, ry, winW, pillH);
        setRect(ID_WIN_2, x0 + innerW - winW, ry, winW, pillH);
        ry += pillH + rowGap;
        // screen-off row (REQUIREMENTS 3.2 stage 2): five pills, the
        // selected delay carries the accent tint (drawn below)
        setRect(ID_SOFF_0, x0 + innerW - 5f * soffW - 4f * 8f * u, ry,
                soffW, pillH);
        setRect(ID_SOFF_1, x0 + innerW - 4f * soffW - 3f * 8f * u, ry,
                soffW, pillH);
        setRect(ID_SOFF_2, x0 + innerW - 3f * soffW - 2f * 8f * u, ry,
                soffW, pillH);
        setRect(ID_SOFF_3, x0 + innerW - 2f * soffW - 8f * u, ry,
                soffW, pillH);
        setRect(ID_SOFF_4, x0 + innerW - soffW, ry, soffW, pillH);
        ry += pillH + rowGap;
        // engine-idle dim row (user feature 2026-12-21): the same
        // right-aligned pill pair shape as the theme row; the selected
        // state carries the accent tint (drawn below)
        setRect(ID_IDLE_DIM_ON, x0 + innerW - 2f * idleW - 8f * u, ry,
                idleW, pillH);
        setRect(ID_IDLE_DIM_OFF, x0 + innerW - idleW, ry, idleW, pillH);
        ry += pillH + rowGap;
        // engine-idle dim level row (user request 2026-12-23): five
        // pills like the screen-off row; the selected level carries the
        // accent tint (drawn below)
        setRect(ID_IDIM_0, x0 + innerW - 5f * dimW - 4f * 8f * u, ry,
                dimW, pillH);
        setRect(ID_IDIM_1, x0 + innerW - 4f * dimW - 3f * 8f * u, ry,
                dimW, pillH);
        setRect(ID_IDIM_2, x0 + innerW - 3f * dimW - 2f * 8f * u, ry,
                dimW, pillH);
        setRect(ID_IDIM_3, x0 + innerW - 2f * dimW - 8f * u, ry,
                dimW, pillH);
        setRect(ID_IDIM_4, x0 + innerW - dimW, ry, dimW, pillH);
        ry += pillH + rowGap;
        // orientation row (user request 2026-12-23): five pills like the
        // chart-window row; the picked orientation carries the accent
        // tint
        setRect(ID_ORIENT_AUTO, x0 + innerW - 5f * orientW - 4f * 8f * u,
                ry, orientW, pillH);
        setRect(ID_ORIENT_LANDSCAPE, x0 + innerW - 4f * orientW
                - 3f * 8f * u, ry, orientW, pillH);
        setRect(ID_ORIENT_LANDSCAPE_REV, x0 + innerW - 3f * orientW
                - 2f * 8f * u, ry, orientW, pillH);
        setRect(ID_ORIENT_PORTRAIT, x0 + innerW - 2f * orientW
                - 8f * u, ry, orientW, pillH);
        setRect(ID_ORIENT_PORTRAIT_REV, x0 + innerW - orientW, ry, orientW,
                pillH);
        ry += pillH + rowGap;
        // draw-rate row (kiosk-perf 0.7.1): auto / 10 Hz / 30 Hz — the
        // glide-rate override; the picked pill carries the accent tint
        setRect(ID_DRAW_AUTO, x0 + innerW - 3f * drawW - 2f * 8f * u,
                ry, drawW, pillH);
        setRect(ID_DRAW_10, x0 + innerW - 2f * drawW - 8f * u, ry,
                drawW, pillH);
        setRect(ID_DRAW_30, x0 + innerW - drawW, ry, drawW, pillH);
        ry += pillH + rowGap;
        // series draw row (kiosk-perf 0.7.1): auto / vector / bitmap —
        // the series channel override; the picked pill carries the
        // accent tint
        setRect(ID_SERIES_AUTO, x0 + innerW - 3f * seriesW
                - 2f * 8f * u, ry, seriesW, pillH);
        setRect(ID_SERIES_VECTOR, x0 + innerW - 2f * seriesW - 8f * u,
                ry, seriesW, pillH);
        setRect(ID_SERIES_BLIT, x0 + innerW - seriesW, ry, seriesW,
                pillH);
        ry += pillH + rowGap;
        // safe-edge sides row (user request 2026-12-23): four check
        // pills like the other right-aligned groups; the enabled sides
        // carry the accent tint and the ✓ prefix (drawn below)
        setRect(ID_SAFE_TOP, x0 + innerW - 4f * sideW - 3f * 8f * u, ry,
                sideW, pillH);
        setRect(ID_SAFE_BOTTOM, x0 + innerW - 3f * sideW - 2f * 8f * u,
                ry, sideW, pillH);
        setRect(ID_SAFE_LEFT, x0 + innerW - 2f * sideW - 8f * u, ry,
                sideW, pillH);
        setRect(ID_SAFE_RIGHT, x0 + innerW - sideW, ry, sideW, pillH);
        ry += pillH + rowGap;
        // safe-edge margin row (user request 2026-12-23): five pills like
        // the screen-off row; the picked margin carries the accent tint
        setRect(ID_SAFE_0, x0 + innerW - 5f * safeW - 4f * 8f * u, ry,
                safeW, pillH);
        setRect(ID_SAFE_1, x0 + innerW - 4f * safeW - 3f * 8f * u, ry,
                safeW, pillH);
        setRect(ID_SAFE_2, x0 + innerW - 3f * safeW - 2f * 8f * u, ry,
                safeW, pillH);
        setRect(ID_SAFE_3, x0 + innerW - 2f * safeW - 8f * u, ry, safeW,
                pillH);
        setRect(ID_SAFE_4, x0 + innerW - safeW, ry, safeW, pillH);
        n++;
        y += h + gap;

        // slider span: between the «Яркость» label and its value
        pTx.setTypeface(ScreenFonts.regular());
        pTx.setTextSize(fLabel);
        float labelW = pTx.measureText(in.sBrightLabel, 0,
                in.sBrightLabel.length());
        float valueW = pTx.measureText(in.sBrightValue, 0,
                in.sBrightValue.length());
        sliderX = x0 + labelW + 12f * u;
        sliderW = innerW - labelW - valueW - 24f * u;

        // ------------------------------------------------------ kiosk card
        h = pad + titleH + statusH + rowGap + pillH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        kioskRowY = y + pad + titleH;
        // toggle pill under the status line (user bug 2026-12-20: the
        // canvas redesign left the card status-only); its width follows
        // the state's label through the pillWidth +2u rule
        setRect(ID_KIOSK, x0, kioskRowY + statusH + rowGap,
                pillWidth(pPillTx, in.kioskActive ? in.sKioskExit
                        : in.sKioskEnable), pillH);
        n++;
        y += h + gap;

        // ------------------------------------------ power card (optional)
        if (in.powerVisible) {
            h = pad + titleH + pillH + pad;
            cardTop[n] = y;
            cardH[n] = h;
            ry = y + pad + titleH;
            float half = (innerW - 8f * u) / 2f;
            setRect(ID_POWER_REBOOT, x0, ry, half, pillH);
            setRect(ID_POWER_SHUTDOWN, x0 + half + 8f * u, ry, half, pillH);
            n++;
            y += h + gap;
        }

        // ------------------------------------------------- navigation card
        h = pad + titleH + pillH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        ry = y + pad + titleH;
        float navHalf = (innerW - 8f * u) / 2f;
        setRect(ID_NAV_STRATA, x0, ry, navHalf, pillH);
        setRect(ID_NAV_MODELS, x0 + navHalf + 8f * u, ry, navHalf, pillH);
        n++;
        y += h + gap;

        // ------------------------------------------------------ about card
        // rows: build, app version and the update row (user decision
        // 2026-12-23): status text left, the manual check pill right
        float updW = pillWidth(pPillTx, in.sUpdateCheck);
        h = pad + titleH + statusH + rowGap + statusH + rowGap + pillH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        buildRowY = y + pad + titleH;
        verRowY = buildRowY + statusH + rowGap;
        updRowY = verRowY + statusH + rowGap;
        setRect(ID_UPDATE, x0 + innerW - updW, updRowY, updW, pillH);
        n++;
        y += h + gap;

        sectionCount = n;
        contentH = (int) Math.ceil(y - gap + margin);
    }

    private float pillWidth(Paint pPillTx, CharSequence s) {
        // +2u rule (user decision 2026-12-20): 10u padding per side plus
        // one extra unit, so pill text keeps clear of the pill edge
        return pPillTx.measureText(s, 0, s.length()) + 20f * u + 2f * u;
    }

    private void setRect(int id, float x, float y, float w, float h) {
        Rect4 r = rects[id];
        r.x = x;
        r.y = y;
        r.w = w;
        r.h = h;
    }

    /** The resolved rect of one control (hit-test and draw read it). */
    public Rect4 rect(int id) {
        return rects[id];
    }

    /** Card top edge (section i) — the chrome titles align to it. */
    public float cardTop(int i) {
        return cardTop[i];
    }

    /** Card height (section i) — the chrome card frames use it. */
    public float cardH(int i) {
        return cardH[i];
    }
}
