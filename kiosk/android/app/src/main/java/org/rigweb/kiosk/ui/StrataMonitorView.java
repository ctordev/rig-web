package org.rigweb.kiosk.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.sys.BatteryMonitor;
import org.rigweb.kiosk.sys.IdleDimPolicy;
import org.rigweb.kiosk.ui.dash.DebugClockHook;
import org.rigweb.kiosk.ui.strata.Chrome;
import org.rigweb.kiosk.ui.strata.DevicesPanel;
import org.rigweb.kiosk.ui.strata.EarlyPanel;
import org.rigweb.kiosk.ui.strata.InstancePanel;
import org.rigweb.kiosk.ui.strata.ProgressPanel;
import org.rigweb.kiosk.ui.strata.LiveReqPanel;
import org.rigweb.kiosk.ui.strata.RecentReqPanel;
import org.rigweb.kiosk.ui.strata.QueuePanel;
import org.rigweb.kiosk.ui.strata.SlotsPanel;
import org.rigweb.kiosk.ui.strata.SpeedCharts;
import org.rigweb.kiosk.ui.strata.SpeedPanel;

/**
 * Full Strata monitor (REQUIREMENTS 2.2): the dense view of the engine —
 * current operation, slot card grid, active requests table, admission
 * summary and the topology/devices strip (the strip lists only the GPUs
 * the engine uses, host-wide fallback when the device set is unknown —
 * the same rule as the dashboard). Same visual language and shared
 * primitives as the dashboard (ui/Draw), same precomputed-layout discipline:
 * geometry comes from onSizeChanged, onDraw only reads cached numbers.
 *
 * The content may exceed the screen: the view computes its content height
 * (on size change and when the data SHAPE changes — slot/request/device
 * counts, at poll rate at most) and a touch drag adjusts scrollY clamped to
 * the zoom band [0, contentH - viewH / zoom]. No Scroller, no ScrollView,
 * no nested views.
 *
 * Pinch zoom (user feature 2026-12-27: «увеличить масштаб, чтобы
 * прочитать текст»): a two-finger spread/pinch scales the whole drawn
 * content around the gesture focal point via a canvas transform in
 * onDraw — the panels keep their cached layout coordinates and every
 * text scales with the canvas. The zoom clamps to [1x, 4x]; a double
 * tap resets to 1x. While zoomed the single-finger drag pans both axes
 * (at 1x the pan range collapses, so the fitted view keeps the exact
 * pre-zoom behaviour).
 */
public class StrataMonitorView extends View implements Chrome {


    // «Живые запросы» (S8, web Strata.tsx:705-785): the live-request table
    // that replaced the legacy REQUESTS card (queue checklist, 2026-12-20).
    // Seven columns — id / state / маршрут / prompt / out / t/s / 1-й токен;
    // the numeric columns (web th.num) are right-aligned. Eight rows + the
    // «показано» footer row (web LIVE_REQ_ROWS).

    private volatile Snapshot snapshot;
    private volatile int connectionErrors;
    private Theme theme;

    // paints (same set as MonitorView)
    private final Paint pCard = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDot = new Paint(Paint.ANTI_ALIAS_FLAG);      // chip dot
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);   // chart lines
    private final Paint pArea = new Paint(Paint.ANTI_ALIAS_FLAG);     // chart fills
    private final Paint pSoftFill = new Paint(Paint.ANTI_ALIAS_FLAG); // hint pills

    private int cScrollbar;

    private final StringBuilder sb1 = new StringBuilder(64);
    private final StringBuilder sb2 = new StringBuilder(64);
    private final StringBuilder sb3 = new StringBuilder(96);

    // cached strings

    private String lblQueued;
    private String lblActive;
    private String strCardInstance;
    private String badgeLoaded;
    private String badgeNotLoaded;
    private String badgeUnknown;
    private String statIdModel;
    private String statGroups;
    private String statUptime;
    private String statBootTime;
    private String statSource;
    private String statRequestsSince;
    private String statPromptToks;
    private String statOutputToks;
    private String strCardQueue;
    private String badgeInQueue;
    private String qWaiting;
    private String qOccupied;
    private String qOutside;
    private String qOldest;
    private String qRejected;
    private String qTimeouts;
    private String qCancels;
    private String strUnitS;
    private String strCardDevices;
    private String colMem;
    private String colUtil;
    private String colTemp;
    private String colPower;
    private String colPcie;
    private String topoMax;
    private String topoLayers;
    private String topoSource;
    private String msgNoDevices;
    private String strUnitGiBRu;
    private String strUnitW;
    private String lblGpu;
    private String strCardSpeed;
    private String statAnswerTok;
    private String statPrefillTok;
    private String statWindow;
    private String lgActive;
    private String lblCtxLabel;
    private String lblOutputTotal;
    private String lgAnswer;
    private String lgMeanToks;
    private String lgPrefill;
    // PCIe mini-chart legend (dash_lg_pcie / dash_lg_mean_mib: the same web
    // texts the dashboard PCIe chart carries)
    private String lgPcie;
    private String lgMeanMib;

    private String msgEarlyWaiting;
    private String strUnitToks;
    private String strUnitC;
    // uptime units (InstancePanel fmtDuration; E-2)
    private String strUnitD;
    private String strUnitH;
    private String strUnitMin;
    // progress-card head strings (E-2: fields, not constructor locals,
    // so reloadStrings can refresh them)
    private String lblPrompt;
    private String strCardProgress;
    private String badgeInWork;
    private String idleSimple;
    private String unitTokens;
    // early-return states (web Strata.tsx «Состояние инстанса» block, 1:1)
    private String strInstanceState;
    private String strEngineDownTitle;
    private String strEngineDownHint;
    private String strEngineUnknownTitle;
    private String strEngineUnknownHint;
    private String strMonitorDownTitle;
    private String strMonitorDownHint;
    private String strEngineBadgePrefix;   // «движок:» (space appended in code)
    private String statState;
    private String statModel;
    private String statModelId;
    private String statContext;
    private String statSlots;
    private String strStateUnknown;        // "unknown" (engine vocabulary)
    private String strStateStopped;        // "stopped"

    // cached layout
    private float u = 1f;
    private float fTiny;
    private float fLabel;
    private float fValue;
    private float pad;
    private float gap;
    private float cardR;
    private float borderW;
    private float innerPad;
    private float barH;
    private float viewW;
    private float viewH;

    // base card geometry (all cards span opX..opX+opW)
    private float opX;
    private float opW;

    // «Прогресс текущей задачи» card (web Strata.tsx:483-589): TaskChips
    // row + live-request rows (two per line on the tablet, like the web
    // flex-wrap at 1024 px)
    // «Прогресс текущей задачи» card: geometry, the chip lamp family and
    // the draw live in ProgressPanel (wave B s7)

    // derived activity state (computed on the snapshot path, read by onDraw)
    private int actReading;
    private int actGenerating;
    private int actThinking;
    private int actThinkingIdx = -1;
    private int actTrackedIdx = -1;
    private boolean actIdle;
    private long thinkHoldUntilMs;
    private int thinkHoldSlot = -1;
    private int errors120;


    // slot plate (web «Слоты (занято A из B)»): the geometry, the grid
    // order, the decode-speed ring and the draw live in SlotsPanel (wave B
    // s8); the facade keeps the hint line height (the Chrome drawHintPill
    // reads it), the chip family below and the panel strings

    // chip lamp words + spacing shared by the progress lamps and the
    // slot-plate legend (wave B s7: ProgressPanel owns the lamp family,
    // the legend keeps reading these)
    private String chipIdle;
    private String chipReading;
    // the remaining lamp words (ProgressPanel takes them; E-2 fields)
    private String chipQueued;
    private String chipThinking;
    private String chipGenerating;
    private String chipError;
    private float chipGap;
    private float slHintLineH;
    // SlotsPanel strings (resource reads, once; the panel caches them)
    private String slKHeld;
    private String slKToks;
    private String slKPrompt;
    private String slKGen;
    private String slKTime;
    private String slKReq;
    private String slIdleWait;
    private String slLgCache;
    private String slHintCache;
    // the second slot hint (web Strata.tsx:697-701): the curves block plus
    // the solo suffix while a request runs outside the slots
    private String slHintCurves;
    private String strataSoloHintSuffix;
    private String strUnitTok;
    private String lgDecoding;
    private String slotsTitleFmt;
    private String strSoloBadgeFmt;
    private String strSlotGroupFmt;
    private String strSlotGroupNone;   // «G–» (group unknown/absent)

    // «Живые запросы» card: geometry, the request-state helpers
    // (liveActive/effState/capState/appendCapState) and the draw live in
    // LiveReqPanel (wave B s6); the counter-carrying badge/shown strings
    // are formatted on the shape path (computeContent), onDraw only reads
    // them
    private String strLiveBadge;        // «N в работе» (shape path)
    private String strLiveShown;        // «показано 8 из N …» (shape path)
    // live-request table head strings (E-2: fields, not constructor
    // locals, so reloadStrings can refresh them)
    private String strLiveTitle;
    private String lvCol0;
    private String lvCol1;
    private String lvCol2;
    private String lvCol3;
    private String lvCol4;
    private String lvCol5;
    private String lvCol6;
    private String strLiveEmpty;
    private String strLiveHint;
    private String strRouteSolo;
    private String strRouteGroupPrefix;
    private String strBannerNoConn;
    private String strBannerStale;

    // «Последние запросы» card: geometry and the draw live in
    // RecentReqPanel (wave B s6); the время cells are wall-clock formats
    // (Calendar allocates), cached here on the shape path, as are the
    // counter strings — onDraw only reads them
    private String[] rcTime = new String[RecentReqPanel.RECENT_ROWS];
    private String strRecentBadge;      // «N в кольце» (shape path)
    private String strRecentShown;      // «показаны последние 10 из N …»
    // recent-request table head strings (E-2: fields, not constructor
    // locals, so reloadStrings can refresh them)
    private String strRecentTitle;
    private String rcCol0;
    private String rcCol1;
    private String rcCol2;
    private String rcCol3;
    private String rcCol4;
    private String rcCol5;
    private String rcCol6;
    private String rcCol7;
    private String rcCol8;
    private String rcCol9;
    private String strRecentEmpty;
    private String strRecentHintReuse;
    private String finStop;
    private String finLength;
    private String finCancel;
    private String finDisconnect;
    private String finError;
    private String finTimeout;

    // «Инстанс · модель» card: geometry, the uptime/boot-time cache and
    // the draw live in InstancePanel (wave B s3)

    // «Очередь» card: geometry, activeSlotCount and the draw live in
    // QueuePanel (wave B s4)
    private float fBadge;

    // «Устройства движка» card: geometry, the device-table column
    // fractions, the slot helpers (slotCountOf/soloEngine/slotMaxLines/
    // upperState) and the draw live in DevicesPanel (wave B s5)

    // «Скорость» card (web Strata.tsx:437-481): the card/grid geometry and
    // the draw live in SpeedPanel, the chart ring + the path rebuild in
    // SpeedCharts (wave B s9); the facade keeps only the two shared reads
    /** Any host GPU reports PCIe throughput counters (web pcieOk: the
     *  PCIe mini chart exists only then); snapshot path, read by the
     *  layout and the shape key. */
    private boolean spPcieOk;
    private float spLegendF;
    private float spAxisF;

    // drawn-frame bookkeeping for the eco frame-skip: the last drawn
    // frame's chart anchor / second / data version (the chart side of
    // the comparison lives in SpeedCharts — winFrom/dataVersion/pxPerSec)
    private double drawnWinFrom = Double.NaN;  // last drawn frame's anchor
    private long drawnSec = -1;
    private int drawnDataVersion = -1;
    private final BatteryMonitor battery = new BatteryMonitor();
    /** Engine-idle dim (user feature 2026-12-21): the same policy feed
     *  as the dashboard (ticker, touch, snapshots); the policy owns the
     *  window fade. Kiosk-only, toggle in Settings; no-ops without an
     *  activity context. See sys/IdleDimPolicy. */
    private final IdleDimPolicy idleDim = new IdleDimPolicy(getContext());

    private float contentH;

    // shared layout/frame objects (refactor plan §3.3, track B): the
    // facade fills them once per layout / per frame, the panels read them
    private final Geometry geo = new Geometry();
    private final Frame frame = new Frame();
    private final EarlyPanel early;
    private final InstancePanel instance;
    private final QueuePanel queue;
    private final DevicesPanel devices;
    private final ProgressPanel progress;
    private final LiveReqPanel live;
    private final RecentReqPanel recent;
    private final SlotsPanel slots;
    private final SpeedPanel speed;
    private final SpeedCharts charts;

    // early-return card strata-specific font sizes (the card geometry and
    // the hint wrap cache live in EarlyPanel; fStatValue is shared with
    // the instance/queue/speed cards)
    private float fEmptyTitle;
    private float fEmptyHint;
    private float fStatValue;

    // scroll state
    private float scrollY;
    private float lastTouchY;
    private float lastTouchX;
    // drag flag (wave E E-1 R4): while a finger is down the ticker skips
    // the sysfs battery reads — a second-granular value aging by the
    // gesture length is harmless, the reads on the main thread are not.
    private boolean scrolling;

    // pinch zoom state (user feature 2026-12-27): zoom is the canvas
    // scale applied to the whole drawn content in onDraw; panX and
    // scrollY are the content-space offsets of the viewport top-left,
    // both clamped by clampPan for the current zoom. At 1x the panX
    // range collapses to [0, 0] (the content width equals the viewport
    // width), so the fitted view behaves exactly like before.
    private float zoom = 1f;
    private float panX;
    /** A multi-finger episode owns the gesture (pinch scaling): the
     *  single-finger pan stays suspended until every finger lifts, so a
     *  stale drag anchor can never jump the content when a pinch ends. */
    private boolean pinching;
    /** Two stationary presses reset the zoom to 1x (the same detector
     *  and tolerances as the dashboard quick panel: a drag or a scroll
     *  never pairs — the movement cancels the press). */
    private final DoubleTapDetector doubleTap;
    private final ScaleGestureDetector scaleDetector;

    /** Pinch-zoom bounds (user feature 2026-12-27): 1x is the fitted
     *  layout (no transform), 4x the ceiling where the smallest face
     *  stays comfortably readable. Pinned by StrataMonitorViewZoomTest. */
    static final float ZOOM_MIN = 1f;
    static final float ZOOM_MAX = 4f;
    /** Double-tap window of the zoom reset: the same constant as the
     *  dashboard quick panel (MonitorView), ViewConfiguration-style. */
    private static final long DOUBLE_TAP_TIMEOUT_MS = 300L;

    // Chart glide ticker (web ticker.ts: the viewport edge rides WALL CLOCK,
    // not the data arrival). The kiosk polls at 1 s (2 s eco floor), so
    // redrawing only on snapshot arrival would freeze the chart edge for a
    // whole poll interval — the user-reported «графики сильно запаздывают».
    // The ticker steps the edge toward now − delay at ~5 Hz (eco 2 Hz while
    // discharging below 30 % — the MonitorView BatteryMonitor#lowPower rule)
    // with the MonitorView chartTick frame-skip: in eco mode no invalidate
    // when neither the edge, the data nor the second moved. The delay is
    // a constant poll-aware formula (kiosk-perf 0.6.18 — see
    // SpeedCharts.stepViewEdge) so the curve reaches the right edge;
    // while the charts draw the edge always moves,
    // so the skip only bites in the idle/early-return states (no points,
    // edge holds).
    private static final long TICK_FULL_MS = 200L;   // ~5 Hz glide
    private static final long TICK_ECO_MS = 500L;    // 2 Hz on battery
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            // no redraw while the view is not visible (StrataActivity paused
            // under another activity) — audit B.9, same pattern as the
            // MonitorView chartTick visibility check
            if (getWindowVisibility() == VISIBLE) {
                // Battery state re-read from sysfs every tick (the
                // MonitorView chartTick rule): this view's BatteryMonitor
                // instance keeps its lowPower() direction/level fresh
                // between the rare broadcasts on this board. Skipped during
                // a drag (wave E E-1 R4). The reads run on the battery
                // refresh worker (refreshAsync, perf iteration 2): the main
                // thread never blocks on sysfs; values age by at most one
                // tick.
                if (!scrolling) {
                    battery.refreshAsync();
                }
                // Eco poll floor (audit S5): the app-wide RigClient flag
                // used to be written only by the dashboard ticker, so on
                // this screen it kept the dashboard's last battery verdict
                // (and a cold start straight into Strata kept the floor
                // off while discharging). This ticker runs only while the
                // view is visible — the window-visibility gate above and
                // the attach/detach lifecycle — so the two screens never
                // race over the flag.
                RigClient.setEcoPollFloor(battery.lowPower());
                // Engine-idle dim: evaluates the 60 s idle streak and
                // runs the 2 s fade / instant wake on the same tick
                // (main thread, no locking; kiosk-only, no-op otherwise).
                idleDim.tick();
                // wall clock through DebugClock: the pixel-diff fixtures
                // freeze it (refactor plan §4.4.2)
                long nowMs = DebugClock.nowMs();
                charts.rebuild(nowMs);   // step the edge to wall clock
                if (!battery.lowPower()) {
                    invalidate();       // full mode: smooth 5 Hz glide
                } else {
                    // eco frame-skip (MonitorView chartTick)
                    boolean need = charts.dataVersion() != drawnDataVersion;
                    if (!need && charts.pxPerSec() > 0f) {
                        need = Math.abs(charts.winFrom() - drawnWinFrom)
                                * charts.pxPerSec() >= 1f;
                    }
                    if (!need) {
                        need = nowMs / 1000L != drawnSec;
                    }
                    if (need) {
                        invalidate();
                    }
                }
            }
            ui.postDelayed(this,
                    battery.lowPower() ? TICK_ECO_MS : TICK_FULL_MS);
        }
    };

    /** Kept for the snapshot-path string lookups (titles with counters). */
    private final Context ctx;

    public StrataMonitorView(Context context) {
        super(context);
        ctx = context;
        // Debug-only clock freeze for the pixel-diff fixtures (refactor
        // plan §4.4.2): pins the DebugClock overrides when the hook file
        // exists, a no-op (one exists() stat) otherwise; before any clock
        // read happens.
        DebugClockHook.applyIfPresent(context);
        // bundled Noto Sans (== web system-ui stack on the reference box),
        // loaded once here — never in onDraw
        ScreenFonts.ensure(context);
        pText.setTypeface(ScreenFonts.regular());
        pBorder.setStyle(Paint.Style.STROKE);
        pBorder.setStrokeWidth(1f);
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setAntiAlias(true);
        pArea.setAntiAlias(true);
        pText.setTextAlign(Paint.Align.LEFT);

        // pinch zoom (user feature 2026-12-27): the scale detector rides
        // every touch event (onTouchEvent feeds it first); the tap
        // detector keeps the dashboard quick panel's contract — the
        // device-calibrated touch slop is the tap tolerance, the second
        // tap of the pair may land twice as far from the first, and a
        // multi-finger press never counts (the view resets it on
        // POINTER_DOWN, the same caller-side exclusion the dashboard's
        // holds use).
        ViewConfiguration vc = ViewConfiguration.get(context);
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
                        // take the false path — the detector would keep
                        // accumulating against the stale baseline and
                        // the bound bite would lag a step behind.
                        return true;
                    }
                });

        readStrings();

        // strata panels (wave B): shared chrome/paints/geometry in, the
        // panel owns its card geometry and caches
        early = new EarlyPanel(pCard, pBorder, pText, sb1, this, geo,
                strInstanceState, strEngineBadgePrefix,
                strMonitorDownTitle, strEngineDownTitle,
                strEngineUnknownTitle, strStateStopped, strStateUnknown,
                statState, statModel, statModelId, statContext, statSlots);
        instance = new InstancePanel(pCard, pBorder, pText, sb1, this, geo,
                strCardInstance, badgeLoaded, badgeNotLoaded, badgeUnknown,
                statIdModel, statContext, statSlots, statGroups, statUptime,
                statRequestsSince, statPromptToks, statOutputToks,
                statBootTime, statSource, strUnitS, strUnitD, strUnitH,
                strUnitMin);
        queue = new QueuePanel(pCard, pBorder, pText, sb1, this, geo,
                strCardQueue, badgeInQueue, lblQueued, lblActive, qWaiting,
                qOccupied, qOutside, qOldest, qRejected, qTimeouts,
                qCancels, strUnitS);
        devices = new DevicesPanel(pCard, pBorder, pText, sb1, sb2, this,
                geo, strCardDevices, colMem, colUtil, colTemp, colPower,
                colPcie, topoMax, topoLayers, topoSource, msgNoDevices,
                strUnitGiBRu, strUnitW, strUnitC, lblGpu);
        progress = new ProgressPanel(pCard, pBorder, pText, pFill, pTrack,
                pStroke, pDot, sb1, sb2, this, geo, strCardProgress,
                badgeInWork, idleSimple, chipIdle, chipQueued, chipReading,
                chipThinking, chipGenerating, chipError, strBannerNoConn,
                strBannerStale, unitTokens, lblPrompt, strUnitS);
        live = new LiveReqPanel(pCard, pBorder, pText, sb1, sb2, this, geo,
                strLiveTitle, strLiveEmpty, strLiveHint, strRouteSolo,
                strRouteGroupPrefix, strUnitS,
                lvCol0, lvCol1, lvCol2, lvCol3, lvCol4, lvCol5, lvCol6);
        recent = new RecentReqPanel(pCard, pBorder, pText, pSoftFill, sb1,
                this, geo, strRecentTitle, strRecentEmpty, strRecentHintReuse,
                finStop, finLength, finCancel, finDisconnect, finError,
                finTimeout, strUnitS,
                new String[] {rcCol0, rcCol1, rcCol2, rcCol3, rcCol4,
                        rcCol5, rcCol6, rcCol7, rcCol8, rcCol9});
        slots = new SlotsPanel(pCard, pBorder, pText, pFill, pStroke, sb1,
                sb2, this, geo,
                slKHeld, slKToks, slKPrompt, slKGen, slKTime, slKReq,
                slIdleWait, slLgCache, slHintCache, slHintCurves,
                strataSoloHintSuffix, strUnitTok, lgDecoding, slotsTitleFmt,
                strSoloBadgeFmt, strSlotGroupFmt, strSlotGroupNone,
                chipIdle, chipReading, strUnitS);
        // «Скорость» (wave B s9): the panel lays out the card + the chart
        // grid, the tracer owns the ring and the rebuild; they reference
        // each other through the package-private seam inside ui.strata
        speed = new SpeedPanel(pCard, pBorder, pText, pFill, pStroke, pTrack,
                sb1, sb2, sb3, this, geo,
                strCardSpeed, statAnswerTok, statPrefillTok, statWindow,
                lblCtxLabel, lblOutputTotal, lgAnswer, lgMeanToks,
                lgPrefill, lgActive, lgPcie, lgMeanMib, strUnitS);
        charts = new SpeedCharts(context, pText, sb3, geo, slots, speed);
        speed.setCharts(charts);

        theme = Theme.get(Prefs.theme(context));
        applyTheme();
    }

    /**
     * Re-reads every localized string into the cached fields (E-2).
     * Called from the constructor (before the panels are built) and
     * from {@link #reloadStrings()}; getString never runs in the draw
     * path. The counter-carrying badge/shown strings stay on the shape
     * path (computeContent formats them through ctx.getString).
     */
    private void readStrings() {
        lblPrompt = ctx.getString(R.string.lbl_prompt);

        lblQueued = ctx.getString(R.string.lbl_queued);
        lblActive = ctx.getString(R.string.lbl_active);
        strCardInstance = ctx.getString(R.string.strata_card_instance);
        badgeLoaded = ctx.getString(R.string.strata_badge_loaded);
        badgeNotLoaded = ctx.getString(R.string.strata_badge_not_loaded);
        badgeUnknown = ctx.getString(R.string.strata_badge_unknown);
        statIdModel = ctx.getString(R.string.strata_stat_id_model);
        statGroups = ctx.getString(R.string.strata_stat_groups);
        statUptime = ctx.getString(R.string.strata_stat_uptime);
        statBootTime = ctx.getString(R.string.strata_stat_boot_time);
        statSource = ctx.getString(R.string.strata_stat_source);
        statRequestsSince = ctx.getString(R.string.strata_stat_requests_since);
        statPromptToks = ctx.getString(R.string.strata_stat_prompt_toks);
        statOutputToks = ctx.getString(R.string.strata_stat_output_toks);
        strCardQueue = ctx.getString(R.string.strata_card_queue);
        badgeInQueue = ctx.getString(R.string.strata_badge_in_queue);
        qWaiting = ctx.getString(R.string.strata_q_waiting);
        qOccupied = ctx.getString(R.string.strata_q_occupied);
        qOutside = ctx.getString(R.string.strata_q_outside);
        qOldest = ctx.getString(R.string.strata_q_oldest);
        qRejected = ctx.getString(R.string.strata_q_rejected);
        qTimeouts = ctx.getString(R.string.strata_q_timeouts);
        qCancels = ctx.getString(R.string.strata_q_cancels);
        strUnitS = ctx.getString(R.string.str_unit_s);
        strUnitD = ctx.getString(R.string.str_unit_d);
        strUnitH = ctx.getString(R.string.str_unit_h);
        strUnitMin = ctx.getString(R.string.str_unit_min);
        strCardDevices = ctx.getString(R.string.strata_card_devices);
        colMem = ctx.getString(R.string.strata_col_mem);
        colUtil = ctx.getString(R.string.strata_col_util);
        colTemp = ctx.getString(R.string.strata_col_temp);
        colPower = ctx.getString(R.string.strata_col_power);
        colPcie = ctx.getString(R.string.strata_col_pcie);
        topoMax = ctx.getString(R.string.strata_topo_max);
        topoLayers = ctx.getString(R.string.strata_topo_layers);
        topoSource = ctx.getString(R.string.strata_topo_source);
        msgNoDevices = ctx.getString(R.string.strata_msg_no_devices);
        strUnitGiBRu = ctx.getString(R.string.strata_unit_gib);
        strUnitW = ctx.getString(R.string.strata_unit_w);
        lblGpu = ctx.getString(R.string.lbl_gpu);
        strCardSpeed = ctx.getString(R.string.strata_card_speed);
        statAnswerTok = ctx.getString(R.string.strata_stat_answer_tok);
        statPrefillTok = ctx.getString(R.string.strata_stat_prefill_tok);
        statWindow = ctx.getString(R.string.strata_stat_window);
        lgActive = ctx.getString(R.string.strata_lg_active);
        lblCtxLabel = ctx.getString(R.string.dash_ctx);
        lblOutputTotal = ctx.getString(R.string.dash_tok_output);
        lgAnswer = ctx.getString(R.string.dash_lg_answer);
        lgMeanToks = ctx.getString(R.string.dash_lg_mean_toks);
        lgPrefill = ctx.getString(R.string.dash_lg_prefill);
        lgPcie = ctx.getString(R.string.dash_lg_pcie);
        lgMeanMib = ctx.getString(R.string.dash_lg_mean_mib);
        chipIdle = ctx.getString(R.string.dash_chip_idle);
        chipQueued = ctx.getString(R.string.dash_chip_queued);
        chipReading = ctx.getString(R.string.dash_chip_reading);
        chipThinking = ctx.getString(R.string.dash_chip_thinking);
        chipGenerating = ctx.getString(R.string.dash_chip_generating);
        chipError = ctx.getString(R.string.dash_chip_error);
        strCardProgress = ctx.getString(R.string.strata_card_progress);
        badgeInWork = ctx.getString(R.string.strata_badge_in_work);
        idleSimple = ctx.getString(R.string.strata_idle_simple);
        unitTokens = ctx.getString(R.string.strata_unit_tokens);
        slKHeld = ctx.getString(R.string.sl_k_held);
        slKToks = ctx.getString(R.string.sl_k_toks);
        slKPrompt = ctx.getString(R.string.sl_k_prompt);
        slKGen = ctx.getString(R.string.sl_k_gen);
        slKTime = ctx.getString(R.string.sl_k_time);
        slKReq = ctx.getString(R.string.sl_k_req);
        slIdleWait = ctx.getString(R.string.sl_idle_wait);
        slLgCache = ctx.getString(R.string.strata_lg_cache);
        slHintCache = ctx.getString(R.string.sl_hint_cache);
        slHintCurves = ctx.getString(R.string.sl_hint_curves);
        strataSoloHintSuffix =
                ctx.getString(R.string.strata_solo_hint_suffix);
        strUnitTok = ctx.getString(R.string.strata_unit_tok);
        lgDecoding = ctx.getString(R.string.strata_lg_decoding);
        slotsTitleFmt = ctx.getString(R.string.strata_slots_title);
        strSoloBadgeFmt = ctx.getString(R.string.strata_solo_badge);
        strSlotGroupFmt = ctx.getString(R.string.strata_slot_group);
        strSlotGroupNone = ctx.getString(R.string.strata_slot_group_none);

        // «Живые запросы» (S8) + «Последние запросы» (S9): web Strata.tsx
        // 705-854. The counter-carrying badge/shown strings are formatted on
        // the shape path (computeContent); onDraw only reads them.
        strLiveTitle = ctx.getString(R.string.strata_live_title);
        lvCol0 = ctx.getString(R.string.strata_live_col_id);
        lvCol1 = ctx.getString(R.string.strata_live_col_state);
        lvCol2 = ctx.getString(R.string.strata_live_col_route);
        lvCol3 = ctx.getString(R.string.strata_live_col_prompt);
        lvCol4 = ctx.getString(R.string.strata_live_col_out);
        lvCol5 = ctx.getString(R.string.strata_live_col_ts);
        lvCol6 = ctx.getString(R.string.strata_live_col_first);
        strLiveEmpty = ctx.getString(R.string.strata_live_empty);
        strLiveHint = ctx.getString(R.string.strata_live_hint);
        strRouteSolo = ctx.getString(R.string.strata_route_solo);
        // the route fragment « · G%1$d»: the prefix before the placeholder is
        // what the row builder appends (the group number goes in via
        // StringBuilder, so no String.format allocation per frame). The
        // EN/RU values keep the «prefix before %» structure; the prefix is
        // re-derived here on every language switch (E-2).
        String routeGroupFmt = ctx.getString(R.string.strata_route_group);
        int routeGroupPct = routeGroupFmt.indexOf('%');
        strRouteGroupPrefix = routeGroupPct > 0
                ? routeGroupFmt.substring(0, routeGroupPct) : routeGroupFmt;
        strRecentTitle = ctx.getString(R.string.strata_recent_title);
        rcCol0 = ctx.getString(R.string.strata_recent_col_time);
        rcCol1 = ctx.getString(R.string.strata_recent_col_id);
        rcCol2 = ctx.getString(R.string.strata_recent_col_status);
        rcCol3 = ctx.getString(R.string.strata_recent_col_dur);
        rcCol4 = ctx.getString(R.string.strata_recent_col_prompt);
        rcCol5 = ctx.getString(R.string.strata_recent_col_reuse);
        rcCol6 = ctx.getString(R.string.strata_recent_col_out);
        rcCol7 = ctx.getString(R.string.strata_recent_col_prefill);
        rcCol8 = ctx.getString(R.string.strata_recent_col_decode);
        rcCol9 = ctx.getString(R.string.strata_recent_col_first);
        strRecentEmpty = ctx.getString(R.string.strata_recent_empty);
        strRecentHintReuse = ctx.getString(R.string.strata_recent_hint_reuse);
        finStop = ctx.getString(R.string.strata_fin_stop);
        finLength = ctx.getString(R.string.strata_fin_length);
        finCancel = ctx.getString(R.string.strata_fin_cancel);
        finDisconnect = ctx.getString(R.string.strata_fin_disconnect);
        finError = ctx.getString(R.string.strata_fin_error);
        finTimeout = ctx.getString(R.string.strata_fin_timeout);

        msgEarlyWaiting = ctx.getString(R.string.strata_early_waiting);
        strUnitToks = ctx.getString(R.string.unit_toks);
        strUnitC = ctx.getString(R.string.unit_c);
        strBannerNoConn = ctx.getString(R.string.banner_no_connection);
        strBannerStale = ctx.getString(R.string.banner_stale);
        strInstanceState = ctx.getString(R.string.strata_instance_state);
        strEngineDownTitle = ctx.getString(R.string.strata_engine_down_title);
        strEngineDownHint = ctx.getString(R.string.strata_engine_down_hint);
        strEngineUnknownTitle = ctx.getString(R.string.strata_engine_unknown_title);
        strEngineUnknownHint = ctx.getString(R.string.strata_engine_unknown_hint);
        strMonitorDownTitle = ctx.getString(R.string.strata_monitor_down_title);
        strMonitorDownHint = ctx.getString(R.string.strata_monitor_down_hint);
        strEngineBadgePrefix = ctx.getString(R.string.strata_engine_badge);
        statState = ctx.getString(R.string.strata_stat_state);
        statModel = ctx.getString(R.string.strata_stat_model);
        statModelId = ctx.getString(R.string.strata_stat_model_id);
        statContext = ctx.getString(R.string.strata_stat_context);
        statSlots = ctx.getString(R.string.strata_stat_slots);
        strStateUnknown = ctx.getString(R.string.strata_state_unknown);
        strStateStopped = ctx.getString(R.string.strata_state_stopped);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        // a fresh attach never inherits a drag: the input stream is
        // per-attach, so a stale flag from a previous session would
        // latch the ticker's battery skip (E-1a remark §3.4, symmetry)
        scrolling = false;
        ui.removeCallbacks(tick);
        ui.postDelayed(tick, 1000L);
        // The ticker comment below promises broadcasts between the rare
        // sysfs reads — but without register() none ever arrived: the
        // hint (status/plugged) stayed 0 and on phone-class devices with
        // sealed sysfs the eco verdict never saw a discharge (backlog
        // #50). Same lifecycle as MonitorView: register on attach,
        // unregister on detach, sticky broadcast fills the first state.
        battery.register(getContext());
    }

    @Override
    protected void onDetachedFromWindow() {
        // a drag cannot survive the window: if ACTION_UP/CANCEL never
        // arrived (visibility lost mid-gesture), clearing the flag here
        // keeps the ticker's battery skip from latching forever
        // (E-1a remark §3.4)
        scrolling = false;
        ui.removeCallbacks(tick);
        battery.unregister(getContext());
        super.onDetachedFromWindow();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        // Idle-dim: re-anchor the 60 s clock on every show (the policy
        // re-checks the idle streak, like the hold-back exit does).
        idleDim.setVisible(visibility == VISIBLE);
        if (visibility == VISIBLE) {
            // Wake gap (user bug 2026-12-26 / backlog #49), same rule as
            // MonitorView: re-read the gauge on wake instead of waiting
            // for the next 200 ms tick.
            battery.refreshAsync();
        }
    }

    // ---------------------------------------------------------- public API

    public void setSnapshot(Snapshot s) {
        snapshot = s;
        // Idle-dim feed: a successful poll refreshes the hold-back
        // anchor (rig stale/stage-2) and the activity source; the
        // ticker evaluates (IdleDimPolicy).
        idleDim.onSnapshot(s);
        deriveActivity(s);
        slots.deriveSlots(s);
        deriveInstance(s);
        spPcieOk = SpeedCharts.pcieCountersAny(s);
        charts.feed(s);
        slots.feedSlotHistory(s);
        recomputeContentIfShapeChanged();
        // one wall-clock read per feed: the chart window anchors at this
        // now (single frame tick — the ticker and onDraw share the anchor)
        charts.rebuild(DebugClock.nowMs());
        invalidate();
    }

    /**
     * Seeds the chart ring from GET /api/history (the Strata page has no
     * history endpoint of its own). Only points OLDER than the live segment
     * are prepended, so a late seed never clobbers fresher polls; the ring
     * and the rebuild live in SpeedCharts (wave B s9), the zero-fill rule
     * follows derive.ts speedHist.
     */
    public void seedHistory(HistoryPoint[] pts) {
        charts.seed(pts);
    }

    public void setConnectionErrors(int n) {
        connectionErrors = n;
        invalidate();
    }

    public void setThemeMode(String mode) {
        theme = Theme.get(mode);
        applyTheme();
        invalidate();
    }

    /**
     * Language switch without recreating the view (E-2): re-read every
     * string, push them into the panels, re-wrap the hint caches and
     * re-stack the content — the counter-carrying badge strings (shape
     * path) and the text-measured slot geometry follow the new language.
     * The chart data and the scroll position are untouched.
     */
    public void reloadStrings() {
        readStrings();
        early.setStrings(strInstanceState, strEngineBadgePrefix,
                strMonitorDownTitle, strEngineDownTitle,
                strEngineUnknownTitle, strStateStopped, strStateUnknown,
                statState, statModel, statModelId, statContext, statSlots);
        instance.setStrings(strCardInstance, badgeLoaded, badgeNotLoaded,
                badgeUnknown, statIdModel, statContext, statSlots,
                statGroups, statUptime, statRequestsSince, statPromptToks,
                statOutputToks, statBootTime, statSource, strUnitS,
                strUnitD, strUnitH, strUnitMin);
        queue.setStrings(strCardQueue, badgeInQueue, lblQueued, lblActive,
                qWaiting, qOccupied, qOutside, qOldest, qRejected,
                qTimeouts, qCancels, strUnitS);
        devices.setStrings(strCardDevices, colMem, colUtil, colTemp,
                colPower, colPcie, topoMax, topoLayers, topoSource,
                msgNoDevices, strUnitGiBRu, strUnitW, strUnitC, lblGpu);
        progress.setStrings(strCardProgress, badgeInWork, idleSimple,
                chipIdle, chipQueued, chipReading, chipThinking,
                chipGenerating, chipError, strBannerNoConn, strBannerStale,
                unitTokens, lblPrompt, strUnitS);
        live.setStrings(strLiveTitle, strLiveEmpty, strLiveHint,
                strRouteSolo, strRouteGroupPrefix, strUnitS,
                lvCol0, lvCol1, lvCol2, lvCol3, lvCol4, lvCol5, lvCol6);
        recent.setStrings(strRecentTitle, strRecentEmpty, strRecentHintReuse,
                finStop, finLength, finCancel, finDisconnect, finError,
                finTimeout, strUnitS,
                new String[] {rcCol0, rcCol1, rcCol2, rcCol3, rcCol4,
                        rcCol5, rcCol6, rcCol7, rcCol8, rcCol9});
        slots.setStrings(slKHeld, slKToks, slKPrompt, slKGen, slKTime,
                slKReq, slIdleWait, slLgCache, slHintCache, slHintCurves,
                strataSoloHintSuffix, strUnitTok, lgDecoding, slotsTitleFmt,
                strSoloBadgeFmt, strSlotGroupFmt, strSlotGroupNone,
                chipIdle, chipReading, strUnitS);
        speed.setStrings(strCardSpeed, statAnswerTok, statPrefillTok,
                statWindow, lblCtxLabel, lblOutputTotal, lgAnswer,
                lgMeanToks, lgPrefill, lgActive, lgPcie, lgMeanMib,
                strUnitS);
        if (viewW > 0 && viewH > 0) {
            refreshHintWrappers();
            computeContent();
        }
        invalidate();
    }

    private void applyTheme() {
        pCard.setColor(theme.panel);
        pBorder.setColor(theme.border);
        pText.setColor(theme.text);
        pTrack.setColor(theme.card2);       // bar track: --st-surface-2
        pFill.setColor(theme.accent);

        cScrollbar = Draw.withAlpha(theme.textDim, 0x55);
    }

    // -------------------------------------------------------------- layout

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        computeLayout(w, h);
    }

    private void computeLayout(int w, int h) {
        viewW = w;
        viewH = h;
        // a resize while zoomed must not strand panX past the new bound
        // (the rotation contract: the zoom survives, the pan re-clamps)
        panX = clampPan(panX, viewW, viewW, zoom);
        float u = Math.min(w / 1024f, h / 600f);
        if (u < 0.4f) {
            u = 0.4f;
        }
        this.u = u;

        fTiny = Math.max(8f, 10f * u);
        fLabel = Math.max(9f, 11.5f * u);
        fValue = Math.max(11f, 14f * u);
        // early-return card (web .empty-title 17.5px/650, .empty-hint
        // 14.5px dim max-w 520px, .stat-value 16.5px/620, .stats gap 18px)
        fEmptyTitle = Math.max(12f, 17.5f * u);
        fEmptyHint = Math.max(9f, 14f * u);
        fStatValue = Math.max(12f, 16.5f * u);
        fBadge = Math.max(12f, 12.5f * u);      // .badge 12.5px/600 (floor = dashboard badge)
        spLegendF = Math.max(8f, 11f * u);      // mini-chart legend chips
        spAxisF = Math.max(7f, 9.5f * u);       // mini-chart y ticks

        pad = Math.max(5f, 9f * u);
        gap = Math.max(4f, 7f * u);
        cardR = Math.max(6f, 14f * u);      // --st-r-md: 14 px
        borderW = Math.max(1f, u);
        innerPad = Math.max(5f, 9f * u);
        barH = Math.max(5f, 9f * u);
        pBorder.setStrokeWidth(borderW);
        pStroke.setStrokeWidth(Math.max(1.5f, 2f * u));

        // the shared Geometry view of the base metrics (plan §3.3: the
        // facade fills it once per layout, panels read it read-only)
        geo.u = u;
        geo.fTiny = fTiny;
        geo.fLabel = fLabel;
        geo.fValue = fValue;
        geo.pad = pad;
        geo.gap = gap;
        geo.cardR = cardR;
        geo.borderW = borderW;
        geo.innerPad = innerPad;
        geo.barH = barH;
        geo.viewW = viewW;
        geo.viewH = viewH;
        early.setMetrics(fEmptyTitle, fEmptyHint, fStatValue);
        instance.setMetrics(fStatValue);
        queue.setMetrics(fStatValue);
        speed.setMetrics(fStatValue, spLegendF);
        charts.setAxisF(spAxisF);

        // wrap the static hints for this width (layout time only; also
        // re-run on a language switch — E-2)
        refreshHintWrappers();

        opX = pad;
        opW = w - 2 * pad;
        slots.setCard(pad, w - 2 * pad);

        // TaskChips row + progress rows geometry (web .state-chip 14 px type,
        // 7 px dot, 4x11 padding; .task-row flex-wrap: two per line at 1024)
        // chip family metrics copied 1:1 from the dashboard (MonitorView
        // drawStateChip / drawBadge): type size, height from the REAL chip
        // font metrics (descender-safe on API 19 Noto Sans, user report
        // 2026-12-20) with the same floors, so both pages render one family
        chipGap = Math.max(7f, 9f * u);
        progress.setMetrics(chipGap);
        // the slot legend/badge read the shared chip family metrics
        slots.setMetrics(slHintLineH, spLegendF, fBadge, chipGap);

        computeContent();
    }

    /**
     * Wraps the static EmptyState / slot-plate / request-table hints for
     * the current width (moved verbatim out of computeLayout, E-2): the
     * wrapped lines are a layout-time cache, but the strings behind them
     * change with the language, so reloadStrings re-runs this too.
     */
    private void refreshHintWrappers() {
        // wrap the static EmptyState hints for this width (layout time only;
        // onDraw draws the cached lines)
        float hintMaxW = Math.min(520f * u, viewW - 2 * pad - 2 * innerPad);
        if (hintMaxW < fEmptyHint) {
            hintMaxW = fEmptyHint;
        }
        pText.setTextSize(fEmptyHint);
        early.refreshHintLines(hintMaxW, pText,
                strEngineDownHint, strEngineUnknownHint,
                strMonitorDownHint);

        // the slot plate hints (div.hint: 12.5px text-faint, 1.5 line-height,
        // card-2 pill with its own padding) — wrapped for this width once
        // (the panel owns the lines; slHintLineH stays here for the Chrome
        // drawHintPill)
        slHintLineH = fTiny * 1.5f;
        float slHintMaxW = viewW - 2 * pad - 2 * innerPad
                - 2 * Math.max(7f, 9f * u);
        if (slHintMaxW < fTiny) {
            slHintMaxW = fTiny;
        }
        slots.refreshHintLines(slHintMaxW, pText);
        // the two request-table hints (S8/S9) share the same pill width
        live.refreshHintLines(slHintMaxW, pText);
        recent.refreshHintLines(slHintMaxW, pText);
        live.setMetrics(slHintLineH);
        recent.setMetrics(slHintLineH);
    }

    /**
     * Stacks the blocks and caches every Y position plus the total content
     * height. Depends only on widths and the data SHAPE (counts), so it runs
     * on size change and on shape change — never per frame.
     */
    private void computeContent() {
        Snapshot s = snapshot;
        // early-return states replace the whole stack (web Strata.tsx:
        // engine down / monitor down render a single «Состояние инстанса»
        // card); monitor == null ⇔ topology == null per API.md
        if (s != null && (!s.engine.up || s.topology == null)) {
            computeEarlyContent(s);
            return;
        }
        int nReq = s != null ? s.requests.length : 0;

        float innerW = opW - 2 * innerPad;
        float y = pad;

        // ---- instance card (web «Инстанс · модель»: two stat rows)
        y += instance.layout(y, opW) + gap;

        // ---- queue card (web «Очередь»: badge + nine stat cells in two
        // rows of five — the web .stats flex-wrap lands the same way at the
        // kiosk card width)
        y += queue.layout(y, opW) + gap;

        // ---- devices card (web «Устройства движка», third card): the
        // panel owns the six-column table geometry and the topology hint
        y += devices.layout(s, y, opW) + gap;

        // ---- speed card (web «Скорость»: stats row, CtxBar, mini-chart
        // grid). The panel owns the card and the grid geometry (wave B s9);
        // layout() returns the card height and the stack always advances —
        // the card is never hidden on the main page
        y += speed.layout(s, y, opW, innerW) + gap;

        // ---- current-task progress card (web «Прогресс текущей задачи»:
        // TaskChips row + live-request rows; the idle state keeps one stub
        // row so the card does not jump when a request starts)
        y += progress.layout(y, opW, nReq) + gap;

        // ---- slot plate (web «Слоты (занято A из B)»: auto-fill grid of
        // state plates with a legend-chip head and the two hint pills below;
        // the whole card is hidden for a slot-less engine, web
        // {!soloEngine}). The panel owns the geometry; layout() returns 0
        // for the hidden card and the stack skips the advance (the original
        // facade advanced y only inside the visible branch)
        float sgH = slots.layout(s, y, opW, innerW);
        if (sgH > 0f) {
            y += sgH + gap;
        }

        // ---- «Живые запросы» (S8, web Strata.tsx:705-785): takes the spot
        // the legacy REQUESTS card held in the stack; hidden for a slot-less
        // engine (web {!soloEngine}). The panel owns the table geometry;
        // the counter-carrying strings: the request count is part of the
        // shape (lastShapeReqs), so this formats on the shape path only
        Snapshot.RecentEntry[] rec = s != null ? s.recent : null;
        int nRec = rec != null ? rec.length : 0;
        if (!DevicesPanel.soloEngine(s)) {
            strLiveBadge = ctx.getString(R.string.strata_live_badge, nReq);
            strLiveShown = nReq > LiveReqPanel.LIVE_ROWS
                    ? ctx.getString(R.string.strata_live_shown,
                            LiveReqPanel.LIVE_ROWS, nReq)
                    : null;
        }
        // The stack advances only while the card is visible: the solo
        // engine hides the live card entirely (web {!soloEngine}), and the
        // original facade skipped the advance for it. layout() returns 0
        // exactly for the hidden card (innerPad keeps the visible height
        // strictly positive), so the gate reproduces the original stack.
        float lvH = live.layout(s, y, opW, innerW, nReq);
        if (lvH > 0f) {
            y += lvH + gap;
        }

        // ---- «Последние запросы» (S9, web Strata.tsx:787-854): the recent
        // ring, always visible. The время cells format through Calendar, so
        // they are cached here (shape path) and read verbatim in onDraw.
        strRecentBadge = ctx.getString(R.string.strata_recent_badge, nRec);
        strRecentShown = nRec > RecentReqPanel.RECENT_ROWS
                ? ctx.getString(R.string.strata_recent_shown, nRec)
                : null;
        for (int i = 0; i < RecentReqPanel.RECENT_ROWS; i++) {
            rcTime[i] = i < nRec && !Double.isNaN(rec[i].time)
                    ? fmtClockRu(rec[i].time) : null;
        }
        y += recent.layout(s, y, opW, innerW, nRec,
                strRecentShown != null) + gap;

        contentH = y + pad;
        clampScroll();
    }

    private int lastShapeSlots = -1;
    private int lastShapeReqs = -1;
    private int lastShapeDevs = -1;
    private int lastShapeState = -1;
    private int lastShapeSolo = -1;
    private int lastShapeSlotLines = -1;
    private int lastShapeSlotCount = -1;
    private int lastShapeSlotCells = -1;
    private int lastShapePcie = -1;
    private int lastShapeStages = -1;
    // the recent ring rotates at a constant length (a new entry shifts every
    // row), so the length key alone would never rebuild the cached время
    // cells — the head/tail stamps catch the rotation
    private int lastShapeRecent = -1;
    private double lastShapeRecentHead = Double.NaN;
    private double lastShapeRecentTail = Double.NaN;

    /** Recomputes the content height only when the data shape changed.
     *  The state key covers the early-return transitions (null → engine
     *  down → monitor down → main page), which change the geometry without
     *  any of the row counts moving. The slot line count matters on its own:
     *  a slot going idle → decoding grows the plate without any count
     *  moving (the web row stretches the same way). The stages presence
     *  grows the devices card by the topology-hint line. */
    private void recomputeContentIfShapeChanged() {
        Snapshot s = snapshot;
        int nSlots = s != null ? s.slots.length : 0;
        int nReq = s != null ? s.requests.length : 0;
        int nDev = s != null ? s.devices.length : 0;
        int solo = DevicesPanel.soloEngine(s) ? 1 : 0;
        int slLines = DevicesPanel.slotMaxLines(s);
        // the grid pads to slotCount, so the count changes the row count on
        // its own (nSlots staying fixed); the cell count is the real geometry
        // key — the slot-number span (buildSlotOrder) can move it while
        // nSlots and slotCount stay put
        int slCount = s != null ? DevicesPanel.slotCountOf(s) : 0;
        int slCellsNow = slots.cellCount();
        int pcie = spPcieOk ? 1 : 0;
        int stages = s != null && s.topology != null
                && s.topology.stages.length > 0 ? 1 : 0;
        Snapshot.RecentEntry[] rec = s != null ? s.recent : null;
        int nRec = rec != null ? rec.length : 0;
        double rcHead = nRec > 0 ? rec[0].time : Double.NaN;
        double rcTail = nRec > 0 ? rec[nRec - 1].time : Double.NaN;
        int stateKey = s == null ? 0
                : (!s.engine.up ? (s.engine.known ? 2 : 3)
                : (s.topology == null ? 4 : 1));
        if (stateKey != lastShapeState
                || nSlots != lastShapeSlots || nReq != lastShapeReqs
                || nDev != lastShapeDevs || solo != lastShapeSolo
                || slLines != lastShapeSlotLines
                || slCount != lastShapeSlotCount
                || slCellsNow != lastShapeSlotCells
                || pcie != lastShapePcie
                || stages != lastShapeStages
                || nRec != lastShapeRecent
                || Double.compare(rcHead, lastShapeRecentHead) != 0
                || Double.compare(rcTail, lastShapeRecentTail) != 0) {
            lastShapeSlots = nSlots;
            lastShapeReqs = nReq;
            lastShapeDevs = nDev;
            lastShapeState = stateKey;
            lastShapeSolo = solo;
            lastShapeSlotLines = slLines;
            lastShapeSlotCount = slCount;
            lastShapeSlotCells = slCellsNow;
            lastShapePcie = pcie;
            lastShapeStages = stages;
            lastShapeRecent = nRec;
            lastShapeRecentHead = rcHead;
            lastShapeRecentTail = rcTail;
            computeContent();
        }
    }

    // ---------------------------------------------------------------- draw

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(theme.bg);
        // single frame tick: one wall-clock + one monotonic read per frame,
        // threaded through every age-dependent piece (stale banner, think
        // hold). The mini-chart window rides the chart anchor (SpeedCharts
        // winFrom — the last rebuild's anchor, the viewport edge), so
        // curves and their legend chips never mix clocks; the eco
        // frame-skip bookkeeping records the same anchor here.
        long nowMs = DebugClock.nowMs();
        long upMs = DebugClock.upMs();
        frame.nowMs = nowMs;
        frame.upMs = upMs;
        frame.nowSec = nowMs / 1000L;
        drawnWinFrom = charts.winFrom();
        drawnSec = nowMs / 1000L;
        drawnDataVersion = charts.dataVersion();
        // Viewport translate instead of View.scrollTo (wave E E-1 R2/R3):
        // a float offset the framework no longer quantises, the drag path
        // invalidates explicitly, and the scrollbar stays pinned to the
        // viewport because it is drawn after restore() (the MonitorView
        // pattern, MonitorView.java:1926-1961).
        // Pinch zoom (user feature 2026-12-27) rides the same transform:
        // scale first, then the pan in content px — a content point maps
        // to screen = (content - pan) * zoom, so the panels keep their
        // cached layout coordinates and every text scales with the canvas
        // (allocation-light: two matrix ops, no re-layout, no re-bake —
        // the view draws vectors directly, there are no baked layers).
        // At 1x the scale is the identity and this reduces to the exact
        // pre-zoom translate.
        canvas.save();
        canvas.scale(zoom, zoom);
        canvas.translate(-panX, -scrollY);
        Snapshot s = snapshot;
        if (s == null) {
            // web: Card «Strata» + muted «ожидание данных…» — the Activity
            // header already carries the card title
            pText.setColor(theme.textDim);
            pText.setTextSize(fValue);
            pText.setTypeface(ScreenFonts.regular());
            pText.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(msgEarlyWaiting, viewW / 2f, viewH / 2f, pText);
            pText.setTextAlign(Paint.Align.LEFT);
            canvas.restore();
            return;
        }
        if (!s.engine.up) {
            early.draw(canvas, s, theme, false);
            canvas.restore();
            return;
        }
        if (s.topology == null) {
            early.draw(canvas, s, theme, true);
            canvas.restore();
            return;
        }
        // Viewport culling (wave E E-1 R1): cards whose cached rect misses
        // [scrollY, scrollY + viewH / zoom] are skipped wholesale — the
        // drag path used to record the invisible 50-75 % of the content
        // into the display list every frame. Culling never clips visible
        // pixels: a block fully outside the band contributes nothing to
        // it. The band is the visible slice in CONTENT px: zooming in
        // narrows it (viewH / zoom), so fewer cards draw while zoomed.
        float vTop = scrollY;
        float vBot = scrollY + viewH / zoom;
        if (instance.visible(vTop, vBot)) {
            instance.draw(canvas, s, theme);
        }
        if (queue.visible(vTop, vBot)) {
            queue.draw(canvas, s, theme);
        }
        if (devices.visible(vTop, vBot)) {
            devices.draw(canvas, s, theme);
        }
        if (speed.visible(vTop, vBot)) {
            speed.draw(canvas, s, theme);
        }
        if (progress.visible(vTop, vBot)) {
            progress.draw(canvas, s, theme, nowMs, upMs, connectionErrors,
                    actIdle, actReading, actGenerating, actThinking,
                    actThinkingIdx, actTrackedIdx, thinkHoldSlot,
                    thinkHoldUntilMs, errors120);
        }
        if (slots.visible(vTop, vBot)) {
            slots.draw(canvas, s, theme);
        }
        if (live.visible(vTop, vBot)) {
            live.draw(canvas, s, theme, upMs, strLiveBadge, strLiveShown,
                    actTrackedIdx, actThinking, actThinkingIdx,
                    thinkHoldUntilMs);
        }
        if (recent.visible(vTop, vBot)) {
            recent.draw(canvas, s, theme, rcTime, strRecentBadge,
                    strRecentShown);
        }
        canvas.restore();
        // pinned to the viewport, outside the content translate (R3): the
        // old scrollTo path translated the indicator away with the content.
        drawScrollbar(canvas);
    }

    /**
     * Geometry of the «Состояние инстанса» early-return card (web
     * Strata.tsx:192-240): title row, centered EmptyState (title + wrapped
     * hint from the width-time wrap cache) and one Stats row.
     */
    private void computeEarlyContent(Snapshot s) {
        // the card geometry lives in EarlyPanel (wave B s2); the
        // orchestration — content height and scroll clamp — stays here,
        // in the same order as before the split (esCardY == pad)
        float esCardH = early.layout(s);
        contentH = pad + esCardH + pad;
        clampScroll();
    }

    // ------------------------------------------- current-task progress card


    /**
     * The activity derivation (web useEngineActivity): effective states per
     * request (effRequestState — queued keeps its own, the slot-less live
     * state is lent only to the tracked row), the reading/generating/
     * thinking counters, the 2 s think hold (web useThinkHold), the idle
     * flag and errors120 (recent rows that finished with an error in the
     * last two minutes). Runs on the snapshot path; onDraw only reads the
     * fields.
     */
    private void deriveActivity(Snapshot s) {
        if (s == null) {
            actReading = actGenerating = actThinking = 0;
            actThinkingIdx = actTrackedIdx = -1;
            actIdle = true;
            errors120 = 0;
            return;
        }
        Snapshot.RequestRow[] reqs = s.requests;
        double newest = -1;
        int newestIdx = -1;
        for (int i = 0; i < reqs.length; i++) {
            if (reqs[i].admittedAt > newest) {
                newest = reqs[i].admittedAt;
                newestIdx = i;
            }
        }
        actTrackedIdx = newestIdx;
        boolean opActive = LiveReqPanel.liveActive(s.live);
        int reading = 0;
        int generating = 0;
        int thinking = 0;
        int thinkingIdx = -1;
        for (int i = 0; i < reqs.length; i++) {
            String eff = LiveReqPanel.effState(s, i, actTrackedIdx);
            if ("reading".equals(eff)) {
                reading++;
            } else if ("decoding".equals(eff) || "generating".equals(eff)) {
                generating++;
            } else if ("thinking".equals(eff)) {
                thinking++;
                if (thinkingIdx < 0) {
                    thinkingIdx = i;
                }
            }
        }
        if (thinking == 0 && reqs.length == 0 && opActive && s.live != null
                && "thinking".equals(s.live.phase)) {
            thinking = 1;   // the slot-less solo path names its phase in live
        }
        actReading = reading;
        actGenerating = generating;
        actThinking = thinking;
        actThinkingIdx = thinkingIdx;
        if (thinking > 0) {
            // monotonic clock, same source as the draw-side compare
            // (DebugClock so a frozen fixture freezes the hold too)
            thinkHoldUntilMs = DebugClock.upMs() + 2000L;
            if (thinkingIdx >= 0 && reqs[thinkingIdx].slot >= 0) {
                thinkHoldSlot = reqs[thinkingIdx].slot;
            }
        }
        actIdle = s.engine.up && !opActive && reqs.length == 0
                && s.queue.queued == 0;
        int err = 0;
        Snapshot.RecentEntry[] rec = s.recent;
        for (int i = 0; i < rec.length; i++) {
            if ("error".equals(rec[i].finish) && s.ts - rec[i].time < 120.0) {
                err++;
            }
        }
        errors120 = err;
    }









    /** Left-anchored badge pill; returns its width. */
    @Override
    public float drawBadgeLeft(Canvas canvas, CharSequence text, int color,
                               float xLeft, float cy) {
        pText.setColor(color);
        pText.setTextSize(fBadge);
        pText.setTypeface(ScreenFonts.bold());
        float tw = pText.measureText(text, 0, text.length());
        // dashboard badge padding (MonitorView drawBadge: fBadge * 0.95)
        float padX = fBadge * 0.95f;
        // +2u width, split +1u per side (user decision 2026-12-20: every
        // pill/chip control keeps its text clear of the edge)
        float w = tw + 2 * padX + 2 * u;
        float h = Math.max(fBadge * 1.75f,
                Draw.chipH(pText, Math.max(3f * u, 3f), borderW));
        // dashboard badge palette (MonitorView bXxxBg/bXxxBd): soft tone
        // background, hue border at .40; dim is a card-2 surface under the
        // frame border — one family on both pages
        int bg;
        int bd;
        if (color == theme.textDim) {
            bg = theme.card2;
            bd = theme.border;
        } else if (color == theme.err) {
            bg = Draw.withAlpha(color, 0x1F);
            bd = Draw.withAlpha(color, 0x40);
        } else if (color == theme.cyan) {
            bg = Draw.withAlpha(color, 0x1A);
            bd = Draw.withAlpha(color, 0x38);
        } else {
            bg = Draw.withAlpha(color, 0x21);
            bd = Draw.withAlpha(color, 0x40);
        }
        float r = Draw.chipRadius(h, u);
        pFill.setColor(bg);
        Draw.roundRect(canvas, pFill, xLeft, cy - h / 2f, xLeft + w,
                cy + h / 2f, r, r);
        // web .badge carries a 1 px tone border (styles.css .badge-ok etc:
        // border-color rgba(.25)); the pill family on both pages keeps one
        // stroke width, inset so the box height (chipH + borderW) clears it
        pBorder.setColor(bd);
        pBorder.setStrokeWidth(borderW);
        float hw = borderW / 2f;
        Draw.roundRect(canvas, pBorder, xLeft + hw, cy - h / 2f + hw,
                xLeft + w - hw, cy + h / 2f - hw, r, r);
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        canvas.drawText(text, 0, text.length(), xLeft + padX + u,
                Draw.baselineOptical(pText, cy), pText);
        return w;
    }

    /**
     * Small status chip right-aligned at (xRight, baseline): soft-tint bg,
     * 1 px border in the state color, leading dot (rig-web .state-chip.on /
     * Strata .st-badge).
     */
    @Override
    public void drawChip(Canvas canvas, CharSequence text, int color,
                         float xRight, float baseline) {
        pText.setColor(color);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.bold());
        float tw = pText.measureText(text, 0, text.length());
        // 7u padding (was 6u) = the +2u width bump every pill/chip control
        // carries since user decision 2026-12-20; Draw.chip derives the
        // pill width from padX, so the content shifts +1u per side too
        float padX = 7f * u;
        float dotR = fTiny * 0.28f;
        float gap = 4f * u;
        // one stroke width for the whole pill family: the view borderW
        float bw = borderW;
        float h = Math.max(fTiny * 1.7f,
                Draw.chipH(pText, Math.max(3f * u, 3f), bw));
        float cy = baseline - fTiny * 0.35f;
        float w = 2f * padX + 2f * dotR + gap + tw;
        float x = xRight - w;
        pFill.setColor(Draw.withAlpha(color, 0x14));
        // family border tone for an ON chip (MonitorView drawStateChip:
        // state color at 0x80), not the solid stroke
        pBorder.setColor(Draw.withAlpha(color, 0x80));
        pDot.setColor(color);
        Draw.chip(canvas, pFill, pBorder, pDot, pText, text,
                x, cy, h, padX, dotR, gap, bw, Draw.chipRadius(h, u));
        // leave the shared border paint clean for the next block
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
    }

    /**
     * The «Инстанс · модель» derived values (snapshot path — the formatted
     * strings are cached there, onDraw only reads them): the uptime counts
     * from the instance boot stamp against the snapshot clock (web
     * fmtUptime(boot_time, snapshot.ts)), the boot time is the local wall
     * clock of the same stamp (web fmtClock). Both format to DASH when the
     * wire carries no instance (monitor down).
     */
    private void deriveInstance(Snapshot s) {
        // the cache and its formatters live in InstancePanel (wave B s3);
        // the feed-path call point stays here
        instance.deriveInstance(s);
    }

    /** web fmtClock (format.ts): the local wall clock «HH:MM:SS» of an epoch
     *  second. The implementation lives in {@link Fmt} (shared helper,
     *  refactor plan §2.2 — track B delegates the view method here, output
     *  byte-identical). Allocation is fine here: the snapshot path calls
     *  this only when the boot stamp changes. */
    private static String fmtClockRu(double epochSec) {
        return Fmt.fmtClockRu(epochSec);
    }



    /** One div.hint pill under a table (card-2 surface, faint tiny lines,
     *  the same rhythm as the slot-plate hint); {@code top} anchors the text
     *  area, the pill extends padY above it. */
    @Override
    public void drawHintPill(Canvas canvas, float ix, float rightX,
                             String[] lines, float top) {
        float padY = Math.max(3f, 4f * u);
        float hintH = lines.length * slHintLineH + 2 * padY;
        pSoftFill.setColor(theme.card2);
        Draw.roundRect(canvas, pSoftFill, ix, top - Math.max(2f, 3f * u),
                rightX, top + hintH, 6f * u, 6f * u);
        pText.setColor(theme.textFaint);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        float ly = top + padY + fTiny * 0.9f;
        float tx = ix + Math.max(7f, 9f * u);
        for (int i = 0; i < lines.length; i++) {
            Draw.text(canvas, pText, lines[i], tx, ly);
            ly += slHintLineH;
        }
    }

    /** One-line variant of {@link #drawHintPill} (finding 36): the same
     *  geometry with the text passed directly, so a caller with a single
     *  line never builds a String[] per frame. */
    @Override
    public void drawHintPillLine(Canvas canvas, float ix, float rightX,
                                 CharSequence line, float top) {
        float padY = Math.max(3f, 4f * u);
        pSoftFill.setColor(theme.card2);
        Draw.roundRect(canvas, pSoftFill, ix, top - Math.max(2f, 3f * u),
                rightX, top + slHintLineH + 2 * padY, 6f * u, 6f * u);
        pText.setColor(theme.textFaint);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, line, ix + Math.max(7f, 9f * u),
                top + padY + fTiny * 0.9f);
    }


    /** Web .badge pill: soft tone background, bold text, no dot, no border
     *  (ui.tsx Badge; the tones map to soft --green/--amber/--red/--card-2).
     *  The width carries +2u over the bare padding (user decision
     *  2026-12-20, applied to every pill/chip control): the text keeps
     *  clear of the pill edge. */
    @Override
    public void drawBadge(Canvas canvas, CharSequence text, int color,
                          float xRight, float baseline) {
        pText.setColor(color);
        pText.setTextSize(fBadge);
        pText.setTypeface(ScreenFonts.bold());
        float tw = pText.measureText(text, 0, text.length());
        // dashboard badge padding (MonitorView drawBadge: fBadge * 0.95)
        float padX = fBadge * 0.95f;
        float w = tw + 2 * padX + 2 * u;
        float h = Math.max(fBadge * 1.75f,
                Draw.chipH(pText, Math.max(3f * u, 3f), borderW));
        float cy = baseline - fBadge * 0.35f;
        // dashboard badge palette (MonitorView bXxxBg/bXxxBd): soft tone
        // background, hue border at .40; dim is a card-2 surface under the
        // frame border — one family on both pages
        int bg;
        int bd;
        if (color == theme.textDim) {
            bg = theme.card2;
            bd = theme.border;
        } else if (color == theme.err) {
            bg = Draw.withAlpha(color, 0x1F);
            bd = Draw.withAlpha(color, 0x40);
        } else if (color == theme.cyan) {
            bg = Draw.withAlpha(color, 0x1A);
            bd = Draw.withAlpha(color, 0x38);
        } else {
            bg = Draw.withAlpha(color, 0x21);
            bd = Draw.withAlpha(color, 0x40);
        }
        float r = Draw.chipRadius(h, u);
        pFill.setColor(bg);
        Draw.roundRect(canvas, pFill, xRight - w, cy - h / 2f, xRight,
                cy + h / 2f, r, r);
        // web .badge border (see drawBadgeLeft): same stroke, inset
        pBorder.setColor(bd);
        pBorder.setStrokeWidth(borderW);
        float hw = borderW / 2f;
        Draw.roundRect(canvas, pBorder, xRight - w + hw, cy - h / 2f + hw,
                xRight - hw, cy + h / 2f - hw, r, r);
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        canvas.drawText(text, 0, text.length(), xRight - padX - u - tw,
                Draw.baselineOptical(pText, cy), pText);
    }

    /** One .stats cell: faint uppercase label above the value, fixed-width
     *  cell (the web flex row never wraps on kiosk widths). The value is a
     *  caller-owned StringBuilder, consumed by this call. */
    @Override
    public void drawStatCell(Canvas canvas, float x, float labelY,
                             float valueY, CharSequence label,
                             CharSequence value) {
        pText.setColor(theme.textFaint);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, label, x, labelY);
        pText.setColor(theme.text);
        pText.setTextSize(fStatValue);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, value, x, valueY);
    }

    /**
     * Scroll clamp on content-shape change (was duplicated in computeContent
     * and computeEarlyContent; wave E E-1 R7). The translate-based scroll
     * needs no scrollTo: invalidate() keeps the old repaint-on-clamp without
     * the framework's postInvalidateOnAnimation indirection. The band is
     * the visible slice in content px (viewH / zoom): zooming in grows the
     * scroll range, and a shape change re-clamps for the current zoom.
     */
    private void clampScroll() {
        float max = Math.max(0f, contentH - viewH / zoom);
        if (scrollY > max) {
            scrollY = max;
            invalidate();
        }
    }

    private void drawScrollbar(Canvas canvas) {
        // the indicator rides the visible band in content px (viewH /
        // zoom): at 1x this is the exact pre-zoom indicator
        float bandH = viewH / zoom;
        float max = contentH - bandH;
        if (max <= 0f) {
            return;
        }
        float sbW = Math.max(2f, 3f * u);
        float sbX = viewW - sbW - 2f;
        float indH = viewH * bandH / contentH;
        float indY = (scrollY / max) * (viewH - indH);
        pFill.setColor(cScrollbar);
        Draw.roundRect(canvas, pFill, sbX, indY, sbX + sbW, indY + indH, sbW / 2f, sbW / 2f);
    }

    // ---------------------------------------------------------- pinch zoom

    /**
     * One pinch step (user feature 2026-12-27): the scale factor rides
     * the gesture focal point — the content point under the fingers
     * stays put while the canvas transform scales around it — and both
     * pan axes re-clamp for the new zoom. A step at a bound (4x spread,
     * 1x pinch-in) clamps back to the current zoom and changes nothing.
     * Allocation-free; called at most once per touch event while a
     * pinch is down.
     */
    private void applyPinch(float factor, float focusX, float focusY) {
        float target = clampZoom(zoom * factor);
        if (target == zoom) {
            return;     // at a bound: the spread/pinch changes nothing
        }
        // focus compensation first (panForFocus), then the band clamp:
        // the compensated pan may run past the bound at the new zoom
        // (e.g. a focus near the edge while the content barely exceeds
        // the viewport), and the clamp is the single source of truth
        panX = clampPan(panForFocus(panX, zoom, target, focusX),
                viewW, viewW, target);
        scrollY = clampPan(panForFocus(scrollY, zoom, target, focusY),
                viewH, contentH, target);
        zoom = target;
        invalidate();
    }

    /**
     * The double-tap reset (user feature 2026-12-27): back to the
     * fitted 1x. panX collapses to 0 (the 1x range is [0, 0]); the
     * scroll position stays where the user left it, re-clamped for the
     * full-height band. A no-op at 1x keeps the gesture from surprising
     * a user who never zoomed.
     */
    private void resetZoom() {
        if (zoom == ZOOM_MIN && panX == 0f) {
            return;
        }
        zoom = ZOOM_MIN;
        panX = 0f;
        clampScroll();
        invalidate();
    }

    /**
     * The zoom clamped into [ZOOM_MIN, ZOOM_MAX]; NaN collapses to the
     * fitted 1x (the bound the whole view assumes). Pure math, pinned by
     * StrataMonitorViewZoomTest — the same pattern as ScrollClamp.
     */
    static float clampZoom(float zoom) {
        if (Float.isNaN(zoom)) {
            return ZOOM_MIN;
        }
        return zoom < ZOOM_MIN ? ZOOM_MIN : (zoom > ZOOM_MAX ? ZOOM_MAX : zoom);
    }

    /**
     * The pan that keeps the content point under {@code focus} (view px)
     * fixed across a scale change. The transform is screen = (content -
     * pan) * zoom, so the content point under the focus is
     * c = focus / zoomFrom + pan; requiring c to map back to focus at
     * zoomTo gives pan' = pan + focus * (1/zoomFrom - 1/zoomTo). A
     * spread (zoomTo > zoomFrom) grows the pan toward the focus side.
     * Both zooms clamp defensively, so the helper stays total.
     */
    static float panForFocus(float pan, float zoomFrom, float zoomTo,
                             float focus) {
        float z0 = clampZoom(zoomFrom);
        float z1 = clampZoom(zoomTo);
        return pan + focus * (1f / z0 - 1f / z1);
    }

    /**
     * The pan clamped into [0, max(0, content - viewport / zoom)]: the
     * visible band is viewport / zoom content px wide, so zooming in
     * grows the range (a zoomed-in page pans further) — and at 1x an
     * axis whose content fits the viewport collapses to [0, 0] (the
     * fitted view cannot pan: the exact pre-zoom behaviour). Mirrors
     * ScrollClamp.clamp's regimes; pinned by StrataMonitorViewZoomTest.
     */
    static float clampPan(float pan, float viewport, float content,
                          float zoom) {
        if (pan <= 0f) {
            return 0f;
        }
        float max = content - viewport / clampZoom(zoom);
        if (max < 0f) {
            return 0f;
        }
        return pan < max ? pan : max;
    }

    // --------------------------------------------------------------- touch

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        // the scale detector rides every event: while a multi-finger
        // episode is down, onScale applies the zoom around the gesture
        // focal point (applyPinch) — the single-finger pan below stays
        // suspended for the episode (pinching)
        scaleDetector.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                // Idle-dim: a touch wakes the window from a dim/fade
                // instantly and restarts the 60 s idle clock (the same
                // activity the dashboard wake hook counts).
                idleDim.touch();
                scrolling = true;
                pinching = false;
                lastTouchX = e.getX();
                lastTouchY = e.getY();
                // a stationary single-finger press is a zoom-reset tap
                // candidate; a drag or a scroll never pairs (the
                // movement cancels the press)
                doubleTap.down(e.getX(), e.getY());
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
                doubleTap.move(e.getX(), e.getY());
                // drag deltas in screen px; the content moves 1:1 with
                // the finger, so the pan steps ride 1/zoom content px
                // per screen px (zoom 1x: the exact pre-zoom vertical
                // scroll, the horizontal axis a no-op)
                float dx = lastTouchX - e.getX();
                float dy = lastTouchY - e.getY();
                lastTouchX = e.getX();
                lastTouchY = e.getY();
                float inv = 1f / zoom;
                float nextX = clampPan(panX + dx * inv, viewW, viewW, zoom);
                float nextY = clampPan(scrollY + dy * inv, viewH, contentH,
                        zoom);
                if (nextX != panX || nextY != scrollY) {
                    // exact float compare is safe here: both sides are
                    // arithmetic of the same running value (wave E R7)
                    panX = nextX;
                    scrollY = nextY;
                    // explicit invalidate (wave E E-1 R2): the old
                    // scrollTo hid a postInvalidateOnAnimation inside
                    // the framework and quantised the offset to int
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                // the pinch owns the gesture from here on: a multi-finger
                // press never counts towards the double tap (the same
                // caller-side exclusion the dashboard's holds use —
                // DoubleTapDetector leaves the multi-finger bookkeeping
                // to its caller), and the single-finger pan stays
                // suspended until UP/CANCEL
                pinching = true;
                doubleTap.reset();
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                // the primary lift ends the drag; a secondary lift does not
                if (e.getActionIndex() == 0) {
                    scrolling = false;
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                scrolling = false;
                pinching = false;
                if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    // two stationary presses within the window reset the
                    // zoom to 1x (a drag never pairs: the movement
                    // cancelled the press above)
                    if (doubleTap.up(SystemClock.uptimeMillis(),
                            e.getX(), e.getY())) {
                        resetZoom();
                    }
                } else {
                    doubleTap.reset();
                }
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }
}