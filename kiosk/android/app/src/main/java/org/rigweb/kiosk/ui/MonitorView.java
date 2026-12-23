package org.rigweb.kiosk.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.sys.BatteryMonitor;
import org.rigweb.kiosk.sys.IdleDimPolicy;
import org.rigweb.kiosk.ui.dash.ChartLayer;
import org.rigweb.kiosk.ui.dash.DashState;
import org.rigweb.kiosk.ui.dash.Chrome;
import org.rigweb.kiosk.ui.dash.GpuHost;
import org.rigweb.kiosk.ui.dash.CpuPanel;
import org.rigweb.kiosk.ui.dash.DebugClockHook;
import org.rigweb.kiosk.ui.dash.RampLine;
import org.rigweb.kiosk.ui.dash.SpeedPanel;
import org.rigweb.kiosk.ui.dash.GpuPanel;
import org.rigweb.kiosk.ui.dash.SpeedHost;
import org.rigweb.kiosk.ui.dash.Row3Panel;
import org.rigweb.kiosk.ui.dash.Ring;
import org.rigweb.kiosk.ui.dash.Smooth;
import org.rigweb.kiosk.ui.settings.SettingsInput;

/**
 * Kiosk dashboard: a 1:1 port of the rig-web dashboard
 * (web/src/views/Dashboard.tsx) — toolbar with the window chips (окно:
 * 1 мин / 5 мин / 15 мин), row 1 ЦП | Strata · скорость, row 2 one card
 * per engine GPU, row 3 RAM · сеть | Процессы | Диск (REQUIREMENTS
 * 2.1/2.5). The stack fills the viewport while the proportional row
 * heights afford the readable chart stacks; on small viewports that
 * cannot hold them (acceptance P2-1) the GPU row keeps its natural
 * height and the excess becomes a clamped vertical scroll (scrollY),
 * while the horizontal swipe that reveals the nav panel keeps working
 * (dominant-axis arbitration in onTouchEvent).
 *
 * The whole screen is drawn in one custom View: a single Canvas pass per
 * frame, zero allocations in onDraw, hardware-canvas friendly primitives
 * only (drawColor/drawRect/drawRoundRect/drawCircle/drawLine/drawText/
 * drawPath; no shadows, no saveLayer, no software layers).
 *
 * Layout is resolution-independent (REQUIREMENTS 1.5/1.6): every geometry
 * number — base unit u, font sizes, block rects, chart plot rects, core
 * grid cells — is computed ONCE in onSizeChanged into cached fields and
 * recomputed when the snapshot shape changes (GPU selection, PCIe
 * availability, core count) or the window chip is tapped. onDraw only
 * reads those cached numbers; data-dependent loops iterate with
 * precomputed strides.
 *
 * Charts mirror the rig-web reference: rolling window (60/300/900 s),
 * NaN = gap (never zero), zero-filled speed series for a verified-up
 * engine (derive.ts speedHist), trailing 30 s means (trailingMean), the
 * viewport clock of ticker.ts (VIEW_DELAY 1.2 s, SNAP_AHEAD 5 s), heat /
 * temperature ramp lines (heat.ts) drawn from the precomputed Theme LUTs,
 * per-core grid after CpuCores.tsx (10 s window, avgTail border glow).
 * Ring buffers and Paths are preallocated once; a Path is rebuilt only
 * when its data changes (dirty flag, at most once per redraw); the
 * viewport slide is a per-redraw canvas translate.
 *
 * The GPU cards show only the GPUs the engine uses (topology.engineDevs,
 * matched by host idx), falling back to the whole host when the set is
 * unknown — the rig-web engineDeviceIndices rule (kiosk REQUIREMENTS 2.1
 * keeps this filter; the web shows every host card).
 */
public class MonitorView extends View implements Chrome,
        GpuHost, SpeedHost {

    /** Navigation contract with the kiosk shell (KioskActivity). */
    public interface NavListener {
        void onOpenStrata();

        void onOpenModels();

        void onOpenSettings();
    }

    /** User-activity hook (wake hook for ScreenPolicy, kiosk shell):
     *  fired on every touch-down and key-down on the dashboard, so the
     *  screen policy can wake the screen while the rig is silent. */
    public interface WakeListener {
        void onUserActivity();
    }

    /** Quick-panel contract (double-tap overlay, user feature
     *  2026-12-21): the kiosk shell applies the brightness (window +
     *  Prefs) and swaps the persisted theme exactly like the Settings
     *  screen does, so every screen picks a change up on its next
     *  resume. */
    public interface QuickListener {
        void onBrightness(float frac);

        void onToggleTheme();
    }

    // ------------------------------------------------------------- history

    // The window can be 900 s and the server ticks at 0.5 s; 4 points per
    // window-second leaves headroom for the seed burst and a faster tick
    // (3700 pts ≈ 1850 s at the 0.5 s tick, well past the widest window).
    private static final int HIST_CAP = Smooth.CAP;
    private static final double VIEW_DELAY_SEC = 1.2;   // ticker.ts VIEW_DELAY
    private static final double SNAP_AHEAD_SEC = 5.0;   // ticker.ts SNAP_AHEAD
    private static final double LEAD_SEC = 6.0;         // Dashboard.tsx LEAD_SEC
    private static final int MAX_GPU_SERIES = 8;
    private static final double TEMP_YMIN = 20.0;       // Chart yLowerAt=20
    private static final double TEMP_YMAX_AT_LEAST = 75.0; // Chart yMaxAtLeast=75
    // height cap from the web chart (Chart.tsx): a chart is never taller
    // than 9/16 of its width (16:9)
    private static final float CHART_AR_MAX = 9f / 16f;
    private static final int FILL_ALPHA = 0x21;         // styles.css softs: 0.13
    // temperature strip on the CPU row: the ramp is calibrated 40..80 °C
    // (heat.ts tempColor); above 80 the bar scale grows with the reading.
    private static final double TEMP_BAR_LO = 40.0;
    private static final double TEMP_BAR_HI = 80.0;
    private static final long SETTINGS_HOLD_MS = 700L;  // three-finger hold
    /** Auto-hide delay of the swipe-revealed nav panel (user decision
     *  2026-12-20: the panel hides when no button was pressed). */
    private static final long NAV_HIDE_MS = 5000L;
    /** Double-tap window of the quick panel (user feature 2026-12-21):
     *  the second stationary tap must land within this many ms of the
     *  first (inclusive; ViewConfiguration-style timeout). */
    private static final long DOUBLE_TAP_TIMEOUT_MS = 300L;
    /** Auto-hide delay of the quick panel, restarted by every slider
     *  move and theme tap so a slow drag is never cut mid-way. */
    private static final long QUICK_HIDE_MS = 5000L;
    private static final long STALE_AFTER_SEC = 10L;
    /** Engine status pill states. */
    private static final int ST_CONNECTING = 0;
    private static final int ST_RUNNING = 1;
    private static final int ST_LOADING = 2;
    private static final int ST_STOPPED = 3;
    private static final int ST_NO_RESPONSE = 4;
    /** The ellipsis glyph of the title/badge budget pattern (GpuPanel's
     *  head uses the same one). */
    private static final String strEllipsis = "…";

    /** Speed-badge tones (Dashboard.tsx speedBadge). */
    private static final int TONE_OK = 0;
    private static final int TONE_WARN = 1;
    private static final int TONE_ERR = 2;
    private static final int TONE_INFO = 3;
    private static final int TONE_DIM = 4;

    /** Window chips (Dashboard.tsx WINDOWS). */
    private static final double[] WINDOW_SEC = {60.0, 300.0, 900.0};

    // ---------------------------------------------------------------- state

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile Snapshot snapshot;
    private volatile int connectionErrors;
    private Theme theme;
    private NavListener navListener;
    private WakeListener wakeListener;
    private QuickListener quickListener;
    /** Live theme mode (Prefs-backed); the quick panel's toggle icon
     *  shows the theme a tap switches TO (user feature 2026-12-21). */
    private String themeMode;
    /** tablet charge for the CPU strip (sticky ACTION_BATTERY_CHANGED). */
    private final BatteryMonitor battery = new BatteryMonitor();
    /** Engine-idle dim (user feature 2026-12-21): the view feeds the
     *  policy (ticker, touch, snapshots) and the policy owns the window
     *  fade. Kiosk-only, toggle in Settings; no-ops without an activity
     *  context. See sys/IdleDimPolicy. */
    private final IdleDimPolicy idleDim = new IdleDimPolicy(getContext());

    // ---------------------------------------------------------------- paints

    private final Paint pCard = new Paint(Paint.ANTI_ALIAS_FLAG);      // card fill
    private final Paint pBorder = new Paint(Paint.ANTI_ALIAS_FLAG);    // card border (stroke)
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);      // all text
    private final Paint pTrack = new Paint(Paint.ANTI_ALIAS_FLAG);     // bar track
    private final Paint pGpuTrack = new Paint(Paint.ANTI_ALIAS_FLAG);  // GPU side-bar track (--bg-soft groove)
    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);      // bars / logo / chips
    private final Paint pDot = new Paint(Paint.ANTI_ALIAS_FLAG);       // state-chip dot
    private final Paint pGrid = new Paint(Paint.ANTI_ALIAS_FLAG);      // chart grid (stroke)
    private final Paint pChartLine = new Paint(Paint.ANTI_ALIAS_FLAG); // chart lines (stroke)
    private final Paint pChartFill = new Paint(Paint.ANTI_ALIAS_FLAG); // chart area fills
    private final Paint pSoftFill = new Paint(Paint.ANTI_ALIAS_FLAG);   // ledger band fill

    private final DashPathEffect pDash53 = new DashPathEffect(new float[]{5f, 3f}, 0f);
    private final DashPathEffect pDash43 = new DashPathEffect(new float[]{4f, 3f}, 0f);
    /** Smooth sub-pixel slide of the series layers: the hardware canvas
     *  linearly filters the blit, so the 10 Hz viewport crawl stays smooth
     *  instead of stepping whole pixels. The chrome layers blit unfiltered
     *  at their exact float origin (bake and blit share it, round trip is
     *  pixel exact). */
    private final Paint pBlitFilter = new Paint(Paint.FILTER_BITMAP_FLAG);

    // ---------------------------------------------------- offscreen layers

    // Perf (user 2026-12-20, the deferred layer-cache): the chart chrome
    // (y axis grid + tick labels + frame), the legends and the series
    // paths are rasterized into offscreen ARGB bitmaps (ChartLayer) and
    // blitted; a bake runs only when geometry, theme or the data shape
    // changed, so the 10 Hz frame carries drawBitmap blits instead of
    // text/path rasterization. The series bitmap is baked SLIDE_RIGHT_PX
    // wider than the plot rect so the per-frame viewport slide (a sub-px
    // crawl between bakes) never runs out of pixels at the right edge;
    // the extra strip stays invisible under the per-frame plot clip — the
    // same clip the untranslated paths run under today. Row 3 (RAM /
    // Процессы / Диск) is hidden by user decision (SHOW_ROW3) and stays
    // uncached.
    private static final int SLIDE_LEFT_PX = 2;
    private static final int SLIDE_RIGHT_PX = 32;
    /** Geometry / theme / chart-shape changed: every layer rebakes. */
    private boolean chartLayersDirty = true;
    /** viewLeft at the last data bake; the per-frame slide is measured
     *  from it (d = (viewLeft - seriesBakedLeft) * pxPerSec). */
    private double seriesBakedLeft;
    // speed charts (2 columns, or 3 with the pcie io column)
    private final ChartLayer[] spdChrome = new ChartLayer[3];
    private final ChartLayer[] spdLegend = new ChartLayer[3];
    private final ChartLayer[] spdSeries = new ChartLayer[3];
    // GPU cards: per visible slot k three plots (util / temp / pcie io)
    private final ChartLayer[] gpuChrome = new ChartLayer[MAX_GPU_SERIES * 3];
    private final ChartLayer[] gpuLegend = new ChartLayer[MAX_GPU_SERIES * 3];
    private final ChartLayer[] gpuSeries = new ChartLayer[MAX_GPU_SERIES * 3];

    // theme-derived colors (rebuilt on theme switch only)
    private int cFillGreen;
    private int cFillBlue;
    private int cFillCyan;
    private int cFillPink;
    /** per-bucket area fill under the heat / temperature ramp lines
     *  (layers.ts: the ramp fills run at the theme alpha, .22 dark / .10
     *  light — Theme.heatFillAlpha); two LUTs so the wash follows the
     *  line colour on both ramp charts */
    private final int[] cHeatFill = new int[Theme.LUT_STEPS];
    private final int[] cTempFill = new int[Theme.LUT_STEPS];
    private int cBannerErrBg;
    private int cBannerWarnBg;
    // badge tones (styles.css .badge-*): bg / fg / border
    private int bOkBg;
    private int bOkFg;
    private int bOkBd;
    private int bWarnBg;
    private int bWarnFg;
    private int bWarnBd;
    private int bErrBg;
    private int bErrFg;
    private int bErrBd;
    private int bInfoBg;
    private int bInfoFg;
    private int bInfoBd;
    private int bDimBg;
    private int bDimFg;
    private int bDimBd;

    // ------------------------------------------------------- cached strings

    private String strRunning;
    private String strLoading;
    private String strStopped;
    private String strNoResponse;
    private String strConnecting;
    private String strBannerNoConn;
    private String strBannerStale;
    private String lblCpu;
    private String lblStrataSpeed;
    private String lblGpu;
    private String lblRamNet;
    private String lblProcs;
    private String lblDisk;
    private String strComfyLabel;
    private String strComfyError;
    private String msgWaiting;
    private String msgNoGpus;
    private String msgNoProcs;
    private String strNavStrata;
    private String strNavModels;
    private String strNavSettings;

    // CPU card
    private String lblCtx;
    private String tokOutput;
    private String tokInput;
    private String tokCache;
    private String tokRequests;

    // speed card badges (rebuilt per snapshot, not per frame)
    private String bdUnknown;
    private String bdStopped;
    private String bdNoMonitor;
    private String bdIdle;
    private String bdAnswerTpl;        // «Answer: %s tok/s»
    private String bdPrefillTpl;       // «Prefill: %s tok/s»
    private String bdInflightTpl;      // «%s in flight»

    // task chips (the engine's own words, English)
    private String chipIdle;
    private String chipQueued;
    private String chipReading;
    private String chipThinking;
    private String chipGenerating;
    private String chipError;
    private String chipLive;

    // chart legend labels
    private String lgAnswer;
    private String lgMeanToks;
    private String lgPrefill;
    private String lgPcie;
    private String lgMeanMib;
    private String lgLoad;
    private String lgTemp;
    private String lgMemUsed;
    private String lgMemAvail;
    private String lgHuge;
    private String lgNetRx;
    private String lgNetTx;
    private String lgDiskRead;
    private String lgDiskWrite;
    private String lgDiskIo;

    // processes table
    private String colPid;
    private String colProc;
    private String colCpu;
    private String colRam;
    private String colRss;
    private String procsBadgeTpl;      // «показано %1$d из %2$d (всего %3$d)»
    private String swapBadgeTpl;       // allocation in drawRamCard)
    private String totalBadgeTpl;

    private String unitGib;
    private String unitW;

    // data-derived strings: rebuilt ONLY when the underlying value changes
    private String statusLabel = "";
    private int statusState = ST_CONNECTING;
    private int statusColor;
    private String pillTextCache = "";
    private long lastAgoSec = -1L;
    private final StringBuilder sb1 = new StringBuilder(96);
    private final StringBuilder sb2 = new StringBuilder(96);
    private final StringBuilder sb3 = new StringBuilder(96);
    // ЦП strip panel (wave A step 3): owns the strip geometry and the
    // measured widths; Paint fields and sb pools stay the facade's
    private final CpuPanel cpuPanel = new CpuPanel(pText, pBorder, pFill,
            pTrack, pCard, sb1, sb2, sb3);

    // -------------------------------------------------- cached layout (u-scale)

    private float u = 1f;
    private float fTiny;
    private float fLabel;
    private float fValue;
    private float fBadge;
    private float fLegend;
    private float pad;
    private float gap;
    private float cardR;
    private float borderW;
    private float innerPad;
    private float barH;

    // swipe-revealed nav panel (Models / Strata / Settings, auto-hide).
    // Button order: 0 Models, 1 Strata, 2 Settings.
    private boolean navPanelVisible;
    private boolean portrait;
    private float navPanelX;
    private float navPanelY;
    private float navPanelW;
    private float navPanelH;
    private final float[] navBtnX = new float[3];
    private final float[] navBtnW = new float[3];
    private float navBtnPadX;
    private float downX;
    private float downY;
    private boolean swipeTracking;

    // quick panel (double-tap, user feature 2026-12-21): brightness
    // slider + theme toggle in one card, the nav panel's bottom slot —
    // the two panels never share the screen. Same contract as the nav
    // panel: dashboard gestures idle while it is up, auto-hide when
    // idle. Geometry is computed in computeLayout like the nav panel's.
    private boolean quickPanelVisible;
    private boolean quickSliderDrag;
    /** A multi-finger press never counts towards a double tap (the
     *  three-finger settings hold owns those gestures). */
    private boolean multiTouchGesture;
    private final DoubleTapDetector doubleTap;
    private float quickPanelX;
    private float quickPanelY;
    private float quickPanelW;
    private float quickPanelH;
    private float quickSliderX;
    private float quickSliderW;
    private float quickSliderCy;
    private float quickTrackH;
    private float quickThumbR;
    private float quickBtnX;
    private float quickBtnY;
    private float quickBtnSize;
    private float quickGlyphCx;
    private float quickGlyphCy;
    private float quickGlyphSize;
    /** Live slider value in percent (Prefs-synced on show, updated by
     *  the drag); the draw path only ever reads this field. */
    private int quickBrightPct = -1;

    // ---- clamp scroll (acceptance P2-1): on small viewports the card stack
    // is content taller than the viewport, so a vertical drag scrolls it while
    // the horizontal swipe still reveals the nav panel (dominant-axis
    // arbitration in onTouchEvent). scrollY lives in content coordinates;
    // onDraw translates the stack by -scrollY and draws the overlays (waiting
    // plate, nav panel, scroll indicator) pinned to the viewport. scrollMax is
    // recomputed from the content bottom in updateScrollState, never cached
    // stale across a layout change.
    private float scrollY;
    private float contentH;
    private float scrollMax;
    private boolean scrollTracking;
    private float lastTouchY;
    /** The GPU row took its natural (stack) height because the proportional
     *  share cannot fit the readable chart stacks (set in computeGpuGrid). */
    private int cScrollbar;

    // banner strip: space reserved only while a banner is active (the
    // layout re-computes on the transition, so the CPU bar sits at the
    // very top in the common case — user decision 2026-12-20)
    private boolean bannerActive;
    private float bannerX;
    private float bannerY;
    private float bannerW;
    private float bannerH;

    // main area rows
    private float mainW;
    private float row1Y;
    private float row1H;
    private float row2Y;
    private float row2H;
    private float row3Y;
    private float row3H;

    // row 1: Strata · скорость card
    private float spdX;
    private float spdY;
    private float spdW;
    private float spdH;
    // per-chart split (recomputed when the PCIe availability changes)
    // speed-card chart typography (computeSpeedCharts): the 16:9 cap frees
    // height; part of it bumps the axis/legend fonts for readability

    // row 2: GPU cards (per visible slot k; shared interior metrics)

    // row 3: three cards
    // RAM card: two stacked charts
    // Процессы card
    // Диск card

    // web-style chart y axis: nice ticks in a slim left gutter (drawYAxis)
    private final double[] yAxisVals = new double[8];
    private int yAxisCnt;
    private float axisGutterW;
    // breathing room between a legend row and the plot top: the topmost
    // tick label is centered on its gridline and pokes above the plot rect
    private float chartLegPad;

    // footer
    private float footerY;
    private float footerMidY;
    private float footerTextY;
    private float footerBarW;
    private float chartStrokeW;

    // ------------------------------------------------------------- history

    // rLoad1 only: the frontier-ts anchor. The avg/load5/load15 rings were
    // dead (the load chart was removed by the 2026-12-20 decision) — audit B.2
    private final Ring rLoad1 = new Ring(HIST_CAP);
    private final Ring rCpuTemp = new Ring(HIST_CAP);
    private final Ring rMemUsed = new Ring(HIST_CAP);
    private final Ring rMemAvail = new Ring(HIST_CAP);
    private final Ring rHuge = new Ring(HIST_CAP);
    private final Ring rNetRx = new Ring(HIST_CAP);
    private final Ring rNetTx = new Ring(HIST_CAP);
    private final Ring rDiskRead = new Ring(HIST_CAP);
    private final Ring rDiskWrite = new Ring(HIST_CAP);
    private final Ring rDiskIo = new Ring(HIST_CAP);
    // speed series: the PLOTTED (zero-filled) values plus their means
    private final Ring rAnsPlot = new Ring(HIST_CAP);
    private final Ring rAnsMean = new Ring(HIST_CAP);
    private final Ring rPrePlot = new Ring(HIST_CAP);
    private final Ring rPcie = new Ring(HIST_CAP);
    private final Ring rPcieMean = new Ring(HIST_CAP);
    private final Ring[] rGpuUtil = new Ring[MAX_GPU_SERIES];
    private final Ring[] rGpuTemp = new Ring[MAX_GPU_SERIES];
    private final Ring[] rGpuPcie = new Ring[MAX_GPU_SERIES];
    private int errors120;               // recent errors in the last 120 s
                                         // (Error lamp; per snapshot)

    // Web smoothing pipeline scratch (layers.ts collect: causal moving
    // average + per-segment decimation) moved to ui/dash/Smooth (wave A
    // step 2): the arrays are the owner state of that class.
    private final Smooth smoothing = new Smooth();

    private final Path pAnsLine = new Path();
    private final Path pAnsFill = new Path();
    private final Path pAnsMeanLine = new Path();
    private final Path pPreLine = new Path();
    private final Path pPreFill = new Path();
    private final Path pPcieLine = new Path();
    private final Path pPcieFill = new Path();
    private final Path pPcieMeanLine = new Path();
    private final Path pMemUsedLine = new Path();
    private final Path pMemUsedFill = new Path();
    private final Path pMemAvailLine = new Path();
    private final Path pMemAvailFill = new Path();
    private final Path pHugeLine = new Path();
    private final Path pNetRxLine = new Path();
    private final Path pNetRxFill = new Path();
    private final Path pNetTxLine = new Path();
    private final Path pNetTxFill = new Path();
    private final Path pDiskReadLine = new Path();
    private final Path pDiskReadFill = new Path();
    private final Path pDiskWriteLine = new Path();
    private final Path pDiskWriteFill = new Path();
    private final Path pDiskIoLine = new Path();
    private final Path pScratch = new Path();
    private final RampLine[] pGpuUtilRamp = new RampLine[MAX_GPU_SERIES];
    private final RampLine[] pGpuTempRamp = new RampLine[MAX_GPU_SERIES];
    private final Path[] pGpuPcieLine = new Path[MAX_GPU_SERIES];
    private final Path[] pGpuPcieFill = new Path[MAX_GPU_SERIES];
    // row 3 panel (wave A step 4): owns the hidden row's geometry and
    // draw code; the badge pill arrives through Chrome (this)
    private final Row3Panel.Strings row3Strings = new Row3Panel.Strings();
    private final Row3Panel.Frame row3Frame = new Row3Panel.Frame();
    private final Row3Panel row3Panel = new Row3Panel(new Row3Panel.Inputs(
            this, pText, pBorder, pFill, pCard, pTrack, pGrid, pChartLine,
            pChartFill, sb1, sb2, rMemUsed, rMemAvail, rHuge, rNetRx,
            rNetTx, rDiskRead, rDiskWrite, rDiskIo, pMemUsedFill,
            pMemUsedLine, pMemAvailFill, pMemAvailLine, pHugeLine,
            pNetRxFill, pNetRxLine, pNetTxFill, pNetTxLine,
            pDiskReadFill, pDiskReadLine, pDiskWriteFill,
            pDiskWriteLine, pDiskIoLine, pDash53, pDash43,
            row3Strings));
    // shared panel state (wave A step 5): ceilings, speed
    // badge and window selection; the facade writes, panels read
    private final DashState dash = new DashState();
    // GPU panel (wave A step 5): the row-2 selection, grid geometry and
    // draw code; the layer bakes and chrome stay with the facade
    private final GpuPanel.Strings gpuStrings = new GpuPanel.Strings();
    private final GpuPanel gpuPanel = new GpuPanel(new GpuPanel.Inputs(
            this, this, pText, pBorder, pFill, pCard, pGpuTrack, sb1, sb2,
            rGpuUtil, rGpuTemp, rGpuPcie, pGpuUtilRamp, pGpuTempRamp,
            pGpuPcieLine, pGpuPcieFill, gpuChrome, gpuLegend, gpuSeries,
            cHeatFill, cTempFill, dash, gpuStrings));
    // speed panel (wave A step 6): the speed card interior; the layer
    // bakes and chrome stay with the facade (shared with the GPU row)
    private final SpeedPanel.Strings speedStrings = new SpeedPanel.Strings();
    private final SpeedPanel speedPanel = new SpeedPanel(new SpeedPanel.Inputs(
            this, pText, pBorder, pFill, pCard, pTrack, pSoftFill, pDot,
            sb1, rAnsPlot, rAnsMean, rPrePlot, rPcie, rPcieMean, pAnsLine,
            pAnsFill, pAnsMeanLine, pPreLine, pPreFill, pPcieLine, pPcieFill,
            pPcieMeanLine, spdChrome, spdLegend, spdSeries, dash, gpuPanel,
            speedStrings));

    private double histAnchor;        // epoch seconds the Paths are anchored to
    private double lastPointTs;       // newest buffered point (dedupe + frontier)

    // viewport clock (ticker.ts stepEdge): the right edge crawls toward
    // target = wall now - poll-aware delay (see stepViewEdge); 0 = not
    // synced yet.
    private double viewEdge;
    private long viewEdgeAtMs;
    /** Perf (user 2026-12-20): frame bookkeeping so the 5 Hz ticker can
     *  skip frames when nothing moved/changed (see chartTick). */
    private double lastDrawnEdge;
    private long drawnSec = -1;
    private double viewRight;
    private double viewLeft;

    // y ranges (web plot.ts buildScales semantics, recomputed on data
    // change only — no per-frame work, no hysteresis): speed charts pin the
    // bottom at 0 and let the top follow the window max + 10 % headroom;
    // temperature charts clamp the bottom at TEMP_YMIN and the top at
    // TEMP_YMAX_AT_LEAST, growing past the clamps with the data.

    private boolean histDirty = true;

    // thinking-lamp hold (TaskChips useThinkHold: 2 s after the last sample)
    private long thinkHoldUntilMs;
    private int thinkHoldSlot = -1;

    // --------------------------------------------------------- tap gesture

    private boolean settingsPressing;
    /** Fingers currently down (the three-finger hold disarm is driven by
     *  this counter, not by getPointerCount() — its semantics for the
     *  lifting pointer are unreliable across Android versions). */
    private int settingsFingers;
    private final Runnable settingsHold = new Runnable() {
        @Override
        public void run() {
            if (settingsPressing && navListener != null) {
                navListener.onOpenSettings();
            }
        }
    };

    // -------------------------------------------------------------- tickers

    /** Chart glide ticker. Economy mode (user decision 2026-12-20,
     *  refinement: «у графиков пропала плавность; применять экономный
     *  режим только при батарее ниже 30 % И разряде»): 5 Hz + frame-skip
     *  (edge >= 1 px, fresh data, or a second tick — the LOADING pill /
     *  staleness banner / mA text are second-granular) ONLY while
     *  discharging below LOW_BATTERY_PCT; every other state (mains,
     *  discharge >= 30 %) gets the original 10 Hz full redraw. The state
     *  is re-read on every tick — the pack current AND the charge level
     *  come from the sysfs re-read in BatteryMonitor.refresh() (user bug
     *  2026-12-21: the broadcasts fire only on level/plug changes, so a
     *  broadcast-only reading froze the mA text at the last broadcast
     *  value and the level at the last broadcast percent), while the
     *  sticky ACTION_BATTERY_CHANGED broadcast keeps owning only the
     *  status/plug direction hint (hintDir) for the zero-reading case.
     *  So plugging in or a level rise restores full smoothness within
     *  one tick — no listener; the only per-tick cost is the small
     *  sysfs reads inside refresh(), kept out of onDraw. Stops while the
     *  window is not visible; it is the only ticker and also drives those
     *  timers; the engine-idle dim policy rides the same tick
     *  (IdleDimPolicy#tick). */
    private static final long GLIDE_FULL_MS = 100L;
    private static final long GLIDE_ECO_MS = 200L;
    /** Economy glide flag; true only in eco mode (see BatteryMonitor#lowPower). */
    private boolean lowPowerMode;
    private final Runnable chartTick = new Runnable() {
        @Override
        public void run() {
            // Battery state re-read from sysfs every tick (user bug
            // 2026-12-21: ACTION_BATTERY_CHANGED fires only on level/plug
            // changes on this board, so the broadcast-only reading froze
            // the mA text AND the level at the last broadcast values).
            // Two small file reads per tick; the allocation stays out of
            // onDraw, and the mA/level texts are really second-granular
            // as claimed above.
            battery.refresh();
            // Engine-idle dim: evaluates the 60 s idle streak and runs
            // the 2 s fade / instant wake on the same tick (main thread,
            // no locking; kiosk-only, no-op otherwise).
            idleDim.tick();
            // wall clock through DebugClock: the pixel-diff fixtures freeze
            // it (refactor plan §4.4.2); the default path is the platform
            // clock, one field read per tick
            stepViewEdge(DebugClock.nowMs());
            lowPowerMode = battery.lowPower();
            // one battery source for both the glide mode and the poll floor
            RigClient.setEcoPollFloor(lowPowerMode);
            if (!lowPowerMode) {
                invalidate();                  // full smoothness, 10 Hz
            } else {
                boolean need = histDirty;
                if (!need && speedPanel.pxPerSecSpd() > 0f) {
                    need = Math.abs(viewEdge - lastDrawnEdge)
                            * speedPanel.pxPerSecSpd() >= 1f;
                }
                if (!need) {
                    need = DebugClock.nowMs() / 1000L != drawnSec;
                }
                if (need) {
                    invalidate();
                }
            }
            if (getWindowVisibility() == VISIBLE) {
                ui.postDelayed(this,
                        lowPowerMode ? GLIDE_ECO_MS : GLIDE_FULL_MS);
            } else {
                chartRunning = false;
            }
        }
    };

    private boolean chartRunning;

    /** Advances the viewport edge toward the crawl target (ticker.ts
     *  stepEdge); extracted from onDraw so the ticker can step the edge
     *  WITHOUT drawing (the frame-skip decision needs the new position).
     *  Capped 0.5 s per call; a gap > SNAP_AHEAD snaps, a backwards
     *  frontier re-anchors, a stalled feed parks at the target. */
    private void stepViewEdge(long nowMs) {
        // Wall-clock target (web ticker.ts semantics, user A4 lag fix):
        // the edge crawls toward now - delay and does NOT wait for the
        // next snapshot, so between arrivals it keeps advancing and the
        // curve stops at the newest point with a gap to the edge instead
        // of the whole window freezing for a poll interval. The delay
        // tracks the poll interval (poll + 0.3 s, clamped to
        // [VIEW_DELAY_SEC, 1.5] s) so the live legend numbers land at the
        // right edge instead of running ahead of it (user A4 sync).
        // Prefs.pollMs is an in-memory read — no I/O, no allocation.
        double pollSec = Prefs.pollMs(getContext()) / 1000.0;
        double delay = Math.min(Math.max(pollSec + 0.3, VIEW_DELAY_SEC), 1.5);
        double target = nowMs / 1000.0 - delay;
        if (lastPointTs > 0) {
            if (viewEdge == 0 || target < viewEdge - SNAP_AHEAD_SEC
                    || target - viewEdge > SNAP_AHEAD_SEC) {
                viewEdge = target;             // first sync / re-anchor / snap
                viewEdgeAtMs = nowMs;
            } else {
                if (viewEdgeAtMs == 0) {
                    viewEdgeAtMs = nowMs;
                }
                long stepMs = nowMs - viewEdgeAtMs;
                if (stepMs < 0) {
                    stepMs = 0;   // clock step backwards: hold the edge
                }
                double dt = Math.min(stepMs / 1000.0, 0.5);
                viewEdgeAtMs = nowMs;
                if (viewEdge < target) {
                    viewEdge = Math.min(viewEdge + dt, target);
                }
            }
        }
    }

    // ------------------------------------------------------------ lifecycle

    public MonitorView(Context context) {
        super(context);
        // Pixel-diff fixture hook (refactor plan §4.4.2): pins the
        // DebugClock overrides from files/debug-clock.txt when the file
        // exists; a no-op stat in production, so the clocks below keep
        // reading the platform time 1:1.
        DebugClockHook.applyIfPresent(context);
        smoothing.windowSec = dash.windowSec;
        // bundled Noto Sans (== web system-ui stack on the reference box),
        // loaded once here — never in onDraw
        ScreenFonts.ensure(context);
        pText.setTypeface(ScreenFonts.regular());
        pBorder.setStyle(Paint.Style.STROKE);
        pBorder.setStrokeWidth(1f);
        pGrid.setStyle(Paint.Style.STROKE);
        pGrid.setStrokeWidth(1f);
        pChartLine.setStyle(Paint.Style.STROKE);
        pChartLine.setStrokeWidth(1.5f);
        pText.setTextAlign(Paint.Align.LEFT);

        // Double-tap detection (quick panel, user feature 2026-12-21):
        // the device-calibrated touch slop is the tap tolerance; the
        // second tap of the pair may land twice as far from the first.
        ViewConfiguration vc = ViewConfiguration.get(context);
        doubleTap = new DoubleTapDetector(DOUBLE_TAP_TIMEOUT_MS,
                vc.getScaledTouchSlop(), vc.getScaledTouchSlop() * 2f);

        readStrings();

        for (int i = 0; i < MAX_GPU_SERIES; i++) {
            rGpuUtil[i] = new Ring(HIST_CAP);
            rGpuTemp[i] = new Ring(HIST_CAP);
            rGpuPcie[i] = new Ring(HIST_CAP);
            pGpuUtilRamp[i] = new RampLine();
            pGpuTempRamp[i] = new RampLine();
            pGpuPcieLine[i] = new Path();
            pGpuPcieFill[i] = new Path();
        }

        themeMode = Prefs.theme(context);
        theme = Theme.get(themeMode);
        // chart window lives in Settings now (toolbar removed 2026-12-20)
        setWindowIndex(Prefs.chartWindow(context));
        applyTheme();
    }

    /**
     * Re-reads every localized string into the cached fields and pushes
     * them into the dash panel holders (E-2). Called from the
     * constructor and from {@link #reloadStrings()}; getString never
     * runs in the draw path.
     */
    private void readStrings() {
        Context context = getContext();
        strRunning = context.getString(R.string.status_running);
        strLoading = context.getString(R.string.status_loading);
        strStopped = context.getString(R.string.status_stopped);
        strNoResponse = context.getString(R.string.status_no_response);
        strConnecting = context.getString(R.string.status_connecting);
        strBannerNoConn = context.getString(R.string.banner_no_connection);
        strBannerStale = context.getString(R.string.banner_stale);
        lblCpu = context.getString(R.string.dash_cpu);
        lblStrataSpeed = context.getString(R.string.dash_strata_speed);
        lblGpu = context.getString(R.string.lbl_gpu);
        lblRamNet = context.getString(R.string.dash_ram_net);
        lblProcs = context.getString(R.string.dash_procs);
        lblDisk = context.getString(R.string.dash_disk);

        strComfyLabel = context.getString(R.string.comfy_label);
        strComfyError = context.getString(R.string.comfy_error);
        msgWaiting = context.getString(R.string.msg_waiting);
        msgNoGpus = context.getString(R.string.msg_no_gpus);
        msgNoProcs = context.getString(R.string.msg_no_procs);
        strNavStrata = context.getString(R.string.nav_strata);
        strNavModels = context.getString(R.string.nav_models);
        strNavSettings = context.getString(R.string.nav_settings);

        lblCtx = context.getString(R.string.dash_ctx);
        tokOutput = context.getString(R.string.dash_tok_output);
        tokInput = context.getString(R.string.dash_tok_input);
        tokCache = context.getString(R.string.dash_tok_cache);
        tokRequests = context.getString(R.string.dash_tok_requests);
        swapBadgeTpl = context.getString(R.string.dash_swap_badge);
        totalBadgeTpl = context.getString(R.string.dash_total_badge);

        bdUnknown = context.getString(R.string.dash_bd_unknown);
        bdStopped = context.getString(R.string.dash_bd_stopped);
        bdNoMonitor = context.getString(R.string.dash_bd_monitor);
        bdIdle = context.getString(R.string.dash_bd_idle);
        bdAnswerTpl = context.getString(R.string.dash_bd_answer);
        bdPrefillTpl = context.getString(R.string.dash_bd_prefill);
        bdInflightTpl = context.getString(R.string.dash_bd_inflight);

        chipIdle = context.getString(R.string.dash_chip_idle);
        chipQueued = context.getString(R.string.dash_chip_queued);
        chipReading = context.getString(R.string.dash_chip_reading);
        chipThinking = context.getString(R.string.dash_chip_thinking);
        chipGenerating = context.getString(R.string.dash_chip_generating);
        chipError = context.getString(R.string.dash_chip_error);
        chipLive = context.getString(R.string.dash_chip_live);

        lgAnswer = context.getString(R.string.dash_lg_answer);
        lgMeanToks = context.getString(R.string.dash_lg_mean_toks);
        lgPrefill = context.getString(R.string.dash_lg_prefill);
        lgPcie = context.getString(R.string.dash_lg_pcie);
        lgMeanMib = context.getString(R.string.dash_lg_mean_mib);
        lgLoad = context.getString(R.string.dash_lg_load);
        lgTemp = context.getString(R.string.dash_lg_temp);
        lgMemUsed = context.getString(R.string.dash_lg_mem_used);
        lgMemAvail = context.getString(R.string.dash_lg_mem_avail);
        lgHuge = context.getString(R.string.dash_lg_huge);
        lgNetRx = context.getString(R.string.dash_lg_net_rx);
        lgNetTx = context.getString(R.string.dash_lg_net_tx);
        lgDiskRead = context.getString(R.string.dash_lg_disk_read);
        lgDiskWrite = context.getString(R.string.dash_lg_disk_write);
        lgDiskIo = context.getString(R.string.dash_lg_disk_io);

        colPid = context.getString(R.string.dash_col_pid);
        colProc = context.getString(R.string.dash_col_proc);
        colCpu = context.getString(R.string.dash_col_cpu);
        colRam = context.getString(R.string.dash_col_ram);
        colRss = context.getString(R.string.dash_col_rss);
        procsBadgeTpl = context.getString(R.string.dash_procs_badge);

        unitGib = context.getString(R.string.dash_unit_gib);
        // row 3 strings (the panel holds the holder reference)
        row3Strings.lblRamNet = lblRamNet;
        row3Strings.lblProcs = lblProcs;
        row3Strings.lblDisk = lblDisk;
        row3Strings.lgMemUsed = lgMemUsed;
        row3Strings.lgMemAvail = lgMemAvail;
        row3Strings.lgHuge = lgHuge;
        row3Strings.lgNetRx = lgNetRx;
        row3Strings.lgNetTx = lgNetTx;
        row3Strings.lgDiskRead = lgDiskRead;
        row3Strings.lgDiskWrite = lgDiskWrite;
        row3Strings.lgDiskIo = lgDiskIo;
        row3Strings.colPid = colPid;
        row3Strings.colProc = colProc;
        row3Strings.colCpu = colCpu;
        row3Strings.colRam = colRam;
        row3Strings.colRss = colRss;
        row3Strings.msgNoProcs = msgNoProcs;
        row3Strings.unitGib = unitGib;
        // GPU panel strings (the panel holds the holder reference)
        gpuStrings.lblGpu = lblGpu;
        gpuStrings.msgNoGpus = msgNoGpus;
        gpuStrings.lgPcie = lgPcie;
        gpuStrings.lgLoad = lgLoad;
        gpuStrings.lgTemp = lgTemp;
        // speed panel strings (the panel holds the holder reference)
        speedStrings.lblStrataSpeed = lblStrataSpeed;
        speedStrings.lblCtx = lblCtx;
        speedStrings.tokOutput = tokOutput;
        speedStrings.tokInput = tokInput;
        speedStrings.tokCache = tokCache;
        speedStrings.tokRequests = tokRequests;
        speedStrings.chipIdle = chipIdle;
        speedStrings.chipQueued = chipQueued;
        speedStrings.chipReading = chipReading;
        speedStrings.chipThinking = chipThinking;
        speedStrings.chipGenerating = chipGenerating;
        speedStrings.chipError = chipError;
        speedStrings.chipLive = chipLive;
        speedStrings.lgAnswer = lgAnswer;
        speedStrings.lgMeanToks = lgMeanToks;
        speedStrings.lgPrefill = lgPrefill;
        speedStrings.lgMeanMib = lgMeanMib;
        speedStrings.lgPcie = lgPcie;
        unitW = context.getString(R.string.dash_unit_w);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startChartTick();
        battery.register(getContext());
    }

    @Override
    protected void onDetachedFromWindow() {
        ui.removeCallbacks(chartTick);
        ui.removeCallbacks(settingsHold);
        ui.removeCallbacks(navHide);
        ui.removeCallbacks(quickHide);
        chartRunning = false;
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
            startChartTick();
            hideNavPanel();
            hideQuickPanel();
        }
    }

    private void startChartTick() {
        if (!chartRunning) {
            chartRunning = true;
            ui.removeCallbacks(chartTick);
            ui.postDelayed(chartTick, 100L);
        }
    }

    // ---------------------------------------------------------- public API

    /** Replaces the chart buffers with a history seed (oldest first). */
    public void seedHistory(HistoryPoint[] points) {
        if (points == null) {
            points = new HistoryPoint[0];
        }

        rLoad1.clear();

        rCpuTemp.clear();
        rMemUsed.clear();
        rMemAvail.clear();
        rHuge.clear();
        rNetRx.clear();
        rNetTx.clear();
        rDiskRead.clear();
        rDiskWrite.clear();
        rDiskIo.clear();
        rAnsPlot.clear();
        rAnsMean.clear();
        rPrePlot.clear();
        rPcie.clear();
        rPcieMean.clear();
        for (int i = 0; i < MAX_GPU_SERIES; i++) {
            rGpuUtil[i].clear();
            rGpuTemp[i].clear();
            rGpuPcie[i].clear();
        }
        // reset the viewport clock (first sync re-anchors); the 30 s means
        // ride the server ring now (offload wave) — no client sum state
        viewEdge = 0;
        viewEdgeAtMs = 0;
        for (int i = 0; i < points.length; i++) {
            seedPoint(points[i]);
        }
        Ring ref = rLoad1;
        lastPointTs = ref.count > 0 ? lastTs(ref) : 0.0;
        histDirty = true;
        invalidate();
    }

    public void setSnapshot(Snapshot s) {
        snapshot = s;
        // Idle-dim feed: a successful poll refreshes the hold-back
        // anchor (rig stale/stage-2) and the activity source; the
        // ticker evaluates (IdleDimPolicy).
        idleDim.onSnapshot(s);
        if (s != null) {
            errors120 = countErrors120(s);
            refreshStatus(s);
            refreshSpeedBadge(s);
            refreshBadgeCounts(s);
            appendLivePoint(s);
            boolean pcieChanged = gpuPanel.onSnapshot(s);
            if (pcieChanged) {
                speedPanel.computeCharts();
                // the column count / plot rects changed: layers rebake
                invalidateChartLayers(true);
            }
            updateThinkHold(s);
        }
        invalidate();
    }

    /** Consecutive connection errors (banner threshold is 2). */
    public void setConnectionErrors(int n) {
        connectionErrors = n;
        invalidate();
    }

    /** "dark" / "light": swaps the palette; geometry is untouched. */
    public void setThemeMode(String mode) {
        themeMode = mode;
        theme = Theme.get(mode);
        applyTheme();
        invalidate();
    }

    /**
     * Language switch without recreating the view (E-2): re-read every
     * string, rebuild the state-dependent caches (status label, badges)
     * and re-resolve the text-driven geometry (the nav panel buttons are
     * measured by label width). The chart data is untouched — the graphs
     * stay continuous, no scroll reset, no flicker.
     */
    public void reloadStrings() {
        readStrings();
        // The cached badge strings were formatted in the old language:
        // invalidate the change keys so the refresh below (and the next
        // snapshot) rebuilds them in the new one.
        badgeMode = -1;
        badgeProcsShown = -1;
        badgeSwapVal = Double.NaN;
        badgeTotalGib = Double.NaN;
        if (snapshot != null) {
            refreshStatus(snapshot);
            refreshSpeedBadge(snapshot);
            refreshBadgeCounts(snapshot);
        } else {
            statusState = ST_CONNECTING;
            statusLabel = strConnecting;
            statusColor = theme.textDim;
        }
        // the legend chips bake into the chart layers: mark them stale
        invalidateChartLayers(false);
        // the nav buttons follow the new label widths
        if (getWidth() > 0 && getHeight() > 0) {
            computeLayout(getWidth(), getHeight());
        }
        invalidate();
    }

    public void setNavListener(NavListener l) {
        navListener = l;
    }

    public void setWakeListener(WakeListener l) {
        wakeListener = l;
    }

    public void setQuickListener(QuickListener l) {
        quickListener = l;
    }

    // ------------------------------------------------------------ theming

    private void applyTheme() {
        pCard.setColor(theme.panel);
        pBorder.setColor(theme.border);
        pText.setColor(theme.text);
        pTrack.setColor(theme.trackBg);     // bar tracks: one gray, both orientations
        pGpuTrack.setColor(theme.trackBg);  // GPU grooves share it (user 2026-12-21)
        pFill.setColor(theme.accent);
        pGrid.setColor(theme.borderSoft);   // chart gridlines
        cFillGreen = withAlpha(theme.ok, FILL_ALPHA);
        cFillBlue = withAlpha(theme.blue, FILL_ALPHA);
        cFillCyan = withAlpha(theme.cyan, FILL_ALPHA);
        cFillPink = withAlpha(theme.pink, FILL_ALPHA);
        for (int i = 0; i < Theme.LUT_STEPS; i++) {
            cHeatFill[i] = withAlpha(theme.heatLut[i], theme.heatFillAlpha);
            cTempFill[i] = withAlpha(theme.tempLut[i], theme.heatFillAlpha);
        }
        cBannerErrBg = theme.errTint;
        cBannerWarnBg = theme.warnTint;
        cScrollbar = withAlpha(theme.textDim, 0x55);
        bOkBg = withAlpha(theme.ok, 0x21);
        bOkFg = theme.ok;
        bOkBd = withAlpha(theme.ok, 0x40);
        bWarnBg = withAlpha(theme.warn, 0x21);
        bWarnFg = theme.warn;
        bWarnBd = withAlpha(theme.warn, 0x40);
        bErrBg = withAlpha(theme.err, 0x1F);
        bErrFg = theme.err;
        bErrBd = withAlpha(theme.err, 0x40);
        bInfoBg = withAlpha(theme.cyan, 0x1A);
        bInfoFg = theme.cyan;
        bInfoBd = withAlpha(theme.cyan, 0x38);
        bDimBg = theme.card2;
        bDimFg = theme.textDim;
        bDimBd = theme.border;
        if (snapshot != null) {
            refreshStatus(snapshot);
            refreshSpeedBadge(snapshot);
            refreshBadgeCounts(snapshot);
        } else {
            statusState = ST_CONNECTING;
            statusLabel = strConnecting;
            statusColor = theme.textDim;
        }
        // the palette changed: every layer pixel is stale
        invalidateChartLayers(false);
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private void refreshStatus(Snapshot s) {
        Snapshot.Engine e = s.engine;
        if (!e.known) {
            statusState = ST_NO_RESPONSE;
            statusLabel = strNoResponse;
            statusColor = theme.errText;
        } else if (!e.up) {
            statusState = ST_STOPPED;
            statusLabel = strStopped;
            statusColor = theme.textDim;
        } else if (e.loading != null) {
            statusState = ST_LOADING;
            statusLabel = strLoading;
            statusColor = theme.warnText;
        } else {
            statusState = ST_RUNNING;
            statusLabel = strRunning;
            statusColor = theme.accentText;
        }
        pillTextCache = "";
    }

    // ------------------------------------------------------ badge rebuilds
    // Rebuilt on data change (per snapshot), never per frame: getString
    // format calls would allocate.

    // Badge-string caches (audit B.4): String.format runs on the main thread
    // only when the displayed inputs actually changed between snapshots.
    private double badgeAns = Double.NaN;
    private double badgePre = Double.NaN;
    private int badgeInflight = -1;
    private int badgeMode = -1;
    private int badgeProcsShown = -1;
    private int badgeProcsTop = -1;
    private int badgeProcsTotal = -1;
    private boolean badgeSwap = false;
    private double badgeSwapVal = -1.0;
    private double badgeTotalGib = -1.0;
    /** Live CPU load for the strip bar, set once per snapshot (audit B.7). */
    private double cpuAvgLive = Double.NaN;

    private void refreshSpeedBadge(Snapshot s) {
        // Dashboard.tsx speedBadge, derived from the kiosk contract:
        // monitor availability maps to rates == null (the kiosk Snapshot has
        // no separate monitor block); errors120 feeds the TaskChips Error
        // lamp only — it is not part of the badge (web parity).
        Snapshot.Engine e = s.engine;
        Snapshot.Rates r = s.rates;
        if (!e.known) {
            dash.speedBadgeText = bdUnknown;
            dash.speedBadgeTone = TONE_WARN;
            badgeMode = 0;
        } else if (!e.up) {
            dash.speedBadgeText = bdStopped;
            dash.speedBadgeTone = TONE_ERR;
            badgeMode = 1;
        } else if (r == null) {
            dash.speedBadgeText = bdNoMonitor;
            dash.speedBadgeTone = TONE_WARN;
            badgeMode = 2;
        } else {
            boolean opActive = liveActive(s.live);
            boolean idle = e.up && !opActive && s.requests.length == 0
                    && s.queue.queued == 0;
            double ans = r.answerTokS;
            double pre = r.prefillTokS;
            if (idle) {
                dash.speedBadgeText = bdIdle;
                dash.speedBadgeTone = TONE_DIM;
                badgeMode = 3;
            } else if (!Double.isNaN(ans)) {
                if (badgeMode != 4 || ans != badgeAns) {
                    sb1.setLength(0);
                    Draw.fmtFixed(sb1, ans, 1);
                    dash.speedBadgeText = String.format(bdAnswerTpl, sb1);
                    badgeAns = ans;
                }
                dash.speedBadgeTone = TONE_OK;
                badgeMode = 4;
            } else if (!Double.isNaN(pre)) {
                if (badgeMode != 5 || pre != badgePre) {
                    sb1.setLength(0);
                    Draw.fmtFixed(sb1, pre, 0);
                    dash.speedBadgeText = String.format(bdPrefillTpl, sb1);
                    badgePre = pre;
                }
                dash.speedBadgeTone = TONE_INFO;
                badgeMode = 5;
            } else {
                int inflight = s.queue.active > 0 ? s.queue.active : s.requests.length;
                if (badgeMode != 6 || inflight != badgeInflight) {
                    sb1.setLength(0);
                    sb1.append(inflight);
                    dash.speedBadgeText = String.format(bdInflightTpl, sb1);
                    badgeInflight = inflight;
                }
                dash.speedBadgeTone = TONE_OK;
                badgeMode = 6;
            }
        }
    }

    private void refreshBadgeCounts(Snapshot s) {
        int shown = Math.min(s.procs.top.length,
                row3Panel.procMaxRows());
        if (shown != badgeProcsShown || s.procs.top.length != badgeProcsTop
                || s.procs.total != badgeProcsTotal) {
            badgeProcsShown = shown;
            badgeProcsTop = s.procs.top.length;
            badgeProcsTotal = s.procs.total;
            row3Frame.procsBadge = String.format(procsBadgeTpl, shown, s.procs.top.length,
                    s.procs.total);
        }
        // hot-row flags (strata/comfyui in name or cmd) precomputed here:
        // the check lowercases, and the draw path must not allocate
        int procsN = s.procs.top.length;
        if (row3Frame.procHot.length < procsN) {
            row3Frame.procHot = new boolean[procsN];
        }
        for (int i = 0; i < procsN; i++) {
            row3Frame.procHot[i] = Row3Panel.isHotProc(s.procs.top[i]);
        }
        // RAM badge: swap warning above 0.1 GiB, else the total
        boolean swap = !Double.isNaN(s.mem.swapGib) && s.mem.swapGib > 0.1;
        if (swap != badgeSwap || s.mem.swapGib != badgeSwapVal
                || s.mem.totalGib != badgeTotalGib) {
            badgeSwap = swap;
            badgeSwapVal = s.mem.swapGib;
            badgeTotalGib = s.mem.totalGib;
            sb1.setLength(0);
            Draw.fmtFixed(sb1, swap ? s.mem.swapGib : s.mem.totalGib,
                    swap ? 1 : 0);
            row3Frame.ramBadge = String.format(
                    swap ? swapBadgeTpl : totalBadgeTpl, sb1);
            row3Frame.ramBadgeTone = swap ? TONE_WARN : TONE_DIM;
        }
    }

    // ------------------------------------------------------------- history

    private static boolean liveActive(Snapshot.Live live) {
        String st = live != null ? live.state : null;
        return st != null && !"idle".equals(st) && !"unloaded".equals(st);
    }

    private static double lastTs(Ring ring) {
        int idx = ring.head - 1;
        if (idx < 0) {
            idx += ring.ts.length;
        }
        return ring.ts[idx];
    }

    /** Value of the newest buffered sample (NaN when the ring is empty). */
    private static double lastVal(Ring ring) {
        if (ring.count == 0) {
            return Double.NaN;
        }
        int idx = ring.head - 1;
        if (idx < 0) {
            idx += ring.ts.length;
        }
        return ring.v[idx];
    }

    /**
     * One seeded history point. The speed series follow the web speedHist
     * rule (derive.ts): a point where the engine is verifiably UP with a
     * monitor present zero-fills a missing rate (an idle engine genuinely
     * generates nothing — the line sits at the floor), while an engine that
     * is down or unproven (no monitor) stays a gap. HistoryPoint carries
     * both flags (engineUp/hasMonitor); see appendLivePoint for the live
     * path, which derives them from the snapshot.
     */
    private void seedPoint(HistoryPoint p) {
        rLoad1.add(p.ts, p.cpuLoad1);
        rCpuTemp.add(p.ts, p.cpuTemp);
        rMemUsed.add(p.ts, p.memUsedGiB);
        rMemAvail.add(p.ts, p.memAvailGiB);
        rHuge.add(p.ts, p.memHugepagesMib / 1024.0); // GiB like the live
                                                     // point; NaN = gap
        rNetRx.add(p.ts, p.netRxMiBs);
        rNetTx.add(p.ts, p.netTxMiB);
        rDiskRead.add(p.ts, p.diskReadMibS);
        rDiskWrite.add(p.ts, p.diskWriteMibS);
        rDiskIo.add(p.ts, p.diskIoPct);
        boolean measured = p.engineUp && p.hasMonitor;
        double ans = measured
                ? (Double.isNaN(p.ansTokS) ? 0 : p.ansTokS) : Double.NaN;
        double pre = measured
                ? (Double.isNaN(p.prefillTokS) ? 0 : p.prefillTokS) : Double.NaN;
        rAnsPlot.add(p.ts, ans);
        // 30 s mean comes from the SERVER ring (offload wave): the seed
        // point carries it, gap point -> gap mean (NaN), O(1) per point
        rAnsMean.add(p.ts, p.answerMean30s());
        rPrePlot.add(p.ts, pre);
        // Seed PCIe (A-13): rx+tx summed over the engine device set the
        // point carries (HistoryPoint.engineDevs — the server _compact()
        // applies the engine_devs -> selected_devices -> stages -> devices
        // chain). An empty set falls back to every GPU in the point, the
        // same precedence as web pcieSum(used=null). The set resolves by
        // HOST idx through gpuIdx, like the live paths — gpus[] positions
        // need not match the idx values; NaN entries are gaps and never
        // count as zero traffic.
        double pc = 0;
        boolean pcAny = false;
        int[] devs = p.engineDevs;
        if (devs.length > 0) {
            for (int j = 0; j < devs.length; j++) {
                int dev = devs[j];
                for (int i = 0; i < p.gpuIdx.length; i++) {
                    if (p.gpuIdx[i] == dev && i < p.gpuPcie.length
                            && !Double.isNaN(p.gpuPcie[i])) {
                        pc += p.gpuPcie[i];
                        pcAny = true;
                        break;
                    }
                }
            }
        } else {
            for (int i = 0; i < p.gpuPcie.length; i++) {
                if (!Double.isNaN(p.gpuPcie[i])) {
                    pc += p.gpuPcie[i];
                    pcAny = true;
                }
            }
        }
        double pcie = pcAny ? pc : Double.NaN;
        rPcie.add(p.ts, pcie);
        // 30 s PCIe mean from the SERVER ring (offload wave): rx+tx over
        // the point's engine device set, gap point -> gap mean (NaN)
        rPcieMean.add(p.ts, p.pcieMean30s());
        int ng = Math.min(p.gpuUtil.length, MAX_GPU_SERIES);
        for (int i = 0; i < ng; i++) {
            rGpuUtil[i].add(p.ts, p.gpuUtil[i]);
            rGpuTemp[i].add(p.ts, i < p.gpuTemp.length ? p.gpuTemp[i] : Double.NaN);
            rGpuPcie[i].add(p.ts, i < p.gpuPcie.length ? p.gpuPcie[i] : Double.NaN);
        }
    }

    /**
     * One live point per snapshot, deduped against the seed. The speed
     * series zero-fill when the engine is verifiably UP with a monitor
     * (derive.ts speedHist: an idle stretch draws a flat zero, only an
     * unproven state keeps the gap).
     */
    private void appendLivePoint(Snapshot s) {
        // live CPU load for the strip bar (audit B.7): computed once per
        // snapshot here instead of avgOf(coresPct) on every frame; set
        // before the dedupe return so a repeated-ts snapshot still refreshes
        // the strip from its own core data
        cpuAvgLive = cpuAvgOf(s.cpu.coresPct);
        // dedupe on the exact timestamp: the server ticks at 0.5 s and the
        // poll can run at 500 ms, so a coarse epsilon would drop every
        // other point; non-advancing (equal or older) points are skipped
        if (s.ts <= lastPointTs) {
            return;
        }
        rLoad1.add(s.ts, s.cpu.load1);
        rCpuTemp.add(s.ts, s.cpu.tempC);
        rMemUsed.add(s.ts, s.mem.usedGib);
        rMemAvail.add(s.ts, s.mem.availGib);
        rHuge.add(s.ts, Double.isNaN(s.mem.hugepagesMib)
                ? Double.NaN : s.mem.hugepagesMib / 1024.0);
        rNetRx.add(s.ts, s.net.rxMibS);
        rNetTx.add(s.ts, s.net.txMibS);
        rDiskRead.add(s.ts, s.disk.readMibS);
        rDiskWrite.add(s.ts, s.disk.writeMibS);
        rDiskIo.add(s.ts, s.disk.ioPct);

        Snapshot.Rates r = s.rates;
        boolean measured = s.engine.up && r != null;
        double ans = measured ? (Double.isNaN(r.answerTokS) ? 0 : r.answerTokS)
                : Double.NaN;
        double pre = measured ? (Double.isNaN(r.prefillTokS) ? 0 : r.prefillTokS)
                : Double.NaN;
        rAnsPlot.add(s.ts, ans);
        // 30 s mean from the SERVER ring (offload wave): state rates carry
        // answer_mean_30s; no monitor -> gap, O(1) per point, no client
        // ring arithmetic
        rAnsMean.add(s.ts, r == null ? Double.NaN : r.answerMean30s());
        rPrePlot.add(s.ts, pre);

        // PCIe over the engine's GPUs only (web pcieSum + engineDeviceIndices);
        // no monitor -> the chart stays empty rather than showing traffic of
        // a model that is not loaded.
        double pcie = r == null ? Double.NaN : enginePcieSum(s);
        rPcie.add(s.ts, pcie);
        // 30 s PCIe mean from the SERVER ring (offload wave): state rates
        // carry pcie_mean_30s (rx+tx over the engine device set)
        rPcieMean.add(s.ts, r == null ? Double.NaN : r.pcieMean30s());

        int ng = Math.min(s.gpus.length, MAX_GPU_SERIES);
        for (int i = 0; i < ng; i++) {
            Snapshot.Gpu g = s.gpus[i];
            rGpuUtil[i].add(s.ts, g.utilPct);
            rGpuTemp[i].add(s.ts, g.tempC);
            double rx = g.pcieRxMibS;
            double tx = g.pcieTxMibS;
            // one side missing -> a gap, never a partial sum (the same
            // contract HistoryPoint.gpuPcie and the seed path enforce)
            double pc = Double.isNaN(rx) || Double.isNaN(tx)
                    ? Double.NaN : rx + tx;
            rGpuPcie[i].add(s.ts, pc);
        }
        lastPointTs = s.ts;
        histDirty = true;
    }

    /**
     * errors120 (web engineActivity.ts:131-133): rows of monitor.recent that
     * finished with an error within the last 120 s. The Error lamp lights
     * when the count is > 0. An untimestamped row (NaN time) never fires —
     * on the web `r.time ?? 0` makes the delta against the epoch huge, here
     * the NaN comparison is false. Rows timestamped in the future of the
     * snapshot (clock skew) are excluded too: only 0 <= age < 120 counts.
     * Precomputed per snapshot: the draw path only reads the counter.
     */
    private static int countErrors120(Snapshot s) {
        Snapshot.RecentEntry[] recent = s.recent;   // never null
        int n = 0;
        for (int i = 0; i < recent.length; i++) {
            Snapshot.RecentEntry r = recent[i];
            if ("error".equals(r.finish) && !Double.isNaN(r.time)) {
                double age = s.ts - r.time;
                if (age >= 0 && age < 120) {
                    n++;
                }
            }
        }
        return n;
    }

    private static double cpuAvgOf(float[] cores) {
        double sum = 0;
        int n = 0;
        for (int i = 0; i < cores.length; i++) {
            if (!Double.isNaN(cores[i])) {
                sum += cores[i];
                n++;
            }
        }
        return n > 0 ? sum / n : Double.NaN;
    }

    /**
     * PCIe rx+tx summed over the engine's device set (matched by host idx);
     * the whole host is the fallback when the set is unknown (the same
     * precedence as engineDeviceIndices).
     */
    private double enginePcieSum(Snapshot s) {
        int[] used = s.topology != null ? s.topology.engineDevs : null;
        boolean filtered = used != null && used.length > 0;
        double rx = 0;
        double tx = 0;
        boolean any = false;
        int ng = Math.min(s.gpus.length, MAX_GPU_SERIES);
        for (int i = 0; i < ng; i++) {
            if (filtered) {
                boolean mine = false;
                for (int j = 0; j < used.length; j++) {
                    if (used[j] == s.gpus[i].idx) {
                        mine = true;
                        break;
                    }
                }
                if (!mine) {
                    continue;
                }
            }
            // a GPU with one side missing contributes nothing rather than
            // a partial sum (gap contract, see appendLivePoint)
            double rx0 = s.gpus[i].pcieRxMibS;
            double tx0 = s.gpus[i].pcieTxMibS;
            if (!Double.isNaN(rx0) && !Double.isNaN(tx0)) {
                rx += rx0;
                tx += tx0;
                any = true;
            }
        }
        return any ? rx + tx : Double.NaN;
    }

    /**
     * Top of a zero-based axis (plot.ts buildScales, yMinFixed branch):
     * the bottom is pinned at 0, the top is the window max plus the ~10 %
     * headroom uPlot's snapNumY would pad; an empty or all-zero window gets
     * a 1-unit top so the axis never collapses.
     */
    private static double zeroBasedTop(double m) {
        return m > 0 ? m * 1.1 : 1.0;
    }

    /**
     * Clamped range for the temperature charts (plot.ts buildScales,
     * yMaxAtLeast/yLowerAt branch): the bottom never shows above TEMP_YMIN
     * and the top never below TEMP_YMAX_AT_LEAST, each clamped only grows
     * into the data by the 10 % headroom; an empty side falls back to the
     * clamp itself. Idempotent, recomputed on data change only.
     */
    private static double tempLo(double clamp, double lo, double delta) {
        if (Double.isNaN(lo)) {
            return clamp;
        }
        return Math.min(clamp, lo - delta * 0.1);
    }

    private static double tempHi(double clamp, double hi, double delta) {
        if (Double.isNaN(hi)) {
            return clamp;
        }
        return Math.max(clamp, hi + delta * 0.1);
    }

    private void recomputeCeilings(double minTs) {
        dash.ansYMax = zeroBasedTop(windowMax(rAnsPlot, minTs));
        dash.preYMax = zeroBasedTop(windowMax(rPrePlot, minTs));
        dash.pcieYMax = zeroBasedTop(windowMax(rPcie, minTs));
        // RAM: hard top at total memory when the host reports it (Chart
        // yMaxFixed), the bottom auto-ranges with the 10 % pad; without a
        // cap the top follows the window max.
        double mm = windowMax3(rMemUsed, rMemAvail, rHuge, minTs);
        double lo = windowMin3(rMemUsed, rMemAvail, rHuge, minTs);
        double cap = snapshot != null ? snapshot.mem.totalGib : Double.NaN;
        if (!Double.isNaN(cap) && cap > 0) {
            row3Frame.memYMax = cap;
        } else {
            row3Frame.memYMax = zeroBasedTop(mm);
        }
        if (Double.isNaN(lo)) {
            lo = 0;
        }
        row3Frame.memYMin = Math.max(0, lo - Math.max(mm - lo, 1) * 0.1);
        row3Frame.netYMax = zeroBasedTop(windowMax2(rNetRx, rNetTx, minTs));
        row3Frame.diskYMax = zeroBasedTop(windowMax2(rDiskRead, rDiskWrite, minTs));
        for (int k = 0; k < gpuPanel.selCount(); k++) {
            int i = gpuPanel.selAt(k);
            double hi = windowMax(rGpuTemp[i], minTs);
            double tlo = windowMin(rGpuTemp[i], minTs, Double.NaN);
            double delta = Double.isNaN(hi) || Double.isNaN(tlo) ? 0
                    : hi - tlo;
            dash.gpuTempYMax[i] = tempHi(TEMP_YMAX_AT_LEAST, hi, delta);
            dash.gpuTempYMin[i] = tempLo(TEMP_YMIN, tlo, delta);
            dash.gpuPcieYMax[i] = zeroBasedTop(windowMax(rGpuPcie[i], minTs));
        }
    }

    /** Max over the window slice: the scan starts at the window edge
     *  (firstInWindow), not at the oldest sample — the ring can hold far
     *  more history than the visible window (audit B.1). */
    private static double windowMax(Ring ring, double minTs) {
        double m = 0;
        int st = ring.firstInWindow(minTs);
        int cap = ring.ts.length;
        for (int idx = st; idx != ring.head; ) {
            double v = ring.v[idx];
            if (!Double.isNaN(v) && v > m) {
                m = v;
            }
            idx++;
            if (idx == cap) {
                idx = 0;
            }
        }
        return m;
    }

    private static double windowMax2(Ring a, Ring b, double minTs) {
        double m = Math.max(windowMax(a, minTs), windowMax(b, minTs));
        return m;
    }

    private static double windowMax3(Ring a, Ring b, Ring c, double minTs) {
        return Math.max(windowMax2(a, b, minTs), windowMax(c, minTs));
    }

    private static double windowMin3(Ring a, Ring b, Ring c, double minTs) {
        double m = Double.NaN;
        m = windowMin(a, minTs, m);
        m = windowMin(b, minTs, m);
        m = windowMin(c, minTs, m);
        return m;
    }

    /** Min over the window slice; see windowMax for the edge-first scan. */
    private static double windowMin(Ring ring, double minTs, double cur) {
        int st = ring.firstInWindow(minTs);
        int cap = ring.ts.length;
        for (int idx = st; idx != ring.head; ) {
            double v = ring.v[idx];
            if (!Double.isNaN(v) && (Double.isNaN(cur) || v < cur)) {
                cur = v;
            }
            idx++;
            if (idx == cap) {
                idx = 0;
            }
        }
        return cur;
    }

    /**
     * Rebuilds every series Path — called at most once per redraw, only when
     * the data changed (histDirty). The Paths live in plot-local time
     * coordinates anchored at {@link #histAnchor}; the per-frame slide is a
     * canvas translate, so no Path work happens per frame.
     */
    private void rebuildChartPaths() {
        recomputeCeilings(viewLeft);
        histAnchor = viewRight;
        double left = viewLeft;

        // speed charts (zero-filled series + 30 s means). The raw series get
        // the web smoothing pipeline (smooth=true); the trailing-mean series
        // stay raw (smooth=false — user decision, «остаются как есть»).
        // plotWpx is the chart wrapper width (web el.clientWidth, axis
        // column included) — the decimation bucket lower bound.
        buildSeries(rAnsPlot, pAnsLine, pAnsFill, true, histAnchor, left, 1.0,
                speedPanel.pxPerSecSpd(), speedPanel.plotHAt(0), 0.0,
                dash.ansYMax, true, speedPanel.chartWAt(0));
        buildSeries(rAnsMean, pAnsMeanLine, pScratch, false, histAnchor,
                left, 1.0, speedPanel.pxPerSecSpd(), speedPanel.plotHAt(0),
                0.0, dash.ansYMax, false, speedPanel.chartWAt(0));
        buildSeries(rPrePlot, pPreLine, pPreFill, true, histAnchor, left, 1.0,
                speedPanel.pxPerSecSpd(), speedPanel.plotHAt(1), 0.0,
                dash.preYMax, true, speedPanel.chartWAt(1));
        if (speedPanel.chartN() == 3) {
            buildSeries(rPcie, pPcieLine, pPcieFill, true, histAnchor, left,
                    1.0, speedPanel.pxPerSecSpd(), speedPanel.plotHAt(2), 0.0,
                    dash.pcieYMax, true, speedPanel.chartWAt(2));
            buildSeries(rPcieMean, pPcieMeanLine, pScratch, false, histAnchor,
                    left, 1.0, speedPanel.pxPerSecSpd(),
                    speedPanel.plotHAt(2), 0.0, dash.pcieYMax, false,
                    speedPanel.chartWAt(2));
        }

        // RAM · сеть / Диск series are NOT built: the row3 cards are hidden
        // (SHOW_ROW3 = false, user decision 2026-12-20) and their draw code
        // never runs, so rebuilding these Paths on every histDirty was pure
        // waste (offload-wave dead-code removal). Flipping SHOW_ROW3 back
        // on requires restoring the buildSeries calls for rMemUsed /
        // rMemAvail / rHuge / rNetRx / rNetTx / rDiskRead / rDiskWrite /
        // rDiskIo here. The rings keep being fed (seed + live) regardless.

        // GPU cards (slot = host position)
        for (int k = 0; k < gpuPanel.selCount(); k++) {
            int i = gpuPanel.selAt(k);
            // util rides the web percent scale [-2, 102] (plot.ts buildScales
            // yRange branch: range[0]-2 / range[1]+2, W3) — the SAME range the
            // chrome axis is drawn with, so the curve keeps its 2 % margin
            // from the frame edges; the fill closes at the plot-box floor,
            // which is now -2 (the web bottom, layers.ts)
            buildRamp(rGpuUtil[i], pGpuUtilRamp[i], histAnchor, left,
                    gpuPanel.pxPerSecGpu(), gpuPanel.plotHUtil(), -2.0, 102.0,
                    false, gpuPanel.chartsW());
            buildRamp(rGpuTemp[i], pGpuTempRamp[i], histAnchor, left,
                    gpuPanel.pxPerSecGpu(), gpuPanel.plotHTemp(),
                    dash.gpuTempYMin[i], dash.gpuTempYMax[i],
                    true, gpuPanel.chartsW());
            buildSeries(rGpuPcie[i], pGpuPcieLine[i], pGpuPcieFill[i], true,
                    histAnchor, left, 1.0, gpuPanel.pxPerSecGpu(),
                    gpuPanel.plotHTemp(), 0.0, dash.gpuPcieYMax[i], true,
                    gpuPanel.chartsW());
        }
    }

    /** Facade plumbing (refactor plan §4.2, wave A step 2): the series
     *  machinery (ring -> Path builders + smoothing pipeline) moved to
     *  ui/dash/Smooth, which owns the scratch arrays; the orchestrator
     *  keeps calling it through these wrappers. */
    private void buildSeries(Ring ring, Path line, Path fill, boolean filled,
                             double anchor, double left, double vScale,
                             float pxPerSec, float plotH,
                             double yMin, double yMax,
                             boolean smooth, float plotWpx) {
        smoothing.buildSeries(ring, line, fill, filled, anchor, left, vScale,
                pxPerSec, plotH, yMin, yMax, smooth, plotWpx);
    }

    private void buildRamp(Ring ring, RampLine ramp, double anchor,
                           double left, float pxPerSec, float plotH,
                           double yMin, double yMax, boolean tempRamp,
                           float plotWpx) {
        smoothing.buildRamp(ring, ramp, anchor, left, pxPerSec, plotH,
                yMin, yMax, tempRamp, plotWpx);
    }

    // -------------------------------------------------------------- layout

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        computeLayout(w, h);
    }

    /**
     * The ONE place geometry is computed: fills every cached field from the
     * actual view size. Base unit u = min(w/1024, h/600) is only the
     * typography reference grid; fonts clamp to readable minimums.
     */
    private void computeLayout(int w, int h) {
        float u = Math.min(w / 1024f, h / 600f);
        if (u < 0.4f) {
            u = 0.4f;
        }
        this.u = u;

        // Kiosk typography is its OWN scale, not the desktop web's pixel
        // sizes: a 7-inch tablet is read at arm's length, so every ink sits
        // above the web's 10-11 px and hard floors keep small screens
        // readable (user decision 2026-12-20). The web hierarchy is kept —
        // title 15.5 / legend 13.5 / stat value 16.5 / axis 11 — lifted by
        // ~30 %: titles and values bold, labels dim, ticks faint.
        fTiny = Math.max(12f, 12f * u);      // axis ticks, small captions
        fLabel = Math.max(15f, 14.5f * u);   // card titles, labels, chips
        fValue = Math.max(17f, 16.5f * u);   // stat values
        fBadge = Math.max(12f, 12.5f * u);   // badge pills
        fLegend = Math.max(13f, 13.5f * u);  // legend chips (web 13.5)

        pad = Math.max(5f, 9f * u);
        gap = Math.max(4f, 7f * u);
        cardR = Math.max(6f, 14f * u);      // --radius: 14 px
        borderW = Math.max(1f, u);
        innerPad = Math.max(5f, 9f * u);
        chartLegPad = fTiny + Math.max(1f, 2f * u);
        barH = Math.max(6f, 9f * u);
        axisGutterW = Math.max(30f, 38f * u);   // web y-axis column, wider
        chartStrokeW = Math.max(1.4f, 1.8f * u);
        pBorder.setStrokeWidth(borderW);
        pGrid.setStrokeWidth(Math.max(1f, 0.75f * u));
        pChartLine.setStrokeWidth(chartStrokeW);

        // ---- banner strip (reserved; drawn only when active). The header
        // strip (logo + status pill) and the «окно» toolbar were removed by
        // user decision 2026-12-20 — they ate vertical space; the window
        // selection lives in Settings now.
        bannerX = pad;
        bannerY = pad;
        bannerW = w - 2 * pad;
        bannerH = bannerActive ? Math.max(13f, 16f * u) : 0f;

        // ---- main area: orientation-aware, like the web dash-grid which
        // reflows per breakpoint instead of only scaling (user decision
        // 2026-12-20: portrait stacks the cards and fills the height).
        portrait = h > w;
        float mainY = bannerActive
                ? bannerY + bannerH + Math.max(3f, 5f * u)
                : bannerY;
        // no footer strip is reserved (build · poll removed 2026-12-20):
        // the cards stretch to the same pad as the top and the sides
        footerY = h - pad;
        float mainH = footerY - mainY;
        mainW = w - 2 * pad;

        if (Row3Panel.SHOW_ROW3) {
            // legacy three-row split (RAM · сеть | Процессы | Диск)
            float rowsH = mainH - 2 * gap;
            row1H = rowsH * 0.42f;
            row2H = rowsH * 0.28f;
            row3H = rowsH - row1H - row2H;
            row1Y = mainY;
            row2Y = row1Y + row1H + gap;
            row3Y = row2Y + row2H + gap;
            float cpuW = (mainW - gap) * 0.5f;
            cpuPanel.layout(pad, row1Y, cpuW, row1H);
            spdX = pad + cpuW + gap;
            spdY = row1Y;
            spdW = mainW - cpuW - gap;
            spdH = row1H;
        } else {
            // ЦП collapses to a thin load bar (user decision 2026-12-20),
            // then Strata · скорость as the main card, GPUs fill the rest:
            // [banner][CPU bar][speed][GPUs]. Same stack in both orientations
            // (the web grid reflows per breakpoint); portrait gives the
            // speed card a smaller share because the width is narrow.
            float cpuH = Math.max(20f, 26f * u);
            cpuPanel.layout(pad, mainY, mainW, cpuH);
            float availH = mainH - cpuH - gap;
            row1Y = mainY + cpuH + gap;
            row1H = availH * (portrait ? 0.52f : 0.60f);
            spdX = pad;
            spdY = row1Y;
            spdW = mainW;
            spdH = row1H;
            row2Y = row1Y + row1H + gap;
            row2H = availH - row1H - gap;
            row3Y = row2Y + row2H + gap;
            row3H = 0f;
        }

        row3Panel.layout(row3Y, row3H);
        if (Row3Panel.SHOW_ROW3) {
            row3Panel.compute(mainW, gap, pad, innerPad, fLabel, fTiny,
                    fLegend, u, cardR, borderW, dash.windowSec);
        }
        cpuPanel.computeMetrics(u, fLabel, fTiny, barH, innerPad, cardR,
                borderW, lblCpu);
        speedPanel.compute(spdX, spdY, spdW, spdH, innerPad, fLabel,
                fTiny, fLegend, u, chartLegPad, axisGutterW, cardR,
                borderW);
        row2H = gpuPanel.computeGrid(mainW, gap, pad, innerPad, fLabel,
                fTiny, fLegend, fBadge, u, chartLegPad, axisGutterW,
                portrait, row2Y, row2H, cardR, borderW);

        // ---- footer: the build · poll line was removed by user decision
        // 2026-12-20 (it ate the bottom strip); only the ComfyUI progress
        // may overlay the very bottom while it is active. The cards stretch
        // to the content bottom (a hairline trim), so no space is reserved
        // here. P2-1: the footer rides the CONTENT bottom (the last card),
        // not the viewport — on a scrolling viewport it stays glued to the
        // cards and stays reachable at full scroll. On a viewport where the
        // content fits, the content bottom IS footerY, so the geometry below
        // is unchanged.
        float cardsBottom = Row3Panel.SHOW_ROW3
                ? row3Y + row3H : row2Y + row2H;
        footerTextY = cardsBottom - Math.max(2f, 3f * u);
        footerMidY = footerTextY - fTiny * 0.4f;
        footerBarW = Math.min(mainW * 0.16f, 130f * u);

        // ---- quick panel (double-tap, user feature 2026-12-21): the
        // nav panel's bottom slot, the two never share the screen. Both
        // popup panels share ONE height (user correction 2026-12-21: the
        // brightness panel keeps its original generous strip and the nav
        // panel grows to match it — compacting the brightness panel was
        // the opposite of the request). The slider mirrors the settings
        // screen (track, accent fill, thumb with a panel-coloured ring);
        // the theme button is a chip-radius square on the right; the bulb
        // glyph labels the slider on the left (user 2026-12-21: the sun
        // glyph was confused with the theme button's sun).
        quickPanelH = Math.max(44f, 56f * u);
        quickPanelW = Math.min(w - 2f * pad, 460f * u);
        quickPanelX = (w - quickPanelW) / 2f;
        quickPanelY = footerY - quickPanelH - gap;
        float qPad = Math.max(10f, 14f * u);
        // max(12, 14u) (E-4 3.7): the thumb ring reaches quickThumbR +
        // max(2,2u)/2 = 11 px at u=1, so the old max(10, 12u) left only
        // ~1 px to the bulb glyph and the theme button; this keeps 3 px of
        // air on both sides (quickSliderW is derived, nothing overflows)
        float qGap = Math.max(12f, 14f * u);
        quickBtnSize = Math.max(30f, 36f * u);
        quickBtnX = quickPanelX + quickPanelW - qPad - quickBtnSize;
        quickBtnY = quickPanelY + (quickPanelH - quickBtnSize) / 2f;
        quickGlyphSize = Math.max(16f, 20f * u);
        quickGlyphCx = quickPanelX + qPad + quickGlyphSize / 2f;
        quickGlyphCy = quickPanelY + quickPanelH / 2f;
        quickTrackH = Math.max(5f, 5f * u);
        quickThumbR = Math.max(8f, 10f * u);
        quickSliderX = quickGlyphCx + quickGlyphSize / 2f + qGap;
        quickSliderW = Math.max(40f, quickBtnX - qGap - quickSliderX);
        quickSliderCy = quickPanelY + quickPanelH / 2f;

        // ---- swipe nav panel: Models | Strata | Settings pills in a
        // rounded card, centered above the footer (drawn only while
        // visible); the SAME height as the quick panel — one popup size
        // for both slots.
        navBtnPadX = Math.max(8f, 12f * u);
        float btnGap = Math.max(6f, 10f * u);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.regular());
        float buttonsW = 0f;
        for (int i = 0; i < 3; i++) {
            String lbl = i == 0 ? strNavModels
                    : i == 1 ? strNavStrata : strNavSettings;
            navBtnW[i] = pText.measureText(lbl) + 2 * navBtnPadX;
            buttonsW += navBtnW[i];
        }
        buttonsW += 2 * btnGap;
        navPanelW = buttonsW + 2 * navBtnPadX;
        navPanelH = quickPanelH;
        navPanelX = (w - navPanelW) / 2f;
        navPanelY = footerY - navPanelH - gap;
        float bx = navPanelX + navBtnPadX;
        for (int i = 0; i < 3; i++) {
            navBtnX[i] = bx;
            bx += navBtnW[i] + btnGap;
        }

        // every cached chart number moved: layers rebake on the next draw
        invalidateChartLayers(true);
        // P2-1: the content bottom (and with it the scroll clamp) moved too
        updateScrollState();
    }

    /**
     * P2-1: content bottom and scroll clamp. The card stack bottom is the
     * single source (row 3 when the legacy row is on, else the GPU row);
     * the ComfyUI footer rides above it and never sticks out past it. Called
     * from computeLayout and once per onDraw (cheap, zero allocations) so a
     * GPU-count change that re-runs computeGpuGrid never leaves a stale
     * clamp behind.
     */
    private void updateScrollState() {
        float cardsBottom = Row3Panel.SHOW_ROW3
                ? row3Y + row3H : row2Y + row2H;
        contentH = cardsBottom + pad;
        float max = contentH - getHeight();
        scrollMax = max > 0f ? max : 0f;
        if (scrollY > scrollMax) {
            scrollY = scrollMax;
        }
    }

    // ---------------------------------------------------------------- draw

    @Override
    protected void onDraw(Canvas canvas) {
        // single wall-clock read of the frame (ticker.ts semantics);
        // DebugClock keeps the diff fixtures in lockstep with the stand,
        // the default path is the platform clock
        long nowMs = DebugClock.nowMs();
        long nowSec = nowMs / 1000L;

        // data-driven text caches: rebuilt only when the value changes
        Snapshot s = snapshot;
        if (s != null) {
            long age = nowSec - (long) s.ts;
            if (age < 0) {
                age = 0;
            }
            lastAgoSec = age;
        }

        // banner space is reserved only while a banner is active; the
        // toggle re-computes the layout so the CPU bar sits at the top
        // in the common case (user decision 2026-12-20)
        boolean wantBanner = connectionErrors >= 2
                || (s != null && lastAgoSec > STALE_AFTER_SEC);
        if (wantBanner != bannerActive) {
            bannerActive = wantBanner;
            computeLayout(getWidth(), getHeight());
        }

        // chart viewport: the edge crawl lives in stepViewEdge (the ticker
        // also drives it, so frame-skip can see motion without drawing)
        stepViewEdge(nowMs);
        viewRight = viewEdge;
        viewLeft = viewRight - dash.windowSec - LEAD_SEC;
        lastDrawnEdge = viewEdge;
        drawnSec = nowSec;
        cpuPanel.noteBattery(battery.levelPct(), battery.stateDir(),
                battery.currentMa());
        if (histDirty) {
            rebuildChartPaths();
            histDirty = false;
            // legends + series layers read the fresh values and paths;
            // chrome layers keep their pixels unless their y range moved
            // (checked at blit time)
            invalidateDataLayers();
            seriesBakedLeft = viewLeft;
        }

        canvas.drawColor(theme.bg);
        // P2-1: the card stack is content — a vertical drag scrolls it (the
        // translate below), the overlays (waiting plate, nav panel, scroll
        // indicator) stay pinned to the viewport. The clamp refreshes here as
        // well, so a GPU-count change that re-ran computeGpuGrid never leaves
        // a stale scrollMax behind. Zero allocations: save/translate only.
        updateScrollState();
        canvas.save();
        canvas.translate(0f, -scrollY);
        drawBanner(canvas, s);
        if (s == null) {
            canvas.restore();
            pText.setColor(theme.textDim);
            pText.setTextSize(fValue);
            pText.setTypeface(ScreenFonts.regular());
            pText.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(msgWaiting, getWidth() / 2f, getHeight() / 2f, pText);
            pText.setTextAlign(Paint.Align.LEFT);
            // the quick panel is a control surface: it stays drawn even
            // while the dashboard waits for its first snapshot (the nav
            // panel does not — it is a transient gesture result)
            if (quickPanelVisible) {
                drawQuickPanel(canvas);
            }
            return;
        }
        cpuPanel.draw(canvas, s, theme, cpuAvgLive, battery);
        speedPanel.draw(canvas, s, theme, nowMs);
        gpuPanel.draw(canvas, s, theme);
        if (Row3Panel.SHOW_ROW3) {
            row3Frame.histAnchor = histAnchor;
            row3Frame.viewLeft = viewLeft;
            row3Panel.draw(canvas, s, theme, row3Frame);
        }
        drawFooter(canvas, s);
        canvas.restore();
        if (navPanelVisible) {
            drawNavPanel(canvas);
        }
        if (quickPanelVisible) {
            drawQuickPanel(canvas);
        }
        drawScrollIndicator(canvas);
        // every layer had its chance to bake this frame; the waiting-screen
        // early return above skips this, so a geometry change taken while
        // waiting rebakes on the first real frame
        chartLayersDirty = false;
    }

    private void drawBanner(Canvas canvas, Snapshot s) {
        String txt;
        int col;
        int bg;
        if (connectionErrors >= 2) {
            txt = strBannerNoConn;
            col = theme.err;
            bg = cBannerErrBg;
        } else if (s != null && lastAgoSec > STALE_AFTER_SEC) {
            txt = strBannerStale;
            col = theme.warn;
            bg = cBannerWarnBg;
        } else {
            return;
        }
        pFill.setColor(bg);
        pBorder.setColor(col);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pFill, pBorder, bannerX, bannerY, bannerW, bannerH,
                cardR * 0.6f, borderW);
        pText.setColor(col);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.textCenter(canvas, pText, txt, bannerX + bannerW / 2f,
                Draw.baseline(pText, bannerY + bannerH / 2f));
        pBorder.setColor(theme.border);   // leave the paint clean for the cards
    }

    /**
     * Card head: title left, badge right (styles.css .card-head). The
     * single-tone form: delegates to the two-tone head with no tail.
     */
    @Override
    public void drawCardHead(Canvas canvas, float cardX, float cardW,
                              float headY, CharSequence title,
                              CharSequence badge, int tone) {
        drawCardHeadTail(canvas, cardX, cardW, headY, title, null, 0,
                badge, tone);
    }

    /**
     * Card head with a colored tail: the title plus a tail drawn in
     * tailColor right after it — the speed card's served model name in
     * amber (user request 2026-12-23). Title and tail share one budget
     * against the badge pill (the drawBadge metrics: tw + 2*padX + 2u)
     * plus a gap, and ellipsis together instead of sliding under the
     * badge — the GPU-card head pattern (E-4 3.4). When the tail does
     * not fit it gives way first (the title keeps its full width); the
     * title ellipsis only when it alone exceeds the budget, so a card
     * title survives narrow cards.
     */
    @Override
    public void drawCardHeadTail(Canvas canvas, float cardX, float cardW,
                                  float headY, CharSequence title,
                                  CharSequence tail, int tailColor,
                                  CharSequence badge, int tone) {
        pText.setColor(theme.text);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.bold());
        boolean hasBadge = badge != null && badge.length() > 0;
        float budget = cardW - 2f * innerPad;
        if (hasBadge) {
            // the pill width with the drawBadge metrics (fBadge bold);
            // the measure switches back to the title size below
            pText.setTextSize(fBadge);
            float badgeW = pText.measureText(badge, 0, badge.length())
                    + 2f * (fBadge * 0.95f) + 2f * u;
            pText.setTextSize(fLabel);
            budget -= badgeW + Math.max(6f, 8f * u);
        }
        budget = Math.max(1f, budget);
        float x = cardX + innerPad;
        float titleW = pText.measureText(title, 0, title.length());
        if (titleW <= budget) {
            Draw.text(canvas, pText, title, x, headY);
            x += titleW;
            if (tail != null && tail.length() > 0) {
                float rem = budget - titleW;
                pText.setColor(tailColor);
                if (pText.measureText(tail, 0, tail.length()) <= rem) {
                    Draw.text(canvas, pText, tail, x, headY);
                } else {
                    // tail ellipsis first: breakText measures the prefix,
                    // no substring allocation (same pattern as the GPU
                    // head / legend chips)
                    float ellW = pText.measureText(strEllipsis, 0, 1);
                    if (rem >= ellW + 1f) {
                        int fit = pText.breakText(tail, 0, tail.length(),
                                true, Math.max(1f, rem - ellW), null);
                        if (fit < 1) {
                            fit = 1;
                        }
                        canvas.drawText(tail, 0, fit, x, headY, pText);
                        canvas.drawText(strEllipsis, 0, 1,
                                x + pText.measureText(tail, 0, fit),
                                headY, pText);
                    }
                    // rem < ellW + 1: no room for even one char plus the
                    // ellipsis — drop the tail entirely
                }
            }
        } else {
            // the title alone exceeds the budget: ellipsis it, no tail
            float ellW = pText.measureText(strEllipsis, 0, 1);
            int fit = pText.breakText(title, 0, title.length(), true,
                    Math.max(1f, budget - ellW), null);
            if (fit < 1) {
                fit = 1;
            }
            canvas.drawText(title, 0, fit, x, headY, pText);
            canvas.drawText(strEllipsis, 0, 1,
                    x + pText.measureText(title, 0, fit), headY, pText);
        }
        if (hasBadge) {
            drawBadge(canvas, badge, tone, cardX + cardW - innerPad,
                    headY - fLabel * 0.30f);
        }
    }

    /**
     * Badge pill (styles.css .badge): tint bg + hue text + .25 border,
     * right-aligned at {@code rightX}, vertically centered on the head line.
     */
    @Override
    public void drawBadge(Canvas canvas, CharSequence text, int tone,
                           float rightX, float cy) {
        int bg;
        int fg;
        int bd;
        switch (tone) {
            case TONE_OK:
                bg = bOkBg;
                fg = bOkFg;
                bd = bOkBd;
                break;
            case TONE_WARN:
                bg = bWarnBg;
                fg = bWarnFg;
                bd = bWarnBd;
                break;
            case TONE_ERR:
                bg = bErrBg;
                fg = bErrFg;
                bd = bErrBd;
                break;
            case TONE_INFO:
                bg = bInfoBg;
                fg = bInfoFg;
                bd = bInfoBd;
                break;
            default:
                bg = bDimBg;
                fg = bDimFg;
                bd = bDimBd;
                break;
        }
        pText.setTextSize(fBadge);
        pText.setTypeface(ScreenFonts.bold());
        float tw = pText.measureText(text, 0, text.length());
        float padX = fBadge * 0.95f;
        // +2u pill width (user 2026-12-20: the text must not ride onto the
        // border), split symmetrically: the right-aligned pill grows 1u to
        // the left, the text sits 1u further right
        float w = tw + 2 * padX + 2f * u;
        float h = Math.max(fBadge * 1.75f,
                Draw.chipH(pText, Math.max(3f * u, 3f), borderW));
        float x = rightX - w;
        float r = chipRadius(h);
        pFill.setColor(bg);
        Draw.roundRect(canvas, pFill, x, cy - h / 2f, x + w, cy + h / 2f,
                r, r);
        pBorder.setColor(bd);
        pBorder.setStrokeWidth(borderW);
        Draw.roundRect(canvas, pBorder, x + borderW / 2f, cy - h / 2f + borderW / 2f,
                x + w - borderW / 2f, cy + h / 2f - borderW / 2f, r, r);
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        pText.setColor(fg);
        Draw.text(canvas, pText, text, x + padX + u,
                Draw.baselineOptical(pText, cy));
    }

    /** Pill radius for the chip family (user 2026-12-20: less pill-like). */
    private float chipRadius(float h) {
        return Draw.chipRadius(h, u);
    }

    /**
     * Web-style y axis (Chart.tsx / uPlot): nice ticks (1/2/5 steps), one
     * gridline per tick across the plot and faint right-aligned labels in a
     * slim left gutter. `x`/`w` are the FULL slot; `font` is the tick label
     * size (it also caps label density); returns the plot left edge
     * (x + gutter). Scratch arrays only — no allocations per frame.
     */
    private float drawYAxis(Canvas canvas, float x, float y, float w, float h,
                            double yMin, double yMax, float font) {
        double span = yMax - yMin;
        double step = 1.0;
        int dec = 0;
        if (span > 0) {
            double raw = span / 4.0;
            double p10 = Math.pow(10, Math.floor(Math.log(raw) / Math.log(10)));
            double err = raw / p10;
            step = p10 * (err < 1.5 ? 1 : err < 3 ? 2 : err < 7 ? 5 : 10);
            // density cap: never stack labels tighter than one text height
            // plus a gap — short axes coarsen the step until they fit,
            // otherwise the tick column turns into an unreadable smear
            int maxCnt = Math.max(2, (int) (h / (font + 8f * u)) + 1);
            while ((int) Math.floor(span / step + 1e-9) + 1 > maxCnt) {
                double m = step / p10;
                if (m < 1.9) {
                    step = p10 * 2;
                } else if (m < 4.9) {
                    step = p10 * 5;
                } else {
                    p10 *= 10;
                    step = p10;
                }
            }
            dec = (int) Math.max(0, Math.min(6,
                    Math.ceil(-Math.log(step / 4) / Math.log(10))));
        }
        float plotX = x + axisGutterW;
        yAxisCnt = 0;
        if (span > 0) {
            double v = Math.ceil(yMin / step) * step;
            for (int i = 0; i < yAxisVals.length && v <= yMax + step * 1e-6; i++) {
                yAxisVals[yAxisCnt++] = v;
                v += step;
            }
        }
        pText.setColor(theme.textFaint);
        pText.setTextSize(font);
        pText.setTypeface(ScreenFonts.regular());
        for (int i = 0; i < yAxisCnt; i++) {
            double v = yAxisVals[i];
            float ty = y + h - (float) ((v - yMin) / span) * h;
            canvas.drawLine(plotX, ty, x + w, ty, pGrid);
            sb1.setLength(0);
            Draw.fmtFixed(sb1, v, dec);
            Draw.textRight(canvas, pText, sb1, plotX - 3f, ty + font * 0.35f);
        }
        return plotX;
    }

    // -------------------------------------------------- offscreen layer bakes

    /** Returns (creating on first use) the layer at {@code arr[slot]} with
     *  its bitmap ensured; the caller checks {@code valid} and bakes. A
     *  size change recreates the bitmap (geometry / chart-shape change). */
    private static ChartLayer layerAt(ChartLayer[] arr, int slot, int w,
                                      int h) {
        ChartLayer l = arr[slot];
        if (l == null) {
            l = arr[slot] = new ChartLayer();
        }
        l.ensure(w, h);
        return l;
    }

    /** The series-layer bitmap rect: the plot width plus the baked slide
     *  margin (see SLIDE_RIGHT_PX). */
    private static ChartLayer ensureSeries(ChartLayer[] arr, int slot,
                                           float plotW, float plotH) {
        return layerAt(arr, slot,
                Math.round(plotW + SLIDE_LEFT_PX + SLIDE_RIGHT_PX),
                Math.round(plotH));
    }

    /** The per-frame viewport slide in px: the series layers were baked at
     *  {@link #seriesBakedLeft}; the crawl since then shifts the content
     *  left by d px. */
    private float slidePx(float pxPerSec) {
        return (float) ((viewLeft - seriesBakedLeft) * pxPerSec);
    }

    /** Safety net for the baked slide margin: the crawl only advances
     *  while new snapshots arrive and every snapshot rebakes the series
     *  layers (histDirty), so d never outruns SLIDE_RIGHT_PX in practice;
     *  if it ever does (starved redraws), rebake now instead of showing a
     *  gap at the plot's right edge. */
    private void seriesSafetyNet(float pxPerSec) {
        if ((viewLeft - seriesBakedLeft) * pxPerSec > SLIDE_RIGHT_PX) {
            invalidateDataLayers();
            seriesBakedLeft = viewLeft;
        }
    }

    /** Blits a series layer under the per-frame viewport slide, clipped to
     *  the plot rect — the clip is what keeps the baked slide margin
     *  invisible, exactly like the untranslated paths run under it today. */
    private void blitSeriesBitmap(Canvas canvas, ChartLayer se, float plotX,
                                  float plotY, float plotW, float plotH,
                                  float d) {
        canvas.save();
        canvas.clipRect(plotX, plotY, plotX + plotW, plotY + plotH);
        canvas.drawBitmap(se.bmp, plotX - SLIDE_LEFT_PX - d, plotY,
                pBlitFilter);
        canvas.restore();
    }

    /** Plain series chart (line + fill + optional mean line): the paths are
     *  baked into the layer canvas on data / geometry change, then blitted
     *  under the slide. */
    @Override
    public void blitPlainSeries(Canvas canvas, ChartLayer[] arr, int slot,
                                 float plotX, float plotY, float plotW,
                                 float plotH, float pxPerSec, Path fill,
                                 Path line, int fillCol, int lineCol,
                                 Path mean, int meanCol) {
        seriesSafetyNet(pxPerSec);
        ChartLayer se = ensureSeries(arr, slot, plotW, plotH);
        float d = slidePx(pxPerSec);
        if (!se.valid || chartLayersDirty) {
            se.clear();
            se.cnv.save();
            float tx = plotX + (float) ((histAnchor - viewLeft) * pxPerSec);
            se.cnv.translate(tx - plotX + SLIDE_LEFT_PX, 0f);
            if (fill != null) {
                pChartFill.setColor(fillCol);
                se.cnv.drawPath(fill, pChartFill);
            }
            pChartLine.setColor(lineCol);
            se.cnv.drawPath(line, pChartLine);
            if (mean != null) {
                pChartLine.setColor(meanCol);
                se.cnv.drawPath(mean, pChartLine);
            }
            se.cnv.restore();
            se.valid = true;
        }
        blitSeriesBitmap(canvas, se, plotX, plotY, plotW, plotH, d);
    }

    /** Ramp series chart (GPU util / temp): the bucketed washes and strokes
     *  baked in the same two-pass order as the direct draw was. */
    @Override
    public void blitRampSeries(Canvas canvas, ChartLayer[] arr, int slot,
                                float plotX, float plotY, float plotW,
                                float plotH, float pxPerSec, RampLine ramp,
                                int[] lut, int[] fillLut) {
        seriesSafetyNet(pxPerSec);
        ChartLayer se = ensureSeries(arr, slot, plotW, plotH);
        float d = slidePx(pxPerSec);
        if (!se.valid || chartLayersDirty) {
            se.clear();
            se.cnv.save();
            float tx = plotX + (float) ((histAnchor - viewLeft) * pxPerSec);
            se.cnv.translate(tx - plotX + SLIDE_LEFT_PX, 0f);
            for (int b = 0; b < Theme.LUT_STEPS; b++) {
                pChartFill.setColor(fillLut[b]);
                se.cnv.drawPath(ramp.fills[b], pChartFill);
            }
            for (int b = 0; b < Theme.LUT_STEPS; b++) {
                pChartLine.setColor(lut[b]);
                se.cnv.drawPath(ramp.paths[b], pChartLine);
            }
            se.cnv.restore();
            se.valid = true;
        }
        blitSeriesBitmap(canvas, se, plotX, plotY, plotW, plotH, d);
    }

    /** Chrome layer (y axis grid + tick labels + optional plot frame):
     *  rebaked on geometry / theme / y-range change; blitted unfiltered at
     *  its exact float origin (bake and blit share it, round trip pixel
     *  exact). */
    @Override
    public void blitChromeLayer(Canvas canvas, ChartLayer[] arr, int slot,
                                 float x, float y, float w, float h,
                                 float plotX, float plotY, float plotW,
                                 float plotH, double yMin, double yMax,
                                 float font, boolean frame) {
        ChartLayer ch = layerAt(arr, slot, Math.round(w), Math.round(h));
        if (!ch.valid || chartLayersDirty || ch.yMin != yMin
                || ch.yMax != yMax) {
            ch.clear();
            Canvas c = ch.cnv;
            c.save();
            c.translate(-x, -y);
            drawYAxis(c, x, plotY, w, plotH, yMin, yMax, font);
            if (frame) {
                // uPlot frames the plot area (web reference); the speed row
                // shares one plot rect, so the frame also makes the equal
                // plot heights visible and verifiable (user 2026-12-20)
                c.drawRect(plotX, plotY, plotX + plotW, plotY + plotH, pGrid);
            }
            c.restore();
            ch.valid = true;
            ch.yMin = yMin;
            ch.yMax = yMax;
        }
        canvas.drawBitmap(ch.bmp, x, y, null);
    }

    /** Marks every data-driven layer (legends + series) for a rebake: the
     *  ring values and the rebuilt paths changed. Chrome layers keep their
     *  pixels unless their y range or the geometry moved (checked at blit
     *  time). */
    private void invalidateDataLayers() {
        for (int i = 0; i < spdLegend.length; i++) {
            if (spdLegend[i] != null) {
                spdLegend[i].valid = false;
                spdSeries[i].valid = false;
            }
        }
        for (int i = 0; i < gpuLegend.length; i++) {
            if (gpuLegend[i] != null) {
                gpuLegend[i].valid = false;
                gpuSeries[i].valid = false;
            }
        }
    }

    /** Marks every layer for a rebake (geometry / theme / chart-shape
     *  change). geometry=true also re-anchors the series paths: they are
     *  scaled by the new px-per-second / plot heights. */
    @Override
    public void invalidateChartLayers(boolean geometry) {
        chartLayersDirty = true;
        if (geometry) {
            histDirty = true;
        }
    }

    @Override
    public boolean layersDirty() {
        return chartLayersDirty;
    }

    @Override
    public int fillCyan() {
        return cFillCyan;
    }

    @Override
    public void setRow2H(float row2H) {
        this.row2H = row2H;
    }

    @Override
    public int fillGreen() {
        return cFillGreen;
    }

    @Override
    public long thinkHoldUntil() {
        return thinkHoldUntilMs;
    }

    @Override
    public int thinkHoldSlot() {
        return thinkHoldSlot;
    }

    @Override
    public int errors120() {
        return errors120;
    }

    /** Legend chip (chart/legend.tsx): swatch + label + bold current value.
     *  The font size is passed in: the speed card runs the bumped
     *  spdLegendF (computeSpeedCharts), the GPU cards the base fLegend
     *  (web 13.5 px) — the chips stay readable on the 7-inch panel. */
    @Override
    public void drawLegendChip(Canvas canvas, float x, float yTop, int color,
                                String label, double value, int decimals,
                                float font) {
        float sq = font * 0.7f;
        float cy = yTop + font * 0.5f;
        pFill.setColor(color);
        Draw.legendSquare(canvas, pFill, x, cy, sq);
        pText.setColor(theme.textDim);
        pText.setTextSize(font);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, label, x + sq + 3f * u, yTop + font);
        float vx = x + sq + 3f * u + pText.measureText(label) + 4f * u;
        sb1.setLength(0);
        Draw.fmtFixed(sb1, value, decimals);
        pText.setColor(theme.text);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, sb1, vx, yTop + font);
    }

    // ---------------------------------------------------------------- footer

    /** The build · poll line was removed by user decision 2026-12-20 (it
     *  ate the bottom strip); the ComfyUI progress stays as a compact
     *  overlay at the very bottom while it is active. */
    private void drawFooter(Canvas canvas, Snapshot s) {
        Snapshot.ComfyProgress cp = s.comfy;
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        if ("running".equals(cp.state)) {
            pText.setColor(theme.textDim);
            Draw.text(canvas, pText, strComfyLabel, pad, footerTextY);
            float lx = pad + pText.measureText(strComfyLabel) + 5f * u;
            float frac = !Double.isNaN(cp.pct) ? (float) (cp.pct / 100.0) : 0f;
            pFill.setColor(theme.accent);
            Draw.bar(canvas, pTrack, pFill, lx, footerMidY - barH / 2f,
                    footerBarW, barH, frac, barH / 2f, theme.border);
            sb2.setLength(0);
            if (Double.isNaN(cp.pct)) {
                sb2.append(Draw.DASH);      // no "—%" next to an empty bar
            } else {
                Draw.fmtFixed(sb2, cp.pct, 0);
                sb2.append('%');
            }
            pText.setColor(theme.text);
            Draw.text(canvas, pText, sb2, lx + footerBarW + 4f * u, footerTextY);
        } else if ("error".equals(cp.state)) {
            pText.setColor(theme.err);
            Draw.text(canvas, pText, strComfyError, pad, footerTextY);
        }
    }

    /** Swipe-revealed nav panel: Models | Strata | Settings pills in a
     *  rounded card above the footer; auto-hides when no button is
     *  pressed. Amber popup frame shared with the quick panel (user
     *  2026-12-21: popups must not blend into the background). */
    private void drawNavPanel(Canvas canvas) {
        pBorder.setColor(theme.warn);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, navPanelX, navPanelY, navPanelW,
                navPanelH, chipRadius(navPanelH), borderW);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.regular());
        pText.setColor(theme.text);
        for (int i = 0; i < 3; i++) {
            String lbl = i == 0 ? strNavModels
                    : i == 1 ? strNavStrata : strNavSettings;
            float tw = pText.measureText(lbl);
            Draw.text(canvas, pText, lbl,
                    navBtnX[i] + (navBtnW[i] - tw) / 2f,
                    Draw.baseline(pText, navPanelY + navPanelH / 2f));
        }
    }

    /**
     * P2-1: thin scroll indicator on the right edge, shown only while the
     * content is taller than the viewport (same family as the Strata page:
     * indicator height scales with viewH/contentH). Pinned overlay, drawn
     * outside the content translate; zero allocations in onDraw.
     */
    private void drawScrollIndicator(Canvas canvas) {
        if (scrollMax <= 0f) {
            return;
        }
        float sbW = Math.max(2f, 3f * u);
        float sbX = getWidth() - sbW - 2f;
        float viewH = getHeight();
        float indH = viewH * viewH / contentH;
        float indY = (scrollY / scrollMax) * (viewH - indH);
        pFill.setColor(cScrollbar);
        Draw.roundRect(canvas, pFill, sbX, indY, sbX + sbW, indY + indH,
                sbW / 2f, sbW / 2f);
    }

    private void showNavPanel() {
        navPanelVisible = true;
        ui.removeCallbacks(navHide);
        ui.postDelayed(navHide, NAV_HIDE_MS);
        invalidate();
    }

    private void hideNavPanel() {
        navPanelVisible = false;
        ui.removeCallbacks(navHide);
        invalidate();
    }

    private final Runnable navHide = new Runnable() {
        @Override
        public void run() {
            navPanelVisible = false;
            invalidate();
        }
    };

    /**
     * Quick panel (double-tap, user feature 2026-12-21): brightness
     * slider + theme toggle button in one compact strip above the
     * footer — the nav panel's visual grammar (card frame, chip radius,
     * shared paints), with the amber popup frame so the overlay never
     * blends into the background (user 2026-12-21). The slider mirrors
     * the settings screen (track, accent fill, thumb with a
     * panel-coloured ring); the button shows the icon of the theme a
     * tap switches TO (sun while dark, moon while light). Zero
     * allocations in the draw path: the only reads are the cached
     * geometry fields and quickBrightPct.
     */
    private void drawQuickPanel(Canvas canvas) {
        // amber popup frame: warn token — bright amber on dark, deep
        // amber on light; the nav panel carries the same rim (one popup
        // slot, one grammar)
        pBorder.setColor(theme.warn);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, quickPanelX, quickPanelY,
                quickPanelW, quickPanelH, chipRadius(quickPanelH), borderW);
        // bulb glyph: static affordance labelling the slider
        pText.setColor(theme.textDim);
        Draw.iconBulb(canvas, pText, quickGlyphCx, quickGlyphCy,
                quickGlyphSize);
        // slider track + fill (the settings screen's 5..100 % mapping)
        float frac = quickBrightPct / 100f;
        pTrack.setColor(theme.trackBg);
        pFill.setColor(theme.accent);
        Draw.bar(canvas, pTrack, pFill, quickSliderX,
                quickSliderCy - quickTrackH / 2f, quickSliderW, quickTrackH,
                frac, quickTrackH / 2f, theme.border);
        // thumb + its panel-coloured ring (SettingsChrome rhythm)
        float thumbCx = quickSliderX + quickSliderW * frac;
        pFill.setColor(theme.accent);
        canvas.drawCircle(thumbCx, quickSliderCy, quickThumbR, pFill);
        pBorder.setColor(theme.panel);
        pBorder.setStrokeWidth(Math.max(2f, 2f * u));
        canvas.drawCircle(thumbCx, quickSliderCy, quickThumbR, pBorder);
        pBorder.setStrokeWidth(borderW);
        // theme toggle button: slot-coloured chip + the target icon,
        // amber-rimmed so the control reads against the panel
        pCard.setColor(theme.card2);
        pBorder.setColor(theme.warn);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, quickBtnX, quickBtnY,
                quickBtnSize, quickBtnSize, chipRadius(quickBtnSize), borderW);
        // leave the paint clean for the cards (user bug 2026-12-22): the
        // button chip tinted pCard, and applyTheme is the only other
        // writer — the dashboard panels draw their card fills without
        // re-coloring pCard, so a leaked card2 tint brightened every card
        // until the next resume re-ran applyTheme
        pCard.setColor(theme.panel);
        float iconCx = quickBtnX + quickBtnSize / 2f;
        float iconCy = quickBtnY + quickBtnSize / 2f;
        float iconSize = quickBtnSize * 0.62f;
        pText.setColor(theme.text);
        if (Prefs.THEME_LIGHT.equals(themeMode)) {
            Draw.iconMoon(canvas, pText, iconCx, iconCy, iconSize);
        } else {
            Draw.iconSun(canvas, pText, iconCx, iconCy, iconSize);
        }
    }

    /** Double-tap opened the quick panel (user feature 2026-12-21):
     *  the nav panel steps aside — one bottom panel at a time — and the
     *  slider starts from the persisted brightness. */
    private void showQuickPanel() {
        hideNavPanel();
        quickPanelVisible = true;
        quickBrightPct = Math.round(Prefs.brightness(getContext()) * 100f);
        scheduleQuickHide();
        invalidate();
    }

    private void hideQuickPanel() {
        quickPanelVisible = false;
        quickSliderDrag = false;
        ui.removeCallbacks(quickHide);
        invalidate();
    }

    /** Restarts the auto-hide timer (every interaction pushes it back,
     *  so a slow slider drag is never cut mid-way). */
    private void scheduleQuickHide() {
        ui.removeCallbacks(quickHide);
        ui.postDelayed(quickHide, QUICK_HIDE_MS);
    }

    private final Runnable quickHide = new Runnable() {
        @Override
        public void run() {
            quickPanelVisible = false;
            quickSliderDrag = false;
            invalidate();
        }
    };

    /**
     * Quick-panel slider drag: the settings screen's 5..100 % mapping
     * (SettingsInput.clampPct — one source for the scale), applied
     * through the listener only when the rounded percent changed, so a
     * still thumb never re-fires.
     */
    private void applyQuickSlider(float x) {
        float frac = (x - quickSliderX) / quickSliderW;
        if (frac < 0f) {
            frac = 0f;
        } else if (frac > 1f) {
            frac = 1f;
        }
        int pct = SettingsInput.clampPct(Math.round(5f + frac * 95f));
        scheduleQuickHide();
        if (pct == quickBrightPct) {
            return;
        }
        quickBrightPct = pct;
        if (quickListener != null) {
            quickListener.onBrightness(pct / 100f);
        }
    }

    // --------------------------------------------------------------- touch

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            // Any touch counts as user activity (wake hook, ScreenPolicy):
            // fires before the nav-panel handling below, a tap on a panel
            // button is activity too.
            if (wakeListener != null) {
                wakeListener.onUserActivity();
            }
            // Idle-dim: the same touch wakes the window from a dim/fade
            // instantly and restarts the 60 s idle clock.
            idleDim.touch();
            float x = e.getX();
            float y = e.getY();
            if (quickPanelVisible) {
                // quick panel wins while it is up: the theme button
                // fires on down, the slider zone starts a drag (a tap
                // on the track jumps the thumb, like Settings), any
                // other touch closes the panel — dashboard gestures
                // stay idle while it is up, the nav panel's contract.
                if (x >= quickBtnX && x <= quickBtnX + quickBtnSize
                        && y >= quickBtnY && y <= quickBtnY + quickBtnSize) {
                    if (quickListener != null) {
                        quickListener.onToggleTheme();
                    }
                    scheduleQuickHide();
                    return true;
                }
                // the drag band never leaves the compact panel: a tap
                // just outside it still closes the panel
                float sliderBand = Math.min(Math.max(16f, 20f * u),
                        quickPanelH / 2f);
                if (x >= quickSliderX - quickThumbR
                        && x <= quickSliderX + quickSliderW + quickThumbR
                        && y >= quickSliderCy - sliderBand
                        && y <= quickSliderCy + sliderBand) {
                    quickSliderDrag = true;
                    applyQuickSlider(x);
                    return true;
                }
                hideQuickPanel();
                return true;
            }
            if (navPanelVisible) {
                // panel buttons win while the panel is up
                if (y >= navPanelY && y <= navPanelY + navPanelH) {
                    for (int i = 0; i < 3; i++) {
                        if (x >= navBtnX[i] && x <= navBtnX[i] + navBtnW[i]) {
                            hideNavPanel();
                            if (navListener != null) {
                                if (i == 0) {
                                    navListener.onOpenModels();
                                } else if (i == 1) {
                                    navListener.onOpenStrata();
                                } else {
                                    navListener.onOpenSettings();
                                }
                            }
                            return true;
                        }
                    }
                }
            }
            downX = x;
            downY = y;
            lastTouchY = y;
            swipeTracking = !navPanelVisible;
            scrollTracking = false;
            settingsFingers = 1;
            multiTouchGesture = false;
            doubleTap.down(x, y);
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (quickPanelVisible) {
                if (quickSliderDrag) {
                    applyQuickSlider(e.getX());
                }
                return true;
            }
            if (navPanelVisible) {
                // panel up: its buttons were handled on down, gestures idle
                return true;
            }
            doubleTap.move(e.getX(), e.getY());
            // dominant-axis arbitration (acceptance P2-1): a horizontal
            // swipe reveals the nav panel (user decision 2026-12-20), a
            // vertical drag scrolls the content; until one axis wins the
            // gesture belongs to neither, so both gestures coexist.
            float threshold = Math.max(36f, 48f * u);
            if (swipeTracking) {
                float dx = e.getX() - downX;
                float dy = e.getY() - downY;
                if (Math.abs(dx) > threshold && Math.abs(dx) > 2f * Math.abs(dy)) {
                    showNavPanel();
                    swipeTracking = false;
                    return true;
                }
                if (Math.abs(dy) > threshold && Math.abs(dy) > 2f * Math.abs(dx)) {
                    swipeTracking = false;
                    scrollTracking = true;
                }
            }
            if (scrollTracking) {
                // incremental drag scroll, clamped like the Strata page;
                // the wake hook already fired on down, scrolling is activity
                float dy = lastTouchY - e.getY();
                lastTouchY = e.getY();
                float next = scrollY + dy;
                if (next < 0f) {
                    next = 0f;
                } else if (next > scrollMax) {
                    next = scrollMax;
                }
                if (next != scrollY) {
                    scrollY = next;
                    invalidate();
                }
            }
            return true;
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            // the three-finger settings hold owns multi-finger presses:
            // they never count towards a double tap
            multiTouchGesture = true;
            doubleTap.reset();
            settingsFingers++;
            if (settingsFingers >= 3) {
                // alternative settings gesture: three-finger hold (ARCHITECTURE)
                settingsPressing = true;
                ui.removeCallbacks(settingsHold);
                ui.postDelayed(settingsHold, SETTINGS_HOLD_MS);
                return true;
            }
        }
        if (action == MotionEvent.ACTION_POINTER_UP) {
            settingsFingers--;
            // lifting below three fingers disarms the hold: the remaining
            // fingers must not open Settings on their own
            if (settingsFingers < 3 && settingsPressing) {
                settingsPressing = false;
                ui.removeCallbacks(settingsHold);
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (quickPanelVisible) {
                // the drag ended (or was cancelled): push the auto-hide
                // back so the panel survives the gesture's aftermath
                quickSliderDrag = false;
                if (action == MotionEvent.ACTION_UP) {
                    scheduleQuickHide();
                }
                return true;
            }
            // a stationary single-finger press is a tap candidate: the
            // double-tap detector decides whether it opens the quick
            // panel (user feature 2026-12-21). Swipes, scrolls and
            // multi-finger holds are excluded by the tracking flags.
            boolean tapCandidate = action == MotionEvent.ACTION_UP
                    && swipeTracking && !scrollTracking && !multiTouchGesture;
            boolean doubleTapNow = false;
            if (tapCandidate && !doubleTap.moved()) {
                doubleTapNow = doubleTap.up(SystemClock.uptimeMillis(),
                        e.getX(), e.getY());
            } else {
                doubleTap.reset();
            }
            swipeTracking = false;
            scrollTracking = false;
            settingsFingers = 0;
            if (settingsPressing) {
                settingsPressing = false;
                ui.removeCallbacks(settingsHold);
            }
            if (doubleTapNow) {
                showQuickPanel();
            }
            return true;
        }
        return super.onTouchEvent(e);
    }

    /** Applies the persisted window selection (Settings screen, onResume). */
    public void setWindowIndex(int idx) {
        setWindow(idx);
    }

    private void setWindow(int idx) {
        if (idx < 0 || idx >= WINDOW_SEC.length || idx == dash.windowIdx) {
            return;
        }
        dash.windowIdx = idx;
        dash.windowSec = WINDOW_SEC[idx];
        // Smooth keys its moving average and decimation
        // bucket on the window (ui/dash/Smooth)
        smoothing.windowSec = dash.windowSec;
        // the ring capacity covers the widest window; only the px-per-second
        // mapping and the visible slice change — Paths rebuild on the next
        // redraw (histDirty), geometry from the fresh computeLayout.
        computeLayout(getWidth(), getHeight());
        histDirty = true;
        invalidate();
    }

    // -------------------------------------------------------------- helpers

    private void updateThinkHold(Snapshot s) {
        boolean thinkingNow = false;
        int slot = -1;
        Snapshot.RequestRow[] reqs = s.requests;
        for (int i = 0; i < reqs.length; i++) {
            if ("thinking".equals(reqs[i].state)) {
                thinkingNow = true;
                if (slot < 0) {
                    slot = reqs[i].slot;
                }
            }
        }
        if (!thinkingNow && reqs.length == 0 && liveActive(s.live)
                && "thinking".equals(s.live.phase)) {
            thinkingNow = true;
        }
        if (thinkingNow) {
            // wall clock, same source as the draw-side compare (user A4
            // sync: one clock for the whole frame pipeline); DebugClock
            // so a frozen fixture freezes the hold too
            thinkHoldUntilMs = DebugClock.nowMs() + 2000L;
            if (slot >= 0) {
                thinkHoldSlot = slot;
            }
        }
    }

}