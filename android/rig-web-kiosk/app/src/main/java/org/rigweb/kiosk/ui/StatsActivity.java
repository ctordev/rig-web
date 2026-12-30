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
import org.rigweb.android.common.ScreenFonts;

/**
 * Stats screen shell (usage journal aggregates, GET /api/stats —
 * contract: android/rig-web-kiosk/docs/API.md «Статистика»): a thin activity around the
 * custom StatsView — a header bar (title + Back) above a full-height
 * canvas, the same shape as StrataActivity. All drawing and the fetch
 * live in the view; this class only owns the lifecycle.
 *
 * <p>Unlike StrataActivity there is no polling feed to attach: the
 * stats answer is one-shot per period change, and StatsView owns it
 * (refresh() is called here on every resume, after the recreate
 * check). BACK finishes to the dashboard. VIEW-ONLY screen: no price
 * editing, no journal reset (user decision).
 */
public class StatsActivity extends Activity {

    private StatsView statsView;
    /** The window root (K5 fix 3): the safe-edge band frame —
     *  applySafeEdges paints it black/transparent and pads it — wrapping
     *  the themed inner surface below, so onResume can re-apply it after
     *  Settings without ever overwriting the palette background. */
    private LinearLayout band;
    /** The themed surface (theme.bg): header band + canvas live inside,
     *  so the band frame can never paint over the palette (the same
     *  contract as StrataActivity). */
    private LinearLayout inner;
    /** The shared custom page header (K6): rebuilt on rotation because
     *  its control scale bakes at build time. */
    private LinearLayout header;
    /** The theme this screen's view tree was built with (audit S6):
     *  the header bar bakes its palette into the widgets at create time,
     *  so a mismatch on resume recreates the screen — the same contract
     *  as StrataActivity. */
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
     * K9 round 2: rotation settle watch — the StrataActivity contract,
     * copied verbatim: a rotation INSIDE the same orientation category
     * raises no configuration change, so the tick compares the display
     * rotation while the screen is visible and re-applies the safe
     * edges whenever it moves. Started in onResume, removed in onPause —
     * no stacking, no leak. */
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
                UiCompat.applySafeEdges(StatsActivity.this, band,
                        Prefs.safeMarginDp(StatsActivity.this),
                        Prefs.safeSides(StatsActivity.this));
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

        // Bundled Noto Sans (the dashboard's faces) for the header
        // widgets; loaded once here — never at draw time.
        ScreenFonts.ensure(this);

        Theme theme = Theme.get(appliedTheme);

        // ---- header bar: compact title + custom back control (K6: the
        // shared PageHeader — the drawn design on every device, compact
        // on phones)
        header = buildHeader();

        // ---- the stats canvas fills the rest
        statsView = new StatsView(this);

        // Inner surface carries theme.bg: the window background alone is
        // not reliable on old API levels (the StrataActivity lesson);
        // the safe-edge band frame lives on the wrapper BELOW this
        // surface, so the band can never overwrite theme.bg.
        inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setBackgroundColor(theme.bg);
        inner.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        inner.addView(statsView, new LinearLayout.LayoutParams(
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
    }

    @Override
    protected void onResume() {
        super.onResume();
        Lang.apply(this);   // self-heal: resources follow the persisted choice
        // Theme or language may have changed in Settings while we paused.
        // The header bar and the inner surface background (plus the baked
        // strings) are built once in onCreate: on a mismatch recreate the
        // whole screen instead of re-theming the canvas alone — the
        // StrataActivity contract (audit S6, E-2).
        if (!Prefs.theme(this).equals(appliedTheme)
                || !Prefs.language(this).equals(appliedLang)) {
            recreate();
            return;
        }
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
        // The one-shot fetch: after the recreate() early return above,
        // so a dying instance never fires a request. The view keeps the
        // previous answer while the new one is in flight.
        statsView.refresh();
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
    }

    /** The shared custom page header (K6): drawn back control + compact
     *  title; palette and control scale bake at build time, rebuilt on
     *  rotation (below) and on the resume theme/language recreate. */
    private LinearLayout buildHeader() {
        return PageHeader.build(this, Theme.get(Prefs.theme(this)),
                R.string.stats_title, getString(R.string.back),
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
     * as StrataActivity's rotation rebuild). The canvas geometry follows
     * the new size on its own (onSizeChanged → relayout).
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
        // converts the physical storage per rotation). This fires only
        // when the configuration category flips; rotations inside one
        // category raise no configuration change — the settle watch
        // covers those.
        UiCompat.applySafeEdges(this, band, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
    }
}
