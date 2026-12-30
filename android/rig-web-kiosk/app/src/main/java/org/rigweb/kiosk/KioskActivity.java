package org.rigweb.kiosk;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.net.UpdateClient;
import org.rigweb.kiosk.sys.ScreenPolicy;
import org.rigweb.kiosk.sys.ScriptDeployer;
import org.rigweb.kiosk.sys.WifiMonitor;
import org.rigweb.kiosk.ui.Lang;
import org.rigweb.kiosk.ui.ModelsActivity;
import org.rigweb.kiosk.ui.MonitorView;
import org.rigweb.kiosk.ui.Pill;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;
import org.rigweb.kiosk.ui.ThemedDialogs;
import org.rigweb.kiosk.ui.SettingsActivity;
import org.rigweb.kiosk.ui.StatsActivity;
import org.rigweb.kiosk.ui.StrataActivity;
import org.rigweb.android.common.UiCompat;

/**
 * The kiosk shell: hosts the dashboard View, wires the polling client and
 * keeps the screen awake (REQUIREMENTS 4.3). Thin on purpose -- all drawing
 * lives in MonitorView, all version branching in UiCompat. The app runs
 * "su" only to deploy the scripts shipped in its assets when kiosk mode is
 * active (sys/ScriptDeployer); every other privileged job lives in the
 * installed boot script's watcher daemon, and updates are pulled from the
 * web rig.
 */
public class KioskActivity extends Activity {

    /** The window root: MonitorView is a canvas view (padding alone would
     *  not shrink its drawing), so the safe-edge padding lives on this
     *  wrapper and the dashboard measures inside it. */
    private FrameLayout root;
    private MonitorView monitorView;
    private ScreenPolicy screenPolicy;
    private UpdateClient updater;
    private WifiMonitor wifiMonitor;
    private boolean wifiMonitorRegistered;

    private RigClient.Callback rigCallback;
    /** The ring refresh listener (batch-K2, charts unification): the
     *  dashboard's speed + per-GPU chart state swaps atomically from the
     *  server ring while this screen is visible (StrataActivity pattern). */
    private RigClient.HistoryListener ringListener;
    /** Set on the first failed poll; the next snapshot refills the charts. */
    private boolean wasOffline;
    /** The language the dashboard was built with (E-2): on a resume
     *  mismatch the view re-reads its strings in place (no recreate —
     *  the charts must stay continuous). */
    private String appliedLang;

    /** K9 round 2: cadence of the rotation settle watch (rotationTick). */
    private static final long ROTATION_CHECK_MS = 250L;
    /** Display rotation the safe edges were last applied at (-1: none). */
    private int lastRotation = -1;
    private final Handler rotationChecker = new Handler(Looper.getMainLooper());
    /**
     * K9 round 2: rotation settle watch. A rotation INSIDE the same
     * orientation category (swapping between 0 and 180, or between 90
     * and 270) produces no configuration change at all —
     * Configuration.orientation stays
     * PORTRAIT (or LANDSCAPE) — so {@link #onConfigurationChanged} never
     * fires for it; and on a resume the window manager restores the
     * activity's PREVIOUS requested orientation before onResume
     * re-applies the new one, so the rotation read in onResume can
     * predate the settle (K9 round-1 repro: the band kept the old
     * logical edge). This tick compares the display rotation while the
     * screen is visible and re-applies the safe edges whenever it moves;
     * the read happens after the rotation settled, so Prefs.safeSides
     * converts the physical storage (K8) at the new rotation. Started in
     * onResume, removed in onPause — no stacking, no leak. */
    private final Runnable rotationTick = new Runnable() {
        @Override
        public void run() {
            if (isFinishing()) {
                return;
            }
            int rotation = getWindowManager().getDefaultDisplay()
                    .getRotation();
            if (rotation != lastRotation) {
                lastRotation = rotation;
                UiCompat.applySafeEdges(KioskActivity.this, root,
                        Prefs.safeMarginDp(KioskActivity.this),
                        Prefs.safeSides(KioskActivity.this));
            }
            rotationChecker.postDelayed(this, ROTATION_CHECK_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // First line (E-2): MonitorView below reads its strings from the
        // picked dictionary, never from the system locale.
        Lang.apply(this);
        appliedLang = Prefs.language(this);

        // The screen must never dim while the app is in use (REQUIREMENTS
        // 4.3). Exception (K33, user decision 2026-12-28): the screen
        // policy releases this lock at its OFF edge when the device has
        // no true-off mechanism, so a phone without root lets its own
        // screen timeout power the panel down while the rig is away.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Wake the screen after reboot / BootReceiver autostart.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        UiCompat.setShowWhenLocked(this);

        monitorView = new MonitorView(this);
        root = new FrameLayout(this);
        root.addView(monitorView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        UiCompat.enterImmersive(this);
        // Forced orientation and safe edges (user request 2026-12-23).
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));

        monitorView.setNavListener(new MonitorView.NavListener() {
            @Override
            public void onOpenStrata() {
                startActivity(new Intent(KioskActivity.this, StrataActivity.class));
            }

            @Override
            public void onOpenModels() {
                startActivity(new Intent(KioskActivity.this, ModelsActivity.class));
            }

            @Override
            public void onOpenSettings() {
                startActivity(new Intent(KioskActivity.this, SettingsActivity.class));
            }

            @Override
            public void onOpenStats() {
                startActivity(new Intent(KioskActivity.this, StatsActivity.class));
            }
        });

        // Wake hook (REQUIREMENTS 3.2 stage 2): a touch on the dashboard
        // wakes the screen the policy dimmed/turned off and restarts the
        // idle clock. Keys are caught at the activity level below.
        monitorView.setWakeListener(new MonitorView.WakeListener() {
            @Override
            public void onUserActivity() {
                screenPolicy.userWake();
            }
        });

        // Quick panel (double-tap on the dashboard, user feature
        // 2026-12-21): brightness and theme go through the same
        // persisted values and the same window call the Settings screen
        // uses, so every screen picks a change up on its next resume.
        monitorView.setQuickListener(new MonitorView.QuickListener() {
            @Override
            public void onBrightness(float frac) {
                UiCompat.applyBrightness(KioskActivity.this, frac);
                Prefs.setBrightness(KioskActivity.this, frac);
            }

            @Override
            public void onToggleTheme() {
                String next = Prefs.THEME_LIGHT.equals(
                        Prefs.theme(KioskActivity.this))
                        ? Prefs.THEME_DARK : Prefs.THEME_LIGHT;
                Prefs.setTheme(KioskActivity.this, next);
                monitorView.setThemeMode(next);
            }
        });

        screenPolicy = new ScreenPolicy(this);
        updater = UpdateClient.get(this);
        wifiMonitor = new WifiMonitor();
        wifiMonitor.setListener(new WifiMonitor.Listener() {
            @Override
            public void onNetworkAvailable() {
                screenPolicy.reevaluate();
            }

            @Override
            public void onConnectivityChanged() {
                // The dashboard has no per-network status line; the
                // screen policy only acts on the network RETURNING
                // (onNetworkAvailable above), so a plain disconnect or
                // switch needs no extra work here.
            }
        });

        rigCallback = new RigClient.Callback() {
            @Override
            public void onSnapshot(Snapshot snapshot) {
                monitorView.setSnapshot(snapshot);
                // a successful poll clears the banner state: without this the
                // NO CONNECTION plate would stick after any transient outage
                monitorView.setConnectionErrors(0);
                screenPolicy.onSuccess();
                if (wasOffline) {
                    // Connectivity recovered: refill the chart buffers from
                    // the history ring so they do not stay empty after an
                    // outage. One re-fetch per offline episode, never per poll.
                    wasOffline = false;
                    fetchHistory();
                }
            }

            @Override
            public void onConnectionError(int consecutiveErrors, String detail) {
                monitorView.setConnectionErrors(consecutiveErrors);
                screenPolicy.onConnectionError();
                wasOffline = true;
            }
        };

        // ---- the ring refresh listener (batch-K2, charts unification
        // remainder): every due refresh swaps the dashboard's speed +
        // per-GPU chart state atomically from the SERVER ring — one slice
        // for every device instead of the per-device accumulation that
        // diverged the screens (recheck-2). Registered in onResume /
        // removed in onPause with the screen's fetch window declared
        // (StrataActivity pattern); errors keep the last good ring behind
        // the stale banner — no local accumulation fallback exists.
        ringListener = new RigClient.HistoryListener() {
            @Override
            public void onHistory(HistoryPoint[] points) {
                if (isFinishing()) {
                    return;   // refresh landed after onDestroy
                }
                monitorView.replaceRing(points);
            }

            @Override
            public void onHistoryError(String detail) {
                // keep the last good ring: the charts freeze behind the
                // stale banner (C1 failure rule)
            }
        };

        RigClient client = RigClient.get(this);
        client.addCallback(rigCallback);
        client.start();

        // Seed the dashboard charts from the rig's history ring
        // (REQUIREMENTS 2.5). Independent of the state poll; errors are
        // ignored -- the charts fill up from live polls. Skipped while
        // no backend URL is configured: the fetch worker would fail at
        // once, and saveUrl seeds the charts after the first address.
        if (!isBaseUrlMissing()) {
            fetchHistory();
        }

        // First launch (or cleared URL): ask for the backend address.
        if (isBaseUrlMissing()) {
            showUrlDialog();
        }

        // The system scripts ride with the APK (user requirement
        // 2026-12-21): a new build updates the installed boot/daemon
        // script on the next launch in active kiosk mode. su runs only
        // when the installed bytes differ from the bundled asset or the
        // watcher heartbeat is stale (a dead loop gets restarted).
        if (Prefs.kioskActive(this)) {
            ScriptDeployer.ensureAsync(this, new ScriptDeployer.Callback() {
                @Override
                public void onDone(boolean ok, boolean changed, String detail) {
                    if (isFinishing()) {
                        return;   // deploy result landed after onDestroy
                    }
                    if (!ok) {
                        // Silence hides a broken system layer
                        // (acceptance finding C-7): the enable flow in
                        // Settings reports the same outcome with a toast.
                        Toast.makeText(KioskActivity.this,
                                R.string.settings_kiosk_scripts_ensure_failed,
                                Toast.LENGTH_LONG).show();
                    } else if (changed) {
                        Toast.makeText(KioskActivity.this,
                                R.string.settings_kiosk_scripts_updated,
                                Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        // K34: devices already in kiosk mode never see the enable-flow
        // dialog — offer the wake permission once at startup instead.
        maybePromptWakePermission();
    }

    /**
     * K34: the enable-flow dialog never reaches devices that were
     * already in kiosk mode before the update — offer the permission
     * once at startup (Prefs flag, once per install). The confirm pill
     * opens the system «Display over other apps» page; dismissed in
     * onDestroy like the other dialogs (window-leak guard).
     */
    private void maybePromptWakePermission() {
        if (!Prefs.kioskActive(this)
                || Build.VERSION.SDK_INT < 29
                || UiCompat.canDrawOverlays(this)
                || Prefs.wakePromptShown(this)) {
            return;
        }
        Prefs.setWakePromptShown(this, true);
        wakeDialog = ThemedDialogs.confirm(this,
                Theme.get(Prefs.theme(this)), ThemedDialogs.unit(this),
                getString(R.string.settings_wake_perm_dialog_title),
                getString(R.string.settings_wake_perm_dialog_message),
                getString(R.string.settings_cancel),
                getString(R.string.settings_wake_perm_open),
                Pill.TONE_ACCENT,
                new ThemedDialogs.OnConfirm() {
                    @Override
                    public void run() {
                        UiCompat.openOverlaySettings(KioskActivity.this);
                    }
                });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Theme, brightness, language and the chart window may have
        // changed in Settings while we paused.
        Lang.apply(this);   // self-heal: resources follow the persisted choice
        if (!Prefs.language(this).equals(appliedLang)) {
            appliedLang = Prefs.language(this);
            monitorView.reloadStrings();
        }
        monitorView.setThemeMode(Prefs.theme(this));
        monitorView.setWindowIndex(Prefs.chartWindow(this));
        // draw rate / series channel may have changed in Settings
        monitorView.applySettingsOverrides();
        // Ring refresh feed (batch-K2, charts unification): the same
        // visibility window as the Strata screen's — the 1 s history
        // refresh only runs while this screen is open, declaring the
        // fetch window the current chart setting needs (a Settings change
        // applies on this resume: the re-registration updates the window).
        RigClient.get(this).addHistoryListener(ringListener,
                monitorView.ringFetchWindowS());
        UiCompat.applyBrightness(this, Prefs.brightness(this));
        // Orientation and safe edges may have changed in Settings.
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
        // K9: the rotation the read above saw can still be the old one
        // (the window settles the requested orientation asynchronously);
        // the settle watch below re-applies whenever the rotation moves.
        lastRotation = getWindowManager().getDefaultDisplay().getRotation();
        rotationChecker.removeCallbacks(rotationTick);
        rotationChecker.postDelayed(rotationTick, ROTATION_CHECK_MS);
        screenPolicy.setVisible(true);
        updater.start();
        registerWifiMonitor();
    }

    /**
     * Rotation without recreate (the manifest declares configChanges):
     * the activity survives a rotation, so the band wrapper never sees a
     * recreate and nothing else re-applies the safe edges. Re-apply them
     * here, where the display rotation has settled: Prefs.safeSides
     * converts the physical storage (K8 frame) to the logical mask of
     * the NEW rotation, so the band stays on the reserved physical edge
     * instead of keeping the pre-rotation logical one (K9 — user re-test
     * 2026-12-26 on the Redmi: after an orientation change in Settings
     *  the band moved to the wrong physical edge; round-1 emulator repro
     *  measured LEFT=0/RIGHT=136/BOTTOM=32 at rot270 instead of LEFT=33).
     * NOTE: this fires only when the configuration category flips
     * (portrait to landscape); rotations inside one category (0 and 180,
     * 90 and 270) raise no configuration change — the rotation settle
     * watch ({@link #rotationTick}) covers those.
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
    }

    @Override
    protected void onPause() {
        super.onPause();
        rotationChecker.removeCallbacks(rotationTick);
        screenPolicy.setVisible(false);
        // Mirror of the onResume registration (batch-K2): the ring refresh
        // stops with the screen — the last good ring stays frozen.
        RigClient.get(this).removeHistoryListener(ringListener);
        updater.stop();
        unregisterWifiMonitor();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            // The system may clear the immersive flags while the window
            // loses and regains focus; re-apply them.
            UiCompat.enterImmersive(this);
        }
    }

    /** Key events are user activity too (wake hook, REQUIREMENTS 3.2
     *  stage 2): a hardware key wakes the screen the policy dimmed. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && screenPolicy != null) {
            screenPolicy.userWake();
        }
        return super.dispatchKeyEvent(event);
    }

    /**
     * K14 #64: BACK on the dashboard asks before exiting (user decision
     * 2026-12-26 — the binding pair with the settings affordances). The
     * confirmation carries the honest way back: kiosk settings stay on
     * the device, the kiosk returns by relaunching the app. The exit
     * itself is a plain {@code finish()}: the finished shell tears the
     * poll worker down with it (onDestroy, finding 24), and no other
     * screen intercepts BACK. Dismissed in onDestroy like the URL
     * dialog (window-leak guard).
     */
    @Override
    public void onBackPressed() {
        exitDialog = ThemedDialogs.confirm(this,
                Theme.get(Prefs.theme(this)), ThemedDialogs.unit(this),
                getString(R.string.settings_exit_app_title),
                getString(R.string.settings_exit_app_message),
                getString(R.string.settings_cancel),
                getString(R.string.settings_exit_app_ok),
                Pill.TONE_ERR,
                new ThemedDialogs.OnConfirm() {
                    @Override
                    public void run() {
                        exitDialog = null;
                        finish();
                    }
                });
    }

    /** The BACK exit confirmation; dismissed in onDestroy (window-leak
      *  guard, the urlDialog contract). */
    private Dialog exitDialog;

    /** The K34 one-time wake-permission prompt; dismissed in onDestroy
      *  (the same window-leak guard). */
    private Dialog wakeDialog;

    @Override
    protected void onDestroy() {
        RigClient.get(this).removeCallback(rigCallback);
        // Finding 24: a finished shell tears the poll worker down with it
        // (stop() interrupts and joins it, bounded). The isFinishing()
        // gate is mandatory: recreate() (theme/language change) also
        // passes through onDestroy, and a multi-second join on the main
        // thread during recreate is unacceptable. A returning shell's
        // onCreate calls start() again, which respawns the worker.
        if (isFinishing()) {
            RigClient.get(this).stop();
        }
        if (urlDialog != null) {
            urlDialog.dismiss();   // window leak: the dialog holds the activity
            urlDialog = null;
        }
        if (exitDialog != null) {
            exitDialog.dismiss();  // window leak: the dialog holds the activity
            exitDialog = null;
        }
        if (wakeDialog != null) {
            wakeDialog.dismiss();  // window leak: the dialog holds the activity
            wakeDialog = null;
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------- URL dialog

    private boolean isBaseUrlMissing() {
        String url = Prefs.baseUrl(this);
        return url == null || url.trim().isEmpty();
    }

    /** First launch: ask for the backend address. No address is hardcoded
     *  anywhere (repository rule); the value lives in SharedPreferences only.
     *  Tracked in a field so onDestroy can dismiss it. Themed via
     *  {@link ThemedDialogs} (user rule 2026-12-20: no Holo chrome). */
    private void showUrlDialog() {
        ScreenFonts.ensure(this);
        urlDialog = ThemedDialogs.edit(this,
                Theme.get(Prefs.theme(this)), ThemedDialogs.unit(this),
                getString(R.string.settings_url_dialog_title),
                getString(R.string.settings_url_dialog_message),
                getString(R.string.settings_url_dialog_hint),
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_URI,
                getString(R.string.settings_cancel),
                getString(R.string.settings_save),
                Pill.TONE_ACCENT,
                new ThemedDialogs.OnSave() {
                    @Override
                    public void save(String value) {
                        saveUrl(value);
                    }
                });
    }

    /** The first-launch dialog; dismissed in onDestroy (window-leak fix). */
    private Dialog urlDialog;

    private void saveUrl(String raw) {
        String url = normalizeBaseUrl(raw);
        if (url == null) {
            Toast.makeText(this, R.string.settings_url_invalid, Toast.LENGTH_LONG).show();
            return;
        }
        Prefs.setBaseUrl(this, url);
        RigClient client = RigClient.get(this);
        client.setBaseUrl(url); // also persists to Prefs (API.md contract)
        client.pollNow();
        // The initial history seed failed on first launch (no URL yet):
        // retry it now that the backend is known.
        fetchHistory();
    }

    /** Accepts http(s)://host[:port][/...]; returns it without trailing slashes, or null.
     *  Package-private for the unit test (the RigClient.historyPath
     *  pattern): SettingsActivity.normalizeUrl is the twin —
     *  KioskUrlValidatorTest pins both entry points of the first-launch
     *  dialog against https. */
    static String normalizeBaseUrl(String raw) {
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
        if (afterScheme.isEmpty()) {
            return null;
        }
        return url;
    }

    // -------------------------------------------------------------- history

    /**
     * One fetch of the rig's history ring for the dashboard charts
     * (REQUIREMENTS 2.5). Called once on create, once when a URL is saved,
     * and once per connectivity recovery -- never on every snapshot. Errors
     * are ignored on purpose: the charts fill up from live polls, history is
     * only a seed.
     */
    private void fetchHistory() {
        RigClient.get(this).fetchHistory(new RigClient.HistoryListener() {
            @Override
            public void onHistory(HistoryPoint[] points) {
                if (isFinishing()) {
                    return;   // one-shot result landed after onDestroy
                }
                monitorView.seedHistory(points);
            }

            @Override
            public void onHistoryError(String detail) {
                // Ignored silently by design.
            }
        });
    }

    // ----------------------------------------------------------- Wi-Fi monitor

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
}
