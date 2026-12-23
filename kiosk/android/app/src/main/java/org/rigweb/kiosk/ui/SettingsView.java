package org.rigweb.kiosk.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.kiosk.ui.settings.SettingsChrome;
import org.rigweb.kiosk.ui.settings.SettingsInput;
import org.rigweb.kiosk.ui.settings.SettingsSections;

/**
 * Settings screen body (REQUIREMENTS 2.4 + 3.x), redrawn 2026-12-20 in the
 * app's canvas language: cards from {@link Draw#card}, pills carrying the
 * +2u width rule (user decision 2026-12-20), Noto Sans via
 * {@link ScreenFonts}, every color from {@link Theme} — the same rhythm as
 * the dashboard and the Strata page.
 *
 * <p>Why canvas and not the old XML layout: the XML screen styled nothing
 * itself and leaned on the Holo widget defaults, so Kiosk_Light (which
 * overrides only four attributes) could never reach the buttons, inputs and
 * the seek bar — the screen stayed in the dark scheme on every theme switch.
 * Drawing everything here removes that whole class of bug: the palette is
 * read at draw time, {@link #setThemeMode} swaps it instantly with no
 * recreate(), and the two text inputs stay real {@link EditText} children
 * (keyboard, IME actions) placed over the drawn input slots.
 *
 * <p>Since the refactor-plan track S this view is the facade/orchestrator:
 * the section model and layout math live in {@link SettingsSections}, the
 * canvas primitives in {@link SettingsChrome} and the touch stream in
 * {@link SettingsInput} (all in {@code ui.settings}). What stays here:
 * the widget lifecycle (the two EditText children and their no-auto-IME
 * opt-in), the cached strings and paints, the public setters, the theme
 * swap and the draw order.
 *
 * <p>Rules honoured: zero allocations in onDraw (paints, rects and strings
 * are cached; layout math lives in {@link SettingsSections#computeLayout}),
 * API ≤19 outside {@link UiCompat}, section labels follow the picked
 * dictionary (strings_settings.xml + values-ru, E-2).
 */
public class SettingsView extends FrameLayout
        implements SettingsInput.Host {

    /** Callbacks into the hosting activity; every control maps to one. */
    public interface Listener {
        void onOpenWifi();

        void onSaveUrl();

        void onThemePick(String mode);

        /** Language row pill pair (E-2): Prefs.LANG_EN / Prefs.LANG_RU;
         *  the activity persists, re-applies ui.Lang and reloads the
         *  strings in place (no recreate). */
        void onLanguagePick(String lang);

        void onChartWindow(int idx);

        /** Live brightness while the slider drags, 0.05..1.0. */
        void onBrightness(float frac);

        void onPower(String action);

        /** Kiosk card pill: enable (flag off) or exit (flag on). */
        void onKioskToggle();

        /** Display card pill: screen-off delay index into
         *  Prefs.SCREEN_OFF_CHOICES_MS (0 = «Выкл», stage 2 disabled). */
        void onScreenOff(int idx);

        /** Display card pill pair: engine-idle dim on/off
         *  (Prefs.idleDimEnabled, default on; the dashboard/Strata
         *  policies read it on every tick, so the change applies live). */
        void onIdleDimPick(boolean enabled);

        /** Display card pill quint: engine-idle dim level index into
         *  Prefs.IDLE_DIM_CHOICES (user request 2026-12-23; the policy
         *  reads it on every tick, so the change applies live — and it
         *  still applies min(level, brightness), never raising the
         *  screen above the user value). */
        void onIdleDimLevel(int idx);

        void onOpenStrata();

        void onOpenModels();
    }

    private Listener listener;

    private Theme theme;
    private String themeMode;
    /** Prefs.LANG_EN / Prefs.LANG_RU: which pill pair carries the tint;
     *  re-read from Prefs on every {@link #reloadStrings()}. */
    private String lang;

    // cached paints (configured per draw; never reallocated)
    private final Paint pBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pCard = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pSlot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pPillBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pPillTx = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTx = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTxTitle = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pThumb = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pThumbRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDot = new Paint(Paint.ANTI_ALIAS_FLAG);

    // cached label strings (built once / on state change, never in onDraw)
    private CharSequence sTitleConnection;
    private CharSequence sTitleDisplay;
    private CharSequence sTitleKiosk;
    private CharSequence sTitlePower;
    private CharSequence sTitleNav;
    private CharSequence sTitleAbout;
    private CharSequence sPollLabel;
    private CharSequence sThemeLabel;
    private CharSequence sLangLabel;
    private CharSequence sWinLabel;
    private CharSequence sScreenOffLabel;
    private CharSequence sIdleDimLabel;
    private CharSequence sIdleDimLevelLabel;
    private CharSequence sPowerReboot;
    private CharSequence sPowerShutdown;
    private CharSequence sNavStrata;
    private CharSequence sNavModels;
    private CharSequence sWifi;
    private CharSequence sKiosk;
    private CharSequence sBuild;
    private CharSequence sVersion;

    // strings the layout measures against (single source: the model reads
    // the same holders the draw path reads)
    private final SettingsSections.In in = new SettingsSections.In();

    private final SettingsSections sections = new SettingsSections();
    private final SettingsChrome chrome;
    private final SettingsInput input;

    private int chartWindow;
    private int brightPct = 87;
    private int screenOffIdx;
    private boolean idleDimOn;
    private int idleDimIdx;
    private boolean wifiOk;
    private boolean wifiKnown;
    private boolean kioskActive;
    private boolean kioskKnown;
    private boolean powerVisible;

    // ------------------------------------------------------------- inputs

    private final EditText urlEdit;
    private final EditText pollEdit;

    public SettingsView(Context ctx) {
        super(ctx);
        // ViewGroup skips onDraw while willNotDraw is set (its default with
        // no background); the whole screen is canvas-drawn, so opt in.
        setWillNotDraw(false);
        ScreenFonts.ensure(ctx);
        theme = Theme.get(Prefs.theme(ctx));
        themeMode = Prefs.theme(ctx);
        chartWindow = Prefs.chartWindow(ctx);
        brightPct = SettingsInput.clampPct(
                Math.round(Prefs.brightness(ctx) * 100f));
        screenOffIdx = Prefs.screenOffIndex(Prefs.screenOffMs(ctx));
        idleDimOn = Prefs.idleDimEnabled(ctx);
        idleDimIdx = Prefs.idleDimIndex(Prefs.idleDimLevel(ctx));
        readStrings();

        chrome = new SettingsChrome(pBg, pCard, pBorder, pSlot, pPillBg,
                pPillTx, pTx, pTxTitle, pDot, pTrack, pFill, pThumb,
                pThumbRing, sections);
        input = new SettingsInput(this, sections, this);

        urlEdit = newInput(ctx, InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        urlEdit.setHint(ctx.getString(R.string.settings_url_hint));
        urlEdit.setSingleLine(true);
        addView(urlEdit);
        pollEdit = newInput(ctx, InputType.TYPE_CLASS_NUMBER);
        pollEdit.setSingleLine(true);
        addView(pollEdit);
        // Focus sink for the screen: a pill press (or the activity on
        // resume) parks focus here so no field keeps the keyboard up.
        setFocusableInTouchMode(true);
    }

    private static String caps(String s) {
        return s.toUpperCase();
    }

    /**
     * Re-reads every localized string into the cached fields and the
     * measured holders (E-2). Called from the constructor and from
     * {@link #reloadStrings()}; getString never runs in the draw path.
     */
    private void readStrings() {
        Context ctx = getContext();
        sTitleConnection = caps(ctx.getString(R.string.settings_sec_connection));
        sTitleDisplay = caps(ctx.getString(R.string.settings_sec_display));
        sTitleKiosk = caps(ctx.getString(R.string.settings_sec_kiosk));
        sTitlePower = caps(ctx.getString(R.string.settings_sec_power));
        sTitleNav = caps(ctx.getString(R.string.settings_sec_navigation));
        sTitleAbout = caps(ctx.getString(R.string.settings_sec_about));
        sPollLabel = ctx.getString(R.string.settings_poll_interval);
        in.sMsUnit = ctx.getString(R.string.settings_ms_unit);
        in.sBrightLabel = ctx.getString(R.string.settings_brightness);
        in.sBrightValue = brightLabel(brightPct);
        sThemeLabel = ctx.getString(R.string.settings_theme);
        sLangLabel = ctx.getString(R.string.settings_lang);
        in.sLangEn = ctx.getString(R.string.settings_lang_en);
        in.sLangRu = ctx.getString(R.string.settings_lang_ru);
        sWinLabel = ctx.getString(R.string.settings_chart_window);
        in.sThemeDark = ctx.getString(R.string.settings_theme_dark_label);
        in.sThemeLight = ctx.getString(R.string.settings_theme_light_label);
        in.sSave = ctx.getString(R.string.settings_save);
        in.sOpenWifi = ctx.getString(R.string.settings_open_wifi);
        in.sWin0 = ctx.getString(R.string.dash_win_1);
        in.sWin1 = ctx.getString(R.string.dash_win_5);
        in.sWin2 = ctx.getString(R.string.dash_win_15);
        sPowerReboot = ctx.getString(R.string.settings_power_reboot);
        sPowerShutdown = ctx.getString(R.string.settings_power_shutdown);
        sNavStrata = ctx.getString(R.string.settings_nav_strata);
        sNavModels = ctx.getString(R.string.settings_nav_models);
        sWifi = ctx.getString(R.string.settings_wifi_checking);
        sKiosk = ctx.getString(R.string.settings_kiosk_status_inactive);
        in.sKioskEnable = ctx.getString(R.string.settings_kiosk_enable);
        in.sKioskExit = ctx.getString(R.string.settings_kiosk_exit);
        sScreenOffLabel = ctx.getString(R.string.settings_screen_off);
        in.sSoff0 = ctx.getString(R.string.settings_screenoff_disabled);
        in.sSoff1 = ctx.getString(R.string.settings_screenoff_30s);
        in.sSoff2 = ctx.getString(R.string.settings_screenoff_1m);
        in.sSoff3 = ctx.getString(R.string.settings_screenoff_2m);
        in.sSoff4 = ctx.getString(R.string.settings_screenoff_5m);
        sIdleDimLabel = ctx.getString(R.string.settings_idle_dim);
        in.sIdleDimOn = ctx.getString(R.string.settings_idle_dim_on);
        in.sIdleDimOff = ctx.getString(R.string.settings_idle_dim_off);
        sIdleDimLevelLabel = ctx.getString(R.string.settings_idle_dim_level);
        in.sIdim0 = ctx.getString(R.string.settings_idle_dim_5);
        in.sIdim1 = ctx.getString(R.string.settings_idle_dim_10);
        in.sIdim2 = ctx.getString(R.string.settings_idle_dim_15);
        in.sIdim3 = ctx.getString(R.string.settings_idle_dim_20);
        in.sIdim4 = ctx.getString(R.string.settings_idle_dim_30);
        sBuild = ctx.getString(R.string.settings_about_build_unknown);
        sVersion = ctx.getString(R.string.settings_version_format, "?");
        // the activity always pushes the live state right after a
        // reload (relanguage), so the defaults above never stick
        lang = Prefs.language(ctx);
    }

    /**
     * Language switch without recreate (E-2): re-read every string, then
     * re-measure — the pill widths follow the new labels, so the layout
     * runs again before the next draw. State (slider, selections) is
     * untouched.
     */
    public void reloadStrings() {
        readStrings();
        requestLayout();
        invalidate();
    }

    private EditText newInput(Context ctx, int inputType) {
        EditText e = new EditText(ctx);
        e.setInputType(inputType);
        e.setBackgroundColor(0);
        e.setGravity(Gravity.CENTER_VERTICAL);
        e.setTypeface(ScreenFonts.regular());
        // No auto-keyboard when the screen opens (user report 2026-12-20):
        // the field starts out of touch-focus, so the first focus search
        // cannot pick it and raise the IME. A tap opts it in (focus + IME);
        // returning false lets the default touch handling place the cursor.
        e.setFocusableInTouchMode(false);
        e.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    v.setFocusableInTouchMode(true);
                    v.requestFocus();
                    InputMethodManager imm = (InputMethodManager) v.getContext()
                            .getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) {
                        imm.showSoftInput(v,
                                InputMethodManager.SHOW_IMPLICIT);
                    }
                }
                return false;
            }
        });
        return e;
    }

    private CharSequence brightLabel(int pct) {
        return getContext().getString(R.string.settings_brightness_format, pct);
    }

    // ------------------------------------------------------ public surface

    public void setListener(Listener l) {
        listener = l;
        input.setListener(l);
    }

    public void setUrls(String url, long pollMs) {
        urlEdit.setText(url);
        pollEdit.setText(String.valueOf(pollMs));
    }

    public EditText urlEdit() {
        return urlEdit;
    }

    public EditText pollEdit() {
        return pollEdit;
    }

    public String urlText() {
        return urlEdit.getText().toString();
    }

    public String pollText() {
        return pollEdit.getText().toString();
    }

    /** Swaps the palette at draw time; instant, no recreate (bug fix). */
    public void setThemeMode(String mode) {
        if (mode == null || mode.equals(themeMode)) {
            return;
        }
        themeMode = mode;
        theme = Theme.get(mode);
        styleInputs();
        invalidate();
    }

    public String themeMode() {
        return themeMode;
    }

    public void setChartWindow(int idx) {
        if (idx == chartWindow) {
            return;
        }
        chartWindow = idx;
        invalidate();
    }

    /** Selection state of the screen-off row (settings -> activity). */
    public void setScreenOff(int idx) {
        if (idx == screenOffIdx) {
            return;
        }
        screenOffIdx = idx;
        invalidate();
    }

    /** Selection state of the engine-idle dim row (settings -> activity). */
    public void setIdleDim(boolean on) {
        if (on == idleDimOn) {
            return;
        }
        idleDimOn = on;
        invalidate();
    }

    /** Selection state of the engine-idle dim level row
     *  (settings -> activity). */
    public void setIdleDimLevel(int idx) {
        if (idx == idleDimIdx) {
            return;
        }
        idleDimIdx = idx;
        invalidate();
    }

    public void setBrightnessPct(int pct) {
        pct = SettingsInput.clampPct(pct);
        if (pct == brightPct) {
            return;
        }
        brightPct = pct;
        in.sBrightValue = brightLabel(pct);
        invalidate();
    }

    public void setWifiStatus(boolean connected, CharSequence text) {
        wifiOk = connected;
        wifiKnown = true;
        sWifi = text;
        invalidate();
    }

    public void setKioskStatus(boolean active, CharSequence text) {
        boolean flip = active != kioskActive;
        kioskActive = active;
        in.kioskActive = active;
        kioskKnown = true;
        sKiosk = text;
        if (flip) {
            requestLayout();   // the toggle pill label (and width) follows the state
        }
        invalidate();
    }

    public void setPowerVisible(boolean visible) {
        if (visible == powerVisible) {
            return;
        }
        powerVisible = visible;
        in.powerVisible = visible;
        requestLayout();
        invalidate();
    }

    public void setAbout(CharSequence build, CharSequence version) {
        sBuild = build;
        sVersion = version;
        invalidate();
    }

    // ------------------------------------------- SettingsInput.Host surface

    @Override
    public int brightnessPct() {
        return brightPct;
    }

    @Override
    public boolean powerShown() {
        return powerVisible;
    }

    /** Slider drag landed on a new percent: state, label, listener. */
    @Override
    public void applyBrightnessDrag(int pct) {
        brightPct = pct;
        in.sBrightValue = brightLabel(pct);
        invalidate();
        if (listener != null) {
            listener.onBrightness(pct / 100f);
        }
    }

    private void styleInputs() {
        urlEdit.setTextColor(theme.text);
        urlEdit.setHintTextColor(theme.textFaint);
        urlEdit.setTextSize(TypedValue.COMPLEX_UNIT_PX, sections.fLabel);
        pollEdit.setTextColor(theme.text);
        pollEdit.setHintTextColor(theme.textFaint);
        pollEdit.setTextSize(TypedValue.COMPLEX_UNIT_PX, sections.fLabel);
    }

    // ------------------------------------------------------------- layout

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        sections.computeLayout(w, pPillTx, pTx, in);
        setMeasuredDimension(w, sections.contentH);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        styleInputs();
        SettingsSections.Rect4 s = sections.rect(SettingsSections.ID_URL);
        urlEdit.layout((int) s.x, (int) s.y, (int) (s.x + s.w),
                (int) (s.y + s.h));
        SettingsSections.Rect4 p = sections.rect(SettingsSections.ID_POLL);
        pollEdit.layout((int) p.x, (int) p.y, (int) (p.x + p.w),
                (int) (p.y + p.h));
    }

    // --------------------------------------------------------------- draw

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float pad = 12f * sections.u;
        float titleH = 22f * sections.u;
        pPillTx.setTextSize(sections.fLabel);
        pPillTx.setTypeface(ScreenFonts.bold());
        float pillH = Math.max(30f * sections.u,
                Draw.chipH(pPillTx, Math.max(3f * sections.u, 3f), 0f));
        float statusH = 24f * sections.u;

        chrome.drawBackground(canvas, theme, w);

        chrome.drawTitle(canvas, theme, 0, sTitleConnection);
        chrome.drawSlot(canvas, theme, SettingsSections.ID_URL);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAVE, in.sSave,
                theme.accentTint, theme.accentText);
        chrome.drawSlot(canvas, theme, SettingsSections.ID_POLL);
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        float pollCy = sections.rect(SettingsSections.ID_POLL).y
                + sections.rect(SettingsSections.ID_POLL).h / 2f;
        float pollBase = Draw.baseline(pTx, pollCy);
        Draw.text(canvas, pTx, sPollLabel,
                sections.rect(SettingsSections.ID_POLL).x - 10f * sections.u
                        - pTx.measureText(sPollLabel, 0, sPollLabel.length()),
                pollBase);
        Draw.textRight(canvas, pTx, in.sMsUnit, sections.x0 + sections.innerW,
                pollBase);
        chrome.drawStatusRow(canvas, theme, sections.wifiRowY,
                wifiKnown && wifiOk, wifiKnown, sWifi);
        chrome.drawPill(canvas, theme, SettingsSections.ID_WIFI_OPEN,
                in.sOpenWifi, theme.card2, theme.textDim);

        chrome.drawTitle(canvas, theme, 1, sTitleDisplay);
        Draw.text(canvas, pTx, in.sBrightLabel, sections.x0,
                Draw.baseline(pTx, sections.sliderCy));
        pTx.setColor(theme.text);
        Draw.textRight(canvas, pTx, in.sBrightValue,
                sections.x0 + sections.innerW, Draw.baseline(pTx,
                        sections.sliderCy));
        chrome.drawSlider(canvas, theme, (brightPct - 5f) / 95f);

        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        float themeCy = sections.rect(SettingsSections.ID_THEME_DARK).y
                + pillH / 2f;
        Draw.text(canvas, pTx, sThemeLabel, sections.x0,
                Draw.baseline(pTx, themeCy));
        boolean darkOn = Prefs.THEME_DARK.equals(themeMode);
        boolean lightOn = Prefs.THEME_LIGHT.equals(themeMode);
        chrome.drawPill(canvas, theme, SettingsSections.ID_THEME_DARK,
                in.sThemeDark, darkOn ? theme.accentTint : theme.card2,
                darkOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_THEME_LIGHT,
                in.sThemeLight, lightOn ? theme.accentTint : theme.card2,
                lightOn ? theme.accentText : theme.textDim);
        // language row (E-2): the theme row's shape and tones — label
        // left, the picked language's pill carries the accent tint
        float langCy = sections.rect(SettingsSections.ID_LANG_EN).y
                + pillH / 2f;
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, sLangLabel, sections.x0,
                Draw.baseline(pTx, langCy));
        boolean enOn = Prefs.LANG_EN.equals(lang);
        boolean ruOn = Prefs.LANG_RU.equals(lang);
        chrome.drawPill(canvas, theme, SettingsSections.ID_LANG_EN,
                in.sLangEn, enOn ? theme.accentTint : theme.card2,
                enOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_LANG_RU,
                in.sLangRu, ruOn ? theme.accentTint : theme.card2,
                ruOn ? theme.accentText : theme.textDim);
        float winCy = sections.rect(SettingsSections.ID_WIN_0).y + pillH / 2f;
        Draw.text(canvas, pTx, sWinLabel, sections.x0,
                Draw.baseline(pTx, winCy));
        chrome.drawPill(canvas, theme, SettingsSections.ID_WIN_0, in.sWin0,
                chartWindow == 0 ? theme.accentTint : theme.card2,
                chartWindow == 0 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_WIN_1, in.sWin1,
                chartWindow == 1 ? theme.accentTint : theme.card2,
                chartWindow == 1 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_WIN_2, in.sWin2,
                chartWindow == 2 ? theme.accentTint : theme.card2,
                chartWindow == 2 ? theme.accentText : theme.textDim);
        float soffCy = sections.rect(SettingsSections.ID_SOFF_0).y + pillH / 2f;
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, sScreenOffLabel, sections.x0,
                Draw.baseline(pTx, soffCy));
        chrome.drawPill(canvas, theme, SettingsSections.ID_SOFF_0, in.sSoff0,
                screenOffIdx == 0 ? theme.accentTint : theme.card2,
                screenOffIdx == 0 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SOFF_1, in.sSoff1,
                screenOffIdx == 1 ? theme.accentTint : theme.card2,
                screenOffIdx == 1 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SOFF_2, in.sSoff2,
                screenOffIdx == 2 ? theme.accentTint : theme.card2,
                screenOffIdx == 2 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SOFF_3, in.sSoff3,
                screenOffIdx == 3 ? theme.accentTint : theme.card2,
                screenOffIdx == 3 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SOFF_4, in.sSoff4,
                screenOffIdx == 4 ? theme.accentTint : theme.card2,
                screenOffIdx == 4 ? theme.accentText : theme.textDim);
        // engine-idle dim row (user feature 2026-12-21): label left, the
        // on/off pill pair right — the theme row's shape and tones
        float idleCy = sections.rect(SettingsSections.ID_IDLE_DIM_ON).y
                + pillH / 2f;
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, sIdleDimLabel, sections.x0,
                Draw.baseline(pTx, idleCy));
        chrome.drawPill(canvas, theme, SettingsSections.ID_IDLE_DIM_ON,
                in.sIdleDimOn, idleDimOn ? theme.accentTint : theme.card2,
                idleDimOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_IDLE_DIM_OFF,
                in.sIdleDimOff, !idleDimOn ? theme.accentTint : theme.card2,
                !idleDimOn ? theme.accentText : theme.textDim);
        // engine-idle dim level row (user request 2026-12-23): label
        // left, the five level pills right — the screen-off row's shape
        float idimCy = sections.rect(SettingsSections.ID_IDIM_0).y
                + pillH / 2f;
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, sIdleDimLevelLabel, sections.x0,
                Draw.baseline(pTx, idimCy));
        chrome.drawPill(canvas, theme, SettingsSections.ID_IDIM_0,
                in.sIdim0, idleDimIdx == 0 ? theme.accentTint : theme.card2,
                idleDimIdx == 0 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_IDIM_1,
                in.sIdim1, idleDimIdx == 1 ? theme.accentTint : theme.card2,
                idleDimIdx == 1 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_IDIM_2,
                in.sIdim2, idleDimIdx == 2 ? theme.accentTint : theme.card2,
                idleDimIdx == 2 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_IDIM_3,
                in.sIdim3, idleDimIdx == 3 ? theme.accentTint : theme.card2,
                idleDimIdx == 3 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_IDIM_4,
                in.sIdim4, idleDimIdx == 4 ? theme.accentTint : theme.card2,
                idleDimIdx == 4 ? theme.accentText : theme.textDim);

        chrome.drawTitle(canvas, theme, 2, sTitleKiosk);
        chrome.drawStatusRow(canvas, theme, sections.kioskRowY,
                kioskKnown && kioskActive, kioskKnown, sKiosk);
        // The toggle pill back in the card (user bug 2026-12-20): accent
        // while off (the save pill's tone), the power buttons' danger
        // tone while on — exiting kiosk is the heavier action.
        if (kioskActive) {
            chrome.drawPill(canvas, theme, SettingsSections.ID_KIOSK,
                    in.sKioskExit, theme.errTint, theme.errText);
        } else {
            chrome.drawPill(canvas, theme, SettingsSections.ID_KIOSK,
                    in.sKioskEnable, theme.accentTint, theme.accentText);
        }

        // card order: connection 0, display 1, kiosk 2, optional power 3,
        // then navigation and about shift right when the power card shows
        int navIdx = powerVisible ? 4 : 3;
        int aboutIdx = powerVisible ? 5 : 4;
        if (powerVisible) {
            chrome.drawTitle(canvas, theme, 3, sTitlePower);
            chrome.drawPill(canvas, theme, SettingsSections.ID_POWER_REBOOT,
                    sPowerReboot, theme.errTint, theme.errText);
            chrome.drawPill(canvas, theme, SettingsSections.ID_POWER_SHUTDOWN,
                    sPowerShutdown, theme.errTint, theme.errText);
        }

        chrome.drawTitle(canvas, theme, navIdx, sTitleNav);
        chrome.drawPill(canvas, theme, SettingsSections.ID_NAV_STRATA,
                sNavStrata, theme.card2, theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_NAV_MODELS,
                sNavModels, theme.card2, theme.textDim);

        chrome.drawTitle(canvas, theme, aboutIdx, sTitleAbout);
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, sBuild, sections.x0,
                Draw.baseline(pTx, sections.buildRowY + statusH / 2f));
        Draw.text(canvas, pTx, sVersion, sections.x0,
                Draw.baseline(pTx, sections.verRowY + statusH / 2f));
    }

    // -------------------------------------------------------------- touch

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        return input.onTouch(ev);
    }
}
