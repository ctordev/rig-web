package org.rigweb.kiosk.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.kiosk.net.AuthStatus;
import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.sys.BatteryMonitor;
import org.rigweb.kiosk.sys.ClockSkew;
import org.rigweb.kiosk.sys.IdleDimPolicy;
import org.rigweb.kiosk.sys.PerfProbe;
import org.rigweb.kiosk.ui.dash.CardHead;
import org.rigweb.kiosk.ui.dash.ChartLayer;
import org.rigweb.kiosk.ui.dash.DashState;
import org.rigweb.kiosk.ui.dash.CpuPanel;
import org.rigweb.kiosk.ui.dash.DebugClockHook;
import org.rigweb.kiosk.ui.dash.PanelCtx;
import org.rigweb.kiosk.ui.dash.PopupPanels;
import org.rigweb.kiosk.ui.dash.RampLine;
import org.rigweb.kiosk.ui.dash.SpeedPanel;
import org.rigweb.kiosk.ui.dash.GpuPanel;
import org.rigweb.kiosk.ui.dash.Row3Panel;
import org.rigweb.kiosk.ui.dash.Ring;
import org.rigweb.kiosk.ui.dash.Smooth;
import org.rigweb.kiosk.ui.settings.SettingsInput;
import org.rigweb.kiosk.ui.settings.SettingsSections;

import java.util.concurrent.locks.ReentrantLock;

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
 * viewport clock of ticker.ts (SNAP_AHEAD 5 s; constant poll-aware
 * delay, kiosk-perf 0.6.18), heat /
 * temperature ramp lines (heat.ts) drawn from the precomputed Theme LUTs,
 * per-core grid after CpuCores.tsx (10 s window, avgTail border glow).
 * Ring buffers and Paths are preallocated once.
 *
 * Chart bake pipeline (kiosk-perf iteration 3): the heavy work — ceilings,
 * Path rebuild and the series-layer rasterization — runs on ONE worker
 * thread, not in onDraw. A data/geometry change queues a bake request
 * (captured main-thread state, one allocation per request); the worker
 * reads the rings lock-free, rebuilds the paths and rasterizes every
 * series layer into a double-buffered packet, then publishes the packet
 * with a single volatile store. onDraw only adopts the published packet
 * (ceilings into the dash state, anchors) and blits its bitmaps under
 * the viewport slide; a cold start without a packet yet bakes inline so
 * the first frame is never empty. The chrome layers and the legends stay
 * on the main thread (their rasterization is small and their triggers —
 * y-range moves, live values — are draw-time state).
 *
 * The GPU cards show only the GPUs the engine uses (topology.engineDevs,
 * matched by host idx), falling back to the whole host when the set is
 * unknown — the rig-web engineDeviceIndices rule (kiosk REQUIREMENTS 2.1
 * keeps this filter; the web shows every host card).
 */
public class MonitorView extends View implements PanelCtx {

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
    private static final double SNAP_AHEAD_SEC = 5.0;   // ticker.ts SNAP_AHEAD
    /** Lag beyond which the edge catches up at 2x (kiosk-perf 0.6.13):
     *  the one-way crawl has no restoring force, so a gap frozen by a
     *  delay collapse would persist forever; 0.25 s from simulation. */
    private static final double LAG_CATCHUP_SEC = 0.25;
    private static final double LEAD_SEC = 6.0;         // Dashboard.tsx LEAD_SEC
    private static final int MAX_GPU_SERIES = 8;
    private static final double TEMP_YMIN = 20.0;       // Chart yLowerAt=20
    private static final double TEMP_YMAX_AT_LEAST = 75.0; // Chart yMaxAtLeast=75
    private static final int FILL_ALPHA = 0x21;         // styles.css softs: 0.13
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
    // Chart-line / chart-fill Paints: the bake worker owns them while a
    // bake runs (it sets the color per path); the main thread only touches
    // the line stroke width in computeLayout (constructor sets the style
    // once) — a concurrent write during a bake yields one bake with the
    // other width, self-healing on the next request. They also ride into
    // Row3Panel.Inputs; re-enabling SHOW_ROW3 must revisit this sharing
    // (the row would draw with them on the main thread mid-bake).
    private final Paint pChartLine = new Paint(Paint.ANTI_ALIAS_FLAG); // chart lines (stroke)
    private final Paint pChartFill = new Paint(Paint.ANTI_ALIAS_FLAG); // chart area fills
    private final Paint pSoftFill = new Paint(Paint.ANTI_ALIAS_FLAG);   // ledger band fill

    private final DashPathEffect pDash53 = new DashPathEffect(new float[]{5f, 3f}, 0f);
    private final DashPathEffect pDash43 = new DashPathEffect(new float[]{4f, 3f}, 0f);
    /** Smooth sub-pixel slide of the series layers: the hardware canvas
     *  linearly filters the blit, so the 60 Hz viewport crawl stays smooth
     *  instead of stepping whole pixels. The chrome layers blit unfiltered
     *  at their exact float origin (bake and blit share it, round trip is
     *  pixel exact). */
    private final Paint pBlitFilter = new Paint(Paint.FILTER_BITMAP_FLAG);

    /** Vector series paints (kiosk-perf 0.7.0): main-thread-owned so
     *  the worker's bake paints (pChartFill / pChartLine) stay
     *  worker-only while a bake may run. Style/width mirror the bake
     *  paints: fill = AA fill, line = AA stroke at chartStrokeW (set
     *  per draw — the width follows the layout density scale). */
    private final Paint pVecFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pVecLine = new Paint(Paint.ANTI_ALIAS_FLAG);

    // ---------------------------------------------------- offscreen layers

    // Perf (user 2026-12-20, the deferred layer-cache): the chart chrome
    // (y axis grid + tick labels + frame), the legends and the series
    // paths are rasterized into offscreen ARGB bitmaps (ChartLayer) and
    // blitted; a bake runs only when geometry, theme or the data shape
    // changed, so the 60 Hz frame carries drawBitmap blits instead of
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
    // speed charts (2 columns, or 3 with the pcie io column)
    private final ChartLayer[] spdChrome = new ChartLayer[3];
    private final ChartLayer[] spdLegend = new ChartLayer[3];
    private final ChartLayer[] spdSeries = new ChartLayer[3];
    // GPU cards: per visible slot k three plots (util / temp / pcie io)
    private final ChartLayer[] gpuChrome = new ChartLayer[MAX_GPU_SERIES * 3];
    private final ChartLayer[] gpuLegend = new ChartLayer[MAX_GPU_SERIES * 3];
    private final ChartLayer[] gpuSeries = new ChartLayer[MAX_GPU_SERIES * 3];

    // ---------------------------------------------------- bake worker state
    // (kiosk-perf iteration 3) The worker owns everything the series bake
    // touches while it runs: the Paths, the Smooth scratch, the RampLines
    // and the bake Paints (pChartFill / pChartLine). The main thread only
    // touches them in the guarded cold-start fallback (bakeSynchronously),
    // serialized by bakeMutex. Hand-off happens through bakeLock: the
    // request is captured under the lock, so every main-thread write that
    // preceded the request (rings included) is visible to the worker.

    private final Object bakeLock = new Object();
    /** Serializes the bake body between the worker and the main-thread
     *  fallback; tryLock on the main side (never block the draw path). */
    private final ReentrantLock bakeMutex = new ReentrantLock();
    /** Retires the worker thread: bumped on every attach/detach so a
     *  re-attach never runs two workers (the old one exits at its next
     *  epoch check). Main thread only, read by the worker under the lock. */
    private int bakeEpoch;
    /** Latest request slot (bakeLock-guarded); the worker takes it, so a
     *  burst of changes coalesces into one bake with the newest state. */
    private BakeRequest pendingRequest;
    /** The published packet (volatile single-store publication); null
     *  until the first bake completes. Two packets alternate (double
     *  buffering), each owning its own layer set. */
    private volatile BakePacket publishedBake;
    private final BakePacket[] bakePackets = {
            new BakePacket(0), new BakePacket(1) };
    /** Layout epoch (kiosk-perf 0.6.27 §3.5): bumped on every geometry /
     *  theme / strings change (the single convergence point is
     *  invalidateChartLayers). The body blit gate requires
     *  pack.bodyEpoch == layoutEpoch, so a stale body (old layout or old
     *  palette) never blits — transition frames take the inline path. */
    private int layoutEpoch;
    /** The bake worker's draw context (§3.2): own Paint/StringBuilder
     *  clones created once, reused between bakes; the captured request is
     *  swapped in before each bake (bakeMutex serializes). */
    private final BakeCtx bakeCtx = new BakeCtx();
    /** Battery scalars last captured into a BakeRequest and the request
     *  time (the 1 s floor of the battery trigger, §3.6). Main thread
     *  only. */
    private long lastBatBakeMs;
    private int lastCapBatLevel;
    private int lastCapBatDir;
    private int lastCapBatMa;
    private boolean lastCapBatHas;
    /** Timestamp of the last per-tick battery sysfs re-read (the fixed
     *  floor below). Main thread only. */
    private long lastBatRefreshMs;
    /** Fixed floor between body rebakes caused by battery scalar changes
     *  (design §3.6, user-approved option A): the raw mA reading is noisy
     *  read-to-read, so a trigger on any change would storm the worker. */
    private static final long BAT_REBAKE_FLOOR_MS = 1000L;
    /** Fixed floor between the per-tick battery sysfs re-reads (kiosk-perf
     *  cycle 1): a per-tick refreshAsync woke the battery worker 30
     *  times/s and took its lock on the main thread each tick, while every
     *  consumer is coarser — the badge text re-bakes on the 1 s floor
     *  above and lowPower() flips on a minutes-scale threshold. A fixed
     *  floor is a fixed mode, not an adaptive rate. */
    private static final long BAT_REFRESH_FLOOR_MS = 1000L;
    /** The think-hold expiry was announced (design §3.7): set when
     *  tickOnce sees the deadline pass, reset when a new hold is set. */
    private boolean thinkHoldFired;
    /** Generation of the packet the main thread last finished drawing
     *  (frame-ack for the worker's double-buffer guard; see ackFrame). */
    private volatile int frameAckGen = -1;
    /** The packet adopted by the CURRENT frame (set in onDraw; the blits
     *  read it, so a mid-frame publish cannot tear the frame). */
    private BakePacket framePacket;
    /** Generation of the packet the last frame drew (frame-skip check in
     *  the eco ticker: a publish while the ticker idles must wake it). */
    private int lastDrawnGen = -1;

    /** Bound of the worker's wait for a frame ack before it rewrites the
     *  other layer set (awaitTargetFree); on timeout it proceeds — the
     *  worst case is one garbled chart frame, fixed by the next publish. */
    private static final long BAKE_TARGET_FREE_WAIT_MS = 300L;

    /** One bake request: the main-thread state a bake needs, captured
     *  when the data or the geometry changed (one allocation per request,
     *  coalescing — the latest wins). Handed to the worker through
     *  bakeLock, so every captured field is safely published. */
    private static final class BakeRequest {
        /** Viewport edge at request time; the worker anchors the paths
         *  there (== histAnchor) and derives viewLeft from it. */
        double viewEdge;
        double windowSec;
        // speed charts
        int spdChartN;
        float spdPxPerSec;
        /** layer width per chart (plot width); the bitmap margin is added
         *  by ensureSeries. */
        final float[] spdPlotW = new float[3];
        final float[] spdPlotH = new float[3];
        /** decimation bucket width per chart (the wrapper width the web
         *  passes as clientWidth — same value the old rebuild used). */
        final float[] spdPlotWpx = new float[3];
        /** plot left edge per chart: the old bake translate was
         *  (plotX + X) - plotX + margin — float rounding makes the plotX
         *  round trip visible at the sub-ulp level, so the worker carries
         *  the exact value to keep the baked pixels bit-identical. */
        final float[] spdPlotX = new float[3];
        // GPU charts (selection copied: the main thread may re-select while
        // the worker bakes; the copy keeps one bake consistent)
        int gpuSelCount;
        final int[] gpuSel = new int[MAX_GPU_SERIES];
        float gpuPxPerSec;
        float gpuPlotW;        // util layer width (charts column minus the
                               // gutter — uniform across cards)
        float gpuPlotWpx;      // decimation bucket width (charts column)
        float gpuPlotHUtil;
        float gpuPlotHTemp;
        /** temp layer width per slot: the temp column widens to the full
         *  charts width on cards without a PCIe source (drawGpuCards'
         *  tempW), so it varies per card. */
        final float[] gpuTempW = new float[MAX_GPU_SERIES];
        /** pcie layer width per slot; 0 where the card has no PCIe source
         *  (the panel does not blit the chart there). */
        final float[] gpuPcieW = new float[MAX_GPU_SERIES];
        /** plot left edge per GPU chart slot (k * 3 + kind); see spdPlotX. */
        final float[] gpuPlotX = new float[MAX_GPU_SERIES * 3];
        // theme-derived bake colors (captured at request time; the wash
        // LUTs are copied, not referenced: applyTheme rewrites the view's
        // arrays in place and a theme switch mid-bake would otherwise mix
        // old and new tones into one baked layer)
        int fillGreen;
        int fillCyan;
        int lineOk;
        int lineCyan;
        int lineWarn;
        int[] heatLut;
        int[] tempLut;
        /** wash LUT copies owned by the request (see the fill-site copy). */
        final int[] heatFill = new int[Theme.LUT_STEPS];
        final int[] tempFill = new int[Theme.LUT_STEPS];
        /** chart line stroke width at request time (kiosk-perf 0.6.27:
         *  the worker sets the bake Paint from the capture —
         *  computeLayout does not touch it while a bake may run). */
        float chartStrokeW;
        // ---- body bake capture (kiosk-perf 0.6.27 design §6.1): the
        // main-thread state the body rasterization reads; everything the
        // worker needs is here, the worker never touches the facade's
        // live draw resources ----
        /** DebugClock.nowMs() at request time: the worker never reads
         *  the clock (§6.4 rule 1). */
        long nowMs;
        /** The immutable theme reference (final fields — safe to share). */
        Theme themeRef;
        /** cpuAvgLive at request time (the CPU strip load). */
        double cpuAvg;
        // battery scalars (the live BatteryMonitor is main-thread only)
        int batLevel;
        int batDir;
        int batMa;
        boolean batHas;
        // speed badge (refreshSpeedBadge, main thread only; String is
        // immutable — reference safe)
        String speedBadgeText;
        int speedBadgeTone;
        // think / error lamps
        long thinkHoldUntil;
        int thinkHoldSlot;
        int errors120;
        // banner decision (captured by value: the backgrounds are written
        // in place by applyTheme)
        boolean bannerActive;
        int bannerType;
        int bannerErrBg;
        int bannerWarnBg;
        // badge pill tones (applyTheme writes them in place — strictly by
        // value)
        int bOkBg;
        int bOkFg;
        int bOkBd;
        int bWarnBg;
        int bWarnFg;
        int bWarnBd;
        int bErrBg;
        int bErrFg;
        int bErrBd;
        int bInfoBg;
        int bInfoFg;
        int bInfoBd;
        int bDimBg;
        int bDimFg;
        int bDimBd;
        // body size + snapshot (the snapshot is immutable per generation:
        // the parser creates a new object per poll)
        int contentW;
        int contentH;
        boolean hasSnapshot;
        Snapshot snapshot;
        /** The layout epoch this request was captured at; the packet
         *  carries it to the blit gate (§3.5). */
        int layoutEpoch;
    }

    /** One series slot's vector form (kiosk-perf 0.7.0): packet-owned
     *  copies of the worker's built paths, pre-offset into bitmap-local
     *  coordinates (the bake translate) so the main thread draws them
     *  under the same clip + translate as the bitmap blit and the two
     *  channels land pixel-identical. Plain slots use line/fill/mean;
     *  ramp slots use the per-bucket arrays (allocated on first ramp
     *  bake). Worker-owned while not published (the packet double-buffer
     *  guard covers the paths exactly like the bitmaps). */
    private static final class VecSeries {
        final Path line = new Path();
        final Path fill = new Path();
        final Path mean = new Path();
        /** true = ramp slot: draw the bucket arrays with the LUT colors
         *  instead of the plain line/fill/mean triple. */
        boolean ramp;
        Path[] rampLine;
        Path[] rampFill;
        /** non-empty bucket masks (bit b = bucket b has ink), written by
         *  the worker together with the copied paths: drawVecRamp skips
         *  the empty buckets' drawPath recording instead of paying it
         *  for nothing (pixels identical — an empty path draws nothing). */
        int rampMaskLine;
        int rampMaskFill;
    }

    /** One published bake generation: the worker fills it completely,
     *  then publishes it with a single volatile store; onDraw and the
     *  blits only read it. Two packets alternate, each owning its own
     *  layer set — the worker rewrites a set only after the frame-ack
     *  guard, so a published packet's bitmaps are immutable while they
     *  are the current frame's source. */
    private static final class BakePacket {
        final int gen;
        /** viewLeft at bake time: the slide origin (d = (viewLeft - it)). */
        double viewLeft;
        /** histAnchor at bake time (== the request's viewEdge). */
        double anchor;
        // ceilings the worker computed (recomputeCeilings moved off the
        // main thread); onDraw copies them into the dash state the chrome
        // blits read.
        double ansYMax;
        double preYMax;
        double pcieYMax;
        final double[] gpuTempYMin = new double[MAX_GPU_SERIES];
        final double[] gpuTempYMax = new double[MAX_GPU_SERIES];
        final double[] gpuPcieYMax = new double[MAX_GPU_SERIES];
        // baked series layers (worker-owned while not published)
        final ChartLayer[] spdSeries = new ChartLayer[3];
        final ChartLayer[] gpuSeries = new ChartLayer[MAX_GPU_SERIES * 3];
        // vector series (kiosk-perf 0.7.0): packet-owned copies of the
        // built paths for the main thread to draw directly on devices
        // whose GL replay snaps the blit channel (vectorSeries). Slots
        // mirror spdSeries / gpuSeries; null = never baked.
        final VecSeries[] spdVec = new VecSeries[3];
        final VecSeries[] gpuVec = new VecSeries[MAX_GPU_SERIES * 3];
        // the body bitmap (kiosk-perf 0.6.27 §3.1/§3.8): the whole
        // dashboard content (banner + cpu + speed + gpu + footer) in
        // content coordinates, rasterized once per generation before the
        // volatile store; recreated on a size change (the ChartLayer.ensure
        // pattern — the old bitmap goes to GC, no recycle). bodyEpoch is
        // the request's layout epoch: the blit gate compares it with the
        // live layoutEpoch (§3.5).
        Bitmap bodyBmp;
        Canvas bodyCnv;
        int bodyEpoch = -1;
        boolean bodyValid;

        BakePacket(int gen) {
            this.gen = gen;
        }
    }

    // theme-derived colors (rebuilt on theme switch only)
    private int cFillGreen;
    private int cFillCyan;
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
    private String procsBadgeTpl;      // processes badge template: shown of top (total)
    private String swapBadgeTpl;       // RAM swap-warning badge template
    private String totalBadgeTpl;

    private String unitGib;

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
    // measured widths; the draw resources arrive per draw through
    // PanelCtx (kiosk-perf 0.6.27)
    private final CpuPanel cpuPanel = new CpuPanel();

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

    // DPI-aware popup-panel geometry resolver (batch K4, user feedback
    // 2026-12-25: the settings-screen control scaling applied to the
    // two dashboard popup panels): computes every panel dimension into
    // its own fields, computeLayout copies them into the cached fields
    // below; unit-testable outside the View (ui/dash/PopupPanels).
    private final PopupPanels popupPanels = new PopupPanels();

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
    /** Panel-internal text size (px) for the pill labels: the
     *  density-floor legibility scale, NOT the global fLabel (batch
     *  K4 — only the two popup panels carry it). */
    private float navTextSize;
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
    /** K16/K17: the triple tap raises the nav panel — the exact
     *  action the horizontal swipe uses (user decision 2026-12-26,
     *  revised after the live test: Settings stays reachable through
     *  the panel's own settings button). It watches the same
     *  qualifying-tap stream as the double tap from the side — the
     *  double tap keeps its exact behaviour. */
    private final TripleTapDetector tripleTap;
    private float quickPanelX;
    private float quickPanelY;
    private float quickPanelW;
    private float quickPanelH;
    private float quickSliderX;
    private float quickSliderW;
    private float quickSliderCy;
    private float quickTrackH;
    private float quickThumbR;
    /** Thumb ring stroke width (px) — panel geometry, carries uC
     *  (batch K4): the old inline max(2, 2u) was a raw px ratio. */
    private float quickThumbRingW;
    /** Slider touch band HALF-extent (px) around the track centre —
     *  the thumb's hit area; resolved in PopupPanels with physical
     *  floors keeping the full band >= 32 dp (batch K4). */
    private float quickSliderBand;
    private float quickBtnX;
    private float quickBtnY;
    private float quickBtnSize;
    private float quickGlyphCx;
    private float quickGlyphCy;
    private float quickGlyphSize;
    /** Live slider value in percent (Prefs-synced on show, updated by
     *  the drag); the draw path only ever reads this field. */
    private int quickBrightPct = -1;

    // K14 #56b / K17: the settings gear chip (user decision
    // 2026-12-26, revised after the live test): resolved in
    // computeLayout into the cached fields below (zero allocations in
    // the draw path); drawn AND hit-testable in the WAITING branch
    // only — gearChipActive is the single shared gate both the draw
    // site and the ACTION_DOWN hit-test read.
    private float gearX;
    private float gearY;
    private float gearSize;
    private final float[] gearRect = new float[3];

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
    /** Scroll-indicator tint (drawScrollIndicator); theme-derived. */
    private int cScrollbar;

    // banner strip: space reserved only while a banner is active (the
    // layout re-computes on the transition, so the CPU bar sits at the
    // very top in the common case — user decision 2026-12-20)
    private boolean bannerActive;
    private float bannerX;
    private float bannerY;
    private float bannerW;
    private float bannerH;

    // battery current column availability of the last computed layout:
    // the flip re-computes the layout so the load bar grows into the
    // freed space (or gives it back) — user request 2026-12-23
    private boolean lastBatCurrent;

    // K22 B: the auth chip column of the ЦП strip — reserved only while
    // the server answers enabled=true (web AuthChip semantics: hidden
    // when disabled or unknown); the flip re-computes the layout like
    // the battery column above. The cached label rebuilds only when the
    // polled state or the language changes, never per frame; the chip
    // itself draws on the main thread over the baked strip
    // (drawAuthChip), the bake worker never sees the live auth state.
    private boolean authChipActive;
    private boolean authChipAuthed;
    private String authChipName;
    private String authChipLabel;
    private String authSignedInTpl;
    private String strAuthNotSignedIn;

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
    /** Chart line stroke width (computeLayout derives it from u). The
     *  bake worker sets the bake Paint from the captured request
     *  (kiosk-perf 0.6.27: computeLayout no longer touches the bake
     *  Paint, so the stroke width cannot race an in-flight bake); the
     *  initializer mirrors the constructor width until the first
     *  computeLayout. */
    private float chartStrokeW = 1.5f;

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
    // draw code; the layer bakes and chrome stay with the facade, the
    // draw resources arrive per draw through PanelCtx
    private final GpuPanel.Strings gpuStrings = new GpuPanel.Strings();
    private final GpuPanel gpuPanel = new GpuPanel(new GpuPanel.Inputs(
            rGpuUtil, rGpuTemp, rGpuPcie, pGpuUtilRamp, pGpuTempRamp,
            pGpuPcieLine, pGpuPcieFill, gpuChrome, gpuLegend, gpuSeries,
            cHeatFill, cTempFill, dash, gpuStrings));
    // speed panel (wave A step 6): the speed card interior; the layer
    // bakes and chrome stay with the facade (shared with the GPU row),
    // the draw resources arrive per draw through PanelCtx
    private final SpeedPanel.Strings speedStrings = new SpeedPanel.Strings();
    private final SpeedPanel speedPanel = new SpeedPanel(new SpeedPanel.Inputs(
            rAnsPlot, rAnsMean, rPrePlot, rPcie, rPcieMean, pAnsLine,
            pAnsFill, pAnsMeanLine, pPreLine, pPreFill, pPcieLine, pPcieFill,
            pPcieMeanLine, spdChrome, spdLegend, spdSeries, dash, gpuPanel,
            speedStrings));

    private double histAnchor;        // epoch seconds the Paths are anchored to
    private double lastPointTs;       // newest buffered point (dedupe + frontier)

    // viewport clock (ticker.ts stepEdge): the right edge crawls toward
    // target = now - data-driven delay (see stepViewEdge); 0 = not
    // synced yet.
    private double viewEdge;
    private long viewEdgeAtMs;
    /** Device-vs-rig clock offset estimator (kiosk-perf 2026-12-24): the
     *  edge target is corrected into the points' rig epoch, so a skewed
     *  device clock no longer shifts the whole window (measured: SM-T210
     *  ran 5 s behind the rig -> dashboard showed ~6 s old data). Fed
     *  from setSnapshot, read by stepViewEdge — main thread only. */
    private final ClockSkew clockSkew = new ClockSkew();
    /** Perf (user 2026-12-20): frame bookkeeping so the 5 Hz ticker can
     *  skip frames when nothing moved/changed (see chartTick). */
    private double lastDrawnEdge;
    private long drawnSec = -1;
    private double viewRight;
    private double viewLeft;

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

    /** K14 #56a: the NO CONNECTION plate hold (user decision
      *  2026-12-26 — the second settings affordance next to the gear
      *  chip). Armed while a stationary press rests on the banner
      *  plate rect; the lift, a movement past the gesture gate or a
      *  second finger disarm it, so the double tap stays a
      *  two-stationary-taps gesture. */
    private boolean bannerHoldPressing;
    private final Runnable bannerHold = new Runnable() {
        @Override
        public void run() {
            // re-check the plate at fire time: a recovery during the
            // press hides it and the hold must not fire on stale
            // geometry
            if (bannerHoldPressing && connectionErrors >= 2
                    && navListener != null) {
                bannerHoldPressing = false;
                // the fired hold owns this press: swipeTracking false
                // takes the lift out of the tap candidate, so it never
                // pairs into a quick-panel double tap
                swipeTracking = false;
                navListener.onOpenSettings();
            }
        }
    };

    /** K14 #8: the hold movement-gate anchors — the position every
      *  pointer had when it went down, captured BEFORE any ACTION_DOWN
      *  branch (the quick/nav panel early returns would leave the
      *  shared downX/downY stale). A three-finger grip on the glass
      *  opens Settings only while the fingers stay put: any pointer
      *  moving past the gesture arbitration threshold disarms the
      *  holds. Ten slots cover every pointer count these devices see. */
    private final float[] holdAnchorX = new float[10];
    private final float[] holdAnchorY = new float[10];

    // -------------------------------------------------------------- tickers

    /** Chart glide ticker. Economy mode (user decision 2026-12-20,
     *  refinement: «у графиков пропала плавность; применять экономный
     *  режим только при батарее ниже 30 % И разряде»): 5 Hz + frame-skip
     *  (edge >= 1 px, fresh data, or a second tick — the LOADING pill /
     *  staleness banner / mA text are second-granular) ONLY while
     *  discharging below LOW_BATTERY_PCT; every other state (mains,
     *  discharge >= 30 %) gets the original 60 Hz full redraw. The state
     *  is re-read on every tick — the pack current AND the charge level
     *  come from the sysfs re-read in BatteryMonitor.refreshAsync()
     *  (user bug 2026-12-21: the broadcasts fire only on level/plug
     *  changes, so a broadcast-only reading froze the mA text at the last
     *  broadcast value and the level at the last broadcast percent), while
     *  the sticky ACTION_BATTERY_CHANGED broadcast keeps owning only the
     *  status/plug direction hint (hintDir) for the zero-reading case.
     *  So plugging in or a level rise restores full smoothness within
     *  one tick — no listener; the per-tick sysfs reads run on the
     *  BatteryMonitor daemon worker (kiosk-perf iteration 2), so the main
     *  thread does no file I/O here and reads the results from volatile
     *  fields (at most one tick stale). Stops while the
     *  window is not visible; it is the only ticker and also drives those
     *  timers; the engine-idle dim policy rides the same tick
     *  (IdleDimPolicy#tick). */
    /** Handler kickoff delay for the glide ticker (kiosk-perf 0.6.22).
     *  Full mode does NOT ride this timer anymore: the 0.6.21 TICK ring
     *  measured postDelayed(17) delivering at 34.0/34.8 ms avg on the
     *  two test devices (exactly 2x, kernel timers ruled out — HRTIMER
     *  1 ns on the tablet), capping the crawl at ~29 fps. The full-mode
     *  glide now runs on Choreographer.postFrameCallback — the vsync-fd
     *  path every Android animation uses — one tick per scanline. The
     *  constant remains the one-shot kickoff delay of startChartTick
     *  and the eco hand-off target base (GLIDE_ECO_MS below). */
    private static final long GLIDE_FULL_MS = 17L;
    private static final long GLIDE_ECO_MS = 200L;

    /** Full-mode glide draws every Nth vsync callback (kiosk-perf
     *  0.6.26). The 0.6.25 stack sampler found the tablet's hidden
     *  CPU: on Android 4.4 HWUI draws on the MAIN thread (the
     *  RenderThread split arrived in 5.0 / API 21) — after onDraw
     *  records the display list (5.4 ms), the main thread replays the
     *  whole dashboard through GL (GLES20Canvas.nDrawDisplayList, ~50%
     *  of samples, the 2013 Vivante driver) plus eglSwapBuffers:
     *  ~15-17 ms total, over the 16.7 ms budget. The callback then
     *  runs ~half a vsync late (vslag p90 15.5) and misses ~every 4th
     *  slot — the visible judder. (The phone runs a modern
     *  RenderThread: its main thread only records — nativePollOnce is
     *  its top frame, 2.1 ms lag, clean 60 fps.) Halving the draw rate
     *  fits recording + replay + swap in a 33.4 ms budget with ~2x
     *  headroom; the crawl speed is unaffected (stepViewEdge is
     *  wall-clock driven). N follows the SDK level, not a setting:
     *  pre-Lollipop HWUI replays on the main thread, so those devices
     *  halve; Lollipop+ have the RenderThread and keep 60 Hz. A fixed
     *  per-device mode chosen by measurement — not an adaptive rate.
     *  kiosk-perf 0.7.1: the divider became a settings row (draw rate):
     *  авто = the measured SDK gate (30 Hz pre-Lollipop — its GL replay
     *  snaps the blit channel to whole pixels, so the sub-pixel crawl
     *  rides the vector series draw — and 60 Hz Lollipop+); the two
     *  pills force 10/30 on every device and suppress the battery eco
     *  hand-off. Re-read on resume through applySettingsOverrides(). */
    private int glideDivider = 1;
    /** false while a manual draw-rate pill overrides the battery eco
     *  hand-off (kiosk-perf 0.7.1). */
    private boolean ecoAllowed = true;
    /** Series draw channel (settings row «Отрисовка серий», kiosk-perf
     *  0.7.1 over the 0.7.0 SDK gate): true = the main thread draws the
     *  packet's pre-offset paths (the geometry channel glides sub-pixel
     *  on the tablet replay), false = the bitmap blit (the GLES3 phones
     *  filter float origins smoothly and the blit is the cheaper draw).
     *  Volatile: the bake worker reads it while the main thread re-reads
     *  the setting on resume. */
    private volatile boolean vectorSeries;
    /** Economy glide flag; true only in eco mode (see BatteryMonitor#lowPower). */
    private boolean lowPowerMode;
    /** Full-mode glide callback (kiosk-perf 0.6.22): one tick per vsync
     *  on the Choreographer path — independent of handler-timer
     *  delivery, which the 0.6.21 TICK ring measured at 2x the
     *  requested delay on both test devices (34 ms for postDelayed(17)). */
    private final Choreographer.FrameCallback glideFrame =
            new Choreographer.FrameCallback() {
        /** Delivered-callback counter for the glide divider (0.6.26):
         *  counts delivered callbacks, so a skipped vsync stretches the
         *  phase instead of stacking draws. */
        private int drawCounter;

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!chartRunning) {
                return;
            }
            // 0.6.23 diag: the vsync grid as delivered (frame-time stamp)
            PerfProbe.vsync(frameTimeNanos);
            // 0.6.24 diag: how late we run this callback vs its stamp
            PerfProbe.vsyncLag(frameTimeNanos);
            drawCounter++;
            if (drawCounter >= glideDivider) {
                drawCounter = 0;
                tickOnce();
            }
            if (getWindowVisibility() != VISIBLE) {
                chartRunning = false;
            } else if (lowPowerMode) {
                // eco took over: hand the glide to the slow handler timer
                ui.postDelayed(chartTick, GLIDE_ECO_MS);
            } else {
                Choreographer.getInstance().postFrameCallback(this);
            }
        }
    };
    /** Kickoff + eco ticker: one tick via the handler timer, then hand
     *  off — eco keeps the timer (battery first), full mode moves to
     *  the vsync path (0.6.22). */
    private final Runnable chartTick = new Runnable() {
        @Override
        public void run() {
            tickOnce();
            if (getWindowVisibility() != VISIBLE) {
                chartRunning = false;
            } else if (lowPowerMode) {
                ui.postDelayed(this, GLIDE_ECO_MS);
            } else {
                Choreographer.getInstance().postFrameCallback(glideFrame);
            }
        }
    };

    /** One glide tick: edge step, async state refresh and the draw
     *  (unconditional in full mode, conditional in eco). Shared by the
     *  handler-timer ticker (kickoff + eco) and the Choreographer frame
     *  callback (full mode). */
    private void tickOnce() {
        // 0.6.23 diag: body-duration span (TICKB) — the tick cost that
        // was invisible inside the TICK interval ring
        final boolean perf = PerfProbe.hooksOn();
        final long perfT0 = perf ? System.nanoTime() : 0L;
        // temporary perf probe (kiosk-perf): one volatile read per
        // tick while disabled, a 5 s logcat dump while enabled
        // (toggle file /data/local/tmp/rigweb-kiosk-perf)
        PerfProbe.maybeDump(DebugClock.nowMs());
        // kiosk-perf 0.6.21 diag: the real tick interval (the timer
        // delivery check; TICK ~17 ms verifies the Choreographer path);
        // no-op while the flag is off
        PerfProbe.tickerTick();
        // wall clock through DebugClock: the pixel-diff fixtures freeze
        // it (refactor plan §4.4.2); the default path is the platform
        // clock, one field read per tick
        final long nowMs = DebugClock.nowMs();
        // Battery re-read on the fixed 1 s floor (kiosk-perf cycle 1):
        // the reads stay on the BatteryMonitor daemon worker (user bug
        // 2026-12-21: broadcasts fire only on level/plug on this board,
        // so the sysfs re-read keeps the mA text and the level moving
        // between broadcasts); broadcasts refresh at once through
        // BatteryMonitor.update, the tick keeps the values fresh on the
        // floor — coarser than every consumer of them.
        if (nowMs - lastBatRefreshMs >= BAT_REFRESH_FLOOR_MS) {
            lastBatRefreshMs = nowMs;
            battery.refreshAsync();
        }
        // Engine-idle dim: evaluates the 60 s idle streak and runs
        // the 2 s fade / instant wake on the same tick (main thread,
        // no locking; kiosk-only, no-op otherwise).
        idleDim.tick();
        stepViewEdge(nowMs);
        // body rebake triggers (kiosk-perf 0.6.27 §3.6/§3.7): the
        // battery scalars with a fixed 1 s floor (the raw mA reading is
        // noisy read-to-read, a trigger on any change would storm the
        // worker), and the think-hold expiry edge (the chip dims by the
        // clock even when the rig went silent right after a thinking
        // snapshot). Both cheap: a few scalar reads per tick.
        if (snapshot != null
                && nowMs - lastBatBakeMs >= BAT_REBAKE_FLOOR_MS
                && (battery.levelPct() != lastCapBatLevel
                        || battery.stateDir() != lastCapBatDir
                        || battery.currentMa() != lastCapBatMa
                        || battery.hasCurrent() != lastCapBatHas)) {
            requestBake();
        }
        if (thinkHoldUntilMs > 0 && !thinkHoldFired
                && nowMs >= thinkHoldUntilMs) {
            thinkHoldFired = true;
            requestBake();
        }
        // temporary perf probe (kiosk-perf): the visible gap between
        // the curve end and the drawn edge (latency-chain audit)
        if (PerfProbe.hooksOn() && lastPointTs > 0) {
            PerfProbe.edgeGap((viewEdge - lastPointTs) * 1000.0);
        }
        lowPowerMode = ecoAllowed && battery.lowPower();
        // one battery source for both the glide mode and the poll floor
        RigClient.setEcoPollFloor(lowPowerMode);
        if (!lowPowerMode) {
            invalidate();              // full smoothness, one frame per vsync
        } else {
            boolean need = histDirty;
            if (!need) {
                // the bake worker published a new packet while the
                // ticker idled: draw it even when nothing else moved
                BakePacket pub = publishedBake;
                need = pub != null && pub.gen != lastDrawnGen;
            }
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
        if (perf) {
            PerfProbe.tickBody(System.nanoTime() - perfT0);
        }
    }

    private boolean chartRunning;

    /** Advances the viewport edge toward the crawl target (ticker.ts
     *  stepEdge); extracted from onDraw so the ticker can step the edge
     *  WITHOUT drawing (the frame-skip decision needs the new position).
     *  Capped 0.5 s per call; a gap > SNAP_AHEAD snaps, a backwards
     *  frontier re-anchors, a stalled feed crawls on at the constant 1x
     *  rate (kiosk-perf 0.6.18). */
    private void stepViewEdge(long nowMs) {
        // Constant poll-aware delay (kiosk-perf 0.6.18): delay =
        // poll/2 + 0.25 s clamped to [0.4, 1.0] — fixed within a
        // session, so the target advances at EXACTLY 1x wall speed and
        // the crawl speed is constant by construction (the 0.6.1
        // architecture the user confirmed smooth). The reactive stack of
        // 0.6.12-0.6.17 (age EMA + slew limiter) could not hold the
        // offset steady on a bursty feed: every wobble of the wanted
        // offset became a speed wave — the 0.6.16 probe measured 0.75x/
        // 1x/2x plateaus, after the 0.6.17 EMA slowdown still 0.75-1.26
        // waves. Poll/2 matches the mean age of the poll sawtooth, so
        // the newest points land at the edge like the EMA did — at a
        // fixed delay. Without data the edge holds; the first step after
        // the first point snaps.
        if (lastPointTs <= 0) {
            return;
        }
        double probePrevEdge = viewEdge;   // perf-probe: pre-step edge
        // rig-epoch offset: the estimated clock offset (clockSkew, 0
        // until the first snapshot arrives) plus the constant delay.
        // Skew moves in small discrete steps; each step shifts the
        // target POSITION (absorbed by the proportional catch-up), the
        // speed between steps stays exactly 1x.
        double pollSec = Prefs.pollMs(getContext()) / 1000.0;
        double delaySec = Math.min(Math.max(pollSec * 0.5 + 0.25, 0.4), 1.0);
        double wanted = clockSkew.skewSec() + delaySec;
        if (viewEdgeAtMs == 0) {
            viewEdgeAtMs = nowMs;
        }
        long stepMs = nowMs - viewEdgeAtMs;
        if (stepMs < 0) {
            stepMs = 0;   // clock step backwards: hold the edge
        }
        double target = nowMs / 1000.0 - wanted;
        double probeLagMs;
        if (viewEdge == 0 || target < viewEdge - SNAP_AHEAD_SEC
                || target - viewEdge > SNAP_AHEAD_SEC) {
            probeLagMs = (target - viewEdge) * 1000.0;   // snap jump
            viewEdge = target;             // first sync / re-anchor / snap
            viewEdgeAtMs = nowMs;
        } else {
            // Catch-up crawl (kiosk-perf 0.6.17): the edge only moves
            // forward (A4), so a lag opened by an offset transient must
            // still close — but the 0.6.13 bang-bang (1x, or 2x past
            // LAG_CATCHUP_SEC) stepped the crawl speed at the threshold
            // and the 0.6.16 probe caught those steps as 2.0x spikes in
            // the speed ring. The multiplier now scales linearly with
            // the lag (1x at zero lag, 2x at LAG_CATCHUP_SEC, capped
            // beyond): the speed changes continuously. With the constant
            // offset (0.6.18) the lag only opens on skew steps and snap
            // re-anchors, so the crawl runs at exactly 1x between them.
            double lag = target - viewEdge;
            probeLagMs = lag * 1000.0;
            double mult = 1.0
                    + Math.min(Math.max(lag, 0.0) / LAG_CATCHUP_SEC, 1.0);
            double dt = Math.min(stepMs / 1000.0 * mult, 0.5);
            viewEdgeAtMs = nowMs;
            if (viewEdge < target) {
                viewEdge = Math.min(viewEdge + dt, target);
            }
        }
        // temporary perf probe (kiosk-perf smoothness dig): the actual
        // crawl speed (x realtime), the lag to target and the delay
        // estimate — the time-resolved edge motion the position rings
        // cannot show. speedTail in the dump makes the wave shape visible.
        if (PerfProbe.hooksOn() && probePrevEdge != 0 && stepMs > 0) {
            PerfProbe.edgeMotion(
                    (viewEdge - probePrevEdge) / (stepMs / 1000.0),
                    probeLagMs, wanted * 1000.0);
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
        // vector series line (kiosk-perf 0.7.0): stroke like the bake
        // paint; the width rides chartStrokeW per draw
        pVecLine.setStyle(Paint.Style.STROKE);
        // settings-driven draw behaviour (kiosk-perf 0.7.1): the glide
        // divider and the series channel resolve here, once per view
        applySettingsOverrides();
        pText.setTextAlign(Paint.Align.LEFT);

        // Double-tap detection (quick panel, user feature 2026-12-21):
        // the device-calibrated touch slop is the tap tolerance; the
        // second tap of the pair may land twice as far from the first.
        ViewConfiguration vc = ViewConfiguration.get(context);
        doubleTap = new DoubleTapDetector(DOUBLE_TAP_TIMEOUT_MS,
                vc.getScaledTouchSlop(), vc.getScaledTouchSlop() * 2f);
        // Triple-tap detection (K16/K17, user decision 2026-12-26):
        // the third stationary tap raises the nav panel (the swipe's
        // action); the inter-tap radius is resolved once from the
        // display density, like the touch slop.
        tripleTap = new TripleTapDetector(TripleTapDetector.TRIPLE_WINDOW_MS,
                TripleTapDetector.radiusPx(
                        context.getResources().getDisplayMetrics().density));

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
        // K22 B: the auth chip strings (the batch keeps every new string
        // in strings_settings.xml; the keys keep the dash_ prefix)
        authSignedInTpl = context.getString(R.string.dash_auth_signed_in);
        strAuthNotSignedIn =
                context.getString(R.string.dash_auth_not_signed_in);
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
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        // 0.6.25 diag: the stack sampler's target (probe-only)
        PerfProbe.setSampledThread(Thread.currentThread());
        startChartTick();
        battery.register(getContext());
        startBakeWorker();
    }

    @Override
    protected void onDetachedFromWindow() {
        ui.removeCallbacks(chartTick);
        Choreographer.getInstance().removeFrameCallback(glideFrame);
        ui.removeCallbacks(settingsHold);
        ui.removeCallbacks(bannerHold);
        ui.removeCallbacks(navHide);
        ui.removeCallbacks(quickHide);
        chartRunning = false;
        stopBakeWorker();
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
            // Wake gap (user bug 2026-12-26 / backlog #49): the full-mode
            // tick rides vsync, which the display stops while it is off,
            // so the battery values can age across a screen-off; re-read
            // on wake instead of waiting for the first tick + the 1 s bake
            // floor. Coalesced by the battery workers, main never blocks.
            battery.refreshAsync();
            hideNavPanel();
            hideQuickPanel();
            // The rig callback kept feeding the rings while the window
            // was hidden (bake requests were skipped then): one re-bake
            // on return. histDirty also covers the frame-skip and the
            // cold-start fallback paths.
            markDataDirty();
        }
    }

    private void startChartTick() {
        if (!chartRunning) {
            chartRunning = true;
            ui.removeCallbacks(chartTick);
            ui.postDelayed(chartTick, GLIDE_FULL_MS);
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
        // reset the viewport clock (first sync re-anchors); the 30 s
        // means ride the server ring now (offload wave) — no client sum
        // state
        viewEdge = 0;
        viewEdgeAtMs = 0;
        for (int i = 0; i < points.length; i++) {
            seedPoint(points[i]);
        }
        Ring ref = rLoad1;
        lastPointTs = ref.count > 0 ? lastTs(ref) : 0.0;
        // a bake in flight may still read the rings being re-seeded; the
        // request below re-bakes after the seed lands (one transient
        // stale publish on recovery, self-healing)
        markDataDirty();
        invalidate();
    }

    public void setSnapshot(Snapshot s) {
        snapshot = s;
        // Idle-dim feed: a successful poll refreshes the hold-back
        // anchor (rig stale/stage-2) and the activity source; the
        // ticker evaluates (IdleDimPolicy).
        idleDim.onSnapshot(s);
        if (s != null) {
            // temporary perf probe (kiosk-perf): data-to-pixel latency
            // anchor — when the newest snapshot gets applied; the age is
            // the data age in device time (freshness+transport+poll phase
            // + clock skew), the arrival period lands in the ARR ring
            if (PerfProbe.hooksOn()) {
                PerfProbe.snapshotApplied(System.nanoTime(),
                        DebugClock.nowMs() / 1000.0 - s.ts);
            }
            // clock-skew estimate: age of the newest data in device time
            // feeds the running minimum (see ClockSkew); the edge target
            // in stepViewEdge rides the corrected clock
            clockSkew.observe(DebugClock.nowMs(), s.ts);
            errors120 = countErrors120(s);
            refreshStatus(s);
            refreshSpeedBadge(s);
            refreshBadgeCounts(s);
            appendLivePoint(s);
            boolean pcieChanged = gpuPanel.onSnapshot(s, this);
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
        // the cached auth chip label was formatted in the old language:
        // invalidate the change keys so refreshAuthChip rebuilds it in
        // the new one (the computeLayout below picks the new width up)
        authChipActive = false;
        authChipName = null;
        refreshAuthChip();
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
        cFillGreen = Draw.withAlpha(theme.ok, FILL_ALPHA);
        cFillCyan = Draw.withAlpha(theme.cyan, FILL_ALPHA);
        for (int i = 0; i < Theme.LUT_STEPS; i++) {
            cHeatFill[i] = Draw.withAlpha(theme.heatLut[i], theme.heatFillAlpha);
            cTempFill[i] = Draw.withAlpha(theme.tempLut[i], theme.heatFillAlpha);
        }
        cBannerErrBg = theme.errTint;
        cBannerWarnBg = theme.warnTint;
        cScrollbar = Draw.withAlpha(theme.textDim, 0x55);
        bOkBg = Draw.withAlpha(theme.ok, 0x21);
        bOkFg = theme.ok;
        bOkBd = Draw.withAlpha(theme.ok, 0x40);
        bWarnBg = Draw.withAlpha(theme.warn, 0x21);
        bWarnFg = theme.warn;
        bWarnBd = Draw.withAlpha(theme.warn, 0x40);
        bErrBg = Draw.withAlpha(theme.err, 0x1F);
        bErrFg = theme.err;
        bErrBd = Draw.withAlpha(theme.err, 0x40);
        bInfoBg = Draw.withAlpha(theme.cyan, 0x1A);
        bInfoFg = theme.cyan;
        bInfoBd = Draw.withAlpha(theme.cyan, 0x38);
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
        // the palette changed: every layer pixel is stale. The chrome and
        // the legends rebake on the main thread via chartLayersDirty; the
        // series layers carry the worker's captured colors, so they need a
        // fresh bake request (the capture below reads the new palette).
        invalidateChartLayers(false);
        requestBake();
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
        // the worker bakes the new data; the main thread never rebuilds
        markDataDirty();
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

    /**
     * Chart ceilings for one bake (recomputeCeilings moved to the worker,
     * kiosk-perf iteration 3): the results travel in the published packet
     * and onDraw copies them into the dash state the chrome blits read.
     * Every GPU position is computed (not only the selected ones — the
     * packet arrays must be fully defined), so a position selected between
     * two bakes already carries fresh values. Row-3 ceilings are NOT
     * computed: the row is hidden (SHOW_ROW3) and its frame is never read;
     * flipping the row back on must restore them here.
     */
    private void computeCeilings(BakePacket pkt, double minTs) {
        pkt.ansYMax = zeroBasedTop(windowMax(rAnsPlot, minTs));
        pkt.preYMax = zeroBasedTop(windowMax(rPrePlot, minTs));
        pkt.pcieYMax = zeroBasedTop(windowMax(rPcie, minTs));
        for (int i = 0; i < MAX_GPU_SERIES; i++) {
            double hi = windowMax(rGpuTemp[i], minTs);
            double tlo = windowMin(rGpuTemp[i], minTs, Double.NaN);
            double delta = Double.isNaN(hi) || Double.isNaN(tlo) ? 0
                    : hi - tlo;
            pkt.gpuTempYMax[i] = tempHi(TEMP_YMAX_AT_LEAST, hi, delta);
            pkt.gpuTempYMin[i] = tempLo(TEMP_YMIN, tlo, delta);
            pkt.gpuPcieYMax[i] = zeroBasedTop(windowMax(rGpuPcie[i], minTs));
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

    /** Facade plumbing (refactor plan §4.2, wave A step 2): the series
     *  machinery (ring -> Path builders + smoothing pipeline) moved to
     *  ui/dash/Smooth, which owns the scratch arrays; the bake worker
     *  calls it through these wrappers (kiosk-perf iteration 3: the whole
     *  build runs on the worker thread, never in onDraw). */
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
        // pChartLine is NOT touched here (kiosk-perf 0.6.27): the bake
        // worker owns the Paint during a bake and sets the stroke width
        // from the captured request (bakeOnce)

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
        cpuPanel.computeMetrics(this, u, fLabel, fTiny, barH, innerPad,
                cardR, borderW, lblCpu, battery.hasCurrent(),
                authChipActive ? authChipLabel : null);
        speedPanel.compute(this, spdX, spdY, spdW, spdH, innerPad, fLabel,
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
        // Batch K4 (user feedback 2026-12-25): the panel geometry is
        // DPI-aware — the same mechanism as the settings screen
        // (PopupPanels, SettingsSections K3): controls follow the
        // physical screen width in dp (uC = clamp((w/density)/1024,
        // 0.7, 1)) with the old max(...) floors expressed in physical
        // terms, so the panels no longer collapse on phones; the tablet
        // reference grid stays bit-identical (PopupPanelsTest).
        popupPanels.compute(w, getResources().getDisplayMetrics().density,
                footerY, pad, gap, pText,
                strNavModels, strNavStrata, strNavSettings);
        quickPanelX = popupPanels.quickPanelX;
        quickPanelY = popupPanels.quickPanelY;
        quickPanelW = popupPanels.quickPanelW;
        quickPanelH = popupPanels.quickPanelH;
        quickSliderX = popupPanels.quickSliderX;
        quickSliderW = popupPanels.quickSliderW;
        quickSliderCy = popupPanels.quickSliderCy;
        quickTrackH = popupPanels.quickTrackH;
        quickThumbR = popupPanels.quickThumbR;
        quickThumbRingW = popupPanels.quickThumbRingW;
        quickSliderBand = popupPanels.quickSliderBand;
        quickBtnX = popupPanels.quickBtnX;
        quickBtnY = popupPanels.quickBtnY;
        quickBtnSize = popupPanels.quickBtnSize;
        quickGlyphCx = popupPanels.quickGlyphCx;
        quickGlyphCy = popupPanels.quickGlyphCy;
        quickGlyphSize = popupPanels.quickGlyphSize;

        // ---- swipe nav panel: Models | Strata | Settings pills in a
        // rounded card, centered above the footer (drawn only while
        // visible); the SAME height as the quick panel — one popup size
        // for both slots (the coupling lives inside PopupPanels).
        navPanelX = popupPanels.navPanelX;
        navPanelY = popupPanels.navPanelY;
        navPanelW = popupPanels.navPanelW;
        navPanelH = popupPanels.navPanelH;
        System.arraycopy(popupPanels.navBtnX, 0, navBtnX, 0, 3);
        System.arraycopy(popupPanels.navBtnW, 0, navBtnW, 0, 3);
        navBtnPadX = popupPanels.navBtnPadX;
        navTextSize = popupPanels.navTextSize;

        // K14 #56b: the gear chip geometry — resolved here so the draw
        // path and the tap hit-test read the same cached numbers (the
        // shared gearChipActive gate exposes them in the WAITING
        // branch only, K17). The content top (mainY) sits below the
        // banner strip whenever the banner is active, so the chip never
        // overlaps the plate; its right edge keeps the card margin,
        // which is always clear of the scroll-indicator column (the
        // pure helper pins the rest).
        gearChipRect(gearRect, w,
                getResources().getDisplayMetrics().density, pad, mainY);
        gearX = gearRect[0];
        gearY = gearRect[1];
        gearSize = gearRect[2];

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

        // temporary perf probe hook (kiosk-perf): one volatile read while
        // the probe is off, nanoTime only while it is on
        final boolean perf = PerfProbe.hooksOn();
        final long perfT0 = perf ? System.nanoTime() : 0L;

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
        // the current column exists only while a current source answers;
        // the flip reflows the strip (same pattern as the banner above)
        if (battery.hasCurrent() != lastBatCurrent) {
            lastBatCurrent = battery.hasCurrent();
            computeLayout(getWidth(), getHeight());
        }
        // K22 B: the auth chip column — the same flip pattern as the
        // current column above; the label rebuilds only on a state or
        // language change (refreshAuthChip keeps the per-frame cost at
        // three volatile reads)
        if (refreshAuthChip()) {
            computeLayout(getWidth(), getHeight());
        }
        // Chart data pipeline (kiosk-perf iteration 3): the path rebuild
        // and the series bakes run on the bake worker; onDraw adopts the
        // published packet and blits it. histDirty means "a bake was
        // requested since the last frame". With no packet yet (cold start)
        // the fallback bakes inline so the first frame is never empty; if
        // the worker is mid-bake the fallback stands down and the curves
        // land one frame later (the chrome and legends still draw).
        histAnchor = viewRight;
        BakePacket pack = publishedBake;
        if (histDirty) {
            histDirty = false;
            if (pack == null) {
                bakeSynchronously();
                pack = publishedBake;
            }
        }
        framePacket = pack;
        if (pack != null) {
            adoptPacketState(pack);
            lastDrawnGen = pack.gen;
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
        // body path (kiosk-perf 0.6.27 §3.1/§3.5): the baked body bitmap
        // carries banner + cpu + speed + gpu + footer as one blit; the
        // live chart blits (legends / chrome / series) run over it in the
        // card order (the chart rects do not overlap the body elements).
        // A geometry / theme / strings change bumps layoutEpoch, so an
        // old body never blits — transition frames take the inline path
        // until the worker publishes the new generation.
        boolean bodyOk = pack != null && pack.bodyValid
                && pack.bodyEpoch == layoutEpoch;
        if (s == null) {
            drawBanner(canvas, this, s);
            canvas.restore();
            pText.setColor(theme.textDim);
            pText.setTextSize(fValue);
            pText.setTypeface(ScreenFonts.regular());
            pText.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(msgWaiting, getWidth() / 2f, getHeight() / 2f, pText);
            pText.setTextAlign(Paint.Align.LEFT);
            // The nav panel and the quick panel stay drawn while the
            // dashboard waits for its first snapshot (K14 #63):
            // onTouchEvent hit-tests their buttons in every state, so
            // an invisible-but-active panel would eat gestures with no
            // visual feedback — the quick panel already kept this
            // contract.
            if (navPanelVisible) {
                drawNavPanel(canvas);
            }
            if (quickPanelVisible) {
                drawQuickPanel(canvas);
            }
            // K17: the gear chip is a waiting-screen affordance — the
            // shared gate gearChipActive() also guards its ACTION_DOWN
            // hit-test, so draw and hit-test cannot drift (the working
            // dashboard below draws no gear).
            if (gearChipActive()) {
                drawGearChip(canvas);
            }
            if (perf) {
                PerfProbe.frameEnd(perfT0, System.nanoTime());
            }
            ackFrame();
            return;
        }
        if (bodyOk) {
            canvas.drawBitmap(pack.bodyBmp, 0f, 0f, null);
            speedPanel.drawCharts(canvas, this);
            gpuPanel.drawCharts(canvas, this, s);
        } else {
            // transition frame (or waiting-adjacent first frames): the
            // full inline pass, exactly the pre-0.6.27 path
            drawBanner(canvas, this, s);
            cpuPanel.draw(canvas, this, s, cpuAvgLive);
            speedPanel.draw(canvas, this, s, nowMs);
            gpuPanel.draw(canvas, this, s);
            if (Row3Panel.SHOW_ROW3) {
                row3Frame.histAnchor = histAnchor;
                row3Frame.viewLeft = viewLeft;
                row3Panel.draw(canvas, s, theme, row3Frame);
            }
            drawFooter(canvas, this, s);
        }
        // K22 B: the auth chip draws over the strip on the main thread
        // only — the baked body carries the reserved column, not the
        // chip itself (one icon + one cached string per frame, zero
        // allocations); both paths above leave the column empty
        if (cpuPanel.authChipShown()) {
            drawAuthChip(canvas);
        }
        canvas.restore();
        if (navPanelVisible) {
            drawNavPanel(canvas);
        }
        if (quickPanelVisible) {
            drawQuickPanel(canvas);
        }
        drawScrollIndicator(canvas);
        // K17: no gear chip on the working dashboard — the waiting
        // branch above draws it through the shared gearChipActive
        // gate; a tap where the gear used to be falls through to the
        // normal tap/panel logic.
        // every layer had its chance to bake this frame; the waiting-screen
        // early return above skips this, so a geometry change taken while
        // waiting rebakes on the first real frame
        chartLayersDirty = false;
        if (perf) {
            PerfProbe.frameEnd(perfT0, System.nanoTime());
        }
        ackFrame();
    }

    /**
     * K22 B: rebuilds the cached auth chip label from the polled state
     * (AuthStatus — one volatile read of an immutable snapshot). Runs
     * from onDraw every frame, so the per-frame cost stays at the read
     * plus at most one string compare; the label itself (and its
     * String.format) rebuilds ONLY when the state or the language
     * changed. Returns true when the strip reservation must flip — the
     * caller re-runs computeLayout, exactly like the battery current
     * column flip above.
     */
    private boolean refreshAuthChip() {
        AuthStatus.State st = AuthStatus.get();
        boolean enabled = AuthModeModel.chipVisible(st.known, st.enabled);
        String name = st.name;
        if (enabled == authChipActive && st.authed == authChipAuthed
                && (name == null ? authChipName == null
                        : name.equals(authChipName))) {
            return false;
        }
        authChipActive = enabled;
        authChipAuthed = st.authed;
        authChipName = name;
        authChipLabel = null;
        if (enabled) {
            authChipLabel = st.authed
                    ? String.format(authSignedInTpl, chipName(name))
                    : strAuthNotSignedIn;
        }
        return true;
    }

    /** Caps the device name in the chip label: the strip column is
     *  bounded and a pathological name must not squeeze the load bar
     *  away (the reservation measures the capped label). */
    private static String chipName(String name) {
        if (name == null) {
            return "";
        }
        return name.length() <= 18 ? name : name.substring(0, 18) + "…";
    }

    /** K22 B: the person chip at the ЦП strip's right edge — icon +
     *  cached label in the state color (accent while the session is
     *  live, warn otherwise; web AuthChip semantics). The geometry
     *  comes from the panel's reserved column
     *  (CpuPanel.computeMetrics/accessors); the draw never re-measures. */
    private void drawAuthChip(Canvas canvas) {
        int col = authChipAuthed ? theme.accent : theme.warn;
        float cy = cpuPanel.authChipCy();
        pText.setColor(col);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        Draw.iconPerson(canvas, pText, cpuPanel.authIconCx(), cy,
                cpuPanel.authIconS());
        Draw.text(canvas, pText, authChipLabel, cpuPanel.authTextX(),
                Draw.baseline(pText, cy));
    }

    /** The banner card (no connection / stale data). The decision comes
     *  from the context: the facade computes it live (the same expression
     *  onDraw makes), the bake context from the captured scalars — the
     *  worker never reads the clocks or the live error counters (§6.4). */
    private void drawBanner(Canvas canvas, PanelCtx ctx, Snapshot s) {
        if (!ctx.bannerActive()) {
            return;
        }
        String txt;
        int col;
        int bg;
        if (ctx.bannerType() == 1) {
            txt = strBannerNoConn;
            col = ctx.theme().err;
            bg = ctx.bannerErrBg();
        } else {
            txt = strBannerStale;
            col = ctx.theme().warn;
            bg = ctx.bannerWarnBg();
        }
        Paint pFill = ctx.pFill();
        Paint pBorder = ctx.pBorder();
        Paint pText = ctx.pText();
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
        pBorder.setColor(ctx.theme().border); // leave the paint clean
    }

    /**
     * Card head: title left, badge right (styles.css .card-head). The
     * single-tone form: the shared head with no tail. The drawing lives
     * in CardHead (kiosk-perf 0.6.27 §3.2): the facade passes the
     * main-thread context, the bake worker passes its own — one
     * implementation for both threads.
     */
    @Override
    public void drawCardHead(Canvas canvas, float cardX, float cardW,
                              float headY, CharSequence title,
                              CharSequence badge, int tone) {
        CardHead.head(canvas, this, cardX, cardW, headY, title, null, 0,
                badge, tone);
    }

    /**
     * Card head with a colored tail: the title plus a tail drawn in
     * tailColor right after it — the speed card's served model name in
     * amber (user request 2026-12-23). Title and tail share one budget
     * against the badge pill (the badge metrics: tw + 2*padX + 2u)
     * plus a gap, and ellipsis together instead of sliding under the
     * badge — the GPU-card head pattern (E-4 3.4). When the tail does
     * not fit it gives way first (the title keeps its full width); the
     * title ellipsis only when it alone exceeds the budget, so a card
     * title survives narrow cards. The drawing lives in CardHead
     * (shared with the bake context, kiosk-perf 0.6.27 §3.2).
     */
    @Override
    public void drawCardHeadTail(Canvas canvas, float cardX, float cardW,
                                  float headY, CharSequence title,
                                  CharSequence tail, int tailColor,
                                  CharSequence badge, int tone) {
        CardHead.head(canvas, this, cardX, cardW, headY, title, tail,
                tailColor, badge, tone);
    }

    /**
     * Badge pill (styles.css .badge): tint bg + hue text + tint border,
     * right-aligned at {@code rightX}, vertically centered on the head
     * line. The drawing lives in CardHead (shared with the bake context,
     * kiosk-perf 0.6.27 §3.2); the tone colors come from the context.
     */
    @Override
    public void drawBadge(Canvas canvas, CharSequence text, int tone,
                           float rightX, float cy) {
        CardHead.badge(canvas, this, text, tone, rightX, cy);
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

    /** True when a content-space rect (y..y+h) intersects the viewport
     *  after the -scrollY translate (perf 2026-12-24: off-screen chart
     *  layers skip bake+blit entirely; they rebake lazily on the first
     *  frame they become visible). */
    public boolean rectVisible(float y, float h) {
        float top = scrollY;
        return y + h > top && y < top + getHeight();
    }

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

    /** The per-frame viewport slide in px from the published packet's bake
     *  anchor: the crawl since the bake shifts the content left by d px.
     *  Clamped to the baked right margin — when the crawl outran the last
     *  publish (starved snapshots, worker stall), an emergency re-bake is
     *  requested and this frame clamps instead of showing a gap at the
     *  plot's right edge (kiosk-perf iteration 3, design §4: never draw
     *  the hole; the re-anchor lands within one bake). */
    private float clampedSlide(BakePacket pkt, float pxPerSec) {
        float d = (float) ((viewLeft - pkt.viewLeft) * pxPerSec);
        if (d > SLIDE_RIGHT_PX) {
            requestBake();
            return SLIDE_RIGHT_PX;
        }
        return d;
    }

    /** The published series layer a panel blit draws from (null = nothing
     *  to draw: cold start before the first publish, or a slot this
     *  generation did not bake — e.g. a GPU selected after the request).
     *  The packet is the frame-captured one, so a mid-frame publish
     *  cannot tear the frame. */
    private ChartLayer publishedSeriesLayer(ChartLayer[] arr, int slot) {
        BakePacket pkt = framePacket;
        if (pkt == null || slot < 0) {
            return null;
        }
        ChartLayer[] src = (arr == gpuSeries) ? pkt.gpuSeries : pkt.spdSeries;
        return slot < src.length ? src[slot] : null;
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

    /** Plain series chart (line + fill + optional mean line). Since
     *  kiosk-perf iteration 3 the layer comes from the published packet —
     *  the bake worker rasterized it — and this method only blits it under
     *  the slide; on the vector-mode devices (kiosk-perf 0.7.0) it draws
     *  the packet's pre-offset paths instead. The fill/line/mean Path
     *  parameters are vestigial (the worker bakes from its own scratch
     *  paths); the colors are live (the vector draw reads them from the
     *  current theme); the signature stays for the panel and
     *  host-interface compatibility. */
    @Override
    public void blitPlainSeries(Canvas canvas, ChartLayer[] arr, int slot,
                                 float plotX, float plotY, float plotW,
                                 float plotH, float pxPerSec, Path fill,
                                 Path line, int fillCol, int lineCol,
                                 Path mean, int meanCol) {
        if (!rectVisible(plotY, plotH)) {
            return;
        }
        BakePacket pkt = framePacket;
        if (pkt == null) {
            return;   // nothing published yet: the cold-start fallback owns it
        }
        if (vectorSeries && slot >= 0) {
            // kiosk-perf 0.7.0: the geometry channel glides sub-pixel on
            // the tablet replay where the blit channel snaps whole pixels
            // (marker probe verdict 2026-12-25) — draw the packet's
            // pre-offset paths instead of the bitmap.
            VecSeries[] vec = (arr == gpuSeries) ? pkt.gpuVec : pkt.spdVec;
            VecSeries vs = slot < vec.length ? vec[slot] : null;
            if (vs != null && !vs.ramp) {
                float d = clampedSlide(pkt, pxPerSec);
                drawVecPlain(canvas, vs, plotX, plotY, plotW, plotH, d,
                        fillCol, lineCol, meanCol);
                return;
            }
        }
        ChartLayer se = publishedSeriesLayer(arr, slot);
        if (se == null) {
            return;   // nothing published yet: the cold-start fallback owns it
        }
        float d = clampedSlide(pkt, pxPerSec);
        blitSeriesBitmap(canvas, se, plotX, plotY, plotW, plotH, d);
    }

    /** Ramp series chart (GPU util / temp): the bucketed washes and strokes
     *  were baked by the worker in the same two-pass order as the direct
     *  draw ever did; here they are only blitted under the slide — or, on
     *  the vector-mode devices (kiosk-perf 0.7.0), drawn from the
     *  packet's pre-offset bucket paths. The ramp and LUT parameters feed
     *  the vector draw (the blit ignores them, see blitPlainSeries). */
    @Override
    public void blitRampSeries(Canvas canvas, ChartLayer[] arr, int slot,
                                float plotX, float plotY, float plotW,
                                float plotH, float pxPerSec, RampLine ramp,
                                int[] lut, int[] fillLut) {
        if (!rectVisible(plotY, plotH)) {
            return;
        }
        BakePacket pkt = framePacket;
        if (pkt == null) {
            return;
        }
        if (vectorSeries && slot >= 0) {
            VecSeries[] vec = (arr == gpuSeries) ? pkt.gpuVec : pkt.spdVec;
            VecSeries vs = slot < vec.length ? vec[slot] : null;
            if (vs != null && vs.ramp) {
                float d = clampedSlide(pkt, pxPerSec);
                drawVecRamp(canvas, vs, plotX, plotY, plotW, plotH, d,
                        lut, fillLut);
                return;
            }
        }
        ChartLayer se = publishedSeriesLayer(arr, slot);
        if (se == null) {
            return;   // nothing published yet: the cold-start fallback owns it
        }
        float d = clampedSlide(pkt, pxPerSec);
        blitSeriesBitmap(canvas, se, plotX, plotY, plotW, plotH, d);
    }

    /** kiosk-perf 0.7.0 vector draw (plain slot): the packet's
     *  pre-offset paths under the same clip + translate as the bitmap
     *  blit, so the geometry lands pixel-identical — except the slide,
     *  which stays sub-pixel because the geometry channel is not snapped
     *  on the tablet replay. Colors come from the call site (the current
     *  theme); the paints are main-thread-owned (the bake paints belong
     *  to the worker while a bake may run). */
    private void drawVecPlain(Canvas canvas, VecSeries vs, float plotX,
                              float plotY, float plotW, float plotH,
                              float d, int fillCol, int lineCol,
                              int meanCol) {
        canvas.save();
        canvas.clipRect(plotX, plotY, plotX + plotW, plotY + plotH);
        canvas.translate(plotX - SLIDE_LEFT_PX - d, plotY);
        pVecFill.setColor(fillCol);
        canvas.drawPath(vs.fill, pVecFill);
        pVecLine.setColor(lineCol);
        pVecLine.setStrokeWidth(chartStrokeW);
        canvas.drawPath(vs.line, pVecLine);
        if (meanCol != 0) {
            pVecLine.setColor(meanCol);
            canvas.drawPath(vs.mean, pVecLine);
        }
        canvas.restore();
    }

    /** kiosk-perf 0.7.0 vector draw (ramp slot): the bucket washes then
     *  the bucket strokes, in the bake order, with the live theme LUTs.
     *  Empty buckets are skipped through the worker's masks (cycle 1):
     *  recording a drawPath for an empty path costs without drawing a
     *  pixel, and idle buckets usually outnumber busy ones. */
    private void drawVecRamp(Canvas canvas, VecSeries vs, float plotX,
                             float plotY, float plotW, float plotH,
                             float d, int[] lut, int[] fillLut) {
        canvas.save();
        canvas.clipRect(plotX, plotY, plotX + plotW, plotY + plotH);
        canvas.translate(plotX - SLIDE_LEFT_PX - d, plotY);
        pVecLine.setStrokeWidth(chartStrokeW);
        int maskFill = vs.rampMaskFill;
        for (int b = 0; b < Theme.LUT_STEPS; b++) {
            if ((maskFill & (1 << b)) == 0) {
                continue;
            }
            pVecFill.setColor(fillLut[b]);
            canvas.drawPath(vs.rampFill[b], pVecFill);
        }
        int maskLine = vs.rampMaskLine;
        for (int b = 0; b < Theme.LUT_STEPS; b++) {
            if ((maskLine & (1 << b)) == 0) {
                continue;
            }
            pVecLine.setColor(lut[b]);
            canvas.drawPath(vs.rampLine[b], pVecLine);
        }
        canvas.restore();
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
        if (!rectVisible(y, h)) {
            return;
        }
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
     *  time). Each array is null-checked on its own: since the bake worker
     *  (kiosk-perf iteration 3) the series layers live in the bake packet,
     *  so the main-thread series arrays stay empty while the legends
     *  already exist — the two are no longer populated in lockstep, and a
     *  shared guard NPEs on the first markDataDirty after the first frame
     *  (the 0.6.10 crash on both test devices). */
    private void invalidateDataLayers() {
        for (int i = 0; i < spdLegend.length; i++) {
            if (spdLegend[i] != null) {
                spdLegend[i].valid = false;
            }
            if (spdSeries[i] != null) {
                spdSeries[i].valid = false;
            }
        }
        for (int i = 0; i < gpuLegend.length; i++) {
            if (gpuLegend[i] != null) {
                gpuLegend[i].valid = false;
            }
            if (gpuSeries[i] != null) {
                gpuSeries[i].valid = false;
            }
        }
    }

    /** Marks every layer for a rebake (geometry / theme / chart-shape
     *  change). geometry=true also re-anchors the series paths: they are
     *  scaled by the new px-per-second / plot heights — the worker needs
     *  the fresh numbers, so it gets a bake request (kiosk-perf
     *  iteration 3). */
    @Override
    public void invalidateChartLayers(boolean geometry) {
        // every geometry / theme / strings change moves the body epoch:
        // the old body bitmap stops being blit-able at once (§3.5)
        layoutEpoch++;
        chartLayersDirty = true;
        if (geometry) {
            histDirty = true;
            requestBake();
        }
    }

    @Override
    public boolean layersDirty() {
        return chartLayersDirty;
    }

    // ------------------------------------------------------- bake worker
    // (kiosk-perf iteration 3) One daemon thread owns the heavy chart
    // work: the ceilings, the Path rebuild and the series-layer
    // rasterization. The main thread queues requests (markDataDirty /
    // invalidateChartLayers / applyTheme), the worker publishes finished
    // packets through a single volatile store, onDraw adopts and blits.
    // Contract details: the class javadoc and BakeRequest/BakePacket.

    /** Starts the worker for this attach. Epoch-guarded: every
     *  attach/detach bumps the epoch, so a re-attach retires the previous
     *  thread at its next epoch check and never runs two workers that
     *  take requests. A fresh thread starts on EVERY attach even when the
     *  previous one is still alive (mid-bake): it exits at its next epoch
     *  check without taking anything (the request slot is only handed out
     *  under bakeLock together with the epoch check), so no request can
     *  be lost to a dying thread and no attach is left worker-less. */
    private void startBakeWorker() {
        final int epoch;
        synchronized (bakeLock) {
            bakeEpoch++;
            epoch = bakeEpoch;
            final Thread worker = new Thread(null, new Runnable() {
                @Override
                public void run() {
                    bakeWorkerLoop(epoch);
                }
            }, "rigweb-chart-bake", 0);
            worker.setDaemon(true);
            worker.start();
            // wake a previous-generation thread parked in wait() so it
            // sees the epoch bump and exits instead of sleeping on
            // until the next request
            bakeLock.notifyAll();
        }
    }

    /** Retires the worker (detach): the thread exits at its next epoch
     *  check; no join on the main thread (it is a daemon). */
    private void stopBakeWorker() {
        synchronized (bakeLock) {
            bakeEpoch++;
            bakeLock.notifyAll();
        }
    }

    /** The worker loop: wait for a request, guard the double buffer,
     *  bake, publish. A request arriving during a bake is picked up right
     *  after it (coalescing: the newest state wins). */
    private void bakeWorkerLoop(int epoch) {
        while (true) {
            BakeRequest req;
            synchronized (bakeLock) {
                while (pendingRequest == null) {
                    if (bakeEpoch != epoch) {
                        return;
                    }
                    try {
                        bakeLock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (bakeEpoch != epoch) {
                    return;
                }
                req = pendingRequest;
                pendingRequest = null;
            }
            awaitTargetFree(epoch);
            if (bakeEpoch != epoch) {
                return;
            }
            bakeMutex.lock();
            try {
                bakeOnce(req);
            } catch (RuntimeException e) {
                // a failed bake leaves the previous packet published; the
                // next request retries. The kiosk must never crash on the
                // draw pipeline.
            } finally {
                bakeMutex.unlock();
            }
        }
    }

    /** Double-buffer guard: the worker rewrites the layer set that is NOT
     *  published; a frame may still be recording against it (onDraw read
     *  the reference before the last swap). Wait — bounded — for the main
     *  thread to ack one completed frame with the current packet
     *  (ackFrame), which proves every older frame finished recording.
     *  On timeout proceed: the worst case is one garbled chart frame,
     *  fixed by the next publish. */
    private void awaitTargetFree(int epoch) {
        long deadline = SystemClock.uptimeMillis() + BAKE_TARGET_FREE_WAIT_MS;
        synchronized (bakeLock) {
            while (publishedBake != null && frameAckGen != publishedBake.gen
                    && bakeEpoch == epoch) {
                long remain = deadline - SystemClock.uptimeMillis();
                if (remain <= 0L) {
                    return;
                }
                try {
                    bakeLock.wait(remain);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /** Frame ack for the worker's double-buffer guard: records that the
     *  main thread FINISHED drawing the frame's packet (framePacket — a
     *  mid-frame publish is not credited). One uncontended lock per
     *  frame; the notify wakes a waiting awaitTargetFree. */
    private void ackFrame() {
        // 0.6.23 diag: the ack span (runs after the frameEnd hook, so it
        // was invisible in the FRAMES/PACE rings)
        final boolean perf = PerfProbe.hooksOn();
        final long perfT0 = perf ? System.nanoTime() : 0L;
        int gen = framePacket != null ? framePacket.gen : -1;
        synchronized (bakeLock) {
            frameAckGen = gen;
            bakeLock.notifyAll();
        }
        if (perf) {
            PerfProbe.ack(System.nanoTime() - perfT0);
        }
    }

    /** Queues a bake with the current main-thread state (one request
     *  allocation; a pending request is replaced, so bursts coalesce).
     *  The fixture mode (DebugClock.syncWorkerBake) bakes inline instead,
     *  keeping the frozen-clock pixel diffs deterministic. Skipped before
     *  the first layout and before the viewport syncs — histDirty keeps
     *  the flag until the first onDraw can bake (the fallback covers it).
     *  Also skipped while the window is hidden (Strata/Models/Settings in
     *  front): no frame is drawn then, so the bake would be waste — the
     *  rings keep filling and onWindowVisibilityChanged marks the data
     *  dirty once on return, which re-requests the bake. */
    private void requestBake() {
        if (getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        if (getWindowVisibility() != VISIBLE) {
            return;
        }
        if (DebugClock.syncWorkerBake) {
            bakeSynchronously();
            return;
        }
        synchronized (bakeLock) {
            BakeRequest req = captureBakeRequest();
            if (req != null) {
                pendingRequest = req;
                bakeLock.notify();
            }
        }
    }

    /** The data-changed entry point: marks the redraw flag, invalidates
     *  the main-thread layers (the legends, which rebake at the next
     *  frame) and queues the worker bake. */
    private void markDataDirty() {
        histDirty = true;
        invalidateDataLayers();
        requestBake();
    }

    /** Captures the main-thread state a bake needs. Runs on the main
     *  thread inside bakeLock, so the worker sees every write that
     *  preceded the request (the rings included — appendLivePoint feeds
     *  them before markDataDirty). Returns null while the viewport clock
     *  is not synced yet (viewEdge == 0): there is nothing sensible to
     *  anchor; the first onDraw steps the edge and bakes via the
     *  fallback, exactly the frame the old rebuild used. */
    private BakeRequest captureBakeRequest() {
        if (viewEdge == 0.0) {
            return null;
        }
        BakeRequest r = new BakeRequest();
        r.viewEdge = viewEdge;
        r.windowSec = dash.windowSec;
        r.spdChartN = speedPanel.chartN();
        r.spdPxPerSec = speedPanel.pxPerSecSpd();
        for (int i = 0; i < 3; i++) {
            r.spdPlotW[i] = speedPanel.chartWAt(i) - axisGutterW;
            r.spdPlotWpx[i] = speedPanel.chartWAt(i);
            r.spdPlotH[i] = speedPanel.plotHAt(i);
            r.spdPlotX[i] = speedPanel.plotXAt(i);
        }
        int n = gpuPanel.selCount();
        r.gpuSelCount = Math.min(n, MAX_GPU_SERIES);
        for (int k = 0; k < r.gpuSelCount; k++) {
            r.gpuSel[k] = gpuPanel.selAt(k);
            r.gpuPlotX[k * 3] = gpuPanel.plotXAt(k, 0);
            r.gpuPlotX[k * 3 + 1] = gpuPanel.plotXAt(k, 1);
            r.gpuPlotX[k * 3 + 2] = gpuPanel.plotXAt(k, 2);
        }
        r.gpuPxPerSec = gpuPanel.pxPerSecGpu();
        r.gpuPlotW = gpuPanel.chartsW() - axisGutterW;
        r.gpuPlotWpx = gpuPanel.chartsW();
        r.gpuPlotHUtil = gpuPanel.plotHUtil();
        r.gpuPlotHTemp = gpuPanel.plotHTemp();
        for (int k = 0; k < r.gpuSelCount; k++) {
            r.gpuTempW[k] = gpuPanel.chartLayerW(snapshot, k, 1);
            r.gpuPcieW[k] = gpuPanel.chartLayerW(snapshot, k, 2);
        }
        r.fillGreen = cFillGreen;
        r.fillCyan = cFillCyan;
        r.lineOk = theme.ok;
        r.lineCyan = theme.cyan;
        r.lineWarn = theme.warn;
        r.heatLut = theme.heatLut;
        r.tempLut = theme.tempLut;
        System.arraycopy(cHeatFill, 0, r.heatFill, 0, Theme.LUT_STEPS);
        System.arraycopy(cTempFill, 0, r.tempFill, 0, Theme.LUT_STEPS);
        r.chartStrokeW = chartStrokeW;
        // ---- body capture (0.6.27 §6.1) ----
        r.nowMs = DebugClock.nowMs();
        r.themeRef = theme;
        r.cpuAvg = cpuAvgLive;
        r.batLevel = battery.levelPct();
        r.batDir = battery.stateDir();
        r.batMa = battery.currentMa();
        r.batHas = battery.hasCurrent();
        // the battery trigger compares against these (§3.6)
        lastBatBakeMs = r.nowMs;
        lastCapBatLevel = r.batLevel;
        lastCapBatDir = r.batDir;
        lastCapBatMa = r.batMa;
        lastCapBatHas = r.batHas;
        r.speedBadgeText = dash.speedBadgeText;
        r.speedBadgeTone = dash.speedBadgeTone;
        r.thinkHoldUntil = thinkHoldUntilMs;
        r.thinkHoldSlot = thinkHoldSlot;
        r.errors120 = errors120;
        // the banner decision drawBanner makes this frame — the same
        // expression the facade getter computes
        r.bannerActive = connectionErrors >= 2
                || (snapshot != null && lastAgoSec > STALE_AFTER_SEC);
        r.bannerType = connectionErrors >= 2 ? 1 : 2;
        r.bannerErrBg = cBannerErrBg;
        r.bannerWarnBg = cBannerWarnBg;
        r.bOkBg = bOkBg;
        r.bOkFg = bOkFg;
        r.bOkBd = bOkBd;
        r.bWarnBg = bWarnBg;
        r.bWarnFg = bWarnFg;
        r.bWarnBd = bWarnBd;
        r.bErrBg = bErrBg;
        r.bErrFg = bErrFg;
        r.bErrBd = bErrBd;
        r.bInfoBg = bInfoBg;
        r.bInfoFg = bInfoFg;
        r.bInfoBd = bInfoBd;
        r.bDimBg = bDimBg;
        r.bDimFg = bDimFg;
        r.bDimBd = bDimBd;
        r.contentW = getWidth();
        r.contentH = (int) Math.ceil(contentH);
        r.hasSnapshot = snapshot != null;
        r.snapshot = snapshot;
        r.layoutEpoch = layoutEpoch;
        return r;
    }

    /** Inline bake on the CALLING thread: the fixture mode (deterministic
     *  pixel diffs) and the cold-start fallback of the first frames. The
     *  mutex comes FIRST: when the worker is mid-bake the call stands down
     *  without consuming the pending request (its data rides the live
     *  rings; the next request picks up anything the worker missed), and
     *  the draw path never blocks. */
    private void bakeSynchronously() {
        if (!bakeMutex.tryLock()) {
            return;
        }
        try {
            BakeRequest req;
            synchronized (bakeLock) {
                req = pendingRequest;
                pendingRequest = null;
                if (req == null) {
                    req = captureBakeRequest();
                }
            }
            if (req != null) {
                bakeOnce(req);
            }
        } finally {
            bakeMutex.unlock();
        }
    }

    /** The whole bake: ceilings + Path rebuild + series-layer
     *  rasterization into the target packet, then ONE volatile store
     *  publishes it. Runs on the worker thread (normal path) or inline on
     *  the main thread (fixture mode / cold-start fallback); bakeMutex
     *  serializes the two. The Paths, the Smooth scratch, the RampLines
     *  and the bake Paints (pChartFill / pChartLine) belong to this
     *  pipeline only while it runs.
     *
     *  The build calls mirror the old rebuildChartPaths one-for-one (same
     *  order, same arguments — the ceilings now come from the packet
     *  instead of the dash state, computed identically), and the layer
     *  bakes mirror the old inline bake verbatim, so the published pixels
     *  are bit-identical to the pre-worker build at the same frozen
     *  clock. */
    private void bakeOnce(BakeRequest req) {
        // temporary perf probe (kiosk-perf): one volatile read while the
        // probe is off; nanoTime + ring write only while it is on
        final long bakeT0 = PerfProbe.hooksOn() ? System.nanoTime() : 0L;
        BakePacket published = publishedBake;
        BakePacket pkt = (published == bakePackets[0])
                ? bakePackets[1] : bakePackets[0];
        double anchor = req.viewEdge;
        double left = anchor - req.windowSec - LEAD_SEC;
        // the stroke width rides the request (kiosk-perf 0.6.27):
        // computeLayout no longer touches the bake Paint, so the worker
        // sets it here — a main-thread geometry change cannot mix into
        // an in-flight bake's line thickness
        pChartLine.setStrokeWidth(req.chartStrokeW);
        // vector-mode offsets (kiosk-perf 0.7.0): the bake translate as
        // a plain number — the packet paths are pre-offset into the same
        // bitmap-local coordinates the blit draws from, so the main-thread
        // vector draw lands pixel-identical to the blit channel
        final float vecOxSpd =
                (float) ((anchor - left) * req.spdPxPerSec) + SLIDE_LEFT_PX;
        final float vecOxGpu =
                (float) ((anchor - left) * req.gpuPxPerSec) + SLIDE_LEFT_PX;

        // ceilings first (the old rebuild computed them before the paths)
        computeCeilings(pkt, left);

        // speed charts (zero-filled series + 30 s means). The raw series
        // get the web smoothing pipeline (smooth=true); the trailing-mean
        // series stay raw (smooth=false — user decision). plotWpx is the
        // chart wrapper width (web el.clientWidth, axis column included)
        // — the decimation bucket lower bound. The size guards only trip
        // on a degenerate pre-layout geometry; real layouts floor the
        // plot heights.
        if (req.spdPlotH[0] > 0f && req.spdPlotW[0] > 0f) {
            buildSeries(rAnsPlot, pAnsLine, pAnsFill, true, anchor, left,
                    1.0, req.spdPxPerSec, req.spdPlotH[0], 0.0,
                    pkt.ansYMax, true, req.spdPlotWpx[0]);
            buildSeries(rAnsMean, pAnsMeanLine, pScratch, false, anchor,
                    left, 1.0, req.spdPxPerSec, req.spdPlotH[0], 0.0,
                    pkt.ansYMax, false, req.spdPlotWpx[0]);
            bakePlainLayer(pkt.spdSeries, 0, req.spdPlotX[0], req.spdPlotW[0],
                    req.spdPlotH[0], req.spdPxPerSec, anchor, left,
                    pAnsFill, req.fillGreen, pAnsLine, req.lineOk,
                    pAnsMeanLine, req.lineWarn);
            vecCopyPlain(pkt.spdVec, 0, pAnsFill, pAnsLine, pAnsMeanLine,
                    vecOxSpd);
        }
        if (req.spdPlotH[1] > 0f && req.spdPlotW[1] > 0f) {
            buildSeries(rPrePlot, pPreLine, pPreFill, true, anchor, left,
                    1.0, req.spdPxPerSec, req.spdPlotH[1], 0.0,
                    pkt.preYMax, true, req.spdPlotWpx[1]);
            bakePlainLayer(pkt.spdSeries, 1, req.spdPlotX[1], req.spdPlotW[1],
                    req.spdPlotH[1], req.spdPxPerSec, anchor, left,
                    pPreFill, req.fillCyan, pPreLine, req.lineCyan, null, 0);
            vecCopyPlain(pkt.spdVec, 1, pPreFill, pPreLine, null, vecOxSpd);
        }
        if (req.spdChartN == 3 && req.spdPlotH[2] > 0f
                && req.spdPlotW[2] > 0f) {
            buildSeries(rPcie, pPcieLine, pPcieFill, true, anchor, left,
                    1.0, req.spdPxPerSec, req.spdPlotH[2], 0.0,
                    pkt.pcieYMax, true, req.spdPlotWpx[2]);
            buildSeries(rPcieMean, pPcieMeanLine, pScratch, false, anchor,
                    left, 1.0, req.spdPxPerSec, req.spdPlotH[2], 0.0,
                    pkt.pcieYMax, false, req.spdPlotWpx[2]);
            bakePlainLayer(pkt.spdSeries, 2, req.spdPlotX[2], req.spdPlotW[2],
                    req.spdPlotH[2], req.spdPxPerSec, anchor, left,
                    pPcieFill, req.fillCyan, pPcieLine, req.lineCyan,
                    pPcieMeanLine, req.lineWarn);
            vecCopyPlain(pkt.spdVec, 2, pPcieFill, pPcieLine, pPcieMeanLine,
                    vecOxSpd);
        }

        // RAM · сеть / Диск series are NOT built: the row3 cards are hidden
        // (SHOW_ROW3 = false, user decision 2026-12-20) and their draw code
        // never runs, so rebuilding these Paths on every histDirty was pure
        // waste (offload-wave dead-code removal). Flipping SHOW_ROW3 back
        // on requires restoring the buildSeries calls for rMemUsed /
        // rMemAvail / rHuge / rNetRx / rNetTx / rDiskRead / rDiskWrite /
        // rDiskIo here (and their ceilings in computeCeilings). The rings
        // keep being fed (seed + live) regardless.

        // GPU cards (layer slot = k * 3 + kind; ring/ramp index = the host
        // position). Widths are per slot: the temp column widens on cards
        // without a PCIe source, and the pcie chart is baked only where the
        // source exists (width 0 otherwise — the panel never blits it, the
        // old lazy bake did not draw it either). The Path builds mirror the
        // old rebuild: decimation bucket width = the full charts column for
        // every kind.
        for (int k = 0; k < req.gpuSelCount; k++) {
            int i = req.gpuSel[k];
            float utilW = req.gpuPlotW;
            float tempW = req.gpuTempW[k];
            float pcieW = req.gpuPcieW[k];
            if (req.gpuPlotHUtil > 0f && utilW > 0f) {
                // util rides the web percent scale [-2, 102] (plot.ts
                // buildScales yRange branch, W3) — the SAME range the
                // chrome axis is drawn with
                buildRamp(rGpuUtil[i], pGpuUtilRamp[i], anchor, left,
                        req.gpuPxPerSec, req.gpuPlotHUtil, -2.0, 102.0,
                        false, req.gpuPlotWpx);
                bakeRampLayer(pkt.gpuSeries, k * 3, req.gpuPlotX[k * 3],
                        utilW, req.gpuPlotHUtil, req.gpuPxPerSec, anchor,
                        left, pGpuUtilRamp[i], req.heatLut, req.heatFill);
                vecCopyRamp(pkt.gpuVec, k * 3, pGpuUtilRamp[i], vecOxGpu);
            }
            if (req.gpuPlotHTemp > 0f && tempW > 0f) {
                buildRamp(rGpuTemp[i], pGpuTempRamp[i], anchor, left,
                        req.gpuPxPerSec, req.gpuPlotHTemp,
                        pkt.gpuTempYMin[i], pkt.gpuTempYMax[i],
                        true, req.gpuPlotWpx);
                bakeRampLayer(pkt.gpuSeries, k * 3 + 1,
                        req.gpuPlotX[k * 3 + 1], tempW, req.gpuPlotHTemp,
                        req.gpuPxPerSec, anchor, left, pGpuTempRamp[i],
                        req.tempLut, req.tempFill);
                vecCopyRamp(pkt.gpuVec, k * 3 + 1, pGpuTempRamp[i],
                        vecOxGpu);
            }
            if (req.gpuPlotHTemp > 0f && pcieW > 0f) {
                buildSeries(rGpuPcie[i], pGpuPcieLine[i], pGpuPcieFill[i],
                        true, anchor, left, 1.0, req.gpuPxPerSec,
                        req.gpuPlotHTemp, 0.0, pkt.gpuPcieYMax[i], true,
                        req.gpuPlotWpx);
                bakePlainLayer(pkt.gpuSeries, k * 3 + 2,
                        req.gpuPlotX[k * 3 + 2], pcieW, req.gpuPlotHTemp,
                        req.gpuPxPerSec, anchor, left, pGpuPcieFill[i],
                        req.fillCyan, pGpuPcieLine[i], req.lineCyan, null, 0);
                vecCopyPlain(pkt.gpuVec, k * 3 + 2, pGpuPcieFill[i],
                        pGpuPcieLine[i], null, vecOxGpu);
            }
        }

        // the body rasterization (kiosk-perf 0.6.27 §3.1/§3.8): banner +
        // cpu + speed + gpu + footer into the packet's body bitmap, in
        // the onDraw order, before the single volatile store — the body
        // and the series rows publish atomically as one generation. The
        // body canvas draws in content coordinates (the blit runs under
        // the same translate(0, -scrollY) as the inline path). SHOW_ROW3
        // is a false constant: the hidden row is outside the body;
        // re-enabling it must add its draw here (mirror of onDraw).
        pkt.bodyEpoch = req.layoutEpoch;
        pkt.bodyValid = req.hasSnapshot && req.contentW > 0
                && req.contentH > 0;
        if (pkt.bodyValid) {
            ensureBody(pkt, req.contentW, req.contentH);
            BakeCtx ctx = bakeCtx;
            ctx.req = req;
            // the card border stroke width rides the geometry (the facade
            // refreshes it in computeLayout; the clone follows the current
            // value — a racing computeLayout is the accepted tear class)
            ctx.pBorder.setStrokeWidth(borderW);
            // mirror applyTheme's paint colours onto the clones: the
            // panels recolour most paints before each draw, but pCard and
            // pGpuTrack they never touch — the facade colours them once in
            // applyTheme, so without this the body cards would bake black
            // (the 0.6.27 body-bake bug, second half)
            Theme bt = req.themeRef;
            ctx.pCard().setColor(bt.panel);
            ctx.pBorder().setColor(bt.border);
            ctx.pText().setColor(bt.text);
            ctx.pTrack().setColor(bt.trackBg);
            ctx.pGpuTrack().setColor(bt.trackBg);
            ctx.pFill().setColor(bt.accent);
            Canvas c = pkt.bodyCnv;
            c.drawColor(req.themeRef.bg);
            drawBanner(c, ctx, req.snapshot);
            cpuPanel.draw(c, ctx, req.snapshot, req.cpuAvg);
            speedPanel.drawCardBody(c, ctx, req.snapshot, req.nowMs);
            gpuPanel.drawCardBody(c, ctx, req.snapshot);
            drawFooter(c, ctx, req.snapshot);
        }

        pkt.viewLeft = left;
        pkt.anchor = anchor;
        // temporary perf probe (kiosk-perf): worker bake cost lands in the
        // BAKE ring (Ring.add is synchronized — written from the worker,
        // read from the main thread at dump time)
        if (bakeT0 != 0L) {
            PerfProbe.bake(bakeT0, System.nanoTime());
        }
        // the single volatile store that publishes every write above
        publishedBake = pkt;
    }

    /** The body bitmap size guard: recreated on a size change (the
     *  ChartLayer.ensure pattern — the old bitmap goes to GC, no
     *  recycle); the bake clears it with its bg fill right after. */
    private void ensureBody(BakePacket pkt, int w, int h) {
        if (pkt.bodyBmp == null || pkt.bodyBmp.getWidth() != w
                || pkt.bodyBmp.getHeight() != h) {
            pkt.bodyBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            pkt.bodyCnv = new Canvas(pkt.bodyBmp);
        }
    }

    /** The bake worker's draw context (kiosk-perf 0.6.27 §3.2/§6): own
     *  Paint and StringBuilder clones (created once, reused between
     *  bakes) plus the captured scalars of the current BakeRequest; the
     *  host services route to stubs and captured values, the head and
     *  badge drawing is real onto the body canvas. Worker-owned: only
     *  bakeOnce touches it (bakeMutex serializes the two bakers). The
     *  layout scalars (fonts, paddings) are read from the facade fields
     *  directly — a computeLayout racing a bake yields one "torn" body
     *  generation, self-healing (the next request always follows the
     *  layout change, design §6.1). */
    private final class BakeCtx implements PanelCtx {
        final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint pBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint pCard = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint pTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint pGpuTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint pSoftFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint pDot = new Paint(Paint.ANTI_ALIAS_FLAG);
        final StringBuilder sb1 = new StringBuilder();
        final StringBuilder sb2 = new StringBuilder();
        final StringBuilder sb3 = new StringBuilder();
        {
            // Mirror the facade Paint styles (the constructor sets them):
            // a bare clone stays FILL, and Draw.card's border roundRect
            // would then fill the whole card interior with the border
            // colour (the 0.6.27 body-bake bug: every card came out in
            // the border grey). pText alignment mirrors too.
            pBorder.setStyle(Paint.Style.STROKE);
            pBorder.setStrokeWidth(1f);
            pText.setTextAlign(Paint.Align.LEFT);
        }
        /** The request whose scalars this context serves; swapped in
         *  before each bake. */
        BakeRequest req;

        @Override
        public Paint pText() {
            return pText;
        }

        @Override
        public Paint pBorder() {
            return pBorder;
        }

        @Override
        public Paint pFill() {
            return pFill;
        }

        @Override
        public Paint pCard() {
            return pCard;
        }

        @Override
        public Paint pTrack() {
            return pTrack;
        }

        @Override
        public Paint pGpuTrack() {
            return pGpuTrack;
        }

        @Override
        public Paint pSoftFill() {
            return pSoftFill;
        }

        @Override
        public Paint pDot() {
            return pDot;
        }

        @Override
        public StringBuilder sb1() {
            return sb1;
        }

        @Override
        public StringBuilder sb2() {
            return sb2;
        }

        @Override
        public StringBuilder sb3() {
            return sb3;
        }

        @Override
        public Theme theme() {
            return req.themeRef;
        }

        @Override
        public float fLabel() {
            return fLabel;
        }

        @Override
        public float fBadge() {
            return fBadge;
        }

        @Override
        public float innerPad() {
            return innerPad;
        }

        @Override
        public float u() {
            return u;
        }

        @Override
        public float borderW() {
            return borderW;
        }

        @Override
        public int badgeBg(int tone) {
            switch (tone) {
                case TONE_OK:
                    return req.bOkBg;
                case TONE_WARN:
                    return req.bWarnBg;
                case TONE_ERR:
                    return req.bErrBg;
                case TONE_INFO:
                    return req.bInfoBg;
                default:
                    return req.bDimBg;
            }
        }

        @Override
        public int badgeFg(int tone) {
            switch (tone) {
                case TONE_OK:
                    return req.bOkFg;
                case TONE_WARN:
                    return req.bWarnFg;
                case TONE_ERR:
                    return req.bErrFg;
                case TONE_INFO:
                    return req.bInfoFg;
                default:
                    return req.bDimFg;
            }
        }

        @Override
        public int badgeBd(int tone) {
            switch (tone) {
                case TONE_OK:
                    return req.bOkBd;
                case TONE_WARN:
                    return req.bWarnBd;
                case TONE_ERR:
                    return req.bErrBd;
                case TONE_INFO:
                    return req.bInfoBd;
                default:
                    return req.bDimBd;
            }
        }

        @Override
        public boolean bannerActive() {
            return req.bannerActive;
        }

        @Override
        public int bannerType() {
            return req.bannerType;
        }

        @Override
        public int bannerErrBg() {
            return req.bannerErrBg;
        }

        @Override
        public int bannerWarnBg() {
            return req.bannerWarnBg;
        }

        @Override
        public String speedBadgeText() {
            return req.speedBadgeText;
        }

        @Override
        public int speedBadgeTone() {
            return req.speedBadgeTone;
        }

        @Override
        public int batteryLevel() {
            return req.batLevel;
        }

        @Override
        public int batteryDir() {
            return req.batDir;
        }

        @Override
        public int batteryMa() {
            return req.batMa;
        }

        @Override
        public boolean batteryHasCurrent() {
            return req.batHas;
        }

        // ------------------------------------------- host services (bake)

        @Override
        public boolean layersDirty() {
            return false;
        }

        @Override
        public boolean rectVisible(float y, float h) {
            return true;
        }

        @Override
        public int fillGreen() {
            return req.fillGreen;
        }

        @Override
        public int fillCyan() {
            return req.fillCyan;
        }

        @Override
        public long thinkHoldUntil() {
            return req.thinkHoldUntil;
        }

        @Override
        public int thinkHoldSlot() {
            return req.thinkHoldSlot;
        }

        @Override
        public int errors120() {
            return req.errors120;
        }

        @Override
        public void drawLegendChip(Canvas canvas, float x, float yTop,
                                   int color, String label, double value,
                                   int decimals, float font) {
            // step 1: the legends stay main-thread lazy bakes blitted
            // over the body; the body pass never draws them
        }

        @Override
        public void drawCardHead(Canvas canvas, float cardX, float cardW,
                                 float headY, CharSequence title,
                                 CharSequence badge, int tone) {
            CardHead.head(canvas, this, cardX, cardW, headY, title, null,
                    0, badge, tone);
        }

        @Override
        public void drawCardHeadTail(Canvas canvas, float cardX, float cardW,
                                     float headY, CharSequence title,
                                     CharSequence tail, int tailColor,
                                     CharSequence badge, int tone) {
            CardHead.head(canvas, this, cardX, cardW, headY, title, tail,
                    tailColor, badge, tone);
        }

        @Override
        public void drawBadge(Canvas canvas, CharSequence text, int tone,
                              float rightX, float cy) {
            CardHead.badge(canvas, this, text, tone, rightX, cy);
        }

        @Override
        public void blitChromeLayer(Canvas canvas, ChartLayer[] arr,
                                    int slot, float x, float y, float w,
                                    float h, float plotX, float plotY,
                                    float plotW, float plotH, double yMin,
                                    double yMax, float font, boolean frame) {
            // step 1: the chrome stays a main-thread lazy blit over the
            // body; the body pass skips it
        }

        @Override
        public void blitRampSeries(Canvas canvas, ChartLayer[] arr,
                                   int slot, float plotX, float plotY,
                                   float plotW, float plotH, float pxPerSec,
                                   RampLine ramp, int[] lut, int[] fillLut) {
            // the series layers come from the packet; the body pass skips
            // them
        }

        @Override
        public void blitPlainSeries(Canvas canvas, ChartLayer[] arr,
                                    int slot, float plotX, float plotY,
                                    float plotW, float plotH,
                                    float pxPerSec, Path fill, Path line,
                                    int fillCol, int lineCol, Path mean,
                                    int meanCol) {
        }

        @Override
        public void invalidateChartLayers(boolean geometry) {
            // the worker never re-enters the main-thread invalidation
        }

        @Override
        public void setRow2H(float row2H) {
            // the worker never re-enters the main-thread layout
        }
    }

    /** Rasterizes one plain series chart into its packet layer: the old
     *  inline bake moved verbatim (same translate expression — including
     *  the plotX round trip the float rounding makes visible — same draw
     *  order, same colors), so the pixels stay bit-identical to the
     *  pre-worker build. The colors mirror what the panels pass to
     *  blitPlainSeries (fill via host.fillGreen/fillCyan, line/mean via
     *  the theme tones), captured into the request. */
    private void bakePlainLayer(ChartLayer[] arr, int slot, float plotX,
                                float plotW, float plotH, float pxPerSec,
                                double anchor, double left, Path fill,
                                int fillCol, Path line, int lineCol,
                                Path mean, int meanCol) {
        ChartLayer se = ensureSeries(arr, slot, plotW, plotH);
        se.clear();
        se.cnv.save();
        float tx = plotX + (float) ((anchor - left) * pxPerSec);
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

    /** Rasterizes one ramp series chart into its packet layer: the old
     *  inline bake moved verbatim (fills first, then the strokes). */
    private void bakeRampLayer(ChartLayer[] arr, int slot, float plotX,
                               float plotW, float plotH, float pxPerSec,
                               double anchor, double left, RampLine ramp,
                               int[] lut, int[] fillLut) {
        ChartLayer se = ensureSeries(arr, slot, plotW, plotH);
        se.clear();
        se.cnv.save();
        float tx = plotX + (float) ((anchor - left) * pxPerSec);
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

    /** Copies one built plain series into the packet's vector slot,
     *  offset into bitmap-local coordinates (the bake translate) — the
     *  main-thread vector draw then lands exactly where the blit would
     *  (kiosk-perf 0.7.0). No-op where the vector path is off. */
    private void vecCopyPlain(VecSeries[] arr, int slot,
                              Path fill, Path line, Path mean, float ox) {
        if (!vectorSeries) {
            return;
        }
        VecSeries vs = arr[slot];
        if (vs == null) {
            vs = arr[slot] = new VecSeries();
        }
        vs.ramp = false;
        if (fill != null) {
            vs.fill.set(fill);
            vs.fill.offset(ox, 0f);
        } else {
            vs.fill.reset();
        }
        vs.line.set(line);
        vs.line.offset(ox, 0f);
        vs.mean.reset();
        if (mean != null) {
            vs.mean.set(mean);
            vs.mean.offset(ox, 0f);
        }
    }

    /** Copies one built ramp series into the packet's vector slot: all
     *  LUT buckets (an unused bucket copies empty — set() from an empty
     *  scratch path resets the target, so no stale pixels survive).
     *  kiosk-perf 0.7.0. */
    private void vecCopyRamp(VecSeries[] arr, int slot,
                             RampLine ramp, float ox) {
        if (!vectorSeries) {
            return;
        }
        VecSeries vs = arr[slot];
        if (vs == null) {
            vs = arr[slot] = new VecSeries();
        }
        vs.ramp = true;
        if (vs.rampLine == null) {
            vs.rampLine = new Path[Theme.LUT_STEPS];
            vs.rampFill = new Path[Theme.LUT_STEPS];
            for (int b = 0; b < Theme.LUT_STEPS; b++) {
                vs.rampLine[b] = new Path();
                vs.rampFill[b] = new Path();
            }
        }
        int maskLine = 0;
        int maskFill = 0;
        for (int b = 0; b < Theme.LUT_STEPS; b++) {
            vs.rampFill[b].set(ramp.fills[b]);
            vs.rampFill[b].offset(ox, 0f);
            vs.rampLine[b].set(ramp.paths[b]);
            vs.rampLine[b].offset(ox, 0f);
            if (!vs.rampFill[b].isEmpty()) {
                maskFill |= 1 << b;
            }
            if (!vs.rampLine[b].isEmpty()) {
                maskLine |= 1 << b;
            }
        }
        vs.rampMaskFill = maskFill;
        vs.rampMaskLine = maskLine;
    }

    /** Copies the published ceilings into the dash state the chrome blits
     *  read (the worker computed them; the panels stay unchanged). */
    private void adoptPacketState(BakePacket pkt) {
        dash.ansYMax = pkt.ansYMax;
        dash.preYMax = pkt.preYMax;
        dash.pcieYMax = pkt.pcieYMax;
        System.arraycopy(pkt.gpuTempYMin, 0, dash.gpuTempYMin, 0,
                MAX_GPU_SERIES);
        System.arraycopy(pkt.gpuTempYMax, 0, dash.gpuTempYMax, 0,
                MAX_GPU_SERIES);
        System.arraycopy(pkt.gpuPcieYMax, 0, dash.gpuPcieYMax, 0,
                MAX_GPU_SERIES);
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

    // ------------------------------------------------- PanelCtx (0.6.27)

    /** The main-thread draw context (kiosk-perf 0.6.27 design §3.2):
     *  every getter wraps the injected field or the live facade state,
     *  so the panel draw code is unchanged on this thread. The bake
     *  worker gets its own context with private Paint/StringBuilder
     *  clones and captured scalars (design §6). */

    @Override
    public Paint pText() {
        return pText;
    }

    @Override
    public Paint pBorder() {
        return pBorder;
    }

    @Override
    public Paint pFill() {
        return pFill;
    }

    @Override
    public Paint pCard() {
        return pCard;
    }

    @Override
    public Paint pTrack() {
        return pTrack;
    }

    @Override
    public Paint pGpuTrack() {
        return pGpuTrack;
    }

    @Override
    public Paint pSoftFill() {
        return pSoftFill;
    }

    @Override
    public Paint pDot() {
        return pDot;
    }

    @Override
    public StringBuilder sb1() {
        return sb1;
    }

    @Override
    public StringBuilder sb2() {
        return sb2;
    }

    @Override
    public StringBuilder sb3() {
        return sb3;
    }

    @Override
    public Theme theme() {
        return theme;
    }

    @Override
    public float fLabel() {
        return fLabel;
    }

    @Override
    public float fBadge() {
        return fBadge;
    }

    @Override
    public float innerPad() {
        return innerPad;
    }

    @Override
    public float u() {
        return u;
    }

    @Override
    public float borderW() {
        return borderW;
    }

    @Override
    public int badgeBg(int tone) {
        switch (tone) {
            case TONE_OK:
                return bOkBg;
            case TONE_WARN:
                return bWarnBg;
            case TONE_ERR:
                return bErrBg;
            case TONE_INFO:
                return bInfoBg;
            default:
                return bDimBg;
        }
    }

    @Override
    public int badgeFg(int tone) {
        switch (tone) {
            case TONE_OK:
                return bOkFg;
            case TONE_WARN:
                return bWarnFg;
            case TONE_ERR:
                return bErrFg;
            case TONE_INFO:
                return bInfoFg;
            default:
                return bDimFg;
        }
    }

    @Override
    public int badgeBd(int tone) {
        switch (tone) {
            case TONE_OK:
                return bOkBd;
            case TONE_WARN:
                return bWarnBd;
            case TONE_ERR:
                return bErrBd;
            case TONE_INFO:
                return bInfoBd;
            default:
                return bDimBd;
        }
    }

    /** The banner decision drawBanner makes this frame (the same
     *  expression; computed live so a capture never reads a frame-stale
     *  flag). */
    @Override
    public boolean bannerActive() {
        return connectionErrors >= 2
                || (snapshot != null && lastAgoSec > STALE_AFTER_SEC);
    }

    @Override
    public int bannerType() {
        return connectionErrors >= 2 ? 1 : 2;
    }

    @Override
    public int bannerErrBg() {
        return cBannerErrBg;
    }

    @Override
    public int bannerWarnBg() {
        return cBannerWarnBg;
    }

    @Override
    public String speedBadgeText() {
        return dash.speedBadgeText;
    }

    @Override
    public int speedBadgeTone() {
        return dash.speedBadgeTone;
    }

    @Override
    public int batteryLevel() {
        return battery.levelPct();
    }

    @Override
    public int batteryDir() {
        return battery.stateDir();
    }

    @Override
    public int batteryMa() {
        return battery.currentMa();
    }

    @Override
    public boolean batteryHasCurrent() {
        return battery.hasCurrent();
    }

    // ---------------------------------------------------------------- footer

    /** The build · poll line was removed by user decision 2026-12-20 (it
     *  ate the bottom strip); the ComfyUI progress stays as a compact
     *  overlay at the very bottom while it is active. */
    /** The ComfyUI progress footer (running bar / error line). Drawn on
     *  either thread through the context (kiosk-perf 0.6.27): the facade
     *  on the main path, the bake context inside the body bitmap. */
    private void drawFooter(Canvas canvas, PanelCtx ctx, Snapshot s) {
        Snapshot.ComfyProgress cp = s.comfy;
        Paint pText = ctx.pText();
        Paint pFill = ctx.pFill();
        Paint pTrack = ctx.pTrack();
        Theme th = ctx.theme();
        StringBuilder sb2 = ctx.sb2();
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        if ("running".equals(cp.state)) {
            pText.setColor(th.textDim);
            Draw.text(canvas, pText, strComfyLabel, pad, footerTextY);
            float lx = pad + pText.measureText(strComfyLabel) + 5f * u;
            float frac = !Double.isNaN(cp.pct) ? (float) (cp.pct / 100.0) : 0f;
            pFill.setColor(th.accent);
            Draw.bar(canvas, pTrack, pFill, lx, footerMidY - barH / 2f,
                    footerBarW, barH, frac, barH / 2f, th.border);
            sb2.setLength(0);
            if (Double.isNaN(cp.pct)) {
                sb2.append(Draw.DASH);      // no "—%" next to an empty bar
            } else {
                Draw.fmtFixed(sb2, cp.pct, 0);
                sb2.append('%');
            }
            pText.setColor(th.text);
            Draw.text(canvas, pText, sb2, lx + footerBarW + 4f * u, footerTextY);
        } else if ("error".equals(cp.state)) {
            pText.setColor(th.err);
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
        // panel-internal text carries the density-floor scale (batch
        // K4), not the global fLabel
        pText.setTextSize(navTextSize);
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
        pBorder.setStrokeWidth(quickThumbRingW);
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

    /**
     * K14 #56b / K17: the settings chip (user decision 2026-12-26,
     * revised after the live test) — a small gear button in the top
     * corner of the dashboard, drawn in the WAITING branch ONLY
     * (gearChipActive gates both this draw site and the ACTION_DOWN
     * hit-test; the working dashboard shows no gear). The quick
     * panel theme button's grammar (chip card + glyph at 0.62 of the
     * chip), themed from the active palette; the geometry arrives
     * pre-resolved from computeLayout (gearChipRect), zero allocations
     * in the draw path. The icon carries no string: the canvas glyph
     * controls of this app (the quick panel theme button, the slider)
     * keep the same pattern — the universal gear metaphor carries the
     * meaning.
     */
    private void drawGearChip(Canvas canvas) {
        if (gearSize <= 0f) {
            return;   // pre-layout frame: nothing resolved yet
        }
        pCard.setColor(theme.card2);
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, gearX, gearY, gearSize,
                gearSize, chipRadius(gearSize), borderW);
        // leave the paint clean for the cards (user bug 2026-12-22:
        // the quick panel button's contract — pCard's only other
        // writer is applyTheme)
        pCard.setColor(theme.panel);
        pText.setColor(theme.text);
        Draw.iconGear(canvas, pText, gearX + gearSize / 2f,
                gearY + gearSize / 2f, gearSize * 0.62f);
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

    /**
     * K14 #56b: the gear chip geometry — a PURE function of the layout
     * numbers computeLayout has resolved (the view width, the display
     * density, the card margin {@code pad} and the content top below
     * the banner strip), resolved into {@code out[0..2] = {x, y, size}}
     * px. Unit-testable off-device (MonitorViewGeometryTest, the
     * PopupPanelsTest style); the draw path reads the cached fields.
     *
     * <p>Placement contract — the chip lives on the waiting screen
     * only (K17), so whenever it is drawn it must never overlap:
     * <ul>
     * <li>the banner plate: it sits AT the content top, which the
     *     caller passes banner-aware (mainY: below the banner strip
     *     whenever the banner is active);</li>
     * <li>the bottom popup panels (quick panel / nav pills): top
     *     corner, far above the footer slot;</li>
     * <li>the scroll indicator: the right edge keeps the card margin
     *     {@code pad}, and {@code pad = max(5, 9u)} is always
     *     {@code >= max(2, 3u) + 2} (the indicator column), so the
     *     chip stays left of it on every u;</li>
     * <li>the safe edges: the root view carries the inset padding
     *     (UiCompat.applySafeEdges), so the view bounds are already
     *     inside them.</li>
     * </ul>
     *
     * <p>Size: the quick panel theme button's physical floors
     * ({@code max(30 dp, 36 dp x uC) x density}, batch K4) — the chip
     * is a touch control, so it keeps the popup panels' dp floor
     * (&gt;= {@link SettingsSections#TOUCH_MIN_DP}) instead of a px
     * ratio that collapses on phones.
     */
    static void gearChipRect(float[] out, float w, float density,
                             float pad, float contentTop) {
        float uC = Math.min(Math.max(w / density / 1024f,
                SettingsSections.CONTROL_FLOOR), 1f);
        float size = Math.max(30f, 36f * uC) * density;
        out[0] = w - pad - size;
        out[1] = contentTop;
        out[2] = size;
    }

    /**
     * K17 (user bug 2026-12-26, after the live test): the gear chip is
     * a WAITING-SCREEN affordance only. This is the single shared
     * condition both consumers read — the onDraw waiting branch draws
     * the chip through it and the ACTION_DOWN hit-test gates on it —
     * so draw and hit-test cannot drift: while a snapshot is present
     * (the working dashboard) the gear rect swallows no tap and the
     * finger falls through to the normal tap/panel logic. The pure
     * form keeps the predicate unit-testable off-device, like
     * {@link #gearChipRect}.
     *
     * <p>The flag IS the waiting condition: true exactly while no
     * snapshot is present (snapshot == null) — the instance form
     * passes it through verbatim.
     */
    static boolean gearChipActive(float gearSize, boolean waiting) {
        return gearSize > 0f && waiting;
    }

    /** The instance form of {@link #gearChipActive(float, boolean)}:
     *  the cached gear size and the WAITING flag — {@code snapshot ==
     *  null} IS the waiting condition, passed through as-is. */
    private boolean gearChipActive() {
        return gearChipActive(gearSize, snapshot == null);
    }

    /** Pure rect hit-test shared by the plate hold (K14 #56a) and the
      *  gear tap (K14 #56b): inclusive edges. The banner hit region
      *  uses the cached banner geometry drawBanner draws from — one
      *  source, no duplicated magic numbers. */
    static boolean inRect(float x, float y, float left, float top,
                          float right, float bottom) {
        return x >= left && x <= right && y >= top && y <= bottom;
    }

    /**
     * Pure hold-gate predicate (K14 #8): true when the displacement
     * from the pointer's down anchor is beyond the threshold (squared
     * compare, no sqrt — the gesture path stays allocation- and
     * trig-free).
     */
    static boolean beyondMoveGate(float dx, float dy, float threshold) {
        return dx * dx + dy * dy > threshold * threshold;
    }

    /** The gesture arbitration threshold in px: the dominant-axis
      *  swipe / scroll arbitration and the hold movement gates (K14
      *  #8 / #56a) share the one number. */
    private float gestureThreshold() {
        return Math.max(36f, 48f * u);
    }

    /** K14 #8: true when any active pointer moved beyond its down
      *  anchor past the gesture arbitration threshold — the holds
      *  disarm, whatever panel state the MOVE early returns would idle
      *  in (a three-finger grip on the glass must never open Settings
      *  by itself). */
    private boolean holdsMovedBeyondGate(MotionEvent e) {
        float threshold = gestureThreshold();
        int count = e.getPointerCount();
        for (int i = 0; i < count && i < holdAnchorX.length; i++) {
            if (beyondMoveGate(e.getX(i) - holdAnchorX[i],
                    e.getY(i) - holdAnchorY[i], threshold)) {
                return true;
            }
        }
        return false;
    }

    /** Disarms the NO CONNECTION plate hold (K14 #56a): movement past
      *  the gesture gate, a second finger or the lift all end it — the
      *  hold fires only a stationary SETTINGS_HOLD_MS press. */
    private void disarmBannerHold() {
        if (bannerHoldPressing) {
            bannerHoldPressing = false;
            ui.removeCallbacks(bannerHold);
        }
    }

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
            // K14 #8: the hold-gate anchor — the first contact of the
            // press, captured before ANY branch below (the quick/nav
            // panel early returns would leave the shared downX/downY
            // stale for the movement gate).
            holdAnchorX[0] = x;
            holdAnchorY[0] = y;
            // K14 #56b / K17: the gear chip opens Settings on tap —
            // but ONLY while the dashboard waits for its first
            // snapshot (user decision 2026-12-26, revised after the
            // live test: the working dashboard shows no gear, so this
            // gate reads the same gearChipActive condition the draw
            // site uses). Waiting-state gear taps stay outside the
            // double-tap detector: they never pair into a quick-panel
            // double tap and never track as a swipe/scroll candidate.
            // In the connected branch the rect swallows nothing — the
            // tap falls through to the panel branches and the tap
            // logic below.
            if (gearChipActive() && inRect(x, y, gearX, gearY,
                    gearX + gearSize, gearY + gearSize)) {
                if (navListener != null) {
                    navListener.onOpenSettings();
                }
                return true;
            }
            if (quickPanelVisible) {
                // quick panel wins while it is up: the theme button
                // fires on down, the slider zone starts a drag (a tap
                // on the track jumps the thumb, like Settings), any
                // other touch closes the panel — the closing touch
                // keeps going into the shared down initialisation
                // below (K14 #60), the nav panel's contract.
                if (x >= quickBtnX && x <= quickBtnX + quickBtnSize
                        && y >= quickBtnY && y <= quickBtnY + quickBtnSize) {
                    if (quickListener != null) {
                        quickListener.onToggleTheme();
                    }
                    scheduleQuickHide();
                    return true;
                }
                // the drag band never leaves the compact panel: a tap
                // just outside it still closes the panel. The band is
                // resolved in PopupPanels with physical floors (batch
                // K4): the full band stays >= 32 dp on every density
                float sliderBand = quickSliderBand;
                if (x >= quickSliderX - quickThumbR
                        && x <= quickSliderX + quickSliderW + quickThumbR
                        && y >= quickSliderCy - sliderBand
                        && y <= quickSliderCy + sliderBand) {
                    quickSliderDrag = true;
                    applyQuickSlider(x);
                    return true;
                }
                // K14 #60: the touch that closes the quick panel is
                // not spent — it continues into the shared down
                // initialisation below, so a three-finger hold started
                // while the panel is up reaches the settings gesture
                // (the panel contract otherwise: the theme button
                // fires on down, the slider zone drags, auto-hide
                // unchanged).
                hideQuickPanel();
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
            // K14 #56a: a long-press on the NO CONNECTION plate opens
            // Settings (user decision 2026-12-26). The hit region is
            // the banner plate rect — the same cached geometry
            // drawBanner draws from, no duplicated magic numbers. The
            // hold shares the three-finger hold's threshold
            // (SETTINGS_HOLD_MS) and its movement gate; a fast tap
            // lifts before the hold fires, so the double-tap quick
            // panel keeps working on the plate too. Only active while
            // the offline plate is up (connectionErrors >= 2).
            if (bannerH > 0f && connectionErrors >= 2
                    && inRect(x, y, bannerX, bannerY,
                            bannerX + bannerW, bannerY + bannerH)) {
                bannerHoldPressing = true;
                ui.removeCallbacks(bannerHold);
                ui.postDelayed(bannerHold, SETTINGS_HOLD_MS);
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
            // K14 #8 + #56a: the holds own their movement gate — a
            // pointer traveling past the gesture arbitration threshold
            // disarms them, whatever panel state the early returns
            // below would idle in (a three-finger grip on the glass
            // must never open Settings by itself; a stationary hold
            // keeps firing exactly as before).
            if (settingsPressing || bannerHoldPressing) {
                if (holdsMovedBeyondGate(e)) {
                    if (settingsPressing) {
                        settingsPressing = false;
                        ui.removeCallbacks(settingsHold);
                    }
                    disarmBannerHold();
                }
            }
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
            float threshold = gestureThreshold();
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
            // K14 #8: the new pointer's movement-gate anchor — captured
            // here because downX/downY only track the first contact.
            int idx = e.getActionIndex();
            if (idx >= 0 && idx < holdAnchorX.length) {
                holdAnchorX[idx] = e.getX(idx);
                holdAnchorY[idx] = e.getY(idx);
            }
            // the multi-finger press owns the gesture: a banner hold in
            // flight steps aside (the three-finger settings hold owns
            // multi-finger presses, never both at once)
            disarmBannerHold();
            // the three-finger settings hold owns multi-finger presses:
            // they never count towards a double tap, and they break the
            // triple-tap chain (K16) as well
            multiTouchGesture = true;
            doubleTap.reset();
            tripleTap.reset();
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
                long nowMs = SystemClock.uptimeMillis();
                float tapX = e.getX();
                float tapY = e.getY();
                // K16/K17: the triple tap raises the nav panel (user
                // decision 2026-12-26, revised after the live test:
                // the triple must not conflict with the double, and
                // the working dashboard keeps its gear hidden). The
                // third qualifying tap within the window and radius
                // closes the quick panel the double tap just raised
                // and opens the nav panel through showNavPanel() —
                // the EXACT call the horizontal swipe uses (the
                // ACTION_MOVE arbitration branch above), same
                // semantics: the panel opens and its 5 s auto-hide
                // starts. Settings stays reachable through the
                // panel's own settings button. The fired triple
                // consumes the detector (tap() resets the chain), so
                // the next double tap pairs from scratch and stays
                // instant. Trade-off: the tap that closes the quick
                // panel is itself a tap candidate (K14 #60), so a
                // closing tap inside the window + radius IS the third
                // tap — the gate cannot tell the two apart; the
                // window + radius pair is what keeps them apart: a
                // closing tap that comes later or farther does not
                // fire, it breaks the chain instead.
                if (tripleTap.tap(nowMs, tapX, tapY)) {
                    hideQuickPanel();
                    showNavPanel();
                    doubleTap.reset();
                } else {
                    doubleTapNow = doubleTap.up(nowMs, tapX, tapY);
                }
            } else {
                doubleTap.reset();
                tripleTap.reset();
            }
            swipeTracking = false;
            scrollTracking = false;
            settingsFingers = 0;
            if (settingsPressing) {
                settingsPressing = false;
                ui.removeCallbacks(settingsHold);
            }
            // K14 #56a: the lift ends the plate hold — a fast tap (the
            // double-tap candidate) never reaches the hold threshold
            disarmBannerHold();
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

    /** Re-reads the two settings rows that change draw behaviour
     *  (kiosk-perf 0.7.1): the glide divider (draw rate: авто = SDK
     *  gate, 10/30 = forced) with its eco suppression, and the series
     *  channel (авто = SDK gate, вектор/битмап = forced). Called from
     *  the constructor and from the activity onResume — a settings pick
     *  applies on the monitor's next resume, the live contract the
     *  orientation row uses. */
    public void applySettingsOverrides() {
        String rate = Prefs.drawRate(getContext());
        glideDivider = Prefs.resolveDrawDivider(
                rate, Build.VERSION.SDK_INT);
        ecoAllowed = Prefs.DRAW_RATE_AUTO.equals(rate);
        vectorSeries = Prefs.resolveSeriesMode(
                Prefs.seriesMode(getContext()), Build.VERSION.SDK_INT);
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
        // mapping and the visible slice change — computeLayout ends with
        // invalidateChartLayers(true), which re-anchors the series paths
        // through a fresh bake request; geometry from the fresh layout.
        computeLayout(getWidth(), getHeight());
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
            // a new hold re-arms the expiry edge trigger (§3.7)
            thinkHoldFired = false;
            if (slot >= 0) {
                thinkHoldSlot = slot;
            }
        }
    }

}