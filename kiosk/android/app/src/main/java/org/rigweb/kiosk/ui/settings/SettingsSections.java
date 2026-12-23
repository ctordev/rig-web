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
    public static final int ID_COUNT = 29;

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
        public CharSequence sSave;
        public CharSequence sOpenWifi;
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
        // engine-idle dim level quint (user request 2026-12-23)
        h = pad + titleH + sliderRowH + rowGap + pillH + rowGap + pillH
                + rowGap + pillH + rowGap + pillH + rowGap + pillH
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
        h = pad + titleH + statusH + rowGap + statusH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        buildRowY = y + pad + titleH;
        verRowY = buildRowY + statusH + rowGap;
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
