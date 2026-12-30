package org.rigweb.kiosk.ui;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.android.common.UiCompat;
import org.rigweb.kiosk.net.ModelsSnapshot;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;

/**
 * Models screen (REQUIREMENTS 2.3): the rig's starter/model list with
 * start/stop actions, grouped by model family exactly like the web UI —
 * parallel ascending, then context ascending, families in first-occurrence
 * order (null family -> "Other"). The currently served model is highlighted
 * (CURRENT badge); usage-journal speed chips ride each row.
 *
 * Built programmatically (no layout XML): rows are cheap here and the list
 * shape changes with every fetch. All colors come from the active Theme;
 * typography scales with uRow, the resolution unit measured in dp
 * (density-aware, the shared {@link ThemedDialogs#unitFor} contract, K35);
 * every face is the bundled Noto Sans pair ({@link ScreenFonts}) — the same
 * type set as the dashboard.
 *
 * <p>No Holo widget survives on this screen (user: «стиль models выбивается
 * из общего!»): buttons are flat {@link Pill} controls in the canvas pill
 * language (tinted fully-rounded bg, 1u stroke, bold Noto, tone swap on
 * press), badges/chips ride the same chip style, and the confirmations are
 * themed {@link Dialog}s ({@link #showConfirm}) painted from Theme — the
 * view-tree equivalent of SettingsView.drawPill / Draw.chip.
 *
 * Like StrataActivity this never touches the RigClient poll loop lifecycle —
 * it only adds/removes callbacks and fires on-demand fetches/actions.
 */
public class ModelsActivity extends Activity {

    private Theme theme;
    private String appliedTheme;
    /** The language the screen was built with (E-2): the header and the
     *  cached row labels bake at create time, so a resume mismatch
     *  recreates the screen (same contract as the theme). */
    private String appliedLang;
    private float uRow = 1f;

    /** The window root (K5 fix 3): the safe-edge padding lives here — the
     *  band frame around the scroll view — so the ScrollView itself never
     *  carries padding. On the API 19 tablet a padded ScrollView mis-renders
     *  its scroll range (the last rows read as cut out while scrolling),
     *  and on API 21+ the sticky-immersive insets listener re-padded the
     *  scroll root mid-scroll; both quirks now land on this plain wrapper.
     *  The screen surface stays theme.bg on the scroll view inside. */
    private LinearLayout root;
    /** The scrolling body: header + status line + list container (field so
     *  onConfigurationChanged can rebuild the header in place). */
    private LinearLayout content;
    private LinearLayout header;
    private LinearLayout listContainer;
    private TextView engineStatus;
    private ScrollView scroll;
    /** The list opens at the top once, after the first rebuild (the
     *  focus/scroll race on a cold start could land on the list bottom).
     *  K5 fix 5: homing is synchronous now — a posted scrollTo(0,0) could
     *  land mid-gesture on a slow cold start and snap the first drag back
     *  to the top. */
    private boolean homed;

    /** K5 P1: the list rebuild races the user's scroll/fling — the 10 s
     *  refresh and the loading-id change fire exactly while the user
     *  watches/scrolls during a model load. While a finger is down (or a
     *  fling is still settling) rebuilds are deferred; the settle watch
     *  below releases them once the scroll position has been stable for
     *  two consecutive ticks. */
    private boolean listTouching;
    private boolean rebuildPending;
    private boolean settleActive;
    private int settleLastY = -1;
    private int settleStable;
    private final Handler settleChecker = new Handler(Looper.getMainLooper());
    private final Runnable settleTick = new Runnable() {
        @Override
        public void run() {
            if (!resumed || isFinishing()) {
                return;
            }
            if (listTouching) {
                // a new gesture started while settling: watch again
                settleLastY = -1;
                settleStable = 0;
                settleChecker.postDelayed(this, 100L);
                return;
            }
            int y = scroll.getScrollY();
            if (y == settleLastY) {
                settleStable++;
            } else {
                settleStable = 0;
                settleLastY = y;
            }
            if (settleStable >= 2) {
                settleActive = false;
                if (rebuildPending) {
                    rebuildPending = false;
                    rebuildList();
                }
                // a status text that changed while the list was being
                // scrolled lands now, never between fling frames
                if (statusPending) {
                    updateEngineStatus();
                }
                return;
            }
            settleChecker.postDelayed(this, 100L);
        }
    };
    /** K5 P2: the status line used to setText/setTextColor on every poll
     *  (~1 Hz) even when the content was identical — a full text-change
     *  pipeline re-measuring the list once per second between fling
     *  frames (worst on the 2013 tablet). The last applied text/color are
     *  cached and identical updates are skipped; a real change while the
     *  user scrolls is deferred to the settle watch. */
    private String lastStatusText;
    private int lastStatusColor;
    private boolean statusPending;

    /** null while the first fetch is in flight; modelsError marks a failure. */
    private ModelsSnapshot models;
    private boolean modelsError;

    /** Latest snapshot: engine state for the status line + loading rows. */
    private Snapshot engine;
    private String lastLoadingId = "";
    private boolean busy;

    /** Throttled list refresh (S2 fix): the list/CURRENT badges/speed chips
     *  were a snapshot of onResume plus the screen's own start/stop, so a
     *  change made through the web UI only became visible after leaving the
     *  screen. The engine callback fires on every poll (1 s), so the list is
     *  re-read at most once per this many ms while the screen is visible.
     *  A time gate — not an engine-state key — because external changes do
     *  not always touch the engine state: a starter-list edit in the web UI
     *  leaves up/modelId/uptime untouched, yet the list must follow it. */
    private static final long MODELS_REFRESH_MS = 10000L;
    /** uptimeMillis stamp of the last fetchModels() issue (0 = never). */
    private long lastModelsFetchMs;
    /** False while the screen is not visible (onPause .. onResume): no
     *  timed refreshes for a backgrounded screen. */
    private boolean resumed;

    /** Consecutive poll failures, mirrored from the engine callback (S3):
     *  the status line keeps the last good snapshot, but from the second
     *  consecutive error it is marked not-live exactly like the dashboard
     *  NO CONNECTION plate. Every successful poll clears it. */
    private int engineErrors;
    /** Not-live marker threshold (S3, mirrors MonitorView.STALE_AFTER_SEC):
     *  the snapshot older than this many wall-clock seconds counts as
     *  stale even without an error callback. */
    private static final long STALE_AFTER_SEC = 10L;
    /** The view-tree screen has no draw ticker, so the age condition needs
     *  its own cadence while the screen is visible: a re-check every 5 s.
     *  A healthy feed re-renders the line on every poll anyway — the
     *  re-check only bites when the feed goes silent without an error
     *  callback (a dead poll worker). */
    private static final long STALE_CHECK_MS = 5000L;
    private final Handler staleChecker = new Handler(Looper.getMainLooper());
    private final Runnable staleTick = new Runnable() {
        @Override
        public void run() {
            if (resumed && !isFinishing()) {
                updateEngineStatus();
                staleChecker.postDelayed(this, STALE_CHECK_MS);
            }
        }
    };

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
            if (!resumed || isFinishing()) {
                return;
            }
            int rotation = getWindowManager().getDefaultDisplay()
                    .getRotation();
            if (rotation != lastRotation) {
                lastRotation = rotation;
                UiCompat.applySafeEdges(ModelsActivity.this, root,
                        Prefs.safeMarginDp(ModelsActivity.this),
                        Prefs.safeSides(ModelsActivity.this));
            }
            rotationChecker.postDelayed(this, ROTATION_CHECK_MS);
        }
    };

    private final StringBuilder sb = new StringBuilder(96);

    // cached strings
    private String strUnitToks;
    private String strGroupOther;
    // meta-row abbreviations (engine vocabulary, E-2: resources so the
    // two dictionaries stay the single source; identical in both)
    private String strModelsCtx;
    private String strModelsSlots;
    private String strModelsMt;

    private RigClient.Callback engineCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // First line (E-2): every getString below (header, cached row
        // labels) reads the picked dictionary, never the system locale.
        Lang.apply(this);
        appliedTheme = Prefs.theme(this);
        appliedLang = Prefs.language(this);
        setTheme(Prefs.THEME_LIGHT.equals(appliedTheme)
                ? R.style.Kiosk_Light : R.style.Kiosk_Dark);
        theme = Theme.get(appliedTheme);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Bundled Noto Sans (the dashboard's faces) for every text control
        // below; loaded once here — never at draw time.
        ScreenFonts.ensure(this);

        // Resolution unit for programmatic sizing (REQUIREMENTS 1.5).
        computeURow();

        strUnitToks = getString(R.string.unit_toks);
        strGroupOther = getString(R.string.models_group_other);
        strModelsCtx = getString(R.string.models_ctx);
        strModelsSlots = getString(R.string.models_slots);
        strModelsMt = getString(R.string.models_mt);

        int pad = dp(12f);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, pad / 2, pad / 2, pad);

        // ---- header: title + custom back control (K6: the shared
        // PageHeader — the same drawn design on every device, compact on
        // phones via its physical-width scale; replaces the baked title +
        // neutral Pill that ate the screen on phones)
        header = buildHeader();
        content.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- engine status line (updated on every snapshot)
        engineStatus = new TextView(this);
        engineStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * uRow);
        engineStatus.setTypeface(ScreenFonts.regular());
        engineStatus.setSingleLine(true);
        engineStatus.setEllipsize(TextUtils.TruncateAt.END);
        engineStatus.setPadding(0, dp(4f * uRow), 0, dp(8f * uRow));
        content.addView(engineStatus, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- model list container
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        content.addView(listContainer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        scroll = new ScrollView(this);
        // The screen surface follows the Theme token, not only the window
        // theme: the canvas screens paint theme.bg themselves, and the
        // view-tree screen must never depend on the window background
        // agreeing with it (light-theme bug: light rows over a dark
        // surface when the two sources of the background disagreed).
        // K5 fix 3: the safe-edge band frame (applySafeEdges paints the
        // root black/transparent) now lands on the wrapper BELOW this
        // view, so the theme.bg guarantee holds again — applySafeEdges
        // used to overwrite the scroll root's background with the band
        // color.
        scroll.setBackgroundColor(theme.bg);
        scroll.addView(content);

        // K5 fix 3: plain wrapper around the ScrollView carries the
        // safe-edge padding — a padded ScrollView mis-renders its scroll
        // range on the API 19 tablet and gets re-padded mid-scroll by the
        // sticky-immersive insets listener on API 21+.
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        UiCompat.enterImmersive(this);
        // Forced orientation and safe edges (user request 2026-12-23):
        // the padding insets the whole screen body inside the band frame.
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));

        // K5 P1: track the user's touch on the list so rebuilds (10 s
        // refresh, loading-id change) never tear the rows down under an
        // active scroll/fling.
        installListTouchTracking();

        // ---- engine state feed (status line + loading rows)
        engineCallback = new RigClient.Callback() {
            @Override
            public void onSnapshot(Snapshot s) {
                engine = s;
                // a successful poll clears the not-live marker (S3, mirror
                // of the dashboard reset in KioskActivity.onSnapshot)
                engineErrors = 0;
                updateEngineStatus();
                String loadingId = engineLoadingId();
                if (!equalsOrEmpty(loadingId, lastLoadingId)) {
                    lastLoadingId = loadingId != null ? loadingId : "";
                    if (models != null && !modelsError && !isFinishing()) {
                        requestRebuild(); // the loading row appears/disappears
                    }
                }
                maybeRefreshModels();
            }

            @Override
            public void onConnectionError(int consecutiveErrors, String detail) {
                // The status line follows the last good snapshot, but the
                // failure count rides it: from the second consecutive error
                // the line carries the NO CONNECTION marker (S3, mirror of
                // the dashboard banner), so a frozen feed is never shown
                // as if it were live.
                engineErrors = consecutiveErrors;
                updateEngineStatus();
            }
        };
    }

    @Override
    protected void onResume() {
        super.onResume();
        Lang.apply(this);   // self-heal: resources follow the persisted choice
        // Theme or language may have changed in Settings while we paused.
        // The header and the cached row labels bake at create time, so a
        // mismatch recreates the screen (same contract as the theme).
        if (!Prefs.theme(this).equals(appliedTheme)
                || !Prefs.language(this).equals(appliedLang)) {
            recreate();
            return;
        }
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
        // A gesture interrupted by the pause leaves the settle watch dead
        // (its tick was removed in onPause) with the deferral flags still
        // set: drop them so the fetch below rebuilds now instead of
        // deferring to a watch that will never run again.
        listTouching = false;
        settleActive = false;
        rebuildPending = false;
        statusPending = false;
        resumed = true;
        // Rig feed (finding 23): added while the screen is visible (the
        // onPause removal mirrors it) — the callback fires on every poll,
        // and a hidden screen must not rebuild its rows. fetchModels()
        // below refreshes the list on every return, so nothing goes stale.
        RigClient.get(this).addCallback(engineCallback);
        fetchModels();
        // not-live re-check cadence while visible (S3)
        staleChecker.removeCallbacks(staleTick);
        staleChecker.postDelayed(staleTick, STALE_CHECK_MS);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // A backgrounded screen gets no timed list refreshes; onResume
        // re-fetches once anyway.
        resumed = false;
        staleChecker.removeCallbacks(staleTick);
        settleChecker.removeCallbacks(settleTick);
        rotationChecker.removeCallbacks(rotationTick);
        // The rig feed stops with the screen (finding 23).
        RigClient.get(this).removeCallback(engineCallback);
    }

    /**
     * K5 P1 touch tracking on the list (see {@link #listTouching}). The
     * listener is a passive gesture tracker: it returns false so the
     * ScrollView keeps the whole gesture and the row pills keep their
     * clicks — the listener never detects a click of its own, so there is
     * nothing to delegate to {@code performClick} (hence the suppression;
     * the accessibility lint reads a tracking listener as a click sink).
     */
    @SuppressLint("ClickableViewAccessibility")
    private void installListTouchTracking() {
        scroll.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        listTouching = true;
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        listTouching = false;
                        startSettleWatch();
                        break;
                    default:
                        break;
                }
                return false;
            }
        });
    }

    /**
     * Rotation without recreate (the manifest declares configChanges):
     * the row scale uRow and the baked header sizes were computed at
     * create time, so with Prefs.orientation=auto a rotation used to leave
     * every row's text size at the old orientation's value (K5 fix 4).
     * Recompute the scale, rebuild the baked header and re-fill the rows;
     * the scroll offset restore is clamped against the new content height.
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        computeURow();
        content.removeView(header);
        header = buildHeader();
        content.addView(header, 0, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        engineStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * uRow);
        rebuildList();
        // K9: re-apply the safe edges at the settled rotation — the band
        // wrapper must follow the new logical mask (Prefs.safeSides
        // converts the physical storage per rotation), otherwise the
        // band keeps the pre-rotation edge (K9 round-1 repro). This
        // fires only when the configuration category flips (portrait to
        // landscape); rotations inside one category raise no
        // configuration change — the rotation settle watch covers those.
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
    }

    /** The resolution unit for programmatic sizing (REQUIREMENTS 1.5),
     *  measured in dp (density-aware, the shared ThemedDialogs.unitFor
     *  contract, K35) so SP text and DP sizes do not inflate with density;
     *  recomputed on rotation (K5 fix 4). */
    private void computeURow() {
        android.view.Display display = getWindowManager().getDefaultDisplay();
        float density = getResources().getDisplayMetrics().density;
        uRow = rowUnitFor(display.getWidth(), display.getHeight(), density);
    }

    /** Pure core of {@link #computeURow}: the density-aware row unit, the
     *  same contract as {@link ThemedDialogs#unitFor}. */
    static float rowUnitFor(int widthPx, int heightPx, float density) {
        return ThemedDialogs.unitFor(widthPx, heightPx, density);
    }

    /** The shared custom page header (K6): drawn back control + compact
     *  title; rebuilt on rotation/theme/language changes like the old
     *  baked header was. padded=false: the header sits inside the
     *  scrolling content, whose padding already insets the whole body —
     *  the bar aligns with the status line and rows below it instead of
     *  doubling the side inset. */
    private LinearLayout buildHeader() {
        return PageHeader.build(this, theme, R.string.models_title,
                getString(R.string.back), new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        finish();
                    }
                }, false);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            UiCompat.enterImmersive(this);
        }
    }

    @Override
    protected void onDestroy() {
        staleChecker.removeCallbacks(staleTick);
        settleChecker.removeCallbacks(settleTick);
        rotationChecker.removeCallbacks(rotationTick);
        if (activeDialog != null) {
            activeDialog.dismiss();   // window leak on recreate()
            activeDialog = null;
        }
        super.onDestroy();
    }

    /** The two-step confirm dialog currently on screen (only one at a
     *  time); dismissed in onDestroy so a recreate() cannot leak it. */
    private Dialog activeDialog;

    // ------------------------------------------------------------- fetching

    private void fetchModels() {
        lastModelsFetchMs = SystemClock.uptimeMillis();
        RigClient.get(this).fetchModels(new RigClient.ModelsListener() {
            @Override
            public void onModels(ModelsSnapshot m) {
                if (isFinishing()) {
                    return;
                }
                models = m;
                modelsError = false;
                requestRebuild();
            }

            @Override
            public void onError(String detail) {
                if (isFinishing()) {
                    return;
                }
                models = null;
                modelsError = true;
                requestRebuild();
            }
        });
    }

    /**
     * Throttled list refresh driven by the engine callback (S2 fix): the
     * snapshot feed fires on every poll (1 s), so re-reading /api/models on
     * every snapshot would be needless load; the list is re-read at most
     * once per {@link #MODELS_REFRESH_MS} while the screen is visible.
     * Skipped while the screen's own start/stop is in flight (busy) —
     * doAction's onResult refreshes right after the operation, so no fetch
     * is lost and none is duplicated. A modal confirm dialog on top needs
     * no guard: a rebuild behind it is invisible until the dialog closes.
     */
    private void maybeRefreshModels() {
        if (!resumed || busy || isFinishing()) {
            return;
        }
        if (SystemClock.uptimeMillis() - lastModelsFetchMs < MODELS_REFRESH_MS) {
            return;
        }
        fetchModels();
    }

    // ---------------------------------------------------------- list render

    /**
     * Rebuild request with the K5 P1 gesture guard: while a finger is on
     * the list (or a fling is still settling) the teardown is deferred —
     * the 10 s refresh and the loading-id change used to fire exactly
     * while the user scrolled, and the removeAllViews/refill/scrollTo
     * sequence tore rows out under an active fling (the reported ghosts,
     * trails and blank patches). The settle watch releases the deferred
     * rebuild once the scroll position has been stable for two ticks.
     */
    private void requestRebuild() {
        if (listTouching || settleActive) {
            rebuildPending = true;
            return;
        }
        rebuildList();
    }

    /** Starts the post-gesture settle watch (K5 P1): after ACTION_UP a
     *  fling keeps scrolling for a while; the watch waits until the
     *  scroll position has been stable for two consecutive 100 ms ticks
     *  before releasing a deferred rebuild. */
    private void startSettleWatch() {
        settleActive = true;
        settleChecker.removeCallbacks(settleTick);
        settleLastY = -1;
        settleStable = 0;
        settleChecker.postDelayed(settleTick, 100L);
    }

    /** Rebuilds the whole list: sorting, family grouping, rows, chips. */
    private void rebuildList() {
        // The timed refresh (S2 fix) rebuilds behind a possibly scrolled
        // list: keep the user's position across the swap instead of
        // snapping back to the top. K5 P1: the offset is no longer applied
        // synchronously — stock scrollTo does NOT clamp against the
        // post-layout content, so a shorter rebuilt list used to over-
        // scroll into blank space until the next gesture, and during an
        // active fling the restore fought the pending FlingRunnable. The
        // restore now runs after the next layout pass, clamped to the NEW
        // content height ({@link #restoreScrollY}).
        final int scrollY = scroll.getScrollY();
        listContainer.removeAllViews();
        if (modelsError) {
            listContainer.addView(messageView(
                    getString(R.string.models_list_error), theme.err));
            return;
        }
        if (models == null) {
            return; // first fetch still in flight
        }
        if (models.items.length == 0) {
            listContainer.addView(messageView(
                    getString(R.string.models_list_empty), theme.textDim));
            return;
        }
        if (!homed) {
            // once per screen open: a cold start could land the focus/scroll
            // race at the list bottom; the user always sees the first group.
            // K5 fix 5: synchronous — offset 0 is always a valid offset, so
            // no post-layout clamp is needed and, unlike the old posted
            // runnable, it can never land mid-gesture and snap the user's
            // first drag back to the top.
            homed = true;
            scroll.scrollTo(0, 0);
        }

        // parallel asc, then context asc, then id (mirrors the web UI order)
        ModelsSnapshot.Item[] items = models.items.clone();
        Arrays.sort(items, new Comparator<ModelsSnapshot.Item>() {
            @Override
            public int compare(ModelsSnapshot.Item a, ModelsSnapshot.Item b) {
                if (a.parallel != b.parallel) {
                    return a.parallel < b.parallel ? -1 : 1;
                }
                if (a.context != b.context) {
                    return a.context < b.context ? -1 : 1;
                }
                String ia = a.id != null ? a.id : "";
                String ib = b.id != null ? b.id : "";
                return ia.compareTo(ib);
            }
        });

        // group by family, first-occurrence order (LinkedHashMap)
        LinkedHashMap<String, List<ModelsSnapshot.Item>> groups =
                new LinkedHashMap<String, List<ModelsSnapshot.Item>>();
        for (int i = 0; i < items.length; i++) {
            ModelsSnapshot.Item it = items[i];
            String fam = it.family != null && it.family.length() > 0
                    ? it.family : strGroupOther;
            List<ModelsSnapshot.Item> list = groups.get(fam);
            if (list == null) {
                list = new ArrayList<ModelsSnapshot.Item>();
                groups.put(fam, list);
            }
            list.add(it);
        }

        for (Map.Entry<String, List<ModelsSnapshot.Item>> entry
                : groups.entrySet()) {
            addFamilyHeader(entry.getKey());
            List<ModelsSnapshot.Item> list = entry.getValue();
            for (int i = 0; i < list.size(); i++) {
                addRow(list.get(i));
            }
        }
        if (scrollY > 0) {
            restoreScrollY(scrollY);
        }
    }

    /**
     * Restores a captured scroll offset after the next layout pass,
     * clamped to the rebuilt content height (K5 P1): the one-shot
     * global-layout listener runs once the new rows are measured and laid
     * out, so {@link ScrollClamp#clamp} sees the real content height —
     * a shorter list collapses the offset to its bottom instead of
     * leaving blank space under the last row.
     */
    private void restoreScrollY(final int wanted) {
        final ViewTreeObserver vto = scroll.getViewTreeObserver();
        vto.addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                vto.removeOnGlobalLayoutListener(this);
                View child = scroll.getChildAt(0);
                int contentH = child != null ? child.getHeight() : 0;
                scroll.scrollTo(0, ScrollClamp.clamp(wanted, contentH,
                        scroll.getHeight()));
            }
        });
    }

    private void addFamilyHeader(String family) {
        TextView tv = new TextView(this);
        tv.setText(family);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * uRow);
        tv.setTypeface(ScreenFonts.bold());
        tv.setAllCaps(true);
        tv.setTextColor(theme.accent);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10f * uRow);
        lp.bottomMargin = dp(3f * uRow);
        listContainer.addView(tv, lp);
    }

    private void addRow(final ModelsSnapshot.Item item) {
        boolean current = models.current != null && models.current.length() > 0
                && item.id != null && item.id.equals(models.current);
        final boolean running = item.running || current;

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(10f * uRow);
        row.setPadding(pad, pad, pad, pad);
        // row card: the canvas card language — panel fill, tone stroke,
        // the shared 14u card radius (MonitorView cardR), not a Holo box
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(Math.max(6f, 14f * uRow)));
        bg.setColor(theme.panel);
        bg.setStroke((int) Math.max(1f, uRow), running ? theme.accent : theme.border);
        row.setBackground(bg);

        // ---- left column: name(+badge) / meta / chips / loading
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout nameLine = new LinearLayout(this);
        nameLine.setOrientation(LinearLayout.HORIZONTAL);
        nameLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(this);
        name.setText(item.name != null ? item.name
                : (item.id != null ? item.id : Draw.DASH));
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f * uRow);
        name.setTypeface(ScreenFonts.bold());
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setTextColor(theme.text);
        // width 0 + weight 1 (E-4 3.6): the name takes the space left
        // after the CURRENT badge, so a long name ellipsises instead of
        // pushing the badge off the row (the badge sits at the name-line's
        // right edge either way)
        nameLine.addView(name, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (current) {
            TextView badge = newChip(getString(R.string.models_current_badge),
                    9f, theme.accentTint, theme.accent, theme.accentText, true);
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            badgeLp.leftMargin = dp(6f * uRow);
            nameLine.addView(badge, badgeLp);
        }
        col.addView(nameLine, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // meta: id · ctx N · M slots
        TextView meta = new TextView(this);
        sb.setLength(0);
        sb.append(item.id != null ? item.id : Draw.DASH);
        sb.append(" · ").append(strModelsCtx).append(' ')
                .append(item.context);
        sb.append(" · ").append(item.parallel).append(' ')
                .append(strModelsSlots);
        meta.setText(sb.toString());
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * uRow);
        meta.setTypeface(ScreenFonts.regular());
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        meta.setTextColor(theme.textDim);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = dp(2f * uRow);
        col.addView(meta, metaLp);

        // speed chips from the usage journal (active -> accent chip)
        ModelsSnapshot.Speed speed = findSpeed(item.id);
        if (speed != null) {
            sb.setLength(0);
            Draw.fmtFixed(sb, speed.tpsStream, 1);
            sb.append(' ').append(strUnitToks);
            if (!Double.isNaN(speed.tps) && speed.tps > 0) {
                sb.append("  ·  ").append(strModelsMt).append(' ');
                Draw.fmtFixed(sb, speed.tps, 1);
                sb.append(' ').append(strUnitToks);
            }
            TextView chip = newChip(sb.toString(), 11f,
                    speed.active ? theme.accentTint : theme.card2,
                    speed.active ? theme.accent : theme.border,
                    speed.active ? theme.accentText : theme.textDim, false);
            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            chipLp.topMargin = dp(4f * uRow);
            col.addView(chip, chipLp);
        }

        // loading indicator for the model the engine is loading right now
        String loadingId = engineLoadingId();
        if (loadingId != null && loadingId.equals(item.id)) {
            sb.setLength(0);
            Draw.fmtDur(sb, loadingElapsedSec());
            TextView load = newChip(
                    getString(R.string.models_row_loading, sb.toString()),
                    11f, theme.warnTint, theme.warn, theme.warnText, false);
            LinearLayout.LayoutParams loadLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            loadLp.topMargin = dp(4f * uRow);
            col.addView(load, loadLp);
        }

        // ---- action pill (start = accent, stop = danger tone)
        Pill action = new Pill(this, theme, uRow,
                running ? getString(R.string.models_stop)
                        : getString(R.string.models_start),
                running ? Pill.TONE_ERR : Pill.TONE_ACCENT, 12.5f);
        action.setEnabled(item.id != null && !busy);
        if (!action.isEnabled()) {
            action.setAlpha(0.45f);
        }
        action.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (busy) {
                    return;
                }
                if (running) {
                    confirmStop(item);
                } else {
                    confirmStart(item);
                }
            }
        });
        row.addView(action, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(4f * uRow);
        listContainer.addView(row, rowLp);
    }

    private TextView messageView(String text, int color) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTypeface(ScreenFonts.regular());
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f * uRow);
        tv.setPadding(dp(8f * uRow), dp(16f * uRow),
                dp(8f * uRow), dp(16f * uRow));
        return tv;
    }

    // -------------------------------------------------------- engine status

    private void updateEngineStatus() {
        Snapshot.Engine e = engine != null ? engine.engine : null;
        String text;
        int color;
        if (e == null || !e.known) {
            text = getString(R.string.models_engine_no_response);
            color = theme.err;
        } else if (e.loading != null) {
            sb.setLength(0);
            Draw.fmtDur(sb, loadingElapsedSec());
            text = getString(R.string.models_engine_loading,
                    e.loading.modelId != null ? e.loading.modelId : Draw.DASH,
                    sb.toString());
            color = theme.warn;
        } else if (e.up) {
            text = getString(R.string.models_engine_running,
                    e.modelId != null ? e.modelId : Draw.DASH);
            color = theme.ok;
        } else {
            text = getString(R.string.models_engine_stopped);
            color = theme.textDim;
        }
        // Not-live marker (S3, mirrors the dashboard banner): from the
        // second consecutive poll error (NO CONNECTION) or once the last
        // snapshot is older than STALE_AFTER_SEC (STALE DATA), the line
        // keeps the last good state but carries the same banner vocabulary
        // in the banner's colour. Every successful poll clears it.
        boolean noConn = engineErrors >= 2;
        boolean stale = !noConn && engine != null
                && snapshotAgeSec() > STALE_AFTER_SEC;
        if (noConn || stale) {
            text = text + "  ·  " + getString(noConn
                    ? R.string.banner_no_connection
                    : R.string.banner_stale);
            color = noConn ? theme.err : theme.warn;
        }
        // K5 P2: identical content never re-enters the text-change
        // pipeline (it re-measured the whole list once per poll between
        // fling frames); a real change while the user scrolls is deferred
        // to the settle watch so the loading timer line cannot reflow the
        // list mid-gesture either.
        if (text.equals(lastStatusText) && color == lastStatusColor) {
            return;
        }
        if (listTouching || settleActive) {
            statusPending = true;
            return;
        }
        lastStatusText = text;
        lastStatusColor = color;
        statusPending = false;
        engineStatus.setText(text);
        engineStatus.setTextColor(color);
    }

    /** Wall-clock age of the last engine snapshot in seconds (the
     *  dashboard banner rule: now − snapshot ts, clamped at 0); call
     *  only with a non-null {@link #engine}. */
    private long snapshotAgeSec() {
        long age = System.currentTimeMillis() / 1000L - (long) engine.ts;
        return age > 0 ? age : 0;
    }

    /** Model id the engine is loading, or null when not loading. */
    private String engineLoadingId() {
        if (engine == null || engine.engine.loading == null) {
            return null;
        }
        return engine.engine.loading.modelId;
    }

    private double loadingElapsedSec() {
        if (engine == null || engine.engine.loading == null) {
            return 0;
        }
        double elapsed = System.currentTimeMillis() / 1000.0 - engine.engine.loading.since;
        return elapsed > 0 ? elapsed : 0;
    }

    private static boolean equalsOrEmpty(String a, String b) {
        return a == null ? b == null || b.isEmpty() : a.equals(b);
    }

    private ModelsSnapshot.Speed findSpeed(String modelId) {
        if (models == null || modelId == null) {
            return null;
        }
        for (int i = 0; i < models.speeds.length; i++) {
            ModelsSnapshot.Speed s = models.speeds[i];
            if (modelId.equals(s.model)) {
                return s;
            }
        }
        return null;
    }

    // -------------------------------------------------------------- actions

    /** Two-step confirmation: details first, then "Are you sure?". */
    private void confirmStart(final ModelsSnapshot.Item item) {
        final String id = itemId(item);
        showConfirm(getString(R.string.models_confirm_start_title),
                getString(R.string.models_confirm_start_msg, id),
                getString(R.string.models_start), Pill.TONE_ACCENT,
                new Runnable() {
                    @Override
                    public void run() {
                        confirmStartFinal(id);
                    }
                });
    }

    private void confirmStartFinal(final String id) {
        showConfirm(getString(R.string.models_confirm_final_title),
                getString(R.string.models_final_start, id),
                getString(R.string.models_start), Pill.TONE_ACCENT,
                new Runnable() {
                    @Override
                    public void run() {
                        doAction(id, true);
                    }
                });
    }

    /** Stop confirmation; warns when the engine is loading this very model. */
    private void confirmStop(final ModelsSnapshot.Item item) {
        final String id = itemId(item);
        String message = getString(R.string.models_confirm_stop_msg, id);
        String loadingId = engineLoadingId();
        if (loadingId != null && loadingId.equals(id)) {
            message += "\n\n" + getString(R.string.models_stop_loading_warn);
        }
        showConfirm(getString(R.string.models_confirm_stop_title), message,
                getString(R.string.models_stop), Pill.TONE_ERR,
                new Runnable() {
                    @Override
                    public void run() {
                        confirmStopFinal(id);
                    }
                });
    }

    private void confirmStopFinal(final String id) {
        showConfirm(getString(R.string.models_confirm_final_title),
                getString(R.string.models_final_stop, id),
                getString(R.string.models_stop), Pill.TONE_ERR,
                new Runnable() {
                    @Override
                    public void run() {
                        doAction(id, false);
                    }
                });
    }

    // ------------------------------------------------- app-style controls

    /**
     * Chip/badge in the canvas chip style: tinted fully-rounded fill, 1u
     * stroke in the tone color, Noto text (bold for heads and badges).
     */
    private TextView newChip(CharSequence s, float sizeSp, int bg, int stroke,
                             int fg, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp * uRow);
        tv.setTypeface(bold ? ScreenFonts.bold() : ScreenFonts.regular());
        tv.setTextColor(fg);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        int h = dp(Math.max(16f, 20f * uRow));
        tv.setHeight(h);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        // same gentle corner family as the buttons (see Draw.chipRadius)
        g.setCornerRadius(Draw.chipRadius(h, uRow));
        g.setStroke((int) Math.max(1f, uRow), stroke);
        int padX = dp(8f * uRow);
        tv.setPadding(padX, 0, padX, 0);
        tv.setBackgroundDrawable(g);
        return tv;
    }

    /**
     * Confirmation dialog in the shared app style ({@link ThemedDialogs}):
     * a Theme-painted panel card with Noto text and pill buttons — the
     * view-tree twin of the canvas cards. The two-step flow stays: details
     * dialog first, then the short final one.
     */
    private void showConfirm(String title, String message,
                             CharSequence positive, int tone,
                             final Runnable onConfirm) {
        // K35: the row scale (uRow) is now density-aware too — the same
        // shared ThemedDialogs.unitFor contract; the dialog keeps
        // ThemedDialogs.unit(this) so both use the identical unit.
        activeDialog = ThemedDialogs.confirm(this, theme,
                ThemedDialogs.unit(this), title,
                message, getString(R.string.models_cancel), positive, tone,
                new ThemedDialogs.OnConfirm() {
                    @Override
                    public void run() {
                        onConfirm.run();
                    }
                });
    }

    private void doAction(final String id, final boolean start) {
        busy = true;
        RigClient.ActionListener listener = new RigClient.ActionListener() {
            @Override
            public void onResult(boolean ok, int httpCode, String serverError) {
                busy = false;
                if (isFinishing()) {
                    return;
                }
                if (ok) {
                    Toast.makeText(ModelsActivity.this,
                            getString(start ? R.string.models_toast_started
                                            : R.string.models_toast_stopped, id),
                            Toast.LENGTH_LONG).show();
                } else if (httpCode == 401 || httpCode == 429) {
                    // Auth + TLS: the rig refused the mutation under
                    // server authorization — the same texts as the power
                    // surface (the twin lives in
                    // SettingsActivity.authFailureText).
                    Toast.makeText(ModelsActivity.this,
                            authFailureText(httpCode),
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(ModelsActivity.this,
                            R.string.models_toast_failed, Toast.LENGTH_LONG).show();
                }
                // The engine state changed: refresh the list (and its chips).
                fetchModels();
            }
        };
        RigClient client = RigClient.get(this);
        if (start) {
            client.startModel(id, listener);
        } else {
            client.stopModel(id, listener);
        }
    }

    /**
     * The localized refusal text for a mutation httpCode 401/429 (Auth +
     * TLS milestone): 401 splits into «secret not configured» (Prefs
     * empty — the UI reads Prefs directly, the documented RigClient
     * contract) vs «rejected — revoked or wrong»; 429 is the login rate
     * limit. Twin: SettingsActivity.authFailureText — both mutation
     * surfaces must show the same texts (shared auth_* string keys).
     */
    private CharSequence authFailureText(int httpCode) {
        if (httpCode == 429) {
            return getString(R.string.auth_rate_limited);
        }
        return Prefs.authSecret(this).length() == 0
                ? getString(R.string.auth_secret_missing)
                : getString(R.string.auth_secret_rejected);
    }

    private static String itemId(ModelsSnapshot.Item item) {
        return item.id != null ? item.id : "";
    }

    private int dp(float v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }
}
