package org.rigweb.kiosk.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.StatsMath;
import org.rigweb.kiosk.net.StatsSnapshot;

import java.util.HashMap;
import java.util.Locale;
import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;

/**
 * The Stats screen canvas (usage journal aggregates, GET /api/stats —
 * contract: android/rig-web-kiosk/docs/API.md «Статистика»). A port of the web Stats tab
 * (web/src/views/Stats.tsx) adapted to the kiosk idiom: the pinned
 * toolbar carries the period chips (Сутки/Неделя/Месяц/Всё) and the two
 * toggles («Накопительно», «учитывать reused»), three stacked-bar chart
 * cards (Usage / Cost / Energy, the Bars.tsx semantics: niceScale
 * gridlines, a dashed average line, value labels while the columns are
 * few, a 1.6 % minimum bar height) sit above the per-model table and the
 * passive prices strip; the content scrolls under the pinned toolbar
 * (the MonitorView scroll pattern).
 *
 * <p>Touch adaptations (no hover on a tablet): a tap on a DAILY bucket
 * drills into that day hour by hour (the web's drillDay — a custom
 * [dayStart, dayStart+1d) range in the RIG's calendar, the «← Назад»
 * chip returns); a tap on an HOURLY bucket shows the selected-bucket
 * readout in place of a tooltip (a second tap on the same bucket, or a
 * tap outside the charts, clears it).
 *
 * <p>VIEW-ONLY (user decision): no price editing, no journal reset, no
 * manual date range. The cost numbers recompute client-side from
 * fresh/reused/output with the price labels the answer carries
 * (StatsMath.costUsd mirrors the server's _usd_for), so the «учитывать
 * reused» toggle is a display mode — the journal stays untouched.
 *
 * <p>The fetch belongs to the view (one-shot per period change, not a
 * poll feed): StatsActivity calls {@link #refresh()} on resume; every
 * callback is posted to the main thread by RigClient. A failed refresh
 * keeps the previous answer on screen with an error banner (the kiosk
 * has no hover to hide stale values with — the banner is the signal).
 *
 * <p>Performance discipline (the MonitorView contract): every data
 * transform (cumulative mode, the reused toggle, the cost mirror, the
 * bucket labels, the y labels, the readouts) lands in the cached
 * strings/arrays of {@link #rebuild()}; onDraw only renders the cache —
 * zero allocations in the draw path. The geometry resolves once per
 * layout through the pure {@link #layout} static (the PopupPanels
 * pattern — the JVM tests pin it with a stub Paint). Java 8 without
 * desugaring: no java.time, no streams, no lambdas. API ≤ 19.
 */
public class StatsView extends View {

    /** The period vocabulary (the server's _WINDOWS names); the chips
     *  offer exactly these four, in this order. The single source is
     *  {@link Prefs#STATS_PERIODS} — the same array the persisted-value
     *  validator reads, so the chips and the validator cannot drift. */
    static final String[] PERIODS = Prefs.STATS_PERIODS;
    /** The window name of the drill-down fetch. */
    static final String WINDOW_CUSTOM = "custom";
    /** Value labels above the columns only while the columns are few
     *  (the web's Bars.tsx threshold). */
    static final int VALUE_LABEL_MAX_COLUMNS = 14;

    /** The month-name resources for the daily bucket labels (index 0 =
     *  January; the dictionaries carry the words). */
    private static final int[] MON_RES = {
            R.string.stats_mon_1, R.string.stats_mon_2, R.string.stats_mon_3,
            R.string.stats_mon_4, R.string.stats_mon_5, R.string.stats_mon_6,
            R.string.stats_mon_7, R.string.stats_mon_8, R.string.stats_mon_9,
            R.string.stats_mon_10, R.string.stats_mon_11,
            R.string.stats_mon_12,
    };

    // ------------------------------------------------------------- state

    private Theme theme;

    /** The last answer; null until the first one lands. */
    private StatsSnapshot stats;
    private boolean loading;
    /** Whether the LAST fetch ended in an error (the banner draws a
     *  fixed message; the failure detail itself is never stored). */
    private boolean hasError;

    /** The picked preset (Prefs) and the drill-down state: drilled shows
     *  one day hour by hour, backPeriod is the preset «← Назад» restores. */
    private String period;
    private String backPeriod;
    private double drillFrom;
    private double drillTo;
    private boolean drilled;

    /** «Накопительно» and «учитывать reused» (both persisted). */
    private boolean cum;
    private boolean reusedOn;
    /** The selected bucket for the readout rows (-1: none). */
    private int selected = -1;

    // ------------------------------------------------------ draw cache

    /** One stacked series of a chart card: colour + per-bucket values
     *  (already transformed: cumulative mode, reused toggle). Rebuilt
     *  by {@link #rebuild()}, read-only in the draw path. */
    private static final class Series {
        final int color;
        final String label;
        final double[] values;

        Series(int color, String label, double[] values) {
            this.color = color;
            this.label = label;
            this.values = values;
        }
    }

    private final Series[][] seriesCache = new Series[3][];
    /** Per card: the stacked totals, the scale top and the average
     *  (the legend + the average line). */
    private final double[][] totalsCache = new double[3][];
    private final double[] topCache = new double[3];
    private final double[] avgCache = new double[3];
    /** Per card: the y-axis labels, one per gridline step. The energy
     *  card carries two lines (value over unit, like the web's
     *  yLines): the value line lives here, the unit line in
     *  {@link #yUnitCache} ("" on the single-line cards) — the draw
     *  path renders the pair as-is, no substring split per frame. */
    private final String[][] yLabelsCache = new String[3][];
    private final String[][] yUnitCache = new String[3][];
    /** The x labels of the current bucket set (rig-calendar render). */
    private String[] bucketLabels = new String[0];
    /** The value labels above the columns (n ≤ 14 only). Rebuilt on
     *  EVERY rebuild() — see {@link #buildValueLabels}. */
    private String[][] valueLabelsCache;
    /** The legend average captions («в среднем X»; null in cum mode). */
    private final String[] avgCaption = new String[3];
    /** The card stat rows (two lines per card) + the prices strip. */
    private final String[] statRow1 = new String[3];
    private final String[] statRow2 = new String[3];
    private String pricesText = "";
    /** The selected-bucket readouts (null when nothing is selected). */
    private final String[] readout = new String[3];

    // ------------------------------------------------- table draw cache

    /** The speed join map (model_raw ?? model → the speeds row),
     *  rebuilt with every snapshot/toggle; the draw path only reads
     *  the precomputed cells, so the map never reaches onDraw. */
    private final HashMap<String, StatsSnapshot.SpeedRow> speedBy =
            new HashMap<String, StatsSnapshot.SpeedRow>();
    /** The table header labels for the current reusedOn state. */
    private String[] tableHeadersCache = new String[0];
    /** The numeric cells of the table rows, aligned with stats.byModel. */
    private String[][] tableCellsCache = new String[0][];
    /** The model cells as drawn: the name with the inactive suffix,
     *  ellipsized to the model column of the current layout. */
    private String[] tableModelCells = new String[0];
    /** The prices strip as drawn (ellipsized to the viewport width). */
    private String pricesDrawText = "";
    /** The readout rows as drawn (ellipsized to the card inner width;
     *  aligned with {@link #readout}, null when nothing is selected). */
    private final String[] readoutDraw = new String[3];

    // ---------------------------------------------------------- geometry

    private final Geom g = new Geom();
    private float scrollY;

    // pinch zoom state (user feature 2026-12-28: «зум свайпом как на
    // странице страта»): the same contract as StrataMonitorView —
    // zoom is the canvas scale applied to the whole drawn content,
    // panX and scrollY are the content-space offsets of the viewport
    // top-left, both clamped by ZoomMath.clampPan for the current
    // zoom. At 1x the panX range collapses to [0, 0] (the content
    // width equals the viewport width), so the fitted view behaves
    // exactly like before.
    private float zoom = 1f;
    private float panX;
    /** A multi-finger episode owns the gesture (pinch scaling): the
     *  single-finger pan stays suspended until every finger lifts, so
     *  a stale drag anchor can never jump the content when a pinch
     *  ends — and an episode that saw POINTER_DOWN never dispatches a
     *  tap. */
    private boolean pinching;

    // ------------------------------------------------------------- input

    private boolean scrolling;
    private float downX;
    private float downY;
    private float lastX;
    private float lastY;
    private final float touchSlop;
    /** Two stationary presses reset the zoom to 1x (the same detector
     *  and tolerances as the Strata page and the dashboard quick
     *  panel: a drag or a scroll never pairs — the movement cancels
     *  the press). */
    private final DoubleTapDetector doubleTap;
    private final ScaleGestureDetector scaleDetector;
    /** Double-tap window of the zoom reset: the same constant as the
     *  Strata page (StrataMonitorView), ViewConfiguration-style. */
    private static final long DOUBLE_TAP_TIMEOUT_MS = 300L;

    // ------------------------------------------------------------- paints

    private final Paint pCard = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGrid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pAvg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pHi = new Paint(Paint.ANTI_ALIAS_FLAG);

    // ------------------------------------------------------------ strings

    private final String[] periodLabels = new String[4];
    private String strCum;
    private String strReused;
    private String strBack;
    /** The back chip label («← Назад»), precomputed once: the toolbar
     *  draw path concatenates nothing per frame (K9 contract). */
    private String strBackChip;
    private final String[] cardTitles = new String[4];
    private String strAvgTpl;
    private String strLoading;
    private String strNoJournal;
    private String strUnavailable;
    private String strInactive;
    private final String[] months = new String[12];
    private String unitKwh;
    private String unitWh;
    private String unitH;
    private String unitMin;
    private String unitS;
    private String unitW;
    // table headers
    private String colModel;
    private String colRequests;
    private String colFresh;
    private String colReused;
    private String colOutput;
    private String colGeneration;
    private String colSolo;
    private String colMulti;
    private String colApi;
    private String colLast;
    // legend words
    private String lgReused;
    private String lgFresh;
    private String lgOutput;
    private String lgApiRub;
    private String lgLightRub;
    // row templates (filled by readStrings, consumed by rebuild)
    private String tplUsageRowR;
    private String tplUsageRow;
    private String tplUsageRow2;
    private String tplCostRow1;
    private String tplCostRow2;
    private String tplEnergyRow1;
    private String tplEnergyRow2;
    private String tplPricesRow;
    private String tplReadoutUsageR;
    private String tplReadoutUsage;
    private String tplReadoutCost;
    private String tplReadoutEnergy;

    public StatsView(Context context) {
        super(context);
        theme = Theme.get(Prefs.theme(context));
        ViewConfiguration vc = ViewConfiguration.get(context);
        touchSlop = vc.getScaledTouchSlop();
        // pinch zoom (user feature 2026-12-28): the same wiring as
        // the Strata page — the scale detector rides every touch
        // event (onTouchEvent feeds it first); the tap detector keeps
        // the dashboard quick panel's contract (device-calibrated
        // slop, the second tap may land twice as far, a multi-finger
        // press never counts — the caller-side exclusion via
        // pinching)
        doubleTap = new DoubleTapDetector(DOUBLE_TAP_TIMEOUT_MS,
                vc.getScaledTouchSlop(), vc.getScaledTouchSlop() * 2f);
        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector d) {
                        applyPinch(d.getScaleFactor(),
                                d.getFocusX(), d.getFocusY());
                        // handled: the detector refreshes its span
                        // baseline, so every callback carries an
                        // INCREMENTAL factor. A clamped step must not
                        // take the false path — the detector would
                        // keep accumulating against the stale
                        // baseline and the bound bite would lag a
                        // step behind.
                        return true;
                    }
                });
        period = Prefs.statsPeriod(context);
        cum = Prefs.statsCum(context);
        reusedOn = Prefs.statsReused(context);
        pAvg.setStyle(Paint.Style.STROKE);
        // the floor only until the first relayout scales the pen with
        // the layout unit (g.u resolves with the first layout; K10)
        pAvg.setStrokeWidth(1.4f);
        pAvg.setPathEffect(new DashPathEffect(new float[]{6f, 5f}, 0f));
        pGrid.setStyle(Paint.Style.STROKE);
        pBorder.setStyle(Paint.Style.STROKE);
        readStrings(context);
        applyTheme();
    }

    // ------------------------------------------------------------ strings

    private void readStrings(Context context) {
        periodLabels[0] = context.getString(R.string.stats_win_day);
        periodLabels[1] = context.getString(R.string.stats_win_week);
        periodLabels[2] = context.getString(R.string.stats_win_month);
        periodLabels[3] = context.getString(R.string.stats_win_all);
        strCum = context.getString(R.string.stats_cum);
        strReused = context.getString(R.string.stats_reused);
        strBack = context.getString(R.string.stats_back);
        strBackChip = "\u2190 " + strBack;
        cardTitles[0] = context.getString(R.string.stats_card_usage);
        cardTitles[1] = context.getString(R.string.stats_card_cost);
        cardTitles[2] = context.getString(R.string.stats_card_energy);
        cardTitles[3] = context.getString(R.string.stats_card_by_model);
        strAvgTpl = context.getString(R.string.stats_avg);
        strLoading = context.getString(R.string.stats_loading);
        strNoJournal = context.getString(R.string.stats_no_journal);
        strUnavailable = context.getString(R.string.stats_unavailable);
        strInactive = context.getString(R.string.stats_inactive);
        for (int i = 0; i < 12; i++) {
            months[i] = context.getString(MON_RES[i]);
        }
        unitKwh = context.getString(R.string.stats_unit_kwh);
        unitWh = context.getString(R.string.stats_unit_wh);
        unitH = context.getString(R.string.str_unit_h);
        unitMin = context.getString(R.string.str_unit_min);
        unitS = context.getString(R.string.str_unit_s);
        unitW = context.getString(R.string.strata_unit_w);
        colModel = context.getString(R.string.stats_col_model);
        colRequests = context.getString(R.string.stats_requests);
        colFresh = context.getString(R.string.stats_prompt_fresh);
        colReused = context.getString(R.string.stats_reused_col);
        colOutput = context.getString(R.string.stats_output);
        colGeneration = context.getString(R.string.stats_generation);
        colSolo = context.getString(R.string.stats_col_solo);
        colMulti = context.getString(R.string.stats_col_multi);
        colApi = context.getString(R.string.stats_col_api);
        colLast = context.getString(R.string.stats_col_last);
        lgReused = context.getString(R.string.stats_s_reused);
        lgFresh = context.getString(R.string.stats_prompt_fresh);
        lgOutput = context.getString(R.string.stats_output);
        lgApiRub = context.getString(R.string.stats_api_rub);
        lgLightRub = context.getString(R.string.stats_electricity_rub);
        tplUsageRowR = context.getString(R.string.stats_usage_row_r);
        tplUsageRow = context.getString(R.string.stats_usage_row);
        tplUsageRow2 = context.getString(R.string.stats_usage_row2);
        tplCostRow1 = context.getString(R.string.stats_cost_row1);
        tplCostRow2 = context.getString(R.string.stats_cost_row2);
        tplEnergyRow1 = context.getString(R.string.stats_energy_row1);
        tplEnergyRow2 = context.getString(R.string.stats_energy_row2);
        tplPricesRow = context.getString(R.string.stats_prices_row);
        tplReadoutUsageR = context.getString(R.string.stats_readout_usage_r);
        tplReadoutUsage = context.getString(R.string.stats_readout_usage);
        tplReadoutCost = context.getString(R.string.stats_readout_cost);
        tplReadoutEnergy = context.getString(R.string.stats_readout_energy);
    }

    // ------------------------------------------------------------- theme

    private void applyTheme() {
        pCard.setColor(theme.panel);
        pBorder.setColor(theme.border);
        pText.setColor(theme.text);
        pGrid.setColor(theme.borderSoft);
        pAvg.setColor(theme.textFaint);
        pHi.setColor(Draw.withAlpha(theme.text, 26));
        pText.setTypeface(ScreenFonts.regular());
    }

    // -------------------------------------------------------------- data

    /** Bumped by every {@link #refresh()}: a callback carries the seq it
     *  was issued with and drops itself once a newer refresh superseded
     *  it — a fast period switch can resolve an older fetch last (the
     *  web's useGuardedFetch/requestKey guard). Main-thread only: both
     *  callbacks arrive through RigClient's main-thread posting. */
    private long fetchSeq;

    /**
     * One fetch of the current period (or the drilled day). Called by
     * the host activity on every resume: a one-shot answer, no poll
     * feed. The previous answer stays on screen while the new one is
     * in flight (a fast LAN/hub answer makes a loading flash worse than
     * the stale frame).
     */
    public void refresh() {
        loading = true;
        hasError = false;
        final long seq = ++fetchSeq;
        RigClient.get(getContext()).fetchStats(
                drilled ? WINDOW_CUSTOM : period, drillFrom, drillTo,
                new RigClient.StatsListener() {
                    @Override
                    public void onStats(StatsSnapshot s) {
                        if (detached || seq != fetchSeq) {
                            return;      // a superseded request
                        }
                        stats = s;
                        loading = false;
                        hasError = false;
                        selected = -1;
                        relayout();
                        invalidate();
                    }

                    @Override
                    public void onStatsError(String detail) {
                        if (detached || seq != fetchSeq) {
                            return;      // a stale error over fresh data
                        }
                        loading = false;
                        // detail rides the StatsListener contract but
                        // is never stored: the banner draws a fixed
                        // message (C2-K3)
                        hasError = true;
                        invalidate();
                    }
                });
    }

    /** The detached gate: a late answer must not rebuild a dead screen. */
    private boolean detached;

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        detached = false;
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        detached = true;
    }

    /** Re-resolve the geometry (the table height follows the row count)
     *  and rebuild the draw cache after a data/state change. The
     *  geometry resolves FIRST: rebuild() closes with the width-bound
     *  draw strings (the ellipsize), which must see the final g. */
    private void relayout() {
        if (getWidth() > 0 && getHeight() > 0) {
            layout(getWidth(), getHeight(), g, tableRows(), pText,
                    chipLabels(), drilled);
            // the zoom-aware re-clamp (the Strata rotation contract:
            // the zoom survives a shape/size change, the pans re-clamp
            // for the current band): at 1x this is the exact pre-zoom
            // clamp against the layout's scrollMax
            float effMax = scrollBandMax(g.contentH, getHeight(), zoom);
            if (scrollY > effMax) {
                scrollY = effMax;
            }
            panX = ZoomMath.clampPan(panX, getWidth(), getWidth(), zoom);
            // the average-line pen scales with the unit like its
            // neighbours (pGrid) — K10
            pAvg.setStrokeWidth(Math.max(1.4f, 1.8f * g.u));
        }
        rebuild();
    }

    private int tableRows() {
        return stats != null ? stats.byModel.length : 0;
    }

    // ----------------------------------------------------------- actions

    private void selectPeriod(String p) {
        if (p == null || (p.equals(period) && !drilled)) {
            return;
        }
        period = p;
        drilled = false;
        selected = -1;
        Prefs.setStatsPeriod(getContext(), p);
        // synchronous geometry refresh (the toggleCum pattern): until
        // the answer lands, the old chips must not stay on screen — a
        // fast double tap would hit the stale chip layout with the new
        // index logic (K3)
        relayout();
        invalidate();
        refresh();
    }

    private void exitDrill() {
        if (!drilled) {
            return;
        }
        period = backPeriod != null ? backPeriod : Prefs.DEFAULT_STATS_PERIOD;
        drilled = false;
        selected = -1;
        relayout();          // K3: geometry follows the state at once
        invalidate();
        refresh();
    }

    /** The day drill-down: one daily bucket opens that day hour by hour
     *  (the web's drillDay — the range is the bucket's own local day in
     *  the rig's calendar; the server clamps the far end to now). */
    private void drillInto(StatsSnapshot.Bucket b) {
        if (stats == null || stats.bucketSec < 86400L || drilled) {
            return;
        }
        long[] range = StatsMath.dayRange(b.t, stats.tzOffsetSec);
        backPeriod = period;
        drillFrom = range[0];
        drillTo = range[1];
        drilled = true;
        selected = -1;
        relayout();          // K3: geometry follows the state at once
        invalidate();
        refresh();
    }

    private void toggleCum() {
        cum = !cum;
        Prefs.setStatsCum(getContext(), cum);
        rebuild();
        invalidate();
    }

    private void toggleReused() {
        reusedOn = !reusedOn;
        Prefs.setStatsReused(getContext(), reusedOn);
        rebuild();
        invalidate();
    }

    // ------------------------------------------------------------- layout

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        relayout();
    }

    /**
     * The ONE place the screen geometry is resolved (the computeLayout
     * contract): every number derives from the view size through the
     * canonical unit u = max(0.4, min(w/1024, h/600)) and the typography
     * floors. The axis gutter is the one data-dependent number: layout()
     * resolves its floor, rebuild() may only widen it to the measured
     * labels (axisGutterFit). Static and Paint-injected so the JVM tests
     * pin it with the WidthPaint stub (the PopupPanels pattern): the
     * stub's zero font metrics make the chip heights deterministic there
     * too.
     *
     * @param chipLabels the toolbar chips in layout order: the four
     *                   period labels, then (when showBack) the «←
     *                   Назад» chip, then the two toggles
     * @param showBack   insert the back chip after the period group
     * @param tableRows  the by_model row count (the table card height
     *                   follows it; an empty table keeps one slot)
     */
    public static Geom layout(int w, int h, Geom out, int tableRows,
                              Paint pText, String[] chipLabels,
                              boolean showBack) {
        float u = Math.min(w / 1024f, h / 600f);
        if (u < 0.4f) {
            u = 0.4f;
        }
        out.u = u;
        out.fTiny = Math.max(12f, 12f * u);
        out.fLabel = Math.max(15f, 14.5f * u);
        out.borderW = Math.max(1f, u);
        out.pad = Math.max(5f, 9f * u);
        out.gap = Math.max(4f, 7f * u);
        out.cardR = Math.max(6f, 14f * u);
        out.innerPad = Math.max(5f, 9f * u);

        // ---- toolbar: two chip groups (periods + back / toggles); each
        // group wraps into extra rows only when its labels do not fit
        // one row (the reference grids never wrap; a very narrow phone
        // keeps every chip tappable instead of clipping it)
        out.chipGap = Math.max(4f, 6f * u);
        out.chipPadX = Math.max(6f, 10f * u);
        float chipPadV = Math.max(4f, 6f * u);
        pText.setTextSize(out.fTiny);
        out.chipH = Draw.chipH(pText, chipPadV, out.borderW);

        int nPeriod = 4;
        int aCount = nPeriod + (showBack ? 1 : 0);
        int nChips = chipLabels != null ? chipLabels.length
                : aCount + 2;
        out.nChips = nChips;
        out.chipX = new float[nChips];
        out.chipW = new float[nChips];
        out.chipY = new float[nChips];
        float[] textW = new float[nChips];
        if (chipLabels != null) {
            for (int i = 0; i < nChips; i++) {
                String lbl = chipLabels[i] != null ? chipLabels[i] : "";
                // indexed overload: the test stubs override it (the
                // PopupPanels idiom — the 1-arg stub measures zero)
                textW[i] = pText.measureText(lbl, 0, lbl.length());
            }
        }
        // group A: the period chips + the back chip; group B: the
        // toggles (one fixed gap separates the groups)
        int[] rowsA = layoutGroup(out, textW, 0, aCount, w, out.pad);
        out.rowsA = rowsA[0];
        float pitchA = out.chipH + out.chipGap;
        float baseB = out.pad + out.rowsA * pitchA + out.gap;
        int[] rowsB = layoutGroup(out, textW, aCount, nChips, w, baseB);
        out.rowsB = rowsB[0];
        out.toolbarH = out.pad + out.rowsA * out.chipH
                + (out.rowsA - 1) * out.chipGap + out.gap
                + out.rowsB * out.chipH
                + (out.rowsB - 1) * out.chipGap + out.pad;
        out.contentTop = out.toolbarH + out.gap;

        // ---- chart cards: title + two stat rows + plot + x labels +
        // legend + the reserved readout row (the selected bucket lands
        // there without moving the cards around)
        out.titleH = out.fLabel + Math.max(4f, 6f * u);
        out.statRowH = out.fTiny + Math.max(2f, 3f * u);
        out.plotH = Math.max(110f, 130f * u);
        out.xAxisH = out.fTiny + Math.max(3f, 4f * u);
        out.legendH = out.fTiny + Math.max(4f, 6f * u);
        out.readoutH = out.fTiny + Math.max(4f, 6f * u);
        // The gutter floor: rebuild() widens axisGutterW to the
        // measured y labels from this floor (axisGutterFit) — the
        // fixed floor alone let grouped counters run off the screen
        // (user report 2026-12-28).
        out.axisGutterW = Math.max(30f, 38f * u);
        out.axisGutterFloor = out.axisGutterW;
        out.chartCardH = 2f * out.innerPad + out.titleH + 2f * out.statRowH
                + out.plotH + out.xAxisH + out.legendH + out.readoutH;

        // ---- table card: title + header + one slot per row (an empty
        // table keeps a single hint slot)
        out.tableHeaderH = out.fTiny + Math.max(4f, 6f * u);
        out.rowH = Math.max(24f, 26f * u);
        int slots = Math.max(1, tableRows);
        out.tableCardH = 2f * out.innerPad + out.titleH + out.tableHeaderH
                + slots * out.rowH;

        // ---- the passive prices strip below the table
        out.priceH = out.fTiny + Math.max(4f, 6f * u);

        // ---- stack: three chart cards, the table, the prices strip
        float y = out.contentTop;
        for (int i = 0; i < 3; i++) {
            out.cardY[i] = y;
            y += out.chartCardH + out.gap;
        }
        out.cardY[3] = y;                       // the table card
        y += out.tableCardH + out.gap;
        out.pricesY = y;
        y += out.priceH + out.pad;
        out.contentH = y;
        out.scrollMax = Math.max(0f, out.contentH - h);
        return out;
    }

    /**
     * Place one chip group left to right starting at {@code baseY},
     * wrapping into extra rows when a chip does not fit the viewport.
     * Returns {rows}; fills x/w/y for the group's label range
     * [from, to).
     */
    private static int[] layoutGroup(Geom out, float[] textWs, int from,
                                     int to, int w, float baseY) {
        float x = out.pad;
        int rows = 1;
        float rowTop = baseY;
        for (int i = from; i < to; i++) {
            out.chipW[i] = textWs[i] + 2f * out.chipPadX;
            if (i > from && x + out.chipW[i] > w - out.pad) {
                rows++;
                x = out.pad;
                rowTop += out.chipH + out.chipGap;
            }
            out.chipX[i] = x;
            out.chipY[i] = rowTop;
            x += out.chipW[i] + out.chipGap;
        }
        return new int[]{rows};
    }

    // ------------------------------------------------------- draw cache

    /**
     * Rebuild every draw-cache entry from the current snapshot + state
     * (the cumulative mode, the reused toggle, the client-side cost
     * mirror, the rig-calendar labels, the y labels, the stat rows, the
     * readouts, the table cells, the ellipsized passive rows). Called
     * on every data/state change, never from onDraw. The width-bound
     * strings close the rebuild so they see the current geometry:
     * {@link #relayout()} resolves the layout FIRST, and the direct
     * callers (the toggles, the bucket selection) run against an
     * unchanged size.
     */
    private void rebuild() {
        if (stats == null) {
            return;
        }
        int n = stats.buckets.length;
        buildSeries(n);
        buildScales(n);
        buildLabels(n);
        buildRows();
        buildReadouts();
        buildTable();
        buildFittedText();
        fitAxisGutter();
    }

    /**
     * Widen the axis gutter to the measured y labels (user report
     * 2026-12-28: a grouped counter or a compacted ruble label is
     * wider than the layout floor and used to run off the screen).
     * The floor always stands underneath — a fresh relayout resets the
     * gutter — so a cumulative toggle never leaves a gutter sized for
     * labels the current data no longer has.
     */
    private void fitAxisGutter() {
        pText.setTextSize(g.fTiny);
        g.axisGutterW = axisGutterFit(pText, yLabelsCache, yUnitCache,
                g.axisGutterFloor, g.u);
    }

    /**
     * The gutter that fits one label set: the widest of the value and
     * unit lines plus the right gap the draw path reserves
     * (labelRight) and a small left margin inside the card. Static
     * and Paint-injected like {@link #layout} — the WidthPaint stub
     * pins both the floor and the widening paths in the JVM tests.
     * The indexed measureText overload: the test stubs override it
     * (the 1-arg stub measures zero).
     */
    static float axisGutterFit(Paint pText, String[][] labels,
                               String[][] units, float floor, float u) {
        float gapR = Math.max(3f, 4f * u);
        float gapL = Math.max(2f, 3f * u);
        float need = floor;
        for (int k = 0; k < labels.length; k++) {
            String[] labs = labels[k];
            if (labs == null) {
                continue;
            }
            String[] uns = units != null && k < units.length
                    ? units[k] : null;
            for (int i = 0; i < labs.length; i++) {
                if (labs[i] != null) {
                    need = Math.max(need, pText.measureText(
                            labs[i], 0, labs[i].length()) + gapR + gapL);
                }
                if (uns != null && i < uns.length && uns[i] != null
                        && uns[i].length() > 0) {
                    need = Math.max(need, pText.measureText(
                            uns[i], 0, uns[i].length()) + gapR + gapL);
                }
            }
        }
        return need;
    }

    private void buildSeries(int n) {
        // usage: reused (dim) / fresh (blue) / output (ok) — the web
        // palette mapping; the reused series drops with the toggle
        double[] reused = new double[n];
        double[] fresh = new double[n];
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            StatsSnapshot.Bucket b = stats.buckets[i];
            reused[i] = b.reused;
            fresh[i] = b.fresh;
            out[i] = b.output;
        }
        if (cum) {
            reused = StatsMath.cumulative(reused);
            fresh = StatsMath.cumulative(fresh);
            out = StatsMath.cumulative(out);
        }
        seriesCache[0] = reusedOn
                ? new Series[]{
                        new Series(theme.dim, lgReused, reused),
                        new Series(theme.blue, lgFresh, fresh),
                        new Series(theme.ok, lgOutput, out),
                }
                : new Series[]{
                        new Series(theme.blue, lgFresh, fresh),
                        new Series(theme.ok, lgOutput, out),
                };
        // cost: the API equivalent in ₽ + the electricity in ₽ (the
        // client-side mirror of the server's _usd_for)
        StatsSnapshot.Prices p = stats.prices;
        double[] api = new double[n];
        double[] light = new double[n];
        for (int i = 0; i < n; i++) {
            StatsSnapshot.Bucket b = stats.buckets[i];
            api[i] = costUsd(b.fresh, b.reused, b.output) * p.usdRub;
            light[i] = (b.gpuWh + b.cpuWh) / 1000.0 * p.tariffRubKwh;
        }
        if (cum) {
            api = StatsMath.cumulative(api);
            light = StatsMath.cumulative(light);
        }
        seriesCache[1] = new Series[]{
                new Series(theme.violet, lgApiRub, api),
                new Series(theme.warn, lgLightRub, light),
        };
        // energy: GPU (violet) / CPU (accent)
        double[] gpu = new double[n];
        double[] cpu = new double[n];
        for (int i = 0; i < n; i++) {
            gpu[i] = stats.buckets[i].gpuWh;
            cpu[i] = stats.buckets[i].cpuWh;
        }
        if (cum) {
            gpu = StatsMath.cumulative(gpu);
            cpu = StatsMath.cumulative(cpu);
        }
        seriesCache[2] = new Series[]{
                new Series(theme.violet, "GPU", gpu),
                new Series(theme.accent, "CPU", cpu),
        };
    }

    /** The stacked totals, the niceScale top and the average per card
     *  (the web's max/avg rules). The y labels read through the
     *  compact ladder (к/М/Г above 1000, user decision 2026-12-28)
     *  and the measured gutter fits them (fitAxisGutter). */
    private void buildScales(int n) {
        for (int k = 0; k < 3; k++) {
            double[] totals = new double[n];
            double max = 0;
            double sum = 0;
            int active = 0;
            Series[] series = seriesCache[k];
            for (int i = 0; i < n; i++) {
                for (Series s : series) {
                    totals[i] += i < s.values.length ? s.values[i] : 0;
                }
                if (totals[i] > max) {
                    max = totals[i];
                }
                if (totals[i] > 0) {
                    sum += totals[i];
                    active++;
                }
            }
            double[] scale = StatsMath.niceScale(max);
            topCache[k] = scale[0];
            totalsCache[k] = totals;
            avgCache[k] = active > 0 ? sum / active : 0;
            // the y labels: one per gridline step (the energy card
            // stacks value over unit onto two lines — kept as a pair,
            // the draw path never splits a joined string)
            double top = scale[0];
            double step = scale[1];
            int ticks = (int) Math.floor(top / step + 0.5);
            String[] labs = new String[Math.max(0, ticks)];
            String[] units = new String[Math.max(0, ticks)];
            for (int t = 0; t < labs.length; t++) {
                double v = step * (t + 1);
                if (k == 0) {
                    labs[t] = shortCount(v);
                    units[t] = "";
                } else if (k == 1) {
                    labs[t] = shortRub(v);
                    units[t] = "";
                } else {
                    String[] parts = StatsMath.whParts(v, unitWh, unitKwh);
                    labs[t] = parts[0];
                    units[t] = parts[1];
                }
            }
            yLabelsCache[k] = labs;
            yUnitCache[k] = units;
        }
    }

    private void buildLabels(int n) {
        bucketLabels = new String[n];
        for (int i = 0; i < n; i++) {
            bucketLabels[i] = StatsMath.bucketLabel(stats.buckets[i].t,
                    stats.bucketSec, stats.tzOffsetSec, months);
        }
        valueLabelsCache = buildValueLabels(n, totalsCache, unitWh, unitKwh);
    }

    /**
     * The value labels above the columns: rebuilt on EVERY rebuild(),
     * the n > 14 reset happens here unconditionally, so a wider
     * snapshot never inherits a narrower snapshot's cache (the draw
     * path checks only != null — K1). Null above
     * {@link #VALUE_LABEL_MAX_COLUMNS} columns (the web's Bars.tsx
     * threshold); the per-card formulas (K6) keep the web's unit
     * ladders (cost rubles, energy Wh scaled to kWh), but every
     * number above 1000 shortens к/М/Г through StatsMath.compact
     * (user decision 2026-12-28 — the web prints a compact notation
     * too, Stats.tsx compact.format; the suffixes are the Russian SI
     * letters); below 1000 the usage counter keeps the grouped
     * Draw.fmtCount convention. A zero sum carries no label.
     */
    static String[][] buildValueLabels(int n, double[][] totals,
                                       String unitWh, String unitKwh) {
        if (n > VALUE_LABEL_MAX_COLUMNS) {
            return null;
        }
        String[][] out = new String[3][n];
        for (int k = 0; k < 3; k++) {
            for (int i = 0; i < n; i++) {
                double t = totals[k][i];
                out[k][i] = t > 0 ? cardValue(k, t, unitWh, unitKwh) : null;
            }
        }
        return out;
    }

    /** One card value in the card's own unit (K6, the web's per-chart
     *  fmt): usage counts, cost rubles, energy Wh scaled to kWh —
     *  every one through the compact ladder above 1000 (user decision
     *  2026-12-28). The shared formula of the value labels and the
     *  legend average caption. */
    private static String cardValue(int k, double v,
                                    String unitWh, String unitKwh) {
        return k == 0 ? shortCount(v)
                : k == 1 ? shortRub(v)
                : StatsMath.fmtWh(v, unitWh, unitKwh);
    }

    private void buildRows() {
        StatsSnapshot.Totals t = stats.totals;
        StatsSnapshot.Prices p = stats.prices;
        // usage card
        if (reusedOn) {
            int pct = t.promptTokens > 0
                    ? (int) Math.round(t.reused / t.promptTokens * 100)
                    : 0;
            statRow1[0] = String.format(Locale.US, tplUsageRowR,
                    shortCount(t.requests), shortCount(t.fresh),
                    shortCount(t.reused), Integer.toString(pct));
        } else {
            statRow1[0] = String.format(Locale.US, tplUsageRow,
                    shortCount(t.requests), shortCount(t.fresh));
        }
        statRow2[0] = String.format(Locale.US, tplUsageRow2,
                shortCount(t.outputTokens),
                StatsMath.fmtHours(t.decodeMs, unitH, unitMin, unitS));
        // cost card
        double usd = costUsd(t.fresh, t.reused, t.outputTokens);
        statRow1[1] = String.format(Locale.US, tplCostRow1,
                StatsMath.fmtUsd(usd), shortRub(usd * p.usdRub));
        statRow2[1] = String.format(Locale.US, tplCostRow2,
                shortRub(t.energyRub));
        // energy card: the average power reads only over the measured
        // time (the web's avgW gate)
        double measuredH = t.measuredSec / 3600.0;
        double avgW = measuredH > 0
                ? (t.energyGpuWh + t.energyCpuWh) / measuredH : 0;
        statRow1[2] = String.format(Locale.US, tplEnergyRow1,
                StatsMath.fmtWh(t.energyGpuWh, unitWh, unitKwh),
                StatsMath.fmtWh(t.energyCpuWh, unitWh, unitKwh));
        statRow2[2] = String.format(Locale.US, tplEnergyRow2,
                avgW > 0 ? StatsMath.fixed(avgW, 0) + " " + unitW
                        : StatsMath.DASH);
        // the legend average captions (hidden in cumulative mode; the
        // value follows the card's own unit formula — K6)
        for (int k = 0; k < 3; k++) {
            if (cum || avgCache[k] <= 0) {
                avgCaption[k] = null;
            } else {
                avgCaption[k] = String.format(Locale.US, strAvgTpl,
                        cardValue(k, avgCache[k], unitWh, unitKwh));
            }
        }
        // the passive prices strip
        String label = p.label != null && p.label.length() > 0
                ? p.label : StatsMath.DASH;
        pricesText = String.format(Locale.US, tplPricesRow, label,
                StatsMath.fixed(p.priceInUsd, 2),
                StatsMath.fixed(p.priceCachedUsd, 2),
                StatsMath.fixed(p.priceOutUsd, 2),
                StatsMath.fixed(p.usdRub, 0),
                StatsMath.fixed(p.tariffRubKwh, 1));
    }

    private void buildReadouts() {
        int n = stats.buckets.length;
        if (selected < 0 || selected >= n || stats.bucketSec >= 86400L) {
            readout[0] = null;
            readout[1] = null;
            readout[2] = null;
            return;
        }
        StatsSnapshot.Bucket b = stats.buckets[selected];
        StatsSnapshot.Prices p = stats.prices;
        String label = bucketLabels[selected];
        if (reusedOn) {
            readout[0] = String.format(Locale.US, tplReadoutUsageR, label,
                    shortCount(b.requests), shortCount(b.reused),
                    shortCount(b.fresh), shortCount(b.output),
                    shortCount(b.reused + b.fresh + b.output));
        } else {
            readout[0] = String.format(Locale.US, tplReadoutUsage, label,
                    shortCount(b.requests), shortCount(b.fresh),
                    shortCount(b.output), shortCount(b.fresh + b.output));
        }
        double api = costUsd(b.fresh, b.reused, b.output) * p.usdRub;
        double light = (b.gpuWh + b.cpuWh) / 1000.0 * p.tariffRubKwh;
        readout[1] = String.format(Locale.US, tplReadoutCost, label,
                shortRub(api), shortRub(light),
                shortRub(api + light));
        readout[2] = String.format(Locale.US, tplReadoutEnergy, label,
                StatsMath.fmtWh(b.gpuWh, unitWh, unitKwh),
                StatsMath.fmtWh(b.cpuWh, unitWh, unitKwh),
                StatsMath.fmtWh(b.gpuWh + b.cpuWh, unitWh, unitKwh));
    }

    /**
     * The table card draw cache (K9): the speed join map, the header
     * labels, the numeric cells and the model display names — all
     * rebuilt with every snapshot/toggle so the draw path only reads.
     * The join key stays the documented model_raw ?? model (the web's
     * speedBy map — the by_model row and the speeds row share the
     * journal key).
     */
    private void buildTable() {
        pText.setTextSize(g.fTiny);   // the ellipsize measures at fTiny
        tableHeadersCache = tableHeaders();
        // the speed join map: cleared + refilled per rebuild (the map
        // object itself is reused — no churn outside rebuild either)
        speedBy.clear();
        for (StatsSnapshot.SpeedRow s : stats.speeds) {
            String key = speedJoinKey(s.modelRaw, s.model);
            if (key != null) {
                speedBy.put(key, s);
            }
        }
        int rows = stats.byModel.length;
        if (tableCellsCache == null || tableCellsCache.length != rows) {
            tableCellsCache = new String[rows][];
            tableModelCells = new String[rows];
        }
        // the model column of the current layout (drawTableCard places
        // the cells with the same numbers)
        float modelW = cardInnerWidth() * 0.26f;
        float cellPad = Math.max(3f, 5f * g.u);
        for (int r = 0; r < rows; r++) {
            StatsSnapshot.ModelRow m = stats.byModel[r];
            // the model cell: name + the inactive suffix, ellipsized
            String name = m.model != null ? m.model : StatsMath.DASH;
            if (!m.active) {
                name = name + " · " + strInactive;
            }
            tableModelCells[r] = ellipsize(name, modelW - cellPad);
            // the join key: model_raw ?? model (the shared seam, K15)
            String joinKey = speedJoinKey(m.modelRaw, m.model);
            StatsSnapshot.SpeedRow sp = joinKey != null
                    ? speedBy.get(joinKey) : null;
            tableCellsCache[r] = tableCells(m, sp);
        }
    }

    /**
     * The speed join key (K15): the web's `s.model_raw ?? s.model`
     * rule with JS nullish semantics — an EMPTY modelRaw is a valid
     * key (the server sends model_raw="" for unnamed models in BOTH
     * arrays), so the display name («—») must never leak into the
     * key; only a null modelRaw falls back to the display model.
     * Pure and package-visible (the buildValueLabels pattern): both
     * join points use it, the JVM tests pin it without Android.
     */
    static String speedJoinKey(String modelRaw, String model) {
        return modelRaw != null ? modelRaw : model;
    }

    /**
     * The width-bound draw strings (K9): the ellipsize of the passive
     * rows (the prices strip + the readouts) against the current
     * layout widths — the draw path never ellipsizes itself. Closes
     * {@link #rebuild()} so the fitted texts see the final geometry.
     */
    private void buildFittedText() {
        pText.setTextSize(g.fTiny);   // the ellipsize measures at fTiny
        pricesDrawText = ellipsize(pricesText, getWidth() - 2f * g.pad);
        float iw = cardInnerWidth();
        for (int k = 0; k < 3; k++) {
            readoutDraw[k] = readout[k] != null
                    ? ellipsize(readout[k], iw) : null;
        }
    }

    /** The inner content width of a card: the draw cards and the
     *  rebuild width-bound strings share the one formula. */
    private float cardInnerWidth() {
        return getWidth() - 2f * g.pad - 2f * g.innerPad;
    }

    /** The client-side cost mirror (Stats.tsx costUsd): the reused
     *  toggle zeroes the cached term, the prices ride the answer. */
    private double costUsd(double fresh, double reused, double out) {
        StatsSnapshot.Prices p = stats.prices;
        return StatsMath.costUsd(fresh, reusedOn ? reused : 0, out,
                p.priceInUsd, p.priceCachedUsd, p.priceOutUsd);
    }

    // --------------------------------------------------------------- draw

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(theme.bg);
        if (g.nChips == 0) {
            return;                       // pre-layout frame
        }
        // the content scrolls under the pinned toolbar; the pinch
        // zoom (user feature 2026-12-28) scales the same content —
        // screen = (content - pan) * zoom. At 1x the scale is the
        // identity and this reduces to the exact pre-zoom translate.
        // The toolbar, the error banner and the indicator stay
        // screen-space surfaces.
        canvas.save();
        canvas.scale(zoom, zoom);
        canvas.translate(-panX, -scrollY);
        drawContent(canvas);
        canvas.restore();
        drawToolbar(canvas);
        if (hasError && stats != null) {
            drawErrorBanner(canvas);
        }
        drawScrollIndicator(canvas);
    }

    private void drawContent(Canvas canvas) {
        if (stats == null) {
            // loading / unavailable: centred in the viewport
            drawStatus(canvas, loading ? strLoading : strUnavailable);
            return;
        }
        if (stats.firstTs == null) {
            // the empty journal: one honest line, centred like the
            // loading state (no zero cards over an empty journal)
            drawStatus(canvas, strNoJournal);
            return;
        }
        for (int k = 0; k < 3; k++) {
            drawChartCard(canvas, k);
        }
        drawTableCard(canvas);
        drawPrices(canvas);
    }

    /** The toolbar band: pinned surface + the chips + the separator. */
    private void drawToolbar(Canvas canvas) {
        float w = getWidth();
        pCard.setColor(theme.panel);
        canvas.drawRect(0f, 0f, w, g.toolbarH, pCard);
        pBorder.setColor(theme.borderSoft);
        pBorder.setStrokeWidth(g.borderW);
        canvas.drawLine(0f, g.toolbarH - g.borderW / 2f, w,
                g.toolbarH - g.borderW / 2f, pBorder);
        pText.setTextSize(g.fTiny);
        for (int i = 0; i < g.nChips; i++) {
            String lbl = chipLabel(i);
            if (lbl == null) {
                continue;
            }
            boolean active = chipActive(i);
            float x = g.chipX[i];
            float y = g.chipY[i];
            pCard.setColor(active ? theme.accentTint : theme.panel);
            Draw.roundRect(canvas, pCard, x, y, x + g.chipW[i], y + g.chipH,
                    g.chipH / 2f, g.chipH / 2f);
            pBorder.setColor(active ? theme.accent : theme.borderSoft);
            pBorder.setStrokeWidth(g.borderW);
            Draw.roundRect(canvas, pBorder, x + g.borderW / 2f,
                    y + g.borderW / 2f, x + g.chipW[i] - g.borderW / 2f,
                    y + g.chipH - g.borderW / 2f, g.chipH / 2f, g.chipH / 2f);
            pText.setColor(active ? theme.accent : theme.text);
            float tw = pText.measureText(lbl);
            Draw.text(canvas, pText, lbl, x + (g.chipW[i] - tw) / 2f,
                    Draw.baseline(pText, y + g.chipH / 2f));
        }
    }

    private void drawErrorBanner(Canvas canvas) {
        pText.setTextSize(g.fTiny);
        pText.setColor(theme.err);
        Draw.text(canvas, pText, strUnavailable, g.pad,
                g.toolbarH + g.gap + g.fTiny);
    }

    /** The thin scroll indicator, drawn outside the content transform
     *  (the MonitorView P2-1 pattern). It rides the zoomed band (the
     *  Strata drawScrollbar contract): at 1x this is the exact
     *  pre-zoom indicator. */
    private void drawScrollIndicator(Canvas canvas) {
        float effMax = scrollBandMax(g.contentH, getHeight(), zoom);
        if (effMax <= 0f) {
            return;
        }
        float sbW = Math.max(2f, 3f * g.u);
        float sbX = getWidth() - sbW - 2f;
        float viewH = getHeight() - g.toolbarH;
        // the thumb is the visible band (viewH / zoom content px)
        // over the content — at 1x the exact pre-zoom formula
        float indH = viewH * (viewH / zoom) / g.contentH;
        float indY = g.toolbarH + (scrollY / effMax) * (viewH - indH);
        pBar.setColor(theme.textFaint);
        Draw.roundRect(canvas, pBar, sbX, indY, sbX + sbW, indY + indH,
                sbW / 2f, sbW / 2f);
    }

    /** The centred status line (loading / unavailable / empty journal)
     *  at ANY zoom: the viewport centre below the toolbar mapped into
     *  content px (screen = (content - pan) * zoom inverted). At 1x
     *  this is the exact pre-zoom centre. */
    private void drawStatus(Canvas canvas, String msg) {
        pText.setTextSize(g.fTiny);
        pText.setColor(theme.textDim);
        Draw.textCenter(canvas, pText, msg,
                panX + getWidth() / (2f * zoom),
                scrollY + (g.toolbarH
                        + (getHeight() - g.toolbarH) / 2f) / zoom);
    }

    /**
     * One chart card: title, the two stat rows, the Bars.tsx plot
     * (niceScale gridlines, stacked columns with the 1.6 % minimum
     * height, value labels while the columns are few, the dashed average
     * line, the x labels, the legend) and the reserved readout row.
     * Everything it draws comes from the rebuild() cache.
     */
    private void drawChartCard(Canvas canvas, int k) {
        float w = getWidth();
        float x = g.pad;
        float y = g.cardY[k];
        float cardW = w - 2f * g.pad;
        Draw.card(canvas, pCard, pBorder, x, y, cardW, g.chartCardH,
                g.cardR, g.borderW);
        float ix = x + g.innerPad;
        float iw = cardW - 2f * g.innerPad;
        float iy = y + g.innerPad;

        // title + stat rows
        pText.setColor(theme.text);
        pText.setTextSize(g.fLabel);
        pText.setFakeBoldText(true);
        Draw.text(canvas, pText, cardTitles[k], ix,
                Draw.baseline(pText, iy + g.titleH / 2f));
        pText.setFakeBoldText(false);
        pText.setTextSize(g.fTiny);
        pText.setColor(theme.textDim);
        if (statRow1[k] != null) {
            Draw.text(canvas, pText, statRow1[k], ix,
                    iy + g.titleH + Draw.baseline(pText, g.statRowH / 2f));
        }
        if (statRow2[k] != null) {
            Draw.text(canvas, pText, statRow2[k], ix,
                    iy + g.titleH + g.statRowH
                            + Draw.baseline(pText, g.statRowH / 2f));
        }

        // the plot box
        float plotX = ix + g.axisGutterW;
        float plotW = iw - g.axisGutterW;
        float plotY = iy + g.titleH + 2f * g.statRowH;
        float plotBottom = plotY + g.plotH;
        int n = stats.buckets.length;
        double top = topCache[k];

        // gridlines + the y labels
        pGrid.setColor(theme.borderSoft);
        pGrid.setStrokeWidth(Math.max(1f, 0.75f * g.u));
        pText.setTextSize(g.fTiny);
        pText.setColor(theme.textFaint);
        float labelRight = ix + g.axisGutterW - Math.max(3f, 4f * g.u);
        String[] labs = yLabelsCache[k];
        double step = top / Math.max(1, labs.length);
        for (int t = 0; t < labs.length; t++) {
            float v = (float) (step * (t + 1));
            float gy = plotBottom - v / (float) top * g.plotH;
            canvas.drawLine(plotX, gy, plotX + plotW, gy, pGrid);
            String lab = labs[t];
            String unit = yUnitCache[k][t];
            if (unit.length() > 0) {
                // the two-line energy label: value over unit, centred
                // on the gridline like the web's yLines (the pair is
                // cached — no substring split per frame)
                float base = Draw.baseline(pText, gy);
                float half = g.fTiny * 0.6f;
                Draw.textRight(canvas, pText, lab, labelRight, base - half);
                Draw.textRight(canvas, pText, unit, labelRight, base + half);
            } else {
                Draw.textRight(canvas, pText, lab, labelRight,
                        Draw.baseline(pText, gy));
            }
        }
        // the baseline
        canvas.drawLine(plotX, plotBottom, plotX + plotW, plotBottom,
                pGrid);

        // the columns
        if (n > 0 && plotW > 0 && top > 0) {
            float bw = plotW / n;
            float barPad = Math.min(bw * 0.15f, plotW * 0.009f);
            float minH = g.plotH * 0.016f;          // 1.6 % (Bars.tsx)
            // the selected column highlight behind the bars
            if (selected >= 0 && selected < n) {
                canvas.drawRect(plotX + selected * bw, plotY,
                        plotX + (selected + 1) * bw, plotBottom, pHi);
            }
            Series[] series = seriesCache[k];
            for (int i = 0; i < n; i++) {
                float acc = 0f;
                for (Series s : series) {
                    double v = i < s.values.length ? s.values[i] : 0;
                    if (v <= 0) {
                        continue;
                    }
                    float h = (float) Math.min(
                            Math.max(v / top * g.plotH, minH),
                            g.plotH - acc);
                    pBar.setColor(s.color);
                    float bx = plotX + i * bw + barPad;
                    float bwi = Math.max(bw - 2 * barPad, plotW * 0.004f);
                    canvas.drawRect(bx, plotBottom - acc - h, bx + bwi,
                            plotBottom - acc, pBar);
                    acc += h;
                }
            }
            // value labels above the columns while they are few
            if (valueLabelsCache != null && k < valueLabelsCache.length
                    && valueLabelsCache[k] != null) {
                pText.setTextSize(g.fTiny);
                pText.setColor(theme.textDim);
                String[] vals = valueLabelsCache[k];
                for (int i = 0; i < n && i < vals.length; i++) {
                    if (vals[i] == null) {
                        continue;
                    }
                    float vy = plotBottom
                            - (float) (totalsCache[k][i] / top) * g.plotH
                            - 2f;
                    Draw.textCenter(canvas, pText, vals[i],
                            plotX + (i + 0.5f) * bw,
                            Math.max(vy, plotY + g.fTiny));
                }
            }
            // the x labels: every 8th column (the web's density)
            int every = Math.max(1, (int) Math.ceil(n / 8f));
            pText.setTextSize(g.fTiny);
            pText.setColor(theme.textFaint);
            for (int i = 0; i < n; i++) {
                if (i % every != 0 || bucketLabels[i] == null) {
                    continue;
                }
                String lab = bucketLabels[i];
                float cx = plotX + (i + 0.5f) * bw;
                float half = pText.measureText(lab) / 2f;
                cx = Math.max(plotX + half,
                        Math.min(cx, plotX + plotW - half));
                Draw.textCenter(canvas, pText, lab, cx,
                        plotBottom + g.xAxisH - Math.max(2f, 3f * g.u));
            }
        }

        // the dashed average line (hidden in cumulative mode — the web's
        // showAvg = !cum)
        if (!cum && avgCache[k] > 0 && top > 0) {
            float ay = plotBottom
                    - (float) (avgCache[k] / top) * g.plotH;
            canvas.drawLine(plotX, ay, plotX + plotW, ay, pAvg);
        }

        // the legend + the average caption
        float lx = ix;
        float ly = plotBottom + g.xAxisH + g.legendH / 2f;
        pText.setTextSize(g.fTiny);
        pText.setColor(theme.textDim);
        float sq = g.fTiny * 0.8f;
        Series[] series = seriesCache[k];
        for (int si = 0; si < series.length; si++) {
            Series s = series[si];
            pBar.setColor(s.color);
            Draw.legendSquare(canvas, pBar, lx, ly, sq);
            lx += sq + Math.max(3f, 4f * g.u);
            Draw.text(canvas, pText, s.label, lx,
                    Draw.baseline(pText, ly));
            lx += pText.measureText(s.label) + Math.max(8f, 10f * g.u);
        }
        if (avgCaption[k] != null) {
            pAvg.setColor(theme.textFaint);
            float dashW = Math.max(10f, 14f * g.u);
            canvas.drawLine(lx, ly, lx + dashW, ly, pAvg);
            lx += dashW + Math.max(3f, 4f * g.u);
            Draw.text(canvas, pText, avgCaption[k], lx,
                    Draw.baseline(pText, ly));
        }

        // the readout row (reserved): the selected hourly bucket
        if (readoutDraw[k] != null) {
            pText.setTextSize(g.fTiny);
            pText.setColor(theme.text);
            Draw.text(canvas, pText, readoutDraw[k], ix,
                    Draw.baseline(pText, plotBottom + g.xAxisH
                            + g.legendH + g.readoutH / 2f));
        }
    }

    // ------------------------------------------------------- table card

    private void drawTableCard(Canvas canvas) {
        float w = getWidth();
        float x = g.pad;
        float y = g.cardY[3];
        float cardW = w - 2f * g.pad;
        Draw.card(canvas, pCard, pBorder, x, y, cardW, g.tableCardH,
                g.cardR, g.borderW);
        float ix = x + g.innerPad;
        float iw = cardW - 2f * g.innerPad;
        float iy = y + g.innerPad;

        pText.setColor(theme.text);
        pText.setTextSize(g.fLabel);
        pText.setFakeBoldText(true);
        Draw.text(canvas, pText, cardTitles[3], ix,
                Draw.baseline(pText, iy + g.titleH / 2f));
        pText.setFakeBoldText(false);

        int rows = stats.byModel.length;
        if (rows == 0) {
            pText.setTextSize(g.fTiny);
            pText.setColor(theme.textDim);
            Draw.text(canvas, pText, strNoJournal, ix,
                    Draw.baseline(pText,
                            iy + g.titleH + g.tableHeaderH + g.rowH / 2f));
            return;
        }

        // the columns: model (left, wide) + the numeric columns sharing
        // the rest; the reused column appears with the toggle (the web)
        int numCols = 8 + (reusedOn ? 1 : 0);
        float modelW = iw * 0.26f;
        float numW = (iw - modelW) / numCols;
        float cellPad = Math.max(3f, 5f * g.u);
        float headerY = iy + g.titleH;

        pText.setTextSize(g.fTiny);
        pText.setColor(theme.textFaint);
        float hy = headerY + g.tableHeaderH / 2f;
        Draw.text(canvas, pText, colModel, ix,
                Draw.baseline(pText, hy));
        float cx = ix + modelW;
        String[] headers = tableHeadersCache;
        for (int c = 0; c < headers.length; c++) {
            Draw.textRight(canvas, pText, headers[c], cx + numW - cellPad,
                    Draw.baseline(pText, hy));
            cx += numW;
        }
        // the header underline
        pGrid.setColor(theme.borderSoft);
        pGrid.setStrokeWidth(g.borderW);
        canvas.drawLine(ix, headerY + g.tableHeaderH, ix + iw,
                headerY + g.tableHeaderH, pGrid);

        // the rows come from the rebuild() cache (the speed join, the
        // cells and the model names are precomputed there — K9)
        pText.setTextSize(g.fTiny);
        float rowY = headerY + g.tableHeaderH;
        for (int r = 0; r < rows; r++) {
            StatsSnapshot.ModelRow m = stats.byModel[r];
            float cy = rowY + r * g.rowH + g.rowH / 2f;
            boolean inactive = !m.active;
            pText.setColor(inactive ? theme.textFaint : theme.text);
            Draw.text(canvas, pText, tableModelCells[r], ix,
                    Draw.baseline(pText, cy));
            cx = ix + modelW;
            String[] cells = tableCellsCache[r];
            for (int c = 0; c < cells.length; c++) {
                Draw.textRight(canvas, pText, cells[c], cx + numW - cellPad,
                        Draw.baseline(pText, cy));
                cx += numW;
            }
        }
    }

    /** The table header labels (the reused column appears with the
     *  toggle — the web); called by {@link #buildTable()}, never from
     *  the draw path. */
    private String[] tableHeaders() {
        return reusedOn
                ? new String[]{colRequests, colFresh, colReused, colOutput,
                        colGeneration, colSolo, colMulti, colApi, colLast}
                : new String[]{colRequests, colFresh, colOutput,
                        colGeneration, colSolo, colMulti, colApi, colLast};
    }

    /** One table row's numeric cells: built by {@link #buildTable()}
     *  (the reused column appears with the toggle, the web), read-only
     *  in the draw path. */
    private String[] tableCells(StatsSnapshot.ModelRow m,
                                StatsSnapshot.SpeedRow sp) {
        String solo = sp != null && sp.tpsStream > 0
                ? StatsMath.fixed(sp.tpsStream, 0) + " t/s"
                : StatsMath.DASH;
        String multi = sp != null && sp.tps > 0
                ? StatsMath.fixed(sp.tps, 0) + " t/s"
                : StatsMath.DASH;
        String api = StatsMath.fmtUsd(costUsd(m.fresh, m.reused, m.output));
        String last = StatsMath.fmtClock(m.lastTs, stats.tzOffsetSec);
        String gen = StatsMath.fmtHours(m.decodeMs, unitH, unitMin, unitS);
        return reusedOn
                ? new String[]{shortCount(m.requests), shortCount(m.fresh),
                        shortCount(m.reused), shortCount(m.output), gen,
                        solo, multi, api, last}
                : new String[]{shortCount(m.requests), shortCount(m.fresh),
                        shortCount(m.output), gen, solo, multi, api, last};
    }

    // ------------------------------------------------------ prices strip

    private void drawPrices(Canvas canvas) {
        pText.setTextSize(g.fTiny);
        pText.setColor(theme.textDim);
        // the fitted string comes from the rebuild() cache (K9)
        Draw.text(canvas, pText, pricesDrawText, g.pad,
                Draw.baseline(pText, g.pricesY + g.priceH / 2f));
    }

    // ---------------------------------------------------------- pinch zoom

    /**
     * The vertical scroll band for the current zoom (the Strata
     * clampScroll regime): the visible slice is viewport / zoom
     * content px, so zooming in grows the range; at 1x this is
     * exactly the layout's scrollMax (contentH - viewH). Pure math,
     * pinned by StatsViewTest — the same pattern as ZoomMath.
     */
    static float scrollBandMax(float contentH, float viewH, float zoom) {
        return Math.max(0f, contentH - viewH / ZoomMath.clampZoom(zoom));
    }

    /**
     * One pinch step (the StrataMonitorView applyPinch contract, user
     * feature 2026-12-28): the scale factor rides the gesture focal
     * point — the content point under the fingers stays put while the
     * canvas transform scales around it — and both pan axes re-clamp
     * for the new zoom. A step at a bound (4x spread, 1x pinch-in)
     * clamps back to the current zoom and changes nothing. The math
     * is ZoomMath's (shared with the Strata page, not copied);
     * allocation-free, called at most once per touch event while a
     * pinch is down.
     */
    private void applyPinch(float factor, float focusX, float focusY) {
        float target = ZoomMath.clampZoom(zoom * factor);
        if (target == zoom) {
            return;     // at a bound: the spread/pinch changes nothing
        }
        // focus compensation first (ZoomMath.panForFocus), then the
        // band clamp: the compensated pan may run past the bound at
        // the new zoom, and the clamp is the single source of truth
        panX = ZoomMath.clampPan(
                ZoomMath.panForFocus(panX, zoom, target, focusX),
                getWidth(), getWidth(), target);
        scrollY = ZoomMath.clampPan(
                ZoomMath.panForFocus(scrollY, zoom, target, focusY),
                getHeight(), g.contentH, target);
        zoom = target;
        invalidate();
    }

    /**
     * The double-tap reset (the Strata contract): back to the fitted
     * 1x. panX collapses to 0 (the 1x range is [0, 0]); the scroll
     * position stays where the user left it, re-clamped for the
     * full-height band. A no-op at 1x keeps the gesture from
     * surprising a user who never zoomed.
     */
    private void resetZoom() {
        if (zoom == ZoomMath.ZOOM_MIN && panX == 0f) {
            return;
        }
        zoom = ZoomMath.ZOOM_MIN;
        panX = 0f;
        float effMax = scrollBandMax(g.contentH, getHeight(), zoom);
        if (scrollY > effMax) {
            scrollY = effMax;
        }
        invalidate();
    }

    // -------------------------------------------------------------- input

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        // the scale detector rides every event: while a multi-finger
        // episode is down, onScale applies the zoom around the gesture
        // focal point (applyPinch) — the single-finger pan below stays
        // suspended for the episode (pinching)
        scaleDetector.onTouchEvent(e);
        int action = e.getActionMasked();
        float x = e.getX();
        float y = e.getY();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = x;
                downY = y;
                lastX = x;
                lastY = y;
                scrolling = false;
                pinching = false;
                // a stationary single-finger press is a zoom-reset tap
                // candidate; a drag or a scroll never pairs (the
                // movement cancels the press)
                doubleTap.down(x, y);
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                // the multi-finger episode owns the gesture: the pinch
                // scales, and the single-finger pan stays suspended
                // until every finger lifts — a stale anchor must not
                // jump the content when a pinch ends
                if (pinching) {
                    return true;
                }
                doubleTap.move(x, y);
                if (!scrolling && (Math.abs(x - downX) > touchSlop
                        || Math.abs(y - downY) > touchSlop)) {
                    scrolling = true;
                }
                if (scrolling) {
                    // drag deltas in screen px; the content moves 1:1
                    // with the finger, so the pan steps ride 1/zoom
                    // content px per screen px (zoom 1x: the exact
                    // pre-zoom vertical scroll, the horizontal axis a
                    // no-op — the content width equals the viewport)
                    float dx = lastX - x;
                    float dy = lastY - y;
                    float inv = 1f / zoom;
                    float nextX = ZoomMath.clampPan(panX + dx * inv,
                            getWidth(), getWidth(), zoom);
                    float nextY = ZoomMath.clampPan(scrollY + dy * inv,
                            getHeight(), g.contentH, zoom);
                    if (nextX != panX || nextY != scrollY) {
                        // exact float compare is safe here: both
                        // sides are arithmetic of the same running
                        // value (the StrataMonitorView wave E R7 note)
                        panX = nextX;
                        scrollY = nextY;
                        invalidate();
                    }
                }
                lastX = x;
                lastY = y;
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                // the pinch owns the gesture from here on: a
                // multi-finger press never counts towards the double
                // tap (the caller-side exclusion DoubleTapDetector
                // leaves to its caller), never dispatches a tap (the
                // UP gate reads pinching), and the single-finger pan
                // stays suspended until UP/CANCEL
                pinching = true;
                doubleTap.reset();
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                // the episode stays owned by the pinch until the last
                // finger lifts (UP below closes it)
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                // the tap gate keeps its pre-zoom contract (a drag
                // never taps) and a pinch episode never taps either.
                // The double-tap reset rides the same UP: the FIRST
                // press of the pair still dispatches as a normal tap
                // (the detector cannot know a pair is coming), the
                // second press resets the zoom instead of tapping
                boolean tap = action == MotionEvent.ACTION_UP
                        && !scrolling && !pinching;
                scrolling = false;
                pinching = false;
                if (tap) {
                    if (doubleTap.up(SystemClock.uptimeMillis(), x, y)) {
                        resetZoom();
                    } else {
                        handleTap(x, y);
                    }
                } else {
                    doubleTap.reset();
                }
                return true;
            }
            default:
                return super.onTouchEvent(e);
        }
    }

    /** The tap dispatch: the pinned toolbar first (screen coordinates
     *  — the toolbar never scales), then the content, whose tap maps
     *  through the zoom transform (screen = (content - pan) * zoom
     *  inverted). */
    private void handleTap(float x, float y) {
        if (y <= g.toolbarH) {
            for (int i = 0; i < g.nChips; i++) {
                if (x >= g.chipX[i] && x <= g.chipX[i] + g.chipW[i]
                        && y >= g.chipY[i] && y <= g.chipY[i] + g.chipH) {
                    chipTap(i);
                    return;
                }
            }
            return;
        }
        // the screen tap mapped into content px through the zoom
        // transform (screen = (content - pan) * zoom inverted)
        float cx = x / zoom + panX;
        float cy = y / zoom + scrollY;
        if (stats == null || stats.firstTs == null) {
            return;
        }
        // the chart plots: a daily bucket drills, an hourly one toggles
        // the readout; a tap outside the plots clears the selection
        boolean hit = false;
        for (int k = 0; k < 3; k++) {
            float plotY = g.cardY[k] + g.innerPad + g.titleH
                    + 2f * g.statRowH;
            if (cy < plotY || cy > plotY + g.plotH) {
                continue;
            }
            float plotX = g.pad + g.innerPad + g.axisGutterW;
            float plotW = getWidth() - 2f * g.pad - 2f * g.innerPad
                    - g.axisGutterW;
            if (cx < plotX || cx > plotX + plotW) {
                continue;
            }
            int n = stats.buckets.length;
            if (n <= 0) {
                return;
            }
            int i = (int) ((cx - plotX) / (plotW / n));
            if (i < 0) {
                i = 0;
            } else if (i >= n) {
                i = n - 1;
            }
            hit = true;
            if (stats.bucketSec >= 86400L && !drilled) {
                drillInto(stats.buckets[i]);
            } else {
                selected = selected == i ? -1 : i;
                rebuild();
            }
            invalidate();
            return;
        }
        if (!hit && selected != -1) {
            selected = -1;
            rebuild();
            invalidate();
        }
    }

    private void chipTap(int i) {
        if (i < 4) {
            selectPeriod(PERIODS[i]);
        } else if (i == 4 && drilled) {
            exitDrill();
        } else if (i == toggleIndex(4)) {
            toggleCum();
        } else if (i == toggleIndex(5)) {
            toggleReused();
        }
    }

    /**
     * Which chip index the toggles sit at: the «← Назад» chip takes
     * index 4 while drilled, pushing the toggles one slot right.
     */
    private int toggleIndex(int slot) {
        return drilled ? slot + 1 : slot;
    }

    /** Which chip sits at index i given the drill state (the layout
     *  order: periods 0..3, back 4 WHEN DRILLED, cum, reused — the
     *  back chip exists only while drilled, so every later index
     *  shifts by one then). */
    private boolean chipActive(int i) {
        if (i < 4) {
            return !drilled && period != null && period.equals(PERIODS[i]);
        }
        if (i == 4 && drilled) {
            return true;                    // the back chip
        }
        return (drilled ? i - 1 : i) == 4 ? cum : reusedOn;
    }

    private String chipLabel(int i) {
        if (i < 4) {
            return periodLabels[i];
        }
        if (i == 4 && drilled) {
            return strBackChip;
        }
        return (drilled ? i - 1 : i) == 4 ? strCum : strReused;
    }

    /** The chip label array for the layout resolver (the back chip
     *  rides between the periods and the toggles while drilled). */
    private String[] chipLabels() {
        if (drilled) {
            return new String[]{periodLabels[0], periodLabels[1],
                    periodLabels[2], periodLabels[3],
                    strBackChip, strCum, strReused};
        }
        return new String[]{periodLabels[0], periodLabels[1],
                periodLabels[2], periodLabels[3], strCum, strReused};
    }

    // ------------------------------------------------------------ helpers

    /** Draw.fmtCount as a String (the app-wide token-count format). */
    private static String countStr(double v) {
        StringBuilder local = new StringBuilder();
        Draw.fmtCount(local, v);
        return local.toString();
    }

    /**
     * The counter through the compact ladder (user decision
     * 2026-12-28): above 1000 the number shortens к/М/Г («1.2М»),
     * below that the grouped Draw.fmtCount stands. The one seam every
     * counter on the screen reads through — axis labels, value labels,
     * stat rows, readouts and table cells — so the same number never
     * reads two ways.
     */
    private static String shortCount(double v) {
        String c = StatsMath.compact(v);
        return c != null ? c : countStr(v);
    }

    /** The ruble amount through the same ladder: «1.2М ₽» above 1000,
     *  the precise fmtRub below. */
    private static String shortRub(double v) {
        String c = StatsMath.compact(v);
        return c != null ? c + " \u20bd" : StatsMath.fmtRub(v);
    }

    /** Cut a text at the last space that fits {@code maxW}, ending with
     *  the ellipsis glyph (the passive rows never wrap on the kiosk). */
    String ellipsize(String text, float maxW) {
        if (text == null || text.length() == 0) {
            return "";
        }
        if (pText.measureText(text) <= maxW) {
            return text;
        }
        int end = text.length();
        // walk back to the last space that fits, keeping room for «…»
        while (end > 0) {
            int sp = text.lastIndexOf(' ', end - 1);
            if (sp < 0) {
                end = -1;
                break;
            }
            String candidate = text.substring(0, sp) + "\u2026";
            if (pText.measureText(candidate) <= maxW) {
                return candidate;
            }
            end = sp;
        }
        // no space fits: hard-cut by characters
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            sb.append(text.charAt(i));
            if (pText.measureText(sb.toString() + "\u2026") > maxW) {
                sb.setLength(sb.length() - 1);
                break;
            }
        }
        sb.append('\u2026');
        return sb.toString();
    }

    /** The resolved layout numbers of one frame (see {@link #layout}). */
    public static final class Geom {
        public float u;
        public float fTiny;
        public float fLabel;
        public float borderW;
        public float pad;
        public float gap;
        public float cardR;
        public float innerPad;
        public float chipH;
        public float chipPadX;
        public float chipGap;
        public int rowsA;
        public int rowsB;
        public float toolbarH;
        public float[] chipX = new float[0];
        public float[] chipW = new float[0];
        public float[] chipY = new float[0];
        public int nChips;
        public float contentTop;
        public float axisGutterW;
        /** The floor axisGutterW resolves to in layout(); rebuild()
         *  widens axisGutterW to the measured labels from this floor
         *  (axisGutterFit), never the other way round. */
        public float axisGutterFloor;
        public float titleH;
        public float statRowH;
        public float plotH;
        public float xAxisH;
        public float legendH;
        public float readoutH;
        public float chartCardH;
        public final float[] cardY = new float[4];
        public float tableHeaderH;
        public float rowH;
        public float tableCardH;
        public float pricesY;
        public float priceH;
        public float contentH;
        /** The 1x scroll band (contentH - viewH): the parity anchor
         *  scrollBandMax reduces to at 1x — the runtime clamps read
         *  the zoom-aware band instead. */
        public float scrollMax;
    }
}
