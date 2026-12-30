package org.rigweb.kiosk.ui;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.android.common.UiCompat;
import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.android.common.ScreenFonts;

/**
 * Strata detail screen (REQUIREMENTS 2.2): a thin activity shell around the
 * custom StrataMonitorView — a header bar (title + Back) above a full-height
 * canvas. All drawing lives in the view; this class only owns the lifecycle.
 *
 * The RigClient polling loop belongs to KioskActivity (it starts/stops the
 * client); this activity merely adds/removes a snapshot callback while it is
 * visible, exactly like the shell does. BACK finishes to the dashboard.
 */
public class StrataActivity extends Activity {

    private StrataMonitorView monitorView;
    /** The window root (K5 fix 3): the safe-edge band frame —
     *  applySafeEdges paints it black/transparent and pads it — wrapping
     *  the themed inner surface below, so onResume can re-apply it after
     *  Settings without ever overwriting the palette background. */
    private LinearLayout band;
    /** The themed surface (theme.bg): header band + canvas live inside, so
     *  the band frame can never paint over the palette (the old root
     *  carried theme.bg directly and applySafeEdges overwrote it with the
     *  band color whenever a margin was enabled). */
    private LinearLayout inner;
    /** The shared custom page header (K6): rebuilt on rotation because its
     *  control scale bakes at build time. */
    private LinearLayout header;
    private RigClient.Callback rigCallback;
    private RigClient.HistoryListener historyListener;
    /** The ring refresh listener (C1, charts unification 2026-12-30): the
     *  Strata charts read the server ring, refreshed by RigClient's poll
     *  worker every second while this listener is registered (onResume/
     *  onPause — the same visibility window as the snapshot callback).
     *  A failed refresh keeps the last good ring (the error callback is a
     *  no-op: the charts freeze behind the stale banner). */
    private RigClient.HistoryListener ringListener;
    /** The theme this screen's view tree was built with (audit S6): the
     *  header bar bakes its palette into the widgets at create time, so
     *  a mismatch on resume recreates the screen — the same contract as
     *  ModelsActivity. */
    private String appliedTheme;
    /** The language the screen was built with (E-2): the header bar and
     *  the view strings bake at create time, so a mismatch recreates —
     *  the same contract as the theme above. */
    private String appliedLang;

    /** K9 round 2: cadence of the rotation settle watch (rotationTick). */
    private static final long ROTATION_CHECK_MS = 250L;
    /** Display rotation the safe edges were last applied at (-1: none). */
    private int lastRotation = -1;
    private final Handler rotationChecker = new Handler(Looper.getMainLooper());
    /**
     * K9 round 2: rotation settle watch. A rotation INSIDE the same
     * orientation category (swapping between 0 and 180, or between 90
     * and 270) produces no configuration change at all, so
     * {@link #onConfigurationChanged} never fires for it; and on a resume
     * the window manager restores the activity's PREVIOUS requested
     * orientation before onResume re-applies the new one, so the rotation
     * read in onResume can predate the settle (K9 round-1 repro). This
     * tick compares the display rotation while the screen is visible and
     * re-applies the safe edges whenever it moves; the read happens after
     * the rotation settled, so Prefs.safeSides converts the physical
     * storage (K8) at the new rotation. Started in onResume, removed in
     * onPause — no stacking, no leak. */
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
                UiCompat.applySafeEdges(StrataActivity.this, band,
                        Prefs.safeMarginDp(StrataActivity.this),
                        Prefs.safeSides(StrataActivity.this));
            }
            rotationChecker.postDelayed(this, ROTATION_CHECK_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // First line (E-2): every getString below reads the picked
        // dictionary, never the system locale.
        Lang.apply(this);
        appliedTheme = Prefs.theme(this);
        appliedLang = Prefs.language(this);
        setTheme(Prefs.THEME_LIGHT.equals(appliedTheme)
                ? R.style.Kiosk_Light : R.style.Kiosk_Dark);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Bundled Noto Sans (the dashboard's faces) for the header widgets;
        // loaded once here — never at draw time.
        ScreenFonts.ensure(this);

        Theme theme = Theme.get(appliedTheme);

        // ---- header bar: compact title + custom back control (K6: the
        // shared PageHeader — the drawn design on every device, compact
        // on phones; replaces the baked title + neutral Pill)
        header = buildHeader();

        // ---- the monitor view fills the rest
        monitorView = new StrataMonitorView(this);

        // Inner surface carries theme.bg: the window background alone is
        // not reliable on old API levels (an API 19 tablet kept the dark
        // KioskTheme window behind the light screen — the header band
        // stayed dark while the canvas was light). K5 fix 3 consistency:
        // the safe-edge band frame (applySafeEdges paints its root
        // black/transparent) lives on the wrapper BELOW this surface, so
        // the band can never overwrite theme.bg over the header again.
        inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setBackgroundColor(theme.bg);
        inner.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        inner.addView(monitorView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        band = new LinearLayout(this);
        band.setOrientation(LinearLayout.VERTICAL);
        band.addView(inner, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        setContentView(band);
        UiCompat.enterImmersive(this);
        // Forced orientation and safe edges (user request 2026-12-23).
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, band, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));

        // ---- snapshot feed (callback only; the poll loop is KioskActivity's)
        rigCallback = new RigClient.Callback() {
            @Override
            public void onSnapshot(Snapshot s) {
                monitorView.setSnapshot(s);
                // a successful poll clears the banner state: without this the
                // NO CONNECTION plate would stick after any transient outage
                // (mirror of the dashboard callback in KioskActivity)
                monitorView.setConnectionErrors(0);
            }

            @Override
            public void onConnectionError(int consecutiveErrors, String detail) {
                monitorView.setConnectionErrors(consecutiveErrors);
            }
        };

        // ---- pre-fill the speed mini charts from the rig's history ring
        // (the wide-window one-shot; the recurring source is the ring
        // refresh below — errors are ignored, the next refresh fills the
        // charts within a second)
        historyListener = new RigClient.HistoryListener() {
            @Override
            public void onHistory(HistoryPoint[] points) {
                if (isFinishing()) {
                    return;   // one-shot result landed after onDestroy
                }
                monitorView.seedHistory(points);
            }

            @Override
            public void onHistoryError(String detail) {
                // the ring refresh fills the charts; nothing to report
            }
        };
        RigClient.get(this).fetchHistory(historyListener);

        // ---- the ring refresh listener (C1, charts unification): every
        // due refresh swaps the chart ring atomically; registered in
        // onResume / removed in onPause (a hidden screen must not rebuild
        // its chart state)
        ringListener = new RigClient.HistoryListener() {
            @Override
            public void onHistory(HistoryPoint[] points) {
                if (isFinishing()) {
                    return;   // refresh landed after onDestroy
                }
                monitorView.replaceHistory(points);
            }

            @Override
            public void onHistoryError(String detail) {
                // keep the last good ring: the charts freeze behind the
                // stale banner (C1 failure rule)
            }
        };
    }

    @Override
    protected void onResume() {
        super.onResume();
        Lang.apply(this);   // self-heal: resources follow the persisted choice
        // Theme or language may have changed in Settings while we paused.
        // The header bar and the inner surface background (plus the baked
        // strings) are built once in onCreate: on a mismatch recreate the
        // whole screen instead of re-theming the canvas alone — the mirror
        // of ModelsActivity (audit S6, E-2).
        if (!Prefs.theme(this).equals(appliedTheme)
                || !Prefs.language(this).equals(appliedLang)) {
            recreate();
            return;
        }
        monitorView.setThemeMode(Prefs.theme(this));
        UiCompat.applyBrightness(this, Prefs.brightness(this));
        // Orientation and safe edges may have changed in Settings.
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, band, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
        // K9: the rotation the read above saw can still be the old one
        // (the window settles the requested orientation asynchronously);
        // the settle watch below re-applies whenever the rotation moves.
        lastRotation = getWindowManager().getDefaultDisplay().getRotation();
        rotationChecker.removeCallbacks(rotationTick);
        rotationChecker.postDelayed(rotationTick, ROTATION_CHECK_MS);
        // Snapshot feed (finding 23): the callback is added here — after
        // the recreate() early return above, so a dying instance never
        // registers itself — and removed in onPause: it fires on every
        // poll, and a hidden screen must not rebuild its view tree.
        RigClient.get(this).addCallback(rigCallback);
        // Ring refresh feed (C1, charts unification): the same visibility
        // window as the snapshot callback — the 1 s history refresh only
        // runs while this screen is open (and the poll worker is up).
        RigClient.get(this).addHistoryListener(ringListener);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            UiCompat.enterImmersive(this);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        rotationChecker.removeCallbacks(rotationTick);
        // Mirror of the onResume registration (finding 23): stop feeding
        // a screen the user cannot see.
        RigClient.get(this).removeCallback(rigCallback);
        // Mirror of the onResume registration (C1): the ring refresh
        // stops with the screen — the last good ring stays frozen.
        RigClient.get(this).removeHistoryListener(ringListener);
    }

    /** The shared custom page header (K6): drawn back control + compact
     *  title; palette and control scale bake at build time, rebuilt on
     *  rotation (below) and on the resume theme/language recreate. */
    private LinearLayout buildHeader() {
        return PageHeader.build(this, Theme.get(Prefs.theme(this)),
                R.string.strata_title, getString(R.string.back),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        finish();
                    }
                }, true);
    }

    /**
     * Rotation without recreate (the manifest declares configChanges):
     * the header bakes its control scale at build time, so rebuild it
     * against the new physical width (K5 fix 4 / K6 — the same contract
     * as SettingsActivity's rotation rebuild).
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        inner.removeView(header);
        header = buildHeader();
        inner.addView(header, 0, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        // K9: re-apply the safe edges at the settled rotation — the band
        // wrapper must follow the new logical mask (Prefs.safeSides
        // converts the physical storage per rotation), otherwise the
        // band keeps the pre-rotation edge (K9 round-1 repro). This
        // fires only when the configuration category flips (portrait to
        // landscape); rotations inside one category raise no
        // configuration change — the rotation settle watch covers those.
        UiCompat.applySafeEdges(this, band, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
    }
}
