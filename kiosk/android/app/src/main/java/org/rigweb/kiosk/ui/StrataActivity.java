package org.rigweb.kiosk.ui;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.kiosk.UiCompat;
import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;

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
    /** The window root: the safe-edge padding lives here (header + canvas
     *  inset together), so onResume can re-apply it after Settings. */
    private LinearLayout root;
    private RigClient.Callback rigCallback;
    private RigClient.HistoryListener historyListener;
    /** The theme this screen's view tree was built with (audit S6): the
     *  header bar bakes its palette into the widgets at create time, so
     *  a mismatch on resume recreates the screen — the same contract as
     *  ModelsActivity. */
    private String appliedTheme;
    /** The language the screen was built with (E-2): the header bar and
     *  the view strings bake at create time, so a mismatch recreates —
     *  the same contract as the theme above. */
    private String appliedLang;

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

        // ---- header bar: title + back
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(12f);
        header.setPadding(pad, pad / 2, pad / 2, pad / 2);

        TextView title = new TextView(this);
        title.setText(R.string.strata_title);
        title.setTextSize(20f);
        title.setTypeface(ScreenFonts.bold());
        title.setSingleLine(true);
        title.setTextColor(theme.text);
        header.addView(title, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // the back control is the app's pill family (Pill: tinted fill,
        // 1u stroke, bold Noto, Draw.chipRadius radius) — a native Holo button
        // would break the canvas language on this screen (user rule
        // 2026-12-20: no Holo widgets anywhere)
        Pill back = new Pill(this, theme, headerU(this),
                getString(R.string.back), Pill.TONE_NEUTRAL, 13f);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        header.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- the monitor view fills the rest
        monitorView = new StrataMonitorView(this);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // explicit palette background on the root: the window background
        // alone is not reliable on old API levels (an API 19 tablet kept the
        // dark KioskTheme window behind the light screen — the header band
        // stayed dark while the canvas was light). The canvas view paints
        // theme.bg itself; this makes the view-tree chrome (header band)
        // follow the palette on every device.
        root.setBackgroundColor(theme.bg);
        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(monitorView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        UiCompat.enterImmersive(this);
        // Forced orientation and safe edges (user request 2026-12-23).
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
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

        // ---- seed the speed mini charts from the rig's history ring (the
        // Strata page has no history endpoint of its own; errors are ignored,
        // the charts fill up from live polls)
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
                // charts fill from live polls; nothing to report here
            }
        };
        RigClient.get(this).fetchHistory(historyListener);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Lang.apply(this);   // self-heal: resources follow the persisted choice
        // Theme or language may have changed in Settings while we paused.
        // The header bar (title + Back pill + root background) and the
        // baked strings are built once in onCreate: on a mismatch recreate
        // the whole screen instead of re-theming the canvas alone — the
        // mirror of ModelsActivity (audit S6, E-2).
        if (!Prefs.theme(this).equals(appliedTheme)
                || !Prefs.language(this).equals(appliedLang)) {
            recreate();
            return;
        }
        monitorView.setThemeMode(Prefs.theme(this));
        UiCompat.applyBrightness(this, Prefs.brightness(this));
        // Orientation and safe edges may have changed in Settings.
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
        // Snapshot feed (finding 23): the callback is added here — after
        // the recreate() early return above, so a dying instance never
        // registers itself — and removed in onPause: it fires on every
        // poll, and a hidden screen must not rebuild its view tree.
        RigClient.get(this).addCallback(rigCallback);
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
        // Mirror of the onResume registration (finding 23): stop feeding
        // a screen the user cannot see.
        RigClient.get(this).removeCallback(rigCallback);
    }

    private int dp(float v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }

    /** The header control scale (the ModelsActivity row clamp): the display
     *  metrics against the 1024×600 design grid, clamped to [0.9, 2.4]. */
    private static float headerU(Activity a) {
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        a.getWindowManager().getDefaultDisplay().getMetrics(dm);
        float u = Math.min(dm.widthPixels / 1024f, dm.heightPixels / 600f);
        if (u < 0.9f) {
            u = 0.9f;
        } else if (u > 2.4f) {
            u = 2.4f;
        }
        return u;
    }
}
