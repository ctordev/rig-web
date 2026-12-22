package org.rigweb.kiosk.ui.dash;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

import org.rigweb.kiosk.net.RigClient;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.ui.Draw;
import org.rigweb.kiosk.ui.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The GPU row (refactor plan §4.2, wave A step 5): the visibility
 * selection (engineDeviceIndices semantics), the two-height grid (P2-1)
 * and the card drawing. The offscreen-layer bakes, the chrome helpers
 * and the invalidation hooks stay with the facade and arrive through
 * GpuHost / Chrome; the Paint fields, the StringBuilder pools, the rings,
 * the series paths and the layer arrays are the facade's and arrive
 * through Inputs (zero allocations in the draw path).
 */
public final class GpuPanel {

    /** Badge pill tones (== MonitorView TONE_*; the facade's are private,
     *  the panel keeps its own copies to avoid an import cycle). */
    private static final int TONE_OK = 0;
    private static final int TONE_DIM = 4;

    /** Readable floor of ONE GPU chart plot (acceptance P2-1): the utilization
     *  and temperature plots never shrink below this. A viewport that cannot
     *  afford the natural card stack scrolls instead of squeezing the plots
     *  into an unreadable strip (see computeGpuGrid / scrollY). */
    private static final float GPU_PLOT_MIN = 44f;

    /** Ellipsis glyph for the head-line truncation (shared convention:
     *  strata/SpeedPanel, InstancePanel). */
    private static final String strEllipsis = "…";

    /** Immutable references the panel draws with. */
    public static final class Inputs {
        public final Chrome chrome;
        public final GpuHost host;
        public final Paint pText;
        public final Paint pBorder;
        public final Paint pFill;
        public final Paint pCard;
        public final Paint pGpuTrack;
        public final StringBuilder sb1;
        public final StringBuilder sb2;
        public final Ring[] rGpuUtil;
        public final Ring[] rGpuTemp;
        public final Ring[] rGpuPcie;
        public final RampLine[] pGpuUtilRamp;
        public final RampLine[] pGpuTempRamp;
        public final Path[] pGpuPcieLine;
        public final Path[] pGpuPcieFill;
        public final ChartLayer[] gpuChrome;
        public final ChartLayer[] gpuLegend;
        public final ChartLayer[] gpuSeries;
        public final int[] cHeatFill;
        public final int[] cTempFill;
        public final DashState dash;
        public final Strings strings;

        public Inputs(Chrome chrome, GpuHost host, Paint pText,
                      Paint pBorder, Paint pFill, Paint pCard,
                      Paint pGpuTrack, StringBuilder sb1, StringBuilder sb2,
                      Ring[] rGpuUtil, Ring[] rGpuTemp, Ring[] rGpuPcie,
                      RampLine[] pGpuUtilRamp, RampLine[] pGpuTempRamp,
                      Path[] pGpuPcieLine, Path[] pGpuPcieFill,
                      ChartLayer[] gpuChrome, ChartLayer[] gpuLegend,
                      ChartLayer[] gpuSeries, int[] cHeatFill,
                      int[] cTempFill, DashState dash, Strings strings) {
            this.chrome = chrome;
            this.host = host;
            this.pText = pText;
            this.pBorder = pBorder;
            this.pFill = pFill;
            this.pCard = pCard;
            this.pGpuTrack = pGpuTrack;
            this.sb1 = sb1;
            this.sb2 = sb2;
            this.rGpuUtil = rGpuUtil;
            this.rGpuTemp = rGpuTemp;
            this.rGpuPcie = rGpuPcie;
            this.pGpuUtilRamp = pGpuUtilRamp;
            this.pGpuTempRamp = pGpuTempRamp;
            this.pGpuPcieLine = pGpuPcieLine;
            this.pGpuPcieFill = pGpuPcieFill;
            this.gpuChrome = gpuChrome;
            this.gpuLegend = gpuLegend;
            this.gpuSeries = gpuSeries;
            this.cHeatFill = cHeatFill;
            this.cTempFill = cTempFill;
            this.dash = dash;
            this.strings = strings;
        }
    }

    /** The GPU row's string resources: the facade reads them once in its
     *  constructor into this holder (the panel keeps the reference, the
     *  fields are filled after construction). */
    public static final class Strings {
        public String lblGpu;
        public String msgNoGpus;
        public String lgPcie;
        public String lgLoad;
        public String lgTemp;
    }

    private final Inputs in;
    private final Chrome chrome;
    private final GpuHost host;
    private final Paint pText;
    private final Paint pBorder;
    private final Paint pFill;
    private final Paint pCard;
    private final Paint pGpuTrack;
    private final StringBuilder sb1;
    private final StringBuilder sb2;
    private final Ring[] rGpuUtil;
    private final Ring[] rGpuTemp;
    private final Ring[] rGpuPcie;
    private final RampLine[] pGpuUtilRamp;
    private final RampLine[] pGpuTempRamp;
    private final Path[] pGpuPcieLine;
    private final Path[] pGpuPcieFill;
    private final ChartLayer[] gpuChrome;
    private final ChartLayer[] gpuLegend;
    private final ChartLayer[] gpuSeries;
    private final int[] cHeatFill;
    private final int[] cTempFill;
    private final DashState dash;
    private final Strings strings;

    // visibility filter (engineDeviceIndices semantics): gpuSel holds HOST
    // positions — the history buffers are positional per the HistoryPoint
    // contract, so a buffer slot is the position in the snapshot's gpus
    // array. When the engine's device set changes between snapshots (model
    // switch) the positional mapping may shift — the same trade-off the
    // web app documents.
    private final int[] gpuSel = new int[DashState.GPU_SERIES];
    private final int[] gpuSelPrev = new int[DashState.GPU_SERIES];
    private int gpuSelCount;
    private boolean gpuSelFiltered;
    private int lastGpuGridCount = -1;
    /** Last NON-EMPTY GPU set: a transient collector failure publishes
     *  gpus: [] and the web keeps the cards alive on the newest non-empty
     *  topology (Dashboard.tsx gpus useMemo) — the kiosk does the same,
     *  the Gpu rows are immutable so holding the array is safe.
     *  Rig-scoped (audit S7): {@link #urlGen} invalidates the set on a
     *  rig URL change, so a different machine's GPUs are never borrowed
     *  across. Accepted limitation (web parity): a rig that legitimately
     *  settles on an empty gpus: [] after having reported some keeps
     *  drawing the last known set — telling a transient collector failure
     *  from a real removal needs a time window the web does not have
     *  either. */
    private Snapshot.Gpu[] gpuFallback;
    /** The RigClient baseUrl generation this panel last saw (audit S7);
     *  -1 until the first snapshot. */
    private int urlGen = -1;
    private boolean pcieOk;            // any visible card has PCIe counters
    private boolean lastPcieOk;
    private boolean lastPcieOkInit;

    // grid geometry + measured widths (panel-owned state)
    private final float[] gpuKX = new float[DashState.GPU_SERIES];
    private final float[] gpuKY = new float[DashState.GPU_SERIES];
    private float gpuKW;
    private float gpuKH;
    private boolean gpuCompact;
    private float gpuHeadOff;
    private float gpuBodyTopOff;
    private float gpuBarsW;
    private float gpuBarsGap;
    private float gpuChartsXOff;
    private float gpuChartsW;
    private float pxPerSecGpu;         // GPU plot time scale
    private float gpuUtilH;
    private float gpuRow2YOff;
    private float gpuRow2H;
    private float gpuRow2Gap;
    private float gpuTempWFull;
    private float gpuTempWHalf;
    private float gpuLegendH;
    private float gpuPlotHUtil;
    private float gpuPlotHTemp;
    private float gpuIconS;
    private float gpuTrackW;
    private float gpuTrackTopOff;
    private float gpuTrackH;

    // layout inputs refreshed by computeGrid (the facade recomputes them
    // in computeLayout before calling in)
    private float mainW;
    private float gap;
    private float pad;
    private float innerPad;
    private float fLabel;
    private float fTiny;
    private float fLegend;
    private float fBadge;
    private float u;
    private float chartLegPad;
    private float axisGutterW;
    private boolean portrait;
    private float row2Y;
    private float row2H;
    private float cardR;
    private float borderW;

    // per-draw context (single-threaded, assigned at draw start)
    private Theme theme;

    public GpuPanel(Inputs in) {
        this.in = in;
        chrome = in.chrome;
        host = in.host;
        pText = in.pText;
        pBorder = in.pBorder;
        pFill = in.pFill;
        pCard = in.pCard;
        pGpuTrack = in.pGpuTrack;
        sb1 = in.sb1;
        sb2 = in.sb2;
        rGpuUtil = in.rGpuUtil;
        rGpuTemp = in.rGpuTemp;
        rGpuPcie = in.rGpuPcie;
        pGpuUtilRamp = in.pGpuUtilRamp;
        pGpuTempRamp = in.pGpuTempRamp;
        pGpuPcieLine = in.pGpuPcieLine;
        pGpuPcieFill = in.pGpuPcieFill;
        gpuChrome = in.gpuChrome;
        gpuLegend = in.gpuLegend;
        gpuSeries = in.gpuSeries;
        cHeatFill = in.cHeatFill;
        cTempFill = in.cTempFill;
        dash = in.dash;
        strings = in.strings;
    }

    /** Facade accessors: the path builders (rebuildChartPaths) and the
     *  ceilings (recomputeCeilings) stay with the orchestrator and read
     *  the selection / grid numbers through these. */
    public int selCount() {
        return gpuSelCount;
    }

    /** Host position of slot k. */
    public int selAt(int k) {
        return gpuSel[k];
    }

    public float pxPerSecGpu() {
        return pxPerSecGpu;
    }

    public float plotHUtil() {
        return gpuPlotHUtil;
    }

    public float plotHTemp() {
        return gpuPlotHTemp;
    }

    public float chartsW() {
        return gpuChartsW;
    }

    /** Any visible card has a PCIe counters source (the speed card's
     *  column count depends on it). */
    public boolean lastPcieOk() {
        return lastPcieOk;
    }

    /** Test seam (GpuPanelTest): the compact flag and the card height of
     *  the last computeGrid call — the grid geometry is otherwise only
     *  observable through the draw path. */
    boolean gridCompact() {
        return gpuCompact;
    }

    float gridKH() {
        return gpuKH;
    }

    /** Per-snapshot GPU state: the fallback set, the visibility selection
     *  (which may rebuild the grid and rebake the layers through the host)
     *  and the PCIe source flag. Returns true when the PCIe column state
     *  changed (the caller rebakes the speed charts). */
    public boolean onSnapshot(Snapshot s) {
        // Rig-scoped fallback (audit S7): a different rig base URL means
        // a different machine — drop the borrowed GPU cards before the
        // new snapshot's own set (if any) takes over.
        if (RigClient.baseUrlGeneration() != urlGen) {
            urlGen = RigClient.baseUrlGeneration();
            gpuFallback = null;
        }
        if (s.gpus.length > 0) {
            gpuFallback = s.gpus;
        }
        recomputeGpuSelection(s);
        boolean po = computePcieOk(s);
        if (po != lastPcieOk || !lastPcieOkInit) {
            lastPcieOk = po;
            lastPcieOkInit = true;
            pcieOk = po;
            return true;
        }
        return false;
    }


    /**
     * GPU visibility filter (rig-web engineDeviceIndices semantics): when
     * the topology reports the engine's device set, only those GPUs are
     * shown (matched by host idx); otherwise the whole host is the fallback
     * (engine down / set unknown). Rebuilds the row grid only when the
     * visible set changes.
     */
    private void recomputeGpuSelection(Snapshot s) {
        Snapshot.Gpu[] src = gpusForDraw(s);
        int n = src != null ? Math.min(src.length, DashState.GPU_SERIES) : 0;
        Snapshot.Topology t = s.topology;
        int[] used = t != null ? t.engineDevs : null;
        boolean filtered = used != null && used.length > 0;
        int cnt = 0;
        if (filtered) {
            for (int i = 0; i < n; i++) {
                int idx = src[i].idx;
                for (int j = 0; j < used.length; j++) {
                    if (used[j] == idx) {
                        gpuSel[cnt++] = i;
                        break;
                    }
                }
            }
        } else {
            for (int i = 0; i < n; i++) {
                gpuSel[cnt++] = i;
            }
        }
        boolean changed = cnt != gpuSelCount || filtered != gpuSelFiltered;
        for (int k = 0; !changed && k < cnt; k++) {
            if (gpuSelPrev[k] != gpuSel[k]) {
                changed = true;
            }
        }
        gpuSelCount = cnt;
        gpuSelFiltered = filtered;
        if (changed) {
            System.arraycopy(gpuSel, 0, gpuSelPrev, 0, cnt);
            if (cnt != lastGpuGridCount) {
                lastGpuGridCount = cnt;
                host.setRow2H(computeGrid(mainW, gap, pad,
                        innerPad, fLabel, fTiny, fLegend, fBadge, u,
                        chartLegPad, axisGutterW, portrait, row2Y,
                        row2H, cardR, borderW));
            }
            // the slot->ring mapping moved: legends and series rebake
            host.invalidateChartLayers(true);
        }
    }

    /** The GPU rows the cards draw from: the snapshot's own set, falling
     *  back to the last non-empty one through a transient collector failure
     *  (the web rule, see gpuFallback). Null when no GPU was ever seen. */
    private Snapshot.Gpu[] gpusForDraw(Snapshot s) {
        return s.gpus.length > 0 ? s.gpus : gpuFallback;
    }

    /** Any visible card has a PCIe throughput source (pcieOk, Dashboard.tsx). */
    private boolean computePcieOk(Snapshot s) {
        Snapshot.Gpu[] src = gpusForDraw(s);
        if (src == null) {
            return false;
        }
        for (int k = 0; k < gpuSelCount; k++) {
            if (src[gpuSel[k]].pcieCounters) {
                return true;
            }
        }
        return false;
    }

    /** GPU row grid: columns, card height and the P2-1 two-height branch
     *  (the scroll trigger when the proportional share cannot afford the
     *  full card stack, acceptance P3-1). Returns the row height:
     *  the compact branch stretches row2H past the proportional share
     *  and the facade scroll clamp reads it back (host.setRow2H). */
    public float computeGrid(float mainW, float gap, float pad,
                             float innerPad, float fLabel, float fTiny,
                             float fLegend, float fBadge, float u,
                             float chartLegPad, float axisGutterW,
                             boolean portrait, float row2Y, float row2H,
                             float cardR, float borderW) {
        this.mainW = mainW;
        this.gap = gap;
        this.pad = pad;
        this.innerPad = innerPad;
        this.fLabel = fLabel;
        this.fTiny = fTiny;
        this.fLegend = fLegend;
        this.fBadge = fBadge;
        this.u = u;
        this.chartLegPad = chartLegPad;
        this.axisGutterW = axisGutterW;
        this.portrait = portrait;
        this.row2Y = row2Y;
        this.cardR = cardR;
        this.borderW = borderW;
        int n = Math.max(1, gpuSelCount);
        // portrait stacks the GPU cards one per row so they fill the height
        // (the web grid reflows to a single column below its breakpoint)
        int cols = portrait ? (n >= 2 ? 1 : n) : (n <= 3 ? n : 2);
        int rows = (n + cols - 1) / cols;
        float cg = gap;
        gpuKW = (mainW - (cols - 1) * cg) / cols;

        gpuHeadOff = innerPad + fLabel * 0.85f;
        // The header badge («NN %» pill) is centred on the header baseline
        // (h = fBadge * 1.75), so its bottom edge reaches below the old
        // body-top line and the side-bar icon row touched it (user:
        // 2026-12-20). The body now starts at the badge bottom + an air
        // gap; the plot heights below are derived from the body height, so
        // they absorb the shift without touching other elements.
        float badgeBot = gpuHeadOff - fLabel * 0.30f + fBadge * 0.875f;
        gpuBodyTopOff = badgeBot + Math.max(4f, 6f * u);
        gpuBarsGap = Math.max(3f, 5f * u);
        // Side-bar columns are the icons/tracks themselves: the old width
        // reserved room for the numeric captions that no longer exist and
        // left dead margins around the thin tracks (user: 2026-12-20). The
        // freed width goes to the charts.
        gpuIconS = Math.max(10f, 13f * u);
        gpuTrackW = Math.max(7f, 9f * u);
        gpuBarsW = 2f * Math.max(gpuTrackW, gpuIconS) + gpuBarsGap;
        gpuChartsXOff = innerPad;
        gpuChartsW = gpuKW - 2f * innerPad - gpuBarsW - Math.max(4f, 6f * u);
        pxPerSecGpu = (float) ((gpuChartsW - axisGutterW) / dash.windowSec);
        gpuLegendH = fLegend + Math.max(2f, 3f * u);
        float gapG = Math.max(4f, 6f * u);
        gpuRow2Gap = gapG;
        // P2-1: the GPU row has TWO heights. The proportional share (the web
        // grid stretches the row to fill the viewport) stays while it affords
        // the readable stack: head + two chart stacks (legend + tick pad +
        // plot at the GPU_PLOT_MIN floor) + trims. Below that share (small
        // viewports) the row takes the natural stack height and the excess
        // becomes scrollable content (scrollY) instead of squeezing the
        // plots into a strip whose bottom ticks collide with the card trim.
        // The compare is against the WHOLE stack — rows cards at the floor
        // plus the gaps between them — not one card's minimum (acceptance
        // P3-1): row2H is the height of EVERY row, so with rows >= 2 the
        // single-card floor let a viewport between stackMin and the stack
        // total squeeze the cards instead of scrolling (4 GPUs at
        // 1024x600). For rows = 1 the expression is bit-identical to the
        // old stackMin compare, so the 2-GPU landscape geometry does not
        // move. On viewports where the share fits (tablet, 1024x600) the
        // branch below is dead and the geometry is bit-identical to the
        // old one.
        float bottomPad = Math.max(innerPad, chartLegPad);
        float stackMin = gpuBodyTopOff + 2f * (gpuLegendH + chartLegPad
                + GPU_PLOT_MIN) + gapG + bottomPad;
        float stackTotalMin = rows * stackMin + (rows - 1) * cg;
        if (row2H < stackTotalMin) {
            gpuCompact = true;
            gpuKH = stackMin;
            row2H = rows * gpuKH + (rows - 1) * cg;
        } else {
            gpuCompact = false;
            gpuKH = (row2H - (rows - 1) * cg) / rows;
        }
        for (int k = 0; k < DashState.GPU_SERIES; k++) {
            gpuKX[k] = pad + (k % cols) * (gpuKW + cg);
            gpuKY[k] = row2Y + (k / cols) * (gpuKH + cg);
        }
        if (gpuCompact) {
            // each chart stack sits at its minimum: legend + tick pad + floor
            // plot; the tick pad below the bottom plot stays inside the card
            gpuUtilH = gpuLegendH + chartLegPad + GPU_PLOT_MIN;
            gpuRow2YOff = gpuBodyTopOff + gpuUtilH + gapG;
            gpuRow2H = gpuUtilH;
            gpuPlotHUtil = GPU_PLOT_MIN;
            gpuPlotHTemp = GPU_PLOT_MIN;
        } else {
            float bodyH = gpuKH - gpuBodyTopOff - innerPad;
            gpuUtilH = bodyH * 0.52f;
            gpuRow2YOff = gpuBodyTopOff + gpuUtilH + gapG;
            gpuRow2H = bodyH - gpuUtilH - gapG;
            // topmost/bottommost tick labels are centered on their gridlines
            // and poke ~half a text height above/below the plot rect, so the
            // pad is reserved on both sides — otherwise the ticks collide
            // with the legend row above and the card trim below (user:
            // «налипает»)
            gpuPlotHUtil = Math.max(16f, gpuUtilH - gpuLegendH - 2f * chartLegPad);
            // -0.6 em bottom reserve (mirrors the util chart's second pad):
            // the temp/PCIe bottom tick pokes 0.594 em below the plot
            // bottom, and without the reserve the poke crossed the card
            // trim at 800x480 and in portrait (E-4 3.2)
            gpuPlotHTemp = Math.max(16f, gpuRow2H - gpuLegendH - chartLegPad
                    - 0.6f * fTiny);
        }
        gpuTempWFull = gpuChartsW;
        gpuTempWHalf = (gpuChartsW - gapG) * 0.5f;
        // side bars: icon on top, then the full-height track — the web card
        // prints no numbers on wide screens (Dashboard.tsx GpuBar keeps them
        // tooltip-only), the kiosk follows (user decision 2026-12-20)
        gpuTrackTopOff = gpuBodyTopOff + gpuIconS + Math.max(4f, 6f * u);
        gpuTrackH = Math.max(12f, gpuKH - bottomPad - gpuTrackTopOff);
        this.row2H = row2H;
        return row2H;
    }

    public void draw(Canvas canvas, Snapshot s, Theme theme) {
        this.theme = theme;
        drawGpuCards(canvas, s);
    }

    private void drawGpuCards(Canvas canvas, Snapshot s) {
        Snapshot.Gpu[] src = gpusForDraw(s);
        if (src == null || src.length == 0 || gpuSelCount == 0) {
            // the empty-state card (Dashboard.tsx: <Card title="GPU"> with
            // the muted «видеокарты не обнаружены»): the title rides the
            // head line, the hint sits below it in the body flow
            Draw.card(canvas, pCard, pBorder, pad, row2Y, mainW, row2H, cardR,
                    borderW);
            host.drawCardHead(canvas, pad, mainW, row2Y + gpuHeadOff, strings.lblGpu, null,
                    TONE_DIM);
            pText.setColor(theme.textDim);
            pText.setTextSize(fLabel);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, strings.msgNoGpus, pad + innerPad,
                    row2Y + gpuHeadOff + Math.max(6f, 9f * u) + fLabel);
            return;
        }
        for (int k = 0; k < gpuSelCount; k++) {
            int i = gpuSel[k];              // host position = buffer slot
            Snapshot.Gpu g = src[i];
            drawGpuCard(canvas, k, g);
        }
    }

    private void drawGpuCard(Canvas canvas, int k, Snapshot.Gpu g) {
        float cx = gpuKX[k];
        float cy = gpuKY[k];
        pBorder.setColor(theme.border);
        Draw.card(canvas, pCard, pBorder, cx, cy, gpuKW, gpuKH, cardR, borderW);

        // head: «GPU idx · name» + util badge (ok above 50 %, else dim);
        // the GPU word is the lbl_gpu resource (E-2: no literal words in
        // the draw path — the holder field reads, identical in both
        // dictionaries). The head budgets against the widest possible util
        // badge («100 %», drawBadge metrics: tw + 2*padX + 2u) and
        // ellipsises instead of sliding under the badge on narrow columns
        // (E-4 3.4)
        sb2.setLength(0);
        sb2.append("100 %");
        pText.setTextSize(fBadge);
        pText.setTypeface(ScreenFonts.bold());
        float badgeW = pText.measureText(sb2, 0, sb2.length())
                + 2f * (fBadge * 0.95f) + 2f * u;
        float headBudget = gpuKW - 2f * innerPad - badgeW
                - Math.max(6f, 8f * u);
        pText.setColor(theme.text);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.bold());
        sb1.setLength(0);
        sb1.append(strings.lblGpu).append(' ').append(g.idx).append(" · ");
        if (g.name != null) {
            sb1.append(g.name);
        } else {
            sb1.append(strings.lblGpu);
        }
        if (pText.measureText(sb1, 0, sb1.length()) <= headBudget) {
            Draw.text(canvas, pText, sb1, cx + innerPad, cy + gpuHeadOff);
        } else {
            // ellipsis: breakText measures the prefix, no substring
            // allocation (same pattern as the strata legend chips)
            float ellW = pText.measureText(strEllipsis, 0, 1);
            int fit = pText.breakText(sb1, 0, sb1.length(), true,
                    Math.max(1f, headBudget - ellW), null);
            if (fit < 1) {
                fit = 1;
            }
            canvas.drawText(sb1, 0, fit, cx + innerPad, cy + gpuHeadOff, pText);
            canvas.drawText(strEllipsis, 0, 1,
                    cx + innerPad + pText.measureText(sb1, 0, fit),
                    cy + gpuHeadOff, pText);
        }
        sb2.setLength(0);
        if (!Double.isNaN(g.utilPct)) {
            Draw.fmtFixed(sb2, g.utilPct, 0);
            sb2.append(" %");
        } else {
            sb2.append(Draw.DASH);
        }
        chrome.drawBadge(canvas, sb2, !Double.isNaN(g.utilPct) && g.utilPct > 50
                ? TONE_OK : TONE_DIM, cx + gpuKW - innerPad,
                cy + gpuHeadOff - fLabel * 0.30f);

        float bodyTop = cy + gpuBodyTopOff;
        float bodyBot = cy + gpuKH - innerPad;

        // charts column: utilization (heat) on top, temperature | PCIe below
        // — legends, chrome and series as offscreen-layer blits
        float chartsX = cx + gpuChartsXOff;
        float utilY = bodyTop;
        int pos = i2pos(k);
        blitGpuLegend(canvas, k * 3, chartsX, utilY, gpuChartsW, gpuLegendH,
                0, pos, g);
        // breathing row between legend and plot top (web reference)
        float utilPlotY = utilY + gpuLegendH + chartLegPad;
        // web percent branch (plot.ts:106, yRange PCT_RANGE): [-2, 102], so
        // the 0/100 lines never sit on the frame edge (parity item W3)
        host.blitChromeLayer(canvas, gpuChrome, k * 3, chartsX,
                utilPlotY - chartLegPad, gpuChartsW,
                gpuPlotHUtil + 2 * chartLegPad, chartsX + axisGutterW,
                utilPlotY, gpuChartsW - axisGutterW, gpuPlotHUtil,
                -2.0, 102.0, fTiny, false);
        host.blitRampSeries(canvas, gpuSeries, k * 3, chartsX + axisGutterW,
                utilPlotY, gpuChartsW - axisGutterW, gpuPlotHUtil,
                pxPerSecGpu, pGpuUtilRamp[pos], theme.heatLut, cHeatFill);

        float row2y = cy + gpuRow2YOff;
        boolean hasPcie = g.pcieCounters;
        float tempW = hasPcie ? gpuTempWHalf : gpuTempWFull;
        float tempPlotY = row2y + gpuLegendH + chartLegPad;
        blitGpuLegend(canvas, k * 3 + 1, chartsX, row2y, tempW, gpuLegendH,
                1, pos, g);
        host.blitChromeLayer(canvas, gpuChrome, k * 3 + 1, chartsX,
                row2y + gpuLegendH, tempW, gpuPlotHTemp + 2 * chartLegPad,
                chartsX + axisGutterW, tempPlotY, tempW - axisGutterW,
                gpuPlotHTemp, dash.gpuTempYMin[pos], dash.gpuTempYMax[pos], fTiny,
                false);
        host.blitRampSeries(canvas, gpuSeries, k * 3 + 1, chartsX + axisGutterW,
                tempPlotY, tempW - axisGutterW, gpuPlotHTemp, pxPerSecGpu,
                pGpuTempRamp[pos], theme.tempLut, cTempFill);
        if (hasPcie) {
            float pcieX = chartsX + tempW + gpuRow2Gap;
            blitGpuLegend(canvas, k * 3 + 2, pcieX, row2y, gpuTempWHalf,
                    gpuLegendH, 2, pos, g);
            host.blitChromeLayer(canvas, gpuChrome, k * 3 + 2, pcieX,
                    row2y + gpuLegendH, gpuTempWHalf,
                    gpuPlotHTemp + 2 * chartLegPad, pcieX + axisGutterW,
                    tempPlotY, gpuTempWHalf - axisGutterW, gpuPlotHTemp,
                    0.0, dash.gpuPcieYMax[pos], fTiny, false);
            host.blitPlainSeries(canvas, gpuSeries, k * 3 + 2, pcieX + axisGutterW,
                    tempPlotY, gpuTempWHalf - axisGutterW, gpuPlotHTemp,
                    pxPerSecGpu, pGpuPcieFill[pos], pGpuPcieLine[pos],
                    host.fillCyan(), theme.cyan, null, 0);
        }

        // side bars: memory (violet, chip icon) and power (pink, bolt)
        drawGpuSideBars(canvas, k, g, bodyTop, bodyBot);
    }

    private int i2pos(int k) {
        return gpuSel[k];
    }

    /** One GPU legend strip (util / temp / pcie io) as a layer blit; the
     *  live value inside is rebaked per snapshot. */
    private void blitGpuLegend(Canvas canvas, int slot, float x, float y,
                               float w, float h, int kind, int pos,
                               Snapshot.Gpu g) {
        ChartLayer lg = ChartLayer.at(gpuLegend, slot, Math.round(w),
                Math.round(h));
        if (!lg.valid || host.layersDirty()) {
            lg.clear();
            Canvas c = lg.cnv;
            c.save();
            c.translate(-x, -y);
            if (kind == 0) {
                drawGpuUtilLegend(c, x, y, pos);
            } else if (kind == 1) {
                host.drawLegendChip(c, x, y, tempColorOfTemp(g), strings.lgTemp, g.tempC,
                        0, fLegend);
            } else {
                drawGpuPcieLegend(c, x, y, pos);
            }
            c.restore();
            lg.valid = true;
        }
        canvas.drawBitmap(lg.bmp, x, y, null);
    }

    /** Util legend with the heat-gradient swatch (three ramp bands). */
    private void drawGpuUtilLegend(Canvas canvas, float x, float yTop, int pos) {
        float sq = fTiny * 0.75f;
        float cy = yTop + fTiny * 0.5f;
        float bw = sq / 3f;
        pFill.setColor(theme.heatLut[0]);
        canvas.drawRect(x, cy - sq / 2f, x + bw, cy + sq / 2f, pFill);
        pFill.setColor(theme.heatLut[Theme.LUT_STEPS / 2]);
        canvas.drawRect(x + bw, cy - sq / 2f, x + 2 * bw, cy + sq / 2f, pFill);
        pFill.setColor(theme.heatLut[Theme.LUT_STEPS - 1]);
        canvas.drawRect(x + 2 * bw, cy - sq / 2f, x + sq, cy + sq / 2f, pFill);
        pText.setColor(theme.textDim);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, strings.lgLoad, x + sq + 3f * u, yTop + fTiny);
        float vx = x + sq + 3f * u + pText.measureText(strings.lgLoad) + 4f * u;
        sb1.setLength(0);
        double v = lastVal(rGpuUtil[pos]);
        Draw.fmtFixed(sb1, v, 0);
        pText.setColor(theme.text);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, sb1, vx, yTop + fTiny);
    }

    /** PCIe legend with the current per-card rx+tx value. */
    private void drawGpuPcieLegend(Canvas canvas, float x, float yTop, int pos) {
        float sq = fTiny * 0.75f;
        float cy = yTop + fTiny * 0.5f;
        pFill.setColor(theme.cyan);
        Draw.legendSquare(canvas, pFill, x, cy, sq);
        pText.setColor(theme.textDim);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, strings.lgPcie, x + sq + 3f * u, yTop + fTiny);
        float vx = x + sq + 3f * u + pText.measureText(strings.lgPcie) + 4f * u;
        sb1.setLength(0);
        Draw.fmtFixed(sb1, lastVal(rGpuPcie[pos]), 0);
        pText.setColor(theme.text);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, sb1, vx, yTop + fTiny);
    }

    private int tempColorOfTemp(Snapshot.Gpu g) {
        return Double.isNaN(g.tempC) ? theme.warn
                : theme.tempLut[Theme.tempBucket(g.tempC)];
    }

    /**
     * Memory/power side bars: icon + full-height track, NO numbers — the
     * web card hides the compact values on wide screens (Dashboard.tsx
     * GpuBar, tooltip-only) and the kiosk card has no hover either, so the
     * clean bars carry the state (user decision 2026-12-20). No reading ->
     * empty track, never a zero fill.
     */
    private void drawGpuSideBars(Canvas canvas, int k, Snapshot.Gpu g,
                                 float bodyTop, float bodyBot) {
        float barsX = gpuKX[k] + gpuKW - innerPad - gpuBarsW;
        float slotW = (gpuBarsW - gpuBarsGap) * 0.5f;
        float trackX0 = barsX + (slotW - gpuTrackW) * 0.5f;
        float trackX1 = barsX + slotW + gpuBarsGap + (slotW - gpuTrackW) * 0.5f;
        float iconCy = bodyTop + gpuIconS / 2f;
        float trackTop = gpuTrackTopOff(k) + bodyTop;
        float trackH = bodyBot - trackTop;

        // memory: violet, chip icon; no reading -> empty track. The groove
        // carries theme.trackBg: the user decision 2026-12-21 gives every
        // bar track — horizontal and vertical alike — one identical gray
        // (the web's --bg-soft split is superseded here).
        long memUsed = g.memUsedMib;
        long memTotal = g.memTotalMib;
        double memPct = memTotal > 0 ? memUsed * 100.0 / memTotal : Double.NaN;
        pFill.setColor(theme.violet);
        Draw.iconChip(canvas, pFill, trackX0 + gpuTrackW / 2f, iconCy, gpuIconS);
        Draw.vbar(canvas, pGpuTrack, pFill, trackX0, trackTop, gpuTrackW, trackH,
                Double.isNaN(memPct) ? -1f : (float) (memPct / 100.0),
                gpuTrackW / 2f, theme.border);

        // power: pink, bolt icon
        double powPct = !Double.isNaN(g.powerW) && g.powerLimit > 0
                ? g.powerW * 100.0 / g.powerLimit : Double.NaN;
        pFill.setColor(theme.pink);
        Draw.iconBolt(canvas, pFill, trackX1 + gpuTrackW / 2f, iconCy, gpuIconS);
        Draw.vbar(canvas, pGpuTrack, pFill, trackX1, trackTop, gpuTrackW, trackH,
                Double.isNaN(powPct) ? -1f : (float) (powPct / 100.0),
                gpuTrackW / 2f, theme.border);
    }

    private float gpuTrackTopOff(int k) {
        return gpuTrackTopOff - gpuBodyTopOff;
    }

    /** Newest value of a ring (legend chips); NaN when the ring is empty.
     *  Same source as the facade's legend values (insertion order, not
     *  array order). */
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
}
