package org.rigweb.kiosk.ui;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.kiosk.UiCompat;
import org.rigweb.kiosk.net.ModelsSnapshot;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Models screen (REQUIREMENTS 2.3): the rig's starter/model list with
 * start/stop actions, grouped by model family exactly like the web UI —
 * parallel ascending, then context ascending, families in first-occurrence
 * order (null family -> "Other"). The currently served model is highlighted
 * (CURRENT badge); usage-journal speed chips ride each row.
 *
 * Built programmatically (no layout XML): rows are cheap here and the list
 * shape changes with every fetch. All colors come from the active Theme;
 * typography scales with uRow, the same resolution unit as the canvas
 * screens (clamped so 960x540 stays readable and 2340x1080 stays sane), and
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

    private LinearLayout listContainer;
    private TextView engineStatus;
    private ScrollView scroll;
    /** The list opens at the top once, after the first rebuild (the
     *  focus/scroll race on a cold start could land on the list bottom). */
    private boolean homed;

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
        android.view.Display display = getWindowManager().getDefaultDisplay();
        uRow = Math.min(display.getWidth() / 1024f, display.getHeight() / 600f);
        if (uRow < 0.9f) {
            uRow = 0.9f;
        } else if (uRow > 2.4f) {
            uRow = 2.4f;
        }

        strUnitToks = getString(R.string.unit_toks);
        strGroupOther = getString(R.string.models_group_other);
        strModelsCtx = getString(R.string.models_ctx);
        strModelsSlots = getString(R.string.models_slots);
        strModelsMt = getString(R.string.models_mt);

        int pad = dp(12f);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, pad / 2, pad / 2, pad);

        // ---- header: title + back
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText(R.string.models_title);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f * uRow);
        title.setTypeface(ScreenFonts.bold());
        title.setSingleLine(true);
        title.setTextColor(theme.text);
        header.addView(title, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Pill back = new Pill(this, theme, uRow,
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
        scroll.setBackgroundColor(theme.bg);
        scroll.addView(content);
        setContentView(scroll);
        UiCompat.enterImmersive(this);
        // Forced orientation and safe edges (user request 2026-12-23):
        // the scroll view is the window root, so its padding insets the
        // whole screen body.
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, scroll, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));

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
                        rebuildList(); // the loading row appears/disappears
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
        UiCompat.applySafeEdges(this, scroll, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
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
        // The rig feed stops with the screen (finding 23).
        RigClient.get(this).removeCallback(engineCallback);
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
                rebuildList();
            }

            @Override
            public void onError(String detail) {
                if (isFinishing()) {
                    return;
                }
                models = null;
                modelsError = true;
                rebuildList();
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

    /** Rebuilds the whole list: sorting, family grouping, rows, chips. */
    private void rebuildList() {
        // The timed refresh (S2 fix) rebuilds behind a possibly scrolled
        // list: keep the user's position across the swap instead of
        // snapping back to the top. Restored right after the re-fill —
        // scrollTo clamps against the pre-layout child height, which is
        // the previous (steady-state) content height, so the offset
        // survives the empty-container moment of removeAllViews().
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
            // race at the list bottom; the user always sees the first group
            homed = true;
            final ScrollView sv = scroll;
            sv.post(new Runnable() {
                @Override
                public void run() {
                    sv.scrollTo(0, 0);
                }
            });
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
            scroll.scrollTo(0, scrollY);
        }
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
        activeDialog = ThemedDialogs.confirm(this, theme, uRow, title,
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

    private static String itemId(ModelsSnapshot.Item item) {
        return item.id != null ? item.id : "";
    }

    private int dp(float v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }
}
