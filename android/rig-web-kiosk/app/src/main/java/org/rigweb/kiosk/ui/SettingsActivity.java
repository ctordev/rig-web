package org.rigweb.kiosk.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.drawable.ColorDrawable;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.android.common.UiCompat;
import org.rigweb.kiosk.net.AuthStatus;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.net.UpdateClient;
import org.rigweb.kiosk.sys.ScriptDeployer;
import org.rigweb.kiosk.sys.WifiMonitor;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;

/**
 * Settings screen host (REQUIREMENTS 2.4 + 3.x): rig connection, poll
 * interval, Wi-Fi row, brightness, theme, kiosk status, rig power and
 * navigation. A header bar (title + Back pill, the Strata/Models shape)
 * sits above the body — Back finishes to the dashboard, the screen's own
 * way out (2026-12-20). The body is {@link SettingsView} — a canvas view
 * in the app's own visual language (redrawn 2026-12-20), so the screen
 * follows the active {@link Theme} at draw time.
 *
 * <p>Theme contract: {@link #retheme()} re-applies the persisted mode on
 * every resume and on every in-screen switch — the view swaps its palette
 * instantly (no recreate()), and the window background follows, so the
 * settings screen can never stay in a stale scheme (the old XML screen kept
 * its Holo-dark widgets on the tablet). Confirmations stay two-step: a
 * detailed dialog (what changes) and a short final "Are you sure?" dialog,
 * themed to match the active scheme.
 *
 * <p>Kiosk-mode entry deploys the system scripts shipped inside the APK
 * (assets/kiosk/*) through "su" (sys/ScriptDeployer, user requirement
 * 2026-12-21): the boot/daemon script lands in /system/etc/init.d and its
 * watcher loop restarts, so the tablet switches over without a manual adb
 * push. Exit flips the device-side flag and stages the one-shot
 * kiosk-dekiosk request for that daemon (the app-private files dir —
 * the daemon protocol location) — the privileged launcher work stays in
 * the installed script. Confirmation dialogs are themed
 * {@link ThemedDialogs} panel cards with the bundled Noto Sans faces like
 * every other screen (user decision: one type set everywhere, the
 * dashboard is the reference; user rule 2026-12-20: no Holo chrome).
 */
public class SettingsActivity extends Activity
        implements SettingsView.Listener {

    private static final String TAG = "Settings";
    private static final long POLL_MIN_MS = 500L;
    private static final long POLL_MAX_MS = 60000L;

    /** One-shot kiosk-exit request for the root daemon; the protocol is
     *  "file present = command" — the daemon restores the stock launcher
     *  and removes the file. The request lives in the app-private files
     *  dir (the daemon protocol location, boot-script watcher,
     *  assets/kiosk/99rigweb-kiosk): only the app writes it and root
     *  reads it — shared storage is not trusted. */
    private static final String DEKIOSK_REQUEST_NAME = "kiosk-dekiosk";
    /** The provisioning boot script that carries the dekiosk watcher. */
    private static final String BOOT_SCRIPT_PATH =
            "/system/etc/init.d/99rigweb-kiosk";

    private SettingsView view;
    private ScrollView scroll;
    private LinearLayout root;
    private LinearLayout header;
    private Dialog activeDialog;
    /** The K34 one-time wake-permission prompt; dismissed in onDestroy
      *  (window-leak guard, the activeDialog contract). */
    private Dialog wakePermDialog;
    private RigClient.Callback rigCallback;
    private Snapshot lastSnapshot;
    /** Wi-Fi row follow (audit S4): the same monitor the dashboard uses,
     *  registered with the activity lifecycle (onResume .. onPause). */
    private WifiMonitor wifiMonitor;
    private boolean wifiMonitorRegistered;
    /** The language this screen was built with (E-2): the header and the
     *  body bake their strings at create/reload time, so a mismatch on
     *  resume re-reads them in place (see {@link #relanguage()}). */
    private String appliedLang;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // First line (E-2): every getString below — the header, the body
        // view — must read the picked dictionary, never the system locale.
        Lang.apply(this);
        appliedLang = Prefs.language(this);
        setTheme(themeStyleRes());

        // Bundled Noto Sans (the dashboard's faces) for the header widgets;
        // loaded once here — never at draw time.
        ScreenFonts.ensure(this);

        view = new SettingsView(this);
        view.setListener(this);
        view.setUrls(Prefs.baseUrl(this), Prefs.pollMs(this));
        scroll = new ScrollView(this);
        scroll.addView(view);
        // The scroll root is the focus sink: fields only take focus on tap
        // (no auto-keyboard), and a pill press returns focus here.
        scroll.setFocusableInTouchMode(true);

        // Header bar (title + Back) above the settings body — the same
        // shape as the Strata/Models screens. The Back pill finishes to
        // the dashboard (user request 2026-12-20: the settings screen had
        // no way back of its own — the system BACK was the only exit, and
        // in kiosk mode the nav chrome is hidden, leaving the user stuck).
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        header = buildHeader();
        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        // The screen must not dim while settings are open (REQUIREMENTS 4.3).
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        UiCompat.enterImmersive(this);
        // Forced orientation and safe edges (user request 2026-12-23):
        // applied here too, so the settings screen obeys its own rows.
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));

        // poll interval commits on IME done/go/next
        view.pollEdit().setOnEditorActionListener(
                new TextView.OnEditorActionListener() {
                    @Override
                    public boolean onEditorAction(TextView v, int actionId,
                                                  KeyEvent event) {
                        if (actionId == EditorInfo.IME_ACTION_DONE
                                || actionId == EditorInfo.IME_ACTION_GO
                                || actionId == EditorInfo.IME_ACTION_NEXT) {
                            applyPollInterval();
                            // the IME action means "done typing": fold the
                            // keyboard back down (user report 2026-12-20)
                            InputMethodManager imm =
                                    (InputMethodManager) getSystemService(
                                            Context.INPUT_METHOD_SERVICE);
                            if (imm != null) {
                                imm.hideSoftInputFromWindow(
                                        v.getWindowToken(), 0);
                            }
                            return true;
                        }
                        return false;
                    }
                });

        rigCallback = new RigClient.Callback() {
            @Override
            public void onSnapshot(Snapshot s) {
                lastSnapshot = s;
                updatePowerVisibility();
                updateAboutBuild();
                // K22 B: the «Режим» row follows the polled auth state
                // while the screen is up (the same lifecycle as the
                // rows above — no rebuild on a hidden screen)
                updateAuthMode();
            }

            @Override
            public void onConnectionError(int consecutiveErrors,
                                          String detail) {
                // The power gate follows the last good snapshot; nothing to do.
            }
        };

        // Wi-Fi row follow (audit S4): the status line was a one-shot
        // onResume read, so a network switch made from the system shade
        // while the screen stayed in the foreground left it stale. The
        // listener re-reads the row on every connectivity change; the
        // receiver itself is registered with the lifecycle below.
        wifiMonitor = new WifiMonitor();
        wifiMonitor.setListener(new WifiMonitor.Listener() {
            @Override
            public void onNetworkAvailable() {
                // Covered by onConnectivityChanged (same broadcast,
                // fired right before).
            }

            @Override
            public void onConnectivityChanged() {
                updateWifiStatus();
            }
        });

        // Update row (user decision 2026-12-23): while the screen is up
        // it is the only listener for the shared client's states.
        UpdateClient.get(this).setListener(updateListener);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back to the screen (e.g. from Wi-Fi settings) must not
        // keep a focused field with its keyboard up: the IME shows on tap
        // only (user report 2026-12-20).
        View focused = getCurrentFocus();
        if (focused instanceof EditText) {
            focused.clearFocus();
            scroll.requestFocus();
        }
        retheme();
        relanguage();
        UiCompat.applyBrightness(this, Prefs.brightness(this));
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
        // Register BEFORE the first read: any connectivity change after
        // this point re-reads the row, and the read below picks up the
        // current state, so the line can never miss a change (S4).
        registerWifiMonitor();
        updateWifiStatus();
        updateKioskStatus();
        updatePowerVisibility();
        updateAboutBuild();
        // K22 A/B: the connection-changed marker (a successful QR scan
        // marks it, Save alone spends it — a peek keeps it alive across
        // re-entries) and the «Режим» row (the secret presence may have
        // changed while the screen was away)
        updateConnChanged();
        updateAuthMode();
        // Rig feed (finding 23): the callback follows the same
        // onResume..onPause lifecycle as the Wi-Fi monitor above — it
        // fires on every poll, so a hidden screen must not rebuild rows.
        // The update* calls above seed the rows on every resume, so the
        // move leaves no stale window.
        RigClient.get(this).addCallback(rigCallback);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // The Wi-Fi row only follows the network while the screen is up
        // (S4, same lifecycle contract as KioskActivity).
        unregisterWifiMonitor();
        // The rig feed stops with the screen (finding 23).
        RigClient.get(this).removeCallback(rigCallback);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            UiCompat.enterImmersive(this);
        }
    }

    /**
     * Rotation without recreate (the manifest declares configChanges
     * "orientation|screenSize|keyboardHidden" — user report 2026-12-25,
     * phone portrait): the header bakes its clamp scale at build time,
     * so rebuild it against the new metrics and re-apply the safe edges.
     * Since K8 the stored sides mask is physical, so the logical mask
     * changes with the rotation — the sides row must be refreshed too,
     * otherwise the check pills would keep the pre-rotation logical bits
     * while the band itself already moved with the physical edges.
     * The body re-measures itself through onMeasure ->
     * SettingsSections.computeLayout(w, density); nothing else is
     * stateful across the rotation.
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        rebuildHeader();
        int sides = Prefs.safeSides(this);
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this), sides);
        view.setSafeSides(sides);
    }

    @Override
    protected void onDestroy() {
        UpdateClient.get(this).setListener(null);
        if (activeDialog != null) {
            activeDialog.dismiss();   // window leak on config change
            activeDialog = null;
        }
        if (wakePermDialog != null) {
            wakePermDialog.dismiss();   // window leak on config change
            wakePermDialog = null;
        }
        super.onDestroy();
    }

    // --------------------------------------------------------------- theme

    private int themeStyleRes() {
        return Prefs.THEME_LIGHT.equals(Prefs.theme(this))
                ? R.style.Kiosk_Light : R.style.Kiosk_Dark;
    }

    /**
     * Re-applies the persisted theme: view palette at draw time (instant,
     * no recreate()) plus the window background, so a settings screen
     * resumed after a theme switch elsewhere never shows a stale scheme.
     * The header is rebuilt too — the baked header ({@link PageHeader} +
     * title) bakes its palette at build time, so it cannot be re-themed
     * in place.
     */
    private void retheme() {
        String mode = Prefs.theme(this);
        setTheme(themeStyleRes());
        getWindow().setBackgroundDrawable(
                new ColorDrawable(Theme.get(mode).bg));
        view.setThemeMode(mode);
        rebuildHeader();
    }

    /** Swaps the header for a freshly themed one (see {@link #retheme()}). */
    private void rebuildHeader() {
        if (root == null || header == null) {
            return;   // onCreate has not built the header yet
        }
        root.removeView(header);
        header = buildHeader();
        root.addView(header, 0, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    /**
     * Header bar: compact title + the shared custom back control (K6:
     * {@link PageHeader} — the drawn design on every device, compact on
     * phones via its physical-width scale; replaces the baked title +
     * neutral Pill). Back finishes the activity, landing on the dashboard.
     */
    private LinearLayout buildHeader() {
        return PageHeader.build(this, Theme.get(Prefs.theme(this)),
                R.string.settings_title, getString(R.string.settings_back),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        finish();   // back to the dashboard
                    }
                }, true);
    }

    private int dp(float v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }

    private void applyTheme(String mode) {
        if (mode.equals(Prefs.theme(this))) {
            return;
        }
        Prefs.setTheme(this, mode);
        retheme();
    }

    // ----------------------------------------------------------- language

    /**
     * Language switch (E-2, user decision 2026-12-21): persist the
     * choice, point the resources at the picked dictionary and re-read
     * every string in place — no recreate(), the same contract as the
     * theme row. The strings that are pushed into the view from here
     * (Wi-Fi row, kiosk status, about lines) are re-read after the
     * body reload, so nothing keeps the old language.
     */
    private void relanguage() {
        String lang = Prefs.language(this);
        if (lang.equals(appliedLang)) {
            return;   // nothing changed; the screens are already in sync
        }
        appliedLang = lang;
        Lang.apply(this);
        view.reloadStrings();
        rebuildHeader();
        updateWifiStatus();
        updateKioskStatus();
        updateAboutBuild();
        // K22 B: the pushed value texts were built in the old language
        // (the marker flag itself lives in the view and survives the
        // reload, so the hint line needs no re-push)
        updateAuthMode();
    }

    // ------------------------------------------------------ view callbacks

    @Override
    public void onOpenWifi() {
        try {
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
        } catch (ActivityNotFoundException primary) {
            try {
                startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            } catch (ActivityNotFoundException fallback) {
                Toast.makeText(this, R.string.settings_wifi_unavailable,
                        Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    public void onSaveUrl() {
        saveUrl();
    }

    @Override
    public void onThemePick(String mode) {
        applyTheme(mode);
    }

    @Override
    public void onLanguagePick(String lang) {
        if (lang.equals(Prefs.language(this))) {
            return;   // the picked pill is already the active language
        }
        Prefs.setLanguage(this, lang);
        relanguage();
    }

    @Override
    public void onChartWindow(int idx) {
        Prefs.setChartWindow(this, idx);
        view.setChartWindow(idx);
    }

    /**
     * Screen-off delay (REQUIREMENTS 3.2 stage 2). Applied live: the
     * ScreenPolicy re-reads Prefs on every poll tick, so the new delay
     * governs the next stale check without a restart.
     */
    @Override
    public void onScreenOff(int idx) {
        Prefs.setScreenOffMs(this, Prefs.SCREEN_OFF_CHOICES_MS[idx]);
        view.setScreenOff(idx);
    }

    /**
     * Engine-idle dim toggle (user feature 2026-12-21). Applied live:
     * the dashboard/Strata IdleDimPolicy re-reads Prefs on every
     * ticker tick, so the new state governs the next idle check without
     * a restart — and turning it off while a screen is dimmed restores
     * the user brightness on the next tick (the same live contract as
     * the screen-off delay row).
     */
    @Override
    public void onIdleDimPick(boolean enabled) {
        Prefs.setIdleDimEnabled(this, enabled);
        view.setIdleDim(enabled);
    }

    /**
     * Engine-idle dim level (user request 2026-12-23). Applied live: the
     * IdleDimPolicy re-reads Prefs on every ticker tick, so the new
     * level governs the next fade without a restart — and the policy
     * still applies min(level, user brightness), so a level above the
     * brightness never raises the screen.
     */
    @Override
    public void onIdleDimLevel(int idx) {
        Prefs.setIdleDimLevel(this, Prefs.IDLE_DIM_CHOICES[idx]);
        view.setIdleDimLevel(idx);
    }

    /**
     * Forced orientation (user request 2026-12-23). Applied live to this
     * window; the other screens pick the value up on their next resume
     * (the same live contract as the brightness row).
     */
    @Override
    public void onOrientationPick(String mode) {
        if (mode.equals(Prefs.orientation(this))) {
            return;
        }
        Prefs.setOrientation(this, mode);
        UiCompat.applyOrientation(this, mode);
        view.setOrientation(mode);
    }

    /**
     * Draw-rate row (kiosk-perf 0.7.1). Persisted without recreate —
     * the monitor's glide divider is re-read on its next resume
     * (KioskActivity.onResume -> applySettingsOverrides), the same
     * live contract the orientation row uses.
     */
    @Override
    public void onDrawRatePick(String mode) {
        if (mode.equals(Prefs.drawRate(this))) {
            return;
        }
        Prefs.setDrawRate(this, mode);
        view.setDrawRate(mode);
    }

    /** Series draw row (kiosk-perf 0.7.1); applies on the monitor's
     *  next resume like the draw-rate row. */
    @Override
    public void onSeriesModePick(String mode) {
        if (mode.equals(Prefs.seriesMode(this))) {
            return;
        }
        Prefs.setSeriesMode(this, mode);
        view.setSeriesMode(mode);
    }

    /**
     * Safe-edge margin (user request 2026-12-23). Applied live: the root
     * view's padding follows the window insets plus the margin on the
     * checked sides, so the screen re-flows without a restart.
     */
    @Override
    public void onSafeMargin(int idx) {
        int dp = Prefs.SAFE_MARGIN_CHOICES_DP[idx];
        if (dp == Prefs.safeMarginDp(this)) {
            return;
        }
        Prefs.setSafeMarginDp(this, dp);
        UiCompat.applySafeEdges(this, root, dp, Prefs.safeSides(this));
        view.setSafeMargin(idx);
    }

    /**
     * Safe-edge sides toggle (user request 2026-12-23, POCO C51 —
     * «галочками»): flips one SIDE_* bit; the margin then applies only
     * to the checked sides, live.
     */
    @Override
    public void onSafeSideToggled(int sideBit) {
        int mask = Prefs.safeSides(this) ^ sideBit;
        Prefs.setSafeSides(this, mask);
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this), mask);
        view.setSafeSides(mask);
    }

    @Override
    public void onBrightness(float frac) {
        UiCompat.applyBrightness(this, frac);
        Prefs.setBrightness(this, frac);
    }

    @Override
    public void onPower(String action) {
        confirmPower(action);
    }

    @Override
    public void onOpenStrata() {
        startActivity(new Intent(this, StrataActivity.class));
    }

    @Override
    public void onOpenModels() {
        startActivity(new Intent(this, ModelsActivity.class));
    }

    /**
     * QR provisioning entry (K13b, user requirement 2026-12-26): the
     * connection card's «Сканировать QR» pill opens the scan screen —
     * the kiosk provisions itself from the «Доступ» card QR instead of
     * the manual URL+secret typing, which stays fully intact.
     */
    @Override
    public void onScanQr() {
        startActivity(new Intent(this, ScanActivity.class));
    }

    // ------------------------------------------------------------ connection

    /** Validates, persists and applies the rig URL (REQUIREMENTS 2.4). */
    private void saveUrl() {
        String url = normalizeUrl(view.urlText());
        if (url == null) {
            Toast.makeText(this, R.string.settings_url_invalid,
                    Toast.LENGTH_LONG).show();
            return;
        }
        Prefs.setBaseUrl(this, url);
        // K22 A: the marker is spent — the stored connection matches
        // the screen now (the scan hint clears with the first Save)
        PendingConnChange.clear();
        view.setConnChanged(false);
        RigClient client = RigClient.get(this);
        client.setBaseUrl(url); // also persists to Prefs and wakes the poll loop
        client.pollNow();
        // The poll interval rides along when it holds a sane value; an
        // invalid one only produces its own toast, never blocks the URL.
        applyPollInterval();
        // The device secret rides along with the same Save pill (Auth +
        // TLS milestone); an invalid one only produces its own toast,
        // never blocks the URL (the applyPollInterval pattern).
        saveAuthSecret();
        // The relay token rides along too (plan 2026-12-27, rig-web relay
        // via the hub section 8.1); an invalid one only produces its own
        // toast, never blocks the URL (the same pattern).
        saveRelayToken();
        Toast.makeText(this, R.string.settings_url_saved,
                Toast.LENGTH_SHORT).show();
    }

    /**
     * Validates, persists and applies the device-account secret (Auth +
     * TLS milestone): the value the rig-web UI hands out once at
     * device-account creation. Empty clears it; internal whitespace is
     * rejected (a device secret is one token — toast, no save). A changed
     * value discards the in-memory session cookie, so the next mutation
     * logs in with the new secret, and the K31 ensure hook (user
     * requirement 2026-12-27: «должно сразу подключиться как задается
     * токен») establishes the session itself within one poll tick after
     * the Prefs write and the clear. The typed secret never stays on
     * screen (the field is not prefilled on the next visit either).
     */
    private void saveAuthSecret() {
        String secret = Prefs.normalizeSecret(view.authSecretText());
        if (secret == null) {
            Toast.makeText(this, R.string.settings_auth_secret_invalid,
                    Toast.LENGTH_LONG).show();
            return;
        }
        boolean changed = !secret.equals(Prefs.authSecret(this));
        Prefs.setAuthSecret(this, secret);
        if (changed) {
            RigClient client = RigClient.get(this);
            client.clearAuthSession();
            // K31 (user requirement 2026-12-27): the secret-set moment —
            // AFTER the Prefs write and the clear above (so the NEW
            // secret is the one the login uses), the ensure hook logs
            // the kiosk in within one poll tick, no restart needed.
            // Inert when the value cleared the secret.
            client.ensureAuthSession();
        }
        view.authEdit().setText("");
        // K22 B: the «Режим» row follows the secret presence right away
        // (the session state itself lands with the next poll tick)
        updateAuthMode();
        Toast.makeText(this, R.string.settings_auth_secret_saved,
                Toast.LENGTH_SHORT).show();
    }

    /**
     * Validates, persists and applies the relay token (plan 2026-12-27,
     * rig-web relay via the hub section 8.1): the manual fallback for
     * the token the provisioning answer delivers. Empty clears the
     * stored token AND its origin pin; internal whitespace is rejected
     * (a token is one token — the device-secret rule, toast no save).
     * A manually typed token records the current base URL as its
     * origin pin, so the token can never ride a request to a different
     * URL (net.RigClient.relayHeader). Unlike the device secret, a
     * change here does NOT touch the account session cookie — the relay
     * token authenticates the hub, not the rig account. The typed value
     * never stays on screen (the field is not prefilled on the next
     * visit either).
     */
    private void saveRelayToken() {
        // The one-token rule of the device secret fits verbatim: trim,
        // reject internal whitespace (Prefs.normalizeSecret).
        String token = Prefs.normalizeSecret(view.relayTokenText());
        if (token == null) {
            Toast.makeText(this, R.string.settings_relay_token_invalid,
                    Toast.LENGTH_LONG).show();
            return;
        }
        Prefs.setRelayToken(this, token);
        if (token.length() == 0) {
            // an empty value erases the stored token AND its origin pin
            Prefs.setRelayOrigin(this, "");
        } else {
            // the origin pin: the current base URL (Prefs.baseUrl is
            // already normalized — trimmed, no trailing slash), so the
            // token only ever rides requests to this URL
            Prefs.setRelayOrigin(this, Prefs.baseUrl(this));
        }
        view.relayEdit().setText("");
        Toast.makeText(this, R.string.settings_relay_token_saved,
                Toast.LENGTH_SHORT).show();
    }

    /** Applies http(s)://host[:port]; returns it trimmed, or null when invalid.
     *  Both schemes are accepted end-to-end (batch A3): the stored URL goes
     *  verbatim into java.net.URL (RigClient/UpdateClient), and the platform
     *  trust for https comes from res/xml/network_security_config.xml.
     *  Package-private for the unit test (the RigClient.historyPath
     *  pattern): KioskActivity.normalizeBaseUrl is the twin —
     *  UrlValidatorTest pins both. */
    static String normalizeUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String url = raw.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return null;
        }
        String afterScheme = url.substring(url.indexOf("://") + 3);
        int slash = afterScheme.indexOf('/');
        if (slash >= 0) {
            afterScheme = afterScheme.substring(0, slash);
        }
        return afterScheme.isEmpty() ? null : url;
    }

    /** Poll interval input -> Prefs + RigClient (bounds 500..60000 ms). */
    private boolean applyPollInterval() {
        long ms;
        try {
            ms = Long.parseLong(view.pollText().trim());
        } catch (NumberFormatException e) {
            Toast.makeText(this, R.string.settings_poll_invalid,
                    Toast.LENGTH_LONG).show();
            return false;
        }
        if (ms < POLL_MIN_MS || ms > POLL_MAX_MS) {
            Toast.makeText(this, R.string.settings_poll_invalid,
                    Toast.LENGTH_LONG).show();
            return false;
        }
        Prefs.setPollMs(this, ms);
        RigClient.get(this).setIntervalMs(ms); // also persists + wakes the loop
        return true;
    }

    /**
     * K22 A: the transient «connection changed» marker — a successful
     * QR scan (ScanActivity) marks it, this screen shows the hint +
     * the Save ring until the first Save spends it. A PEEK, not a
     * consume: re-entering the screen keeps the marker alive.
     */
    private void updateConnChanged() {
        view.setConnChanged(PendingConnChange.isPending());
    }

    /**
     * K22 B: the «Режим» row — the polled auth state
     * (AuthStatus, fed by the RigClient poll loop) mapped through the
     * pure AuthModeModel helper; the localized value text is built
     * here, the color comes from the kind at draw time. Runs on every
     * resume, after a secret save and on every snapshot while the
     * screen is up.
     */
    private void updateAuthMode() {
        boolean secretStored = Prefs.authSecret(this).length() > 0;
        AuthStatus.State st = AuthStatus.get();
        AuthModeModel.Kind kind = AuthModeModel.resolve(st.known,
                st.enabled, st.authed, secretStored);
        CharSequence value;
        switch (kind) {
            case SIGNED_IN:
                value = getString(R.string.settings_auth_mode_signed_in,
                        st.name != null ? st.name : "");
                break;
            case TOKEN_NO_SESSION:
                value = getString(R.string.settings_auth_mode_no_session);
                break;
            case NO_SECRET:
                value = getString(R.string.settings_auth_mode_no_secret);
                break;
            case AUTH_OFF:
                value = getString(R.string.settings_auth_mode_off);
                break;
            default:
                value = getString(R.string.settings_auth_mode_unknown);
                break;
        }
        view.setAuthMode(kind, value);
    }

    /** Wi-Fi status line: connectivity + current SSID (REQUIREMENTS 3.4).
     *  Re-read on every connectivity change while the screen is visible
     *  (audit S4) and once per resume. */
    private void updateWifiStatus() {
        boolean connected = false;
        ConnectivityManager cm =
                (ConnectivityManager) getSystemService(
                        Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            NetworkInfo info = cm.getActiveNetworkInfo();
            connected = info != null && info.isConnected();
        }
        CharSequence text;
        if (!connected) {
            text = getString(R.string.settings_wifi_disconnected);
        } else {
            String ssid = WifiMonitor.currentSsid(this);
            text = getString(R.string.settings_wifi_connected) + " · "
                    + (ssid != null
                            ? getString(R.string.settings_wifi_ssid_format,
                                    ssid)
                            : getString(R.string.settings_wifi_ssid_unknown));
        }
        view.setWifiStatus(connected, text);
    }

    // ------------------------------------------------------- Wi-Fi monitor

    private void registerWifiMonitor() {
        if (!wifiMonitorRegistered) {
            registerReceiver(wifiMonitor,
                    new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
            wifiMonitorRegistered = true;
        }
    }

    private void unregisterWifiMonitor() {
        if (wifiMonitorRegistered) {
            unregisterReceiver(wifiMonitor);
            wifiMonitorRegistered = false;
        }
    }

    // -------------------------------------------------------------- kiosk

    /** Live status line + toggle-pill state (SettingsView kiosk card). */
    private void updateKioskStatus() {
        boolean active = Prefs.kioskActive(this);
        view.setKioskStatus(active,
                active ? getString(R.string.settings_kiosk_status_active)
                        : getString(R.string.settings_kiosk_status_inactive));
    }

    /**
     * The kiosk card's toggle pill (user bug 2026-12-20: the canvas
     * redesign of the settings screen left the card status-only). Enable
     * is a plain flag flip; exit is a flag flip plus — on a provisioned
     * tablet — a one-shot request file for the root daemon.
     */
    @Override
    public void onKioskToggle() {
        if (Prefs.kioskActive(this)) {
            confirmKioskExit();
        } else {
            confirmKioskEnable();
        }
    }

    /**
     * K34 wake-permission pill (user decision 2026-12-28): opens the
     * system «Display over other apps» page — the one-time grant the
     * screen wake needs on Android 10+.
     */
    @Override
    public void onWakePerm() {
        // K34: the pill only asks for the permission while it is missing
        // and only on API 29+ (below it the wake needs no permission)
        if (Build.VERSION.SDK_INT >= 29
                && !UiCompat.canDrawOverlays(this)) {
            UiCompat.openOverlaySettings(this);
        }
    }

    private void confirmKioskEnable() {
        activeDialog = ThemedDialogs.confirm(this,
                Theme.get(Prefs.theme(this)), ThemedDialogs.unit(this),
                getString(R.string.settings_kiosk_confirm_enable_title),
                getString(R.string.settings_kiosk_confirm_enable_message),
                getString(R.string.settings_cancel),
                getString(R.string.settings_kiosk_confirm_enable_ok),
                Pill.TONE_ACCENT,
                new ThemedDialogs.OnConfirm() {
                    @Override
                    public void run() {
                        Prefs.setKioskActive(SettingsActivity.this, true);
                        updateKioskStatus();
                        Toast.makeText(SettingsActivity.this,
                                R.string.settings_kiosk_enabled,
                                Toast.LENGTH_SHORT).show();
                        deployKioskScripts();
                        // K34: a phone that enables kiosk mode now is
                        // the only audience the startup prompt never
                        // reaches — offer the permission right here
                        if (Build.VERSION.SDK_INT >= 29
                                && !UiCompat.canDrawOverlays(
                                        SettingsActivity.this)
                                && !Prefs.wakePromptShown(
                                        SettingsActivity.this)) {
                            Prefs.setWakePromptShown(
                                    SettingsActivity.this, true);
                            wakePermDialog = ThemedDialogs.confirm(
                                    SettingsActivity.this,
                                    Theme.get(Prefs.theme(
                                            SettingsActivity.this)),
                                    ThemedDialogs.unit(
                                            SettingsActivity.this),
                                    getString(R.string
                                            .settings_wake_perm_dialog_title),
                                    getString(R.string
                                            .settings_wake_perm_dialog_message),
                                    getString(R.string.settings_cancel),
                                    getString(R.string
                                            .settings_wake_perm_open),
                                    Pill.TONE_ACCENT,
                                    new ThemedDialogs.OnConfirm() {
                                        @Override
                                        public void run() {
                                            UiCompat.openOverlaySettings(
                                                    SettingsActivity.this);
                                        }
                                    });
                        }
                    }
                });
    }

    /**
     * Kiosk-mode entry: install the scripts shipped in the APK into
     * /system/etc/init.d and restart their watcher loop (sys/ScriptDeployer).
     * Runs on a background thread — "su" may show the SuperSU grant prompt
     * on screen — and reports the outcome with a toast. On a device without
     * root the flag still flips (app-level kiosk behaviour works) and the
     * toast says the system scripts were not installed.
     */
    private void deployKioskScripts() {
        ScriptDeployer.deployAsync(this, new ScriptDeployer.Callback() {
            @Override
            public void onDone(boolean ok, boolean changed, String detail) {
                if (isFinishing()) {
                    return;   // deploy result landed after onDestroy
                }
                Log.i(TAG, "kiosk scripts deploy: ok=" + ok + " detail=" + detail);
                Toast.makeText(SettingsActivity.this,
                        ok ? R.string.settings_kiosk_scripts_ok
                                : R.string.settings_kiosk_scripts_failed,
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    /**
     * Exit confirmation with the honest two-level picture: the app stops
     * its kiosk behaviour (dimming, self-update), and the system-level
     * part goes through the one-shot request file the root daemon
     * consumes. When no daemon is present (an un-provisioned device, or
     * a boot script predating the watcher), the dialog carries the
     * manual adb way back and the flag is still turned off.
     */
    private void confirmKioskExit() {
        String message =
                getString(R.string.settings_kiosk_confirm_exit_message);
        if (!dekioskDaemonPresent()) {
            String pkg = kioskLauncherPackage();
            message += pkg.length() > 0
                    ? "\n\n" + getString(
                            R.string.settings_kiosk_exit_manual, pkg)
                    : "\n\n" + getString(
                            R.string.settings_kiosk_exit_manual_generic);
        }
        activeDialog = ThemedDialogs.confirm(this,
                Theme.get(Prefs.theme(this)), ThemedDialogs.unit(this),
                getString(R.string.settings_kiosk_confirm_exit_title),
                message,
                getString(R.string.settings_cancel),
                getString(R.string.settings_kiosk_confirm_exit_ok),
                Pill.TONE_ERR,
                new ThemedDialogs.OnConfirm() {
                    @Override
                    public void run() {
                        exitKiosk();
                    }
                });
    }

    private void exitKiosk() {
        boolean queued = writeDekioskRequest();
        Prefs.setKioskActive(this, false);
        updateKioskStatus();
        Toast.makeText(this,
                queued ? R.string.settings_kiosk_exit_queued
                        : R.string.settings_kiosk_exit_not_queued,
                Toast.LENGTH_LONG).show();
    }

    /**
     * Writes the one-shot exit request for the tablet's root daemon: the
     * protocol is "file present = command" — the daemon puts the stock
     * launcher back and removes the file. The request lives in the
     * app-private files dir (the daemon protocol location, the boot
     * script's DEKIOSK_REQ): only the app writes it and the root daemon
     * reads it — shared storage is not trusted. Best effort: when the
     * request cannot be written the flag is still turned off and the
     * dialog's adb text is the way back.
     */
    private boolean writeDekioskRequest() {
        File req = new File(getFilesDir(), DEKIOSK_REQUEST_NAME);
        try {
            if (req.exists()) {
                return true;   // a request is already pending
            }
            if (req.createNewFile()) {
                return true;
            }
        } catch (Exception failure) {
            Log.w(TAG, "dekiosk request: " + req + " failed: " + failure);
        }
        return false;
    }

    /**
     * True when the tablet's root daemon can be expected: the
     * provisioning boot script must exist and carry the dekiosk watcher
     * (recognised by the request-file name it acts on). An un-provisioned
     * device — or a script predating the watcher — reports the daemon
     * absent, and the exit dialog shows the manual adb steps.
     */
    private boolean dekioskDaemonPresent() {
        try {
            File script = new File(BOOT_SCRIPT_PATH);
            if (!script.exists() || !script.canRead()) {
                return false;
            }
            BufferedReader r = new BufferedReader(new FileReader(script));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.contains(DEKIOSK_REQUEST_NAME)) {
                        return true;
                    }
                }
                return false;
            } finally {
                r.close();
            }
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The launcher package provisioning recorded (read-only; a legacy key
     * of the provisioning build, never written here) so the manual adb
     * command names the real package. Empty when unknown.
     */
    private String kioskLauncherPackage() {
        try {
            String pkg = Prefs.get(this).getString("kiosk_launcher_pkg", "");
            return pkg != null ? pkg.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- power

    /**
     * Two-step confirmation, then POST /api/power (REQUIREMENTS 3.1).
     * Themed dialogs (no Holo chrome), danger tone for the destructive
     * action.
     */
    private void confirmPower(final String action) {
        final boolean reboot = "reboot".equals(action);
        activeDialog = ThemedDialogs.confirm(this,
                Theme.get(Prefs.theme(this)), ThemedDialogs.unit(this),
                getString(reboot
                                ? R.string.settings_power_confirm_reboot_title
                                : R.string
                                .settings_power_confirm_shutdown_title),
                getString(reboot
                                ? R.string
                                .settings_power_confirm_reboot_message
                                : R.string
                                .settings_power_confirm_shutdown_message),
                getString(R.string.settings_cancel),
                getString(reboot
                                ? R.string.settings_power_reboot
                                : R.string.settings_power_shutdown),
                Pill.TONE_ERR,
                new ThemedDialogs.OnConfirm() {
                    @Override
                    public void run() {
                        confirmPowerFinal(action, reboot);
                    }
                });
    }

    private void confirmPowerFinal(final String action,
                                   final boolean reboot) {
        activeDialog = ThemedDialogs.confirm(this,
                Theme.get(Prefs.theme(this)), ThemedDialogs.unit(this),
                getString(R.string.settings_confirm_final_title), null,
                getString(R.string.settings_cancel),
                getString(reboot
                                ? R.string.settings_power_reboot
                                : R.string.settings_power_shutdown),
                Pill.TONE_ERR,
                new ThemedDialogs.OnConfirm() {
                    @Override
                    public void run() {
                        sendPower(action);
                    }
                });
    }

    private void sendPower(final String action) {
        RigClient.get(this).power(action, new RigClient.ActionListener() {
            @Override
            public void onResult(boolean ok, int httpCode, String serverError) {
                if (isFinishing()) {
                    return;   // activity destroyed before the POST landed
                }
                if (ok) {
                    Toast.makeText(SettingsActivity.this,
                            R.string.settings_power_sent,
                            Toast.LENGTH_LONG).show();
                } else if (httpCode == 401 || httpCode == 429) {
                    // Auth + TLS: the rig refused the mutation under
                    // server authorization — map the status to the
                    // actionable text (the twin lives in
                    // ModelsActivity.authFailureText).
                    Toast.makeText(SettingsActivity.this,
                            authFailureText(httpCode),
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(SettingsActivity.this,
                            serverError != null
                                    ? getString(
                                    R.string.settings_power_failed,
                                    serverError)
                                    : getString(
                                    R.string.settings_power_failed_generic),
                            Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    /**
     * The localized refusal text for a mutation httpCode 401/429 (Auth +
     * TLS milestone): 401 splits into «secret not configured» (Prefs
     * empty — the UI reads Prefs directly, the documented RigClient
     * contract) vs «rejected — revoked or wrong»; 429 is the login rate
     * limit. Twin: ModelsActivity.authFailureText — both mutation surfaces
     * must show the same texts (shared auth_* string keys).
     */
    private CharSequence authFailureText(int httpCode) {
        if (httpCode == 429) {
            return getString(R.string.auth_rate_limited);
        }
        return Prefs.authSecret(this).length() == 0
                ? getString(R.string.auth_secret_missing)
                : getString(R.string.auth_secret_rejected);
    }

    /**
     * The power gate (RIG_WEB_POWER_ENABLED) follows the last snapshot and
     * is fail-CLOSED (issue A-7): before the first snapshot arrives — e.g.
     * the rig is down — the section stays hidden; it is shown only once a
     * snapshot with powerEnabled=true is present, hidden again when the rig
     * reports powerEnabled=false.
     */
    private void updatePowerVisibility() {
        view.setPowerVisible(
                lastSnapshot != null && lastSnapshot.powerEnabled);
    }

    // ---------------------------------------------------------------- about

    private void updateAboutBuild() {
        String build = lastSnapshot != null ? lastSnapshot.build : null;
        view.setAbout(build != null
                        ? getString(R.string.settings_build_format, build)
                        : getString(R.string.settings_about_build_unknown),
                getString(R.string.settings_version_format, appVersion()));
    }

    /** The app version name, cached after the first read (finding 23):
     *  the PackageInfo query is binder IPC and updateAboutBuild() runs on
     *  every snapshot — the version never changes inside one process. */
    private static volatile String sAppVersion;

    private String appVersion() {
        String v = sAppVersion;
        if (v == null) {
            try {
                PackageManager pm = getPackageManager();
                v = pm.getPackageInfo(getPackageName(), 0).versionName;
            } catch (PackageManager.NameNotFoundException e) {
                v = "?";
            }
            sAppVersion = v;
        }
        return v;
    }

    // ------------------------------------------------------------- update

    /** The settings row follows the shared client's update states. */
    private final UpdateClient.Listener updateListener =
            new UpdateClient.Listener() {
                @Override
                public void onUpdateState(int state, String versionName) {
                    view.setUpdateStatus(updateStateText(state, versionName));
                }
            };

    /** Update row pill (user decision 2026-12-23): check on the spot and
     *  install when the user-mode path has an update. */
    @Override
    public void onUpdateCheck() {
        UpdateClient.get(this).manualCheck();
    }

    private CharSequence updateStateText(int state, String versionName) {
        switch (state) {
            case UpdateClient.STATE_CHECKING:
                return getString(R.string.settings_update_checking);
            case UpdateClient.STATE_AVAILABLE:
                return getString(R.string.settings_update_available_format,
                        versionName != null ? versionName : "");
            case UpdateClient.STATE_UP_TO_DATE:
                return getString(R.string.settings_update_uptodate);
            default:
                return getString(R.string.settings_update_failed);
        }
    }
}
