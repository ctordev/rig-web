package org.rigweb.kiosk.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Build;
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
import org.rigweb.android.common.UiCompat;
import org.rigweb.kiosk.ui.settings.SettingsChrome;
import org.rigweb.kiosk.ui.settings.SettingsInput;
import org.rigweb.kiosk.ui.settings.SettingsSections;
import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;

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
 * recreate(), and the four text inputs stay real {@link EditText} children
 * (keyboard, IME actions) placed over the drawn input slots.
 *
 * <p>Since the refactor-plan track S this view is the facade/orchestrator:
 * the section model and layout math live in {@link SettingsSections}, the
 * canvas primitives in {@link SettingsChrome} and the touch stream in
 * {@link SettingsInput} (all in {@code ui.settings}). What stays here:
 * the widget lifecycle (the four EditText children and their no-auto-IME
 * opt-in — including the secret fields, which are never prefilled with the
 * stored values), the cached strings and paints, the public setters, the
 * theme swap and the draw order.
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

        /** Kiosk card pill (K34): open the system overlay-permission
         *  settings (Android 10+ background-start exemption). */
        void onWakePerm();

        /** Display card pill: screen-off delay index into
         *  Prefs.SCREEN_OFF_CHOICES_MS (0 = Off, stage 2 disabled). */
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

        /** Display card pill trio: forced orientation, Prefs.ORIENT_*
         *  (user request 2026-12-23); the activity persists, applies it
         *  to the window and re-applies it to the other screens on their
         *  next resume. */
        void onOrientationPick(String mode);

        /** Draw-rate row (kiosk-perf 0.7.1): auto / 10 Hz / 30 Hz. */
        void onDrawRatePick(String mode);

        /** Series draw row (kiosk-perf 0.7.1): auto / vector / bitmap. */
        void onSeriesModePick(String mode);

        /** Display card pill quint: safe-edge margin index into
         *  Prefs.SAFE_MARGIN_CHOICES_DP (0 = off; user request
         *  2026-12-23); the activity persists and re-applies the window
         *  padding live. */
        void onSafeMargin(int idx);

        /** Display card check pill quart: safe-edge sides (user request
         *  2026-12-23, POCO C51 — «галочками»): each pill toggles one
         *  Prefs.SIDE_* bit; the margin applies only to the checked
         *  sides, the activity re-applies the window padding live. */
        void onSafeSideToggled(int sideBit);

        void onOpenStrata();

        void onOpenModels();

        /** QR provisioning entry (K13b): the connection card's «Сканировать
         *  QR» pill opens the scan screen — the second way into the
         *  connection next to the manual URL/secret fields. */
        void onScanQr();

        /** Update row pill (user decision 2026-12-23): manual check on
         *  the spot; the activity hands it to UpdateClient.manualCheck. */
        void onUpdateCheck();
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
    private CharSequence sPowerReboot;
    private CharSequence sPowerShutdown;
    private CharSequence sNavStrata;
    private CharSequence sNavModels;
    private CharSequence sWifi;
    private CharSequence sKiosk;
    private CharSequence sBuild;
    private CharSequence sVersion;
    /** Update row status line (activity pushes the localized state). */
    private CharSequence sUpdateStatus;
    /** K22 A: the transient «connection changed» hint line (a
     *  successful QR scan waits for the first Save) + the flag driving
     *  the card band and the Save-pill ring (activity pushes it on
     *  every resume from PendingConnChange). */
    private CharSequence sConnChanged;
    private boolean connChanged;
    /** K22 B: the «Режим» row — dim label + the polled auth state in
     *  its kind color (the activity pushes the localized value and the
     *  resolved kind; the default keeps the honest unknown text until
     *  the first push). */
    private CharSequence sAuthModeLabel;
    private CharSequence sAuthModeValue;
    private AuthModeModel.Kind authModeKind = AuthModeModel.Kind.UNKNOWN;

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
    /** Prefs.ORIENT_*: which orientation pill carries the tint. */
    private String orientMode;
    private String drawRateMode;
    private String seriesMode;
    /** Index into Prefs.SAFE_MARGIN_CHOICES_DP for the safe-edge row. */
    private int safeIdx;
    /** Prefs.SIDE_* mask: which side pills carry the ✓ and the tint. */
    private int sidesMask;
    private boolean wifiOk;
    private boolean wifiKnown;
    private boolean kioskActive;
    private boolean kioskKnown;
    private boolean powerVisible;
    /** K34: the «Display over other apps» grant answer the wake pill
      *  draws from — below API 29 the permission is not needed, so the
      *  allowed state shows; above it the system answer decides.
      *  Re-read whenever the activity pushes the kiosk row (the user
      *  returns from the system settings screen after granting). */
    private boolean wakePermGranted;

    // ------------------------------------------------------------- inputs

    private final EditText urlEdit;
    private final EditText pollEdit;
    /** Device-account secret (Auth + TLS milestone): password input, never
     *  prefilled with the stored value — the hint says what it is for. */
    private final EditText authEdit;
    /** Relay token (plan 2026-12-27, rig-web relay via the hub section
     *  8.1): password input, the manual fallback for the token the
     *  provisioning answer delivers; never prefilled with the stored
     *  value — the same lifecycle as {@link #authEdit}. */
    private final EditText relayEdit;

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
        orientMode = Prefs.orientation(ctx);
        drawRateMode = Prefs.drawRate(ctx);
        seriesMode = Prefs.seriesMode(ctx);
        safeIdx = Prefs.safeMarginIndex(Prefs.safeMarginDp(ctx));
        sidesMask = Prefs.safeSides(ctx);
        // K34: the wake pill shows the allowed state below API 29 (the
        // permission is not needed there); above it the system grant
        // decides. The activity pushes the kiosk row on every resume,
        // which re-reads the grant then (setKioskStatus).
        wakePermGranted = Build.VERSION.SDK_INT < 29
                || UiCompat.canDrawOverlays(ctx);
        in.wakePermGranted = wakePermGranted;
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
        // Device-account secret (Auth + TLS milestone): password input so
        // the secret is never readable on screen, and the same no-auto-IME
        // lifecycle as the two fields above. The stored secret is NEVER
        // prefilled into the field — the hint says what the stored value
        // is for; the activity saves/clears the field through the Save
        // pill (SettingsActivity.saveAuthSecret).
        authEdit = newInput(ctx, InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        authEdit.setHint(ctx.getString(
                R.string.settings_auth_secret_hint));
        authEdit.setSingleLine(true);
        // Platform rule: setSingleLine(true) resets the input type on
        // Android, dropping any password variation applied earlier - the
        // password variation must therefore be applied AFTER it,
        // otherwise the field renders its text unmasked.
        authEdit.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        addView(authEdit);
        // Relay token (plan 2026-12-27, rig-web relay via the hub section
        // 8.1): the manual fallback for the token the provisioning answer
        // delivers — password input, the stored token NEVER prefilled,
        // the same no-auto-IME lifecycle; saved/cleared by the same Save
        // pill (SettingsActivity.saveRelayToken).
        relayEdit = newInput(ctx, InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        relayEdit.setHint(ctx.getString(
                R.string.settings_relay_token_hint));
        relayEdit.setSingleLine(true);
        // Platform rule (the authEdit comment): setSingleLine(true)
        // resets the input type — the password variation must be applied
        // AFTER it, otherwise the field renders its text unmasked.
        relayEdit.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        addView(relayEdit);
        // Focus sink for the screen: a pill press (or the activity on
        // resume) parks focus here so no field keeps the keyboard up.
        setFocusableInTouchMode(true);
    }

    private static String caps(String s) {
        return s.toUpperCase(java.util.Locale.ROOT);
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
        in.sThemeLabel = ctx.getString(R.string.settings_theme);
        in.sLangLabel = ctx.getString(R.string.settings_lang);
        in.sLangEn = ctx.getString(R.string.settings_lang_en);
        in.sLangRu = ctx.getString(R.string.settings_lang_ru);
        in.sWinLabel = ctx.getString(R.string.settings_chart_window);
        in.sThemeDark = ctx.getString(R.string.settings_theme_dark_label);
        in.sThemeLight = ctx.getString(R.string.settings_theme_light_label);
        in.sSave = ctx.getString(R.string.settings_save);
        in.sOpenWifi = ctx.getString(R.string.settings_open_wifi);
        in.sScanQr = ctx.getString(R.string.settings_scan_qr);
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
        in.sWakePermOk = ctx.getString(R.string.settings_wake_perm_ok);
        in.sWakePermNeed = ctx.getString(R.string.settings_wake_perm_need);
        in.sScreenOffLabel = ctx.getString(R.string.settings_screen_off);
        in.sSoff0 = ctx.getString(R.string.settings_screenoff_disabled);
        in.sSoff1 = ctx.getString(R.string.settings_screenoff_30s);
        in.sSoff2 = ctx.getString(R.string.settings_screenoff_1m);
        in.sSoff3 = ctx.getString(R.string.settings_screenoff_2m);
        in.sSoff4 = ctx.getString(R.string.settings_screenoff_5m);
        in.sIdleDimLabel = ctx.getString(R.string.settings_idle_dim);
        in.sIdleDimOn = ctx.getString(R.string.settings_idle_dim_on);
        in.sIdleDimOff = ctx.getString(R.string.settings_idle_dim_off);
        in.sIdleDimLevelLabel = ctx.getString(R.string.settings_idle_dim_level);
        in.sIdim0 = ctx.getString(R.string.settings_idle_dim_5);
        in.sIdim1 = ctx.getString(R.string.settings_idle_dim_10);
        in.sIdim2 = ctx.getString(R.string.settings_idle_dim_15);
        in.sIdim3 = ctx.getString(R.string.settings_idle_dim_20);
        in.sIdim4 = ctx.getString(R.string.settings_idle_dim_30);
        in.sOrientLabel = ctx.getString(R.string.settings_orient);
        in.sOrient0 = ctx.getString(R.string.settings_orient_auto);
        in.sOrient1 = ctx.getString(R.string.settings_orient_landscape);
        in.sOrient2 = ctx.getString(R.string.settings_orient_landscape_rev);
        in.sOrient3 = ctx.getString(R.string.settings_orient_portrait);
        in.sOrient4 = ctx.getString(R.string.settings_orient_portrait_rev);
        in.sDrawLabel = ctx.getString(R.string.settings_draw_rate);
        in.sDraw0 = ctx.getString(R.string.settings_draw_auto);
        in.sDraw1 = ctx.getString(R.string.settings_draw_10);
        in.sDraw2 = ctx.getString(R.string.settings_draw_30);
        in.sSeriesLabel = ctx.getString(R.string.settings_series_mode);
        in.sSeries0 = ctx.getString(R.string.settings_series_auto);
        in.sSeries1 = ctx.getString(R.string.settings_series_vector);
        in.sSeries2 = ctx.getString(R.string.settings_series_bitmap);
        in.sSafeLabel = ctx.getString(R.string.settings_safe_edges);
        in.sSidesLabel = ctx.getString(R.string.settings_safe_sides);
        in.sSide0 = ctx.getString(R.string.settings_side_top);
        in.sSide1 = ctx.getString(R.string.settings_side_bottom);
        in.sSide2 = ctx.getString(R.string.settings_side_left);
        in.sSide3 = ctx.getString(R.string.settings_side_right);
        in.sSafe0 = ctx.getString(R.string.settings_safe_off);
        in.sSafe1 = ctx.getString(R.string.settings_safe_12);
        in.sSafe2 = ctx.getString(R.string.settings_safe_24);
        in.sSafe3 = ctx.getString(R.string.settings_safe_36);
        in.sSafe4 = ctx.getString(R.string.settings_safe_48);
        sBuild = ctx.getString(R.string.settings_about_build_unknown);
        sVersion = ctx.getString(R.string.settings_version_format, "?");
        in.sUpdateCheck = ctx.getString(R.string.settings_update_check);
        sUpdateStatus = ctx.getString(R.string.settings_update_idle);
        // K22 A/B: the connection-changed hint and the «Режим» row
        // (the value default keeps the honest unknown state until the
        // activity pushes the polled one — onResume does it right away)
        sConnChanged = ctx.getString(R.string.settings_conn_changed);
        sAuthModeLabel = ctx.getString(R.string.settings_auth_mode_label);
        sAuthModeValue =
                ctx.getString(R.string.settings_auth_mode_unknown);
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
        // authEdit and relayEdit stay empty by design: the stored secret
        // and the stored relay token are never prefilled into visible
        // fields (Auth + TLS milestone; hub relay 2026-12-27).
    }

    public EditText urlEdit() {
        return urlEdit;
    }

    public EditText pollEdit() {
        return pollEdit;
    }

    public EditText authEdit() {
        return authEdit;
    }

    public EditText relayEdit() {
        return relayEdit;
    }

    public String urlText() {
        return urlEdit.getText().toString();
    }

    public String pollText() {
        return pollEdit.getText().toString();
    }

    /** The typed device secret (empty until the user types one; the
     *  stored secret is never read back into the field). */
    public String authSecretText() {
        return authEdit.getText().toString();
    }

    /** The typed relay token (empty until the user types one; the
     *  stored token is never read back into the field). */
    public String relayTokenText() {
        return relayEdit.getText().toString();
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

    /** Selection state of the orientation row (settings -> activity). */
    public void setOrientation(String mode) {
        if (mode == null || mode.equals(orientMode)) {
            return;
        }
        orientMode = mode;
        invalidate();
    }

    /** Selection state of the draw-rate row (settings -> activity,
     *  kiosk-perf 0.7.1). */
    public void setDrawRate(String mode) {
        if (mode == null || mode.equals(drawRateMode)) {
            return;
        }
        drawRateMode = mode;
        invalidate();
    }

    /** Selection state of the series draw row (kiosk-perf 0.7.1). */
    public void setSeriesMode(String mode) {
        if (mode == null || mode.equals(seriesMode)) {
            return;
        }
        seriesMode = mode;
        invalidate();
    }

    /** Selection state of the safe-edge margin row (settings -> activity). */
    public void setSafeMargin(int idx) {
        if (idx == safeIdx) {
            return;
        }
        safeIdx = idx;
        invalidate();
    }

    /** Check state of the safe-edge sides row (settings -> activity). */
    public void setSafeSides(int mask) {
        if (mask == sidesMask) {
            return;
        }
        sidesMask = mask;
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
        // K34: the wake pill lives in this card and the grant may have
        // changed while the screen was away (the user returns from the
        // system overlay-settings page) — the activity pushes this row
        // on every resume, so re-read the grant here; the pill label
        // (and width) follows the new state.
        boolean granted = Build.VERSION.SDK_INT < 29
                || UiCompat.canDrawOverlays(getContext());
        if (granted != wakePermGranted) {
            wakePermGranted = granted;
            in.wakePermGranted = granted;
            flip = true;
        }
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

    /** Update row status line (activity pushes the localized state). */
    public void setUpdateStatus(CharSequence status) {
        sUpdateStatus = status;
        invalidate();
    }

    /** K22 A: the transient «connection changed» marker — the
     *  connection card grows by the hint band and the Save pill wears
     *  the accent ring while it is pending (the activity pushes the
     *  PendingConnChange flag on every resume; Save spends it). */
    public void setConnChanged(boolean changed) {
        if (changed == connChanged) {
            return;
        }
        connChanged = changed;
        in.connChanged = changed;
        requestLayout();   // the card height follows the marker band
        invalidate();
    }

    /** K22 B: the «Режим» row — the kind drives the color
     *  (AuthModeModel.color), the activity pushes the localized value
     *  text built from the polled auth state. */
    public void setAuthMode(AuthModeModel.Kind kind, CharSequence value) {
        authModeKind = kind;
        sAuthModeValue = value;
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
        authEdit.setTextColor(theme.text);
        authEdit.setHintTextColor(theme.textFaint);
        authEdit.setTextSize(TypedValue.COMPLEX_UNIT_PX, sections.fLabel);
        relayEdit.setTextColor(theme.text);
        relayEdit.setHintTextColor(theme.textFaint);
        relayEdit.setTextSize(TypedValue.COMPLEX_UNIT_PX, sections.fLabel);
    }

    // ------------------------------------------------------------- layout

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        // two scales inside computeLayout (user report 2026-12-25):
        // the density normalises the TEXT (design px x density keeps
        // every glyph at its reference-grid physical size), the control
        // geometry follows the physical screen width in dp (variant A,
        // dpi-proportional controls)
        sections.computeLayout(w,
                getResources().getDisplayMetrics().density, pPillTx, pTx,
                in);
        setMeasuredDimension(w, sections.contentH);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        styleInputs();
        SettingsSections.Rect4 s = sections.rect(SettingsSections.ID_URL);
        layoutInput(urlEdit, s);
        SettingsSections.Rect4 a = sections.rect(
                SettingsSections.ID_AUTH_SECRET);
        layoutInput(authEdit, a);
        SettingsSections.Rect4 rt = sections.rect(
                SettingsSections.ID_RELAY_TOKEN);
        layoutInput(relayEdit, rt);
        SettingsSections.Rect4 p = sections.rect(SettingsSections.ID_POLL);
        layoutInput(pollEdit, p);
    }

    /**
     * Places one input child into its section rect. Two guards against
     * the platform TextView misrendering inside a hand-laid-out screen
     * (user report 2026-12-23, POCO C51: glyph tops sliced off the
     * fields; API 19 tablet unaffected):
     * - measure() first: an unmeasured TextView draws from stale metrics;
     * - the view overhangs the rect symmetrically (over) so any internal
     *   clip line lands outside the visible box; the text stays centered
     *   on the box centre (gravity), hence zero visual change;
     * - software layer: the two fields are small, so rasterizing them
     *   off the hardware path removes HWUI text-clip quirks for good.
     */
    private void layoutInput(EditText e, SettingsSections.Rect4 r) {
        int over = (int) (4f * sections.u) + 2;
        int w = (int) (r.x + r.w) - (int) r.x;
        int h = (int) (r.y + r.h) - (int) r.y;
        e.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h + 2 * over,
                        View.MeasureSpec.EXACTLY));
        e.layout((int) r.x, (int) r.y - over, (int) (r.x + r.w),
                (int) (r.y + r.h) + over);
        e.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
    }

    // --------------------------------------------------------------- draw

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        // every scale constant comes from the layout cache (computeLayout
        // resolves them once per width); onDraw never re-derives them —
        // draw and layout cannot diverge (user report 2026-12-25)

        chrome.drawBackground(canvas, theme, w);

        chrome.drawTitle(canvas, theme, 0, sTitleConnection);
        chrome.drawSlot(canvas, theme, SettingsSections.ID_URL);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAVE, in.sSave,
                theme.accentTint, theme.accentText);
        // K22 A: while the connection-changed marker is pending the
        // Save pill wears an accent ring on top of its accent fill —
        // the hint line names it, the ring points at it
        if (connChanged) {
            SettingsSections.Rect4 sr =
                    sections.rect(SettingsSections.ID_SAVE);
            float grow = Math.max(1.5f, 2f * sections.u);
            Paint.Style prevStyle = pBorder.getStyle();
            float prevW = pBorder.getStrokeWidth();
            pBorder.setColor(theme.accent);
            pBorder.setStyle(Paint.Style.STROKE);
            pBorder.setStrokeWidth(Math.max(sections.borderW, 1f));
            Draw.roundRect(canvas, pBorder, sr.x - grow, sr.y - grow,
                    sr.x + sr.w + grow, sr.y + sr.h + grow,
                    Draw.chipRadius(sr.h, sections.u) + grow,
                    Draw.chipRadius(sr.h, sections.u) + grow);
            pBorder.setStyle(prevStyle);
            pBorder.setStrokeWidth(prevW);
            // the transient hint: a successful QR scan changed the
            // connection and Save was not pressed yet (the flag
            // survives re-entering the screen, Save alone spends it)
            pTx.setColor(theme.accent);
            pTx.setTextSize(sections.fLabel);
            pTx.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pTx, sConnChanged, sections.x0,
                    Draw.baseline(pTx, sections.connMarkerRowY
                            + sections.statusH / 2f));
        }
        // device secret slot (Auth + TLS milestone): drawn like the URL
        // slot; the EditText child carries its own hint text
        chrome.drawSlot(canvas, theme, SettingsSections.ID_AUTH_SECRET);
        // relay token slot (hub relay 2026-12-27 section 8.1): drawn
        // like the device-secret slot; the EditText child carries its
        // own hint text
        chrome.drawSlot(canvas, theme, SettingsSections.ID_RELAY_TOKEN);
        // K22 B: the «Режим» row — dim label, the polled auth state in
        // its kind color (AuthModeModel.color); the activity pushes the
        // localized value text
        float authCy = Draw.baseline(pTx, sections.authModeRowY
                + sections.statusH / 2f);
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, sAuthModeLabel, sections.x0, authCy);
        pTx.setColor(AuthModeModel.color(authModeKind, theme));
        Draw.text(canvas, pTx, sAuthModeValue,
                sections.x0
                        + pTx.measureText(sAuthModeLabel, 0,
                                sAuthModeLabel.length())
                        + sections.statusTextGap,
                authCy);
        // QR provisioning pill (K13b): neutral tone like the open-Wi-Fi
        // pill — it opens a screen, it saves nothing by itself
        chrome.drawPill(canvas, theme, SettingsSections.ID_SCAN_QR,
                in.sScanQr, theme.card2, theme.textDim);
        chrome.drawSlot(canvas, theme, SettingsSections.ID_POLL);
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        float pollCy = sections.rect(SettingsSections.ID_POLL).y
                + sections.rect(SettingsSections.ID_POLL).h / 2f;
        float pollBase = Draw.baseline(pTx, pollCy);
        Draw.text(canvas, pTx, sPollLabel,
                sections.rect(SettingsSections.ID_POLL).x
                        - sections.pollLabelGap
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
        Draw.text(canvas, pTx, in.sThemeLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_THEME_DARK)));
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
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, in.sLangLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_LANG_EN)));
        boolean enOn = Prefs.LANG_EN.equals(lang);
        boolean ruOn = Prefs.LANG_RU.equals(lang);
        chrome.drawPill(canvas, theme, SettingsSections.ID_LANG_EN,
                in.sLangEn, enOn ? theme.accentTint : theme.card2,
                enOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_LANG_RU,
                in.sLangRu, ruOn ? theme.accentTint : theme.card2,
                ruOn ? theme.accentText : theme.textDim);
        Draw.text(canvas, pTx, in.sWinLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_WIN_0)));
        chrome.drawPill(canvas, theme, SettingsSections.ID_WIN_0, in.sWin0,
                chartWindow == 0 ? theme.accentTint : theme.card2,
                chartWindow == 0 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_WIN_1, in.sWin1,
                chartWindow == 1 ? theme.accentTint : theme.card2,
                chartWindow == 1 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_WIN_2, in.sWin2,
                chartWindow == 2 ? theme.accentTint : theme.card2,
                chartWindow == 2 ? theme.accentText : theme.textDim);
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, in.sScreenOffLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_SOFF_0)));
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
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, in.sIdleDimLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_IDLE_DIM_ON)));
        chrome.drawPill(canvas, theme, SettingsSections.ID_IDLE_DIM_ON,
                in.sIdleDimOn, idleDimOn ? theme.accentTint : theme.card2,
                idleDimOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_IDLE_DIM_OFF,
                in.sIdleDimOff, !idleDimOn ? theme.accentTint : theme.card2,
                !idleDimOn ? theme.accentText : theme.textDim);
        // engine-idle dim level row (user request 2026-12-23): label
        // left, the five level pills right — the screen-off row's shape
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, in.sIdleDimLevelLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_IDIM_0)));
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
        // orientation row (user request 2026-12-23): label left, the
        // picked orientation's pill carries the accent tint — the
        // chart-window row's shape and tones
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, in.sOrientLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_ORIENT_AUTO)));
        boolean autoOn = Prefs.ORIENT_AUTO.equals(orientMode);
        boolean landOn = Prefs.ORIENT_LANDSCAPE.equals(orientMode);
        boolean landRevOn = Prefs.ORIENT_LANDSCAPE_REV.equals(orientMode);
        boolean portOn = Prefs.ORIENT_PORTRAIT.equals(orientMode);
        boolean portRevOn = Prefs.ORIENT_PORTRAIT_REV.equals(orientMode);
        chrome.drawPill(canvas, theme, SettingsSections.ID_ORIENT_AUTO,
                in.sOrient0, autoOn ? theme.accentTint : theme.card2,
                autoOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_ORIENT_LANDSCAPE,
                in.sOrient1, landOn ? theme.accentTint : theme.card2,
                landOn ? theme.accentText : theme.textDim);
        // second landscape direction (user request 2026-12-23): the two
        // landscape pills are the two rotation directions, so a mounted
        // phone can put the charging cable on either side
        chrome.drawPill(canvas, theme, SettingsSections.ID_ORIENT_LANDSCAPE_REV,
                in.sOrient2, landRevOn ? theme.accentTint : theme.card2,
                landRevOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_ORIENT_PORTRAIT,
                in.sOrient3, portOn ? theme.accentTint : theme.card2,
                portOn ? theme.accentText : theme.textDim);
        // second portrait direction (user request 2026-12-23): completes
        // the four forced rotations
        chrome.drawPill(canvas, theme, SettingsSections.ID_ORIENT_PORTRAIT_REV,
                in.sOrient4, portRevOn ? theme.accentTint : theme.card2,
                portRevOn ? theme.accentText : theme.textDim);
        // draw-rate row (kiosk-perf 0.7.1): label left, the picked
        // rate's pill carries the accent tint — the orientation row's
        // shape and tones
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, in.sDrawLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_DRAW_AUTO)));
        boolean drawAutoOn = Prefs.DRAW_RATE_AUTO.equals(drawRateMode);
        boolean draw10On = Prefs.DRAW_RATE_10.equals(drawRateMode);
        boolean draw30On = Prefs.DRAW_RATE_30.equals(drawRateMode);
        chrome.drawPill(canvas, theme, SettingsSections.ID_DRAW_AUTO,
                in.sDraw0, drawAutoOn ? theme.accentTint : theme.card2,
                drawAutoOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_DRAW_10,
                in.sDraw1, draw10On ? theme.accentTint : theme.card2,
                draw10On ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_DRAW_30,
                in.sDraw2, draw30On ? theme.accentTint : theme.card2,
                draw30On ? theme.accentText : theme.textDim);
        // series draw row (kiosk-perf 0.7.1): label left, the picked
        // channel's pill carries the accent tint
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, in.sSeriesLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_SERIES_AUTO)));
        boolean serAutoOn = Prefs.SERIES_MODE_AUTO.equals(seriesMode);
        boolean serVecOn = Prefs.SERIES_MODE_VECTOR.equals(seriesMode);
        boolean serBmpOn = Prefs.SERIES_MODE_BLIT.equals(seriesMode);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SERIES_AUTO,
                in.sSeries0, serAutoOn ? theme.accentTint : theme.card2,
                serAutoOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SERIES_VECTOR,
                in.sSeries1, serVecOn ? theme.accentTint : theme.card2,
                serVecOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SERIES_BLIT,
                in.sSeries2, serBmpOn ? theme.accentTint : theme.card2,
                serBmpOn ? theme.accentText : theme.textDim);
        // safe-edge sides row (user request 2026-12-23, POCO C51): label
        // left, four check pills; the enabled sides carry the ✓ prefix
        // and the accent tint (the user asked for checkmarks and
        // rejected the uniform four-side margin — only checked sides
        // are padded)
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, in.sSidesLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_SAFE_TOP)));
        boolean topOn = (sidesMask & Prefs.SIDE_TOP) != 0;
        boolean bottomOn = (sidesMask & Prefs.SIDE_BOTTOM) != 0;
        boolean leftOn = (sidesMask & Prefs.SIDE_LEFT) != 0;
        boolean rightOn = (sidesMask & Prefs.SIDE_RIGHT) != 0;
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAFE_TOP,
                topOn ? SettingsSections.CHECK_PREFIX + in.sSide0 : in.sSide0,
                topOn ? theme.accentTint : theme.card2,
                topOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAFE_BOTTOM,
                bottomOn
                        ? SettingsSections.CHECK_PREFIX + in.sSide1 : in.sSide1,
                bottomOn ? theme.accentTint : theme.card2,
                bottomOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAFE_LEFT,
                leftOn ? SettingsSections.CHECK_PREFIX + in.sSide2
                        : in.sSide2,
                leftOn ? theme.accentTint : theme.card2,
                leftOn ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAFE_RIGHT,
                rightOn
                        ? SettingsSections.CHECK_PREFIX + in.sSide3 : in.sSide3,
                rightOn ? theme.accentTint : theme.card2,
                rightOn ? theme.accentText : theme.textDim);
        // safe-edge margin row (user request 2026-12-23): five pills like
        // the screen-off row; the picked margin carries the accent tint
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, in.sSafeLabel, sections.x0,
                Draw.baseline(pTx,
                        sections.labelCy(SettingsSections.ID_SAFE_0)));
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAFE_0, in.sSafe0,
                safeIdx == 0 ? theme.accentTint : theme.card2,
                safeIdx == 0 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAFE_1, in.sSafe1,
                safeIdx == 1 ? theme.accentTint : theme.card2,
                safeIdx == 1 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAFE_2, in.sSafe2,
                safeIdx == 2 ? theme.accentTint : theme.card2,
                safeIdx == 2 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAFE_3, in.sSafe3,
                safeIdx == 3 ? theme.accentTint : theme.card2,
                safeIdx == 3 ? theme.accentText : theme.textDim);
        chrome.drawPill(canvas, theme, SettingsSections.ID_SAFE_4, in.sSafe4,
                safeIdx == 4 ? theme.accentTint : theme.card2,
                safeIdx == 4 ? theme.accentText : theme.textDim);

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
        // K34 wake-permission pill under the toggle pill: the
        // actionable accent tone while the permission is missing, the
        // neutral status tone once granted
        chrome.drawPill(canvas, theme, SettingsSections.ID_WAKE_PERM,
                wakePermGranted ? in.sWakePermOk : in.sWakePermNeed,
                wakePermGranted ? theme.card2 : theme.accentTint,
                wakePermGranted ? theme.textDim : theme.accentText);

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
                Draw.baseline(pTx, sections.buildRowY + sections.statusH
                        / 2f));
        Draw.text(canvas, pTx, sVersion, sections.x0,
                Draw.baseline(pTx, sections.verRowY + sections.statusH
                        / 2f));
        // update row (user decision 2026-12-23): status text left, the
        // manual check/install pill right
        Draw.text(canvas, pTx, sUpdateStatus, sections.x0,
                Draw.baseline(pTx, sections.updRowY + sections.statusH
                        / 2f));
        chrome.drawPill(canvas, theme, SettingsSections.ID_UPDATE,
                in.sUpdateCheck, theme.card2, theme.textDim);
    }

    // -------------------------------------------------------------- touch

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        return input.onTouch(ev);
    }
}
