package org.rigweb.kiosk.ui.dash;

import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.ui.Draw;
import org.rigweb.kiosk.ui.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * Row 3: RAM · сеть | Процессы | Диск (refactor plan §4.2, wave A step 4).
 * The row is hidden by user decision (SHOW_ROW3 = false) but the drawing
 * code stays live and moved verbatim from MonitorView: the panel owns the
 * row geometry, the measured column widths and the badge/ceiling state
 * that only the row reads (Frame). The Paint fields, the StringBuilder
 * pools, the rings and the Paths stay the facade's and arrive through
 * Inputs (zero allocations in the draw path); the badge pill comes from
 * the facade through Chrome.
 */
public final class Row3Panel {

    /** RAM · сеть / Процессы / Диск row hidden by user decision 2026-12-20
     *  (the drawing code stays, the flag brings the row back). */
    public static final boolean SHOW_ROW3 = false;

    /** Badge pill tone of the row-3 heads (== MonitorView TONE_DIM). */
    private static final int TONE_DIM = 4;

    /** Immutable references the panel draws with (facade field initializers
     *  only — nothing here is reassigned after construction). */
    public static final class Inputs {
        public final Chrome chrome;
        public final Paint pText;
        public final Paint pBorder;
        public final Paint pFill;
        public final Paint pCard;
        public final Paint pTrack;
        public final Paint pGrid;
        public final Paint pChartLine;
        public final Paint pChartFill;
        public final StringBuilder sb1;
        public final StringBuilder sb2;
        public final Ring rMemUsed;
        public final Ring rMemAvail;
        public final Ring rHuge;
        public final Ring rNetRx;
        public final Ring rNetTx;
        public final Ring rDiskRead;
        public final Ring rDiskWrite;
        public final Ring rDiskIo;
        public final Path pMemUsedFill;
        public final Path pMemUsedLine;
        public final Path pMemAvailFill;
        public final Path pMemAvailLine;
        public final Path pHugeLine;
        public final Path pNetRxFill;
        public final Path pNetRxLine;
        public final Path pNetTxFill;
        public final Path pNetTxLine;
        public final Path pDiskReadFill;
        public final Path pDiskReadLine;
        public final Path pDiskWriteFill;
        public final Path pDiskWriteLine;
        public final Path pDiskIoLine;
        public final DashPathEffect pDash53;
        public final DashPathEffect pDash43;
        public final Strings strings;

        public Inputs(Chrome chrome, Paint pText, Paint pBorder, Paint pFill,
                      Paint pCard, Paint pTrack, Paint pGrid,
                      Paint pChartLine, Paint pChartFill,
                      StringBuilder sb1, StringBuilder sb2,
                      Ring rMemUsed, Ring rMemAvail, Ring rHuge,
                      Ring rNetRx, Ring rNetTx, Ring rDiskRead,
                      Ring rDiskWrite, Ring rDiskIo,
                      Path pMemUsedFill, Path pMemUsedLine,
                      Path pMemAvailFill, Path pMemAvailLine, Path pHugeLine,
                      Path pNetRxFill, Path pNetRxLine, Path pNetTxFill,
                      Path pNetTxLine, Path pDiskReadFill, Path pDiskReadLine,
                      Path pDiskWriteFill, Path pDiskWriteLine,
                      Path pDiskIoLine, DashPathEffect pDash53,
                      DashPathEffect pDash43, Strings strings) {
            this.chrome = chrome;
            this.pText = pText;
            this.pBorder = pBorder;
            this.pFill = pFill;
            this.pCard = pCard;
            this.pTrack = pTrack;
            this.pGrid = pGrid;
            this.pChartLine = pChartLine;
            this.pChartFill = pChartFill;
            this.sb1 = sb1;
            this.sb2 = sb2;
            this.rMemUsed = rMemUsed;
            this.rMemAvail = rMemAvail;
            this.rHuge = rHuge;
            this.rNetRx = rNetRx;
            this.rNetTx = rNetTx;
            this.rDiskRead = rDiskRead;
            this.rDiskWrite = rDiskWrite;
            this.rDiskIo = rDiskIo;
            this.pMemUsedFill = pMemUsedFill;
            this.pMemUsedLine = pMemUsedLine;
            this.pMemAvailFill = pMemAvailFill;
            this.pMemAvailLine = pMemAvailLine;
            this.pHugeLine = pHugeLine;
            this.pNetRxFill = pNetRxFill;
            this.pNetRxLine = pNetRxLine;
            this.pNetTxFill = pNetTxFill;
            this.pNetTxLine = pNetTxLine;
            this.pDiskReadFill = pDiskReadFill;
            this.pDiskReadLine = pDiskReadLine;
            this.pDiskWriteFill = pDiskWriteFill;
            this.pDiskWriteLine = pDiskWriteLine;
            this.pDiskIoLine = pDiskIoLine;
            this.pDash53 = pDash53;
            this.pDash43 = pDash43;
            this.strings = strings;
        }
    }

    /** The row's string resources: the facade reads them once in its
     *  constructor into this holder (the panel keeps the reference, the
     *  fields are filled after construction). */
    public static final class Strings {
        public String lblRamNet;
        public String lblProcs;
        public String lblDisk;
        public String lgMemUsed;
        public String lgMemAvail;
        public String lgHuge;
        public String lgNetRx;
        public String lgNetTx;
        public String lgDiskRead;
        public String lgDiskWrite;
        public String lgDiskIo;
        public String colPid;
        public String colProc;
        public String colCpu;
        public String colRam;
        public String colRss;
        public String msgNoProcs;
        public String unitGib;
    }

    /** State only the row reads: the ceilings of its charts (recomputed
     *  per snapshot by the facade), its badges and the hot-row flags
     *  (rebuilt per snapshot), plus the frame clock scalars copied in
     *  onDraw. One instance, mutated in place — no per-frame allocation. */
    public static final class Frame {
        public double histAnchor;
        public double viewLeft;
        public double memYMin = Double.NaN;
        public double memYMax = 1.0;
        public double netYMax = 0.01;
        public double diskYMax = 1.0;
        public String ramBadge;
        public String procsBadge;
        public int ramBadgeTone;
        public boolean[] procHot = new boolean[0];
    }

    private final Inputs in;
    private final Paint pText;
    private final Paint pBorder;
    private final Paint pFill;
    private final Paint pCard;
    private final Paint pTrack;
    private final Paint pGrid;
    private final Paint pChartLine;
    private final Paint pChartFill;
    private final StringBuilder sb1;
    private final StringBuilder sb2;

    // row geometry + measured widths (panel-owned state)
    private float ramX;
    private float ramW;
    private float procX;
    private float procW;
    private float diskX;
    private float diskW;
    private float memChartX;
    private float memChartW;
    private float memChartY;
    private float memChartH;
    private float memPlotTop;
    private float memPlotH;
    private float netChartY;
    private float netChartH;
    private float netPlotTop;
    private float netPlotH;
    private float ramLegendRowH;
    private float pxPerSecRow3;
    private float procHeadY;
    private float procTheadY;
    private float procRowsTop;
    private float procRowH;
    private int procMaxRows;
    private float procFontSize;
    private float procTinyFont;
    private float pidColX;
    private float procNameX;
    private float procNameW;
    private float rssColRight;
    private float ramColRight;
    private float cpuColRight;
    private float diskHeadY;
    private float diskChartX;
    private float diskChartW;
    private float diskChartY;
    private float diskChartH;
    private float diskPlotTop;
    private float diskPlotH;
    private float fsTop;
    private float fsRowH;
    private float fsMountW;
    private float fsPctW;
    private float fsBarH;
    private int fsMaxRows;

    // layout inputs refreshed by compute (the facade recomputes them in
    // computeLayout before calling in)
    private float fLabel;
    private float fTiny;
    private float fLegend;
    private float u;
    private float innerPad;
    private float cardR;
    private float borderW;

    // per-draw context (single-threaded, assigned at draw start)
    private Theme theme;
    private Frame frame;
    private float row3Y;
    private float row3H;
    // theme-alpha area fills (styles.css softs): the facade keeps its own
    // copies for the other cards; the panel derives them per draw so the
    // theme switch needs no sync site here
    private static final int FILL_ALPHA = 0x21;
    private int fillBlue;
    private int fillGreen;
    private int fillCyan;
    private int fillPink;

    public Row3Panel(Inputs in) {
        this.in = in;
        pText = in.pText;
        pBorder = in.pBorder;
        pFill = in.pFill;
        pCard = in.pCard;
        pTrack = in.pTrack;
        pGrid = in.pGrid;
        pChartLine = in.pChartLine;
        pChartFill = in.pChartFill;
        sb1 = in.sb1;
        sb2 = in.sb2;
    }

    /** The row rect, set by the facade layout (row3Y/row3H stay with it:
     *  cardsBottom and the scroll clamp read them). */
    public void layout(float y, float h) {
        row3Y = y;
        row3H = h;
    }

    /** Row cap of the Процессы card (the badge counts "shown of N"). */
    public int procMaxRows() {
        return procMaxRows;
    }

    /** Row 3: RAM · сеть | Процессы | Диск. */
    public void compute(float mainW, float gap, float pad, float innerPad,
                        float fLabel, float fTiny, float fLegend, float u,
                        float cardR, float borderW, double windowSec) {
        this.fLabel = fLabel;
        this.fTiny = fTiny;
        this.fLegend = fLegend;
        this.u = u;
        this.innerPad = innerPad;
        this.cardR = cardR;
        this.borderW = borderW;
        float inner = mainW - 2 * gap;
        ramW = inner * 0.375f;
        procW = inner * 0.315f;
        diskW = inner - ramW - procW;
        ramX = pad;
        procX = pad + ramW + gap;
        diskX = procX + procW + gap;

        // ---- RAM card: two stacked charts (duo-grid), legends above each
        float ix = ramX + innerPad;
        float iw = ramW - 2 * innerPad;
        float headY = row3Y + innerPad + fLabel * 0.85f;
        float bodyTop = headY + Math.max(4f, 6f * u);
        float bodyBot = row3Y + row3H - innerPad;
        float duoGap = Math.max(4f, 6f * u);
        float chartH = (bodyBot - bodyTop - duoGap) * 0.5f;
        memChartX = ix;
        memChartW = iw;
        memChartY = bodyTop;
        memChartH = chartH;
        ramLegendRowH = fTiny + Math.max(2f, 3f * u);
        // memory legend wraps to two rows at kiosk widths; net fits one
        memPlotTop = memChartY + 2 * ramLegendRowH;
        memPlotH = Math.max(18f, memChartY + memChartH - memPlotTop);
        netChartY = memChartY + memChartH + duoGap;
        netChartH = chartH;
        netPlotTop = netChartY + ramLegendRowH;
        netPlotH = Math.max(18f, netChartY + netChartH - netPlotTop);
        pxPerSecRow3 = (float) (iw / windowSec);

        // ---- Процессы card: header + 7 rows
        float pix = procX + innerPad;
        float piw = procW - 2 * innerPad;
        procHeadY = row3Y + innerPad + fLabel * 0.85f;
        procTheadY = procHeadY + Math.max(8f, 12f * u);
        procRowsTop = procTheadY + Math.max(2f, 3f * u);
        float avail = (row3Y + row3H - innerPad) - procRowsTop;
        procRowH = Math.max(12f, Math.min(16f * u, avail / 7.6f));
        procMaxRows = Math.max(1, Math.min(7, (int) (avail / procRowH)));
        procFontSize = Math.min(fLabel, procRowH * 0.78f);
        procTinyFont = Math.min(fTiny, procRowH * 0.66f);
        float pidW = Math.max(24f, 32f * u);
        float numW = Math.max(32f, 40f * u);
        float rssW = Math.max(38f, 48f * u);
        pidColX = pix;
        procNameX = pix + pidW + Math.max(3f, 5f * u);
        rssColRight = pix + piw;
        ramColRight = rssColRight - rssW;
        cpuColRight = ramColRight - numW;
        procNameW = Math.max(30f, cpuColRight - numW - procNameX);

        // ---- Диск card: fs rows (when any) + chart
        diskHeadY = row3Y + innerPad + fLabel * 0.85f;
        float dix = diskX + innerPad;
        float diw = diskW - 2 * innerPad;
        float dheadBot = diskHeadY + Math.max(4f, 6f * u);
        float dchartH = Math.max(44f,
                (row3Y + row3H - innerPad - dheadBot) * 0.55f);
        diskChartX = dix;
        diskChartW = diw;
        diskChartY = row3Y + row3H - innerPad - dchartH;
        diskChartH = dchartH;
        diskPlotTop = diskChartY + ramLegendRowH;
        diskPlotH = Math.max(18f, diskChartY + diskChartH - diskPlotTop);
        fsTop = dheadBot;
        fsRowH = Math.max(12f, 15f * u);
        fsMountW = Math.max(46f, 66f * u);
        fsPctW = Math.max(26f, 34f * u);
        fsBarH = Math.max(5f, 7f * u);
        fsMaxRows = Math.max(0, (int) ((diskChartY - Math.max(4f, 6f * u) - fsTop)
                / fsRowH));
    }

    public void draw(Canvas canvas, Snapshot s, Theme theme, Frame frame) {
        this.theme = theme;
        this.frame = frame;
        fillBlue = withAlpha(theme.blue, FILL_ALPHA);
        fillGreen = withAlpha(theme.ok, FILL_ALPHA);
        fillCyan = withAlpha(theme.cyan, FILL_ALPHA);
        fillPink = withAlpha(theme.pink, FILL_ALPHA);
        drawRamCard(canvas, s);
        drawProcsCard(canvas, s);
        drawDiskCard(canvas, s);
    }

    /** Same alpha mask as the facade's (coordinator decision: the helper
     *  stays duplicated rather than extracted). */
    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    // ------------------------------------------------------- row 3: RAM card

    private void drawRamCard(Canvas canvas, Snapshot s) {
        pBorder.setColor(theme.border);
        Draw.card(canvas, pCard, pBorder, ramX, row3Y, ramW, row3H, cardR,
                borderW);

        // badge: swap warning above 0.1 GiB, else the total — rebuilt per
        // snapshot in refreshBadgeCounts, the draw path only reads it
        drawCardHeadAt(canvas, ramX, ramW, row3Y, in.strings.lblRamNet,
                frame.ramBadge, frame.ramBadgeTone);

        // memory chart: занято / доступно / hugepages (hard top at total)
        drawMemLegend(canvas);
        drawRow3Plot(canvas, memChartX, memPlotTop, memChartW, memPlotH,
                in.pMemUsedFill, in.pMemUsedLine, fillBlue, theme.blue,
                in.pMemAvailFill, in.pMemAvailLine, fillGreen, theme.ok,
                in.pHugeLine, theme.warn, in.pDash53, frame.memYMin,
                frame.memYMax, pxPerSecRow3, memChartX);
        drawNetLegend(canvas);
        drawRow3Plot(canvas, memChartX, netPlotTop, memChartW, netPlotH,
                in.pNetRxFill, in.pNetRxLine, fillGreen, theme.ok,
                in.pNetTxFill, in.pNetTxLine, fillBlue, theme.blue,
                null, 0, null, 0.0, frame.netYMax, pxPerSecRow3, memChartX);
    }

    private void drawMemLegend(Canvas canvas) {
        float x = memChartX;
        float y = memChartY;
        x = drawLegendChipAt(canvas, x, y, theme.blue, in.strings.lgMemUsed,
                lastVal(in.rMemUsed), 1);
        x = drawLegendChipAt(canvas, x, y, theme.ok, in.strings.lgMemAvail,
                lastVal(in.rMemAvail), 1);
        double huge = lastVal(in.rHuge);
        x = drawLegendChipAt(canvas, x, y, theme.warn, in.strings.lgHuge,
                huge, 1);
        // wrap check: if the chips exceeded the chart width they stay drawn
        // (kiosk widths fit two rows by construction of memPlotTop)
    }

    private void drawNetLegend(Canvas canvas) {
        float x = memChartX;
        float y = netChartY;
        x = drawLegendChipAt(canvas, x, y, theme.ok, in.strings.lgNetRx,
                lastVal(in.rNetRx), 2);
        drawLegendChipAt(canvas, x, y, theme.blue, in.strings.lgNetTx,
                lastVal(in.rNetTx), 2);
    }

    /** Legend chip returning the x after it (for wrapped rows). */
    private float drawLegendChipAt(Canvas canvas, float x, float yTop,
                                   int color, String label, double value,
                                   int decimals) {
        float sq = fLegend * 0.7f;
        float cy = yTop + fLegend * 0.5f;
        pFill.setColor(color);
        Draw.legendSquare(canvas, pFill, x, cy, sq);
        pText.setColor(theme.textDim);
        pText.setTextSize(fLegend);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, label, x + sq + 3f * u, yTop + fLegend);
        float vx = x + sq + 3f * u + pText.measureText(label) + 4f * u;
        sb1.setLength(0);
        Draw.fmtFixed(sb1, value, decimals);
        pText.setColor(theme.text);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, sb1, vx, yTop + fLegend);
        return vx + pText.measureText(sb1, 0, sb1.length())
                + Math.max(6f, 10f * u);
    }

    /**
     * Two-series stacked chart plot (RAM card): fill+line per series, the
     * hugepages line dashed amber. yMin/yMax come from the ceilings.
     */
    private void drawRow3Plot(Canvas canvas, float x, float y, float w,
                              float h, Path fill1, Path line1, int fillCol1,
                              int lineCol1, Path fill2, Path line2,
                              int fillCol2, int lineCol2, Path line3,
                              int lineCol3, DashPathEffect dash3,
                              double yMin, double yMax, float pxPerSec,
                              float plotX) {
        float gy1 = y + h * 0.25f;
        float gy2 = y + h * 0.5f;
        float gy3 = y + h * 0.75f;
        canvas.drawLine(x, gy1, x + w, gy1, pGrid);
        canvas.drawLine(x, gy2, x + w, gy2, pGrid);
        canvas.drawLine(x, gy3, x + w, gy3, pGrid);

        canvas.save();
        canvas.clipRect(x, y, x + w, y + h);
        float tx = plotX + (float) ((frame.histAnchor - frame.viewLeft)
                * pxPerSec);
        canvas.translate(tx, y);
        if (fill1 != null) {
            pChartFill.setColor(fillCol1);
            canvas.drawPath(fill1, pChartFill);
        }
        pChartLine.setColor(lineCol1);
        canvas.drawPath(line1, pChartLine);
        if (fill2 != null) {
            pChartFill.setColor(fillCol2);
            canvas.drawPath(fill2, pChartFill);
        }
        pChartLine.setColor(lineCol2);
        canvas.drawPath(line2, pChartLine);
        if (line3 != null) {
            pChartLine.setColor(lineCol3);
            pChartLine.setPathEffect(dash3);
            canvas.drawPath(line3, pChartLine);
            pChartLine.setPathEffect(null);
        }
        canvas.restore();

        // axis ticks: ceiling top-left, floor bottom-left
        pText.setColor(theme.textFaint);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        sb1.setLength(0);
        Draw.fmtFixed(sb1, yMax, yMax >= 10 ? 0 : 1);
        Draw.text(canvas, pText, sb1, x + 2f, y + fTiny);
        sb2.setLength(0);
        Draw.fmtFixed(sb2, yMin, yMin >= 10 || yMin == 0 ? 0 : 1);
        Draw.text(canvas, pText, sb2, x + 2f, y + h - 2f);
    }

    // ---------------------------------------------------- row 3: Процессы

    private void drawProcsCard(Canvas canvas, Snapshot s) {
        pBorder.setColor(theme.border);
        Draw.card(canvas, pCard, pBorder, procX, row3Y, procW, row3H, cardR,
                borderW);
        drawCardHeadAt(canvas, procX, procW, row3Y, in.strings.lblProcs,
                frame.procsBadge, TONE_DIM);

        // column headers (faint, uppercase words as in the web table)
        pText.setColor(theme.textFaint);
        pText.setTextSize(procTinyFont);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, in.strings.colPid, pidColX, procTheadY);
        Draw.text(canvas, pText, in.strings.colProc, procNameX, procTheadY);
        Draw.textRight(canvas, pText, in.strings.colCpu, cpuColRight,
                procTheadY);
        Draw.textRight(canvas, pText, in.strings.colRam, ramColRight,
                procTheadY);
        Draw.textRight(canvas, pText, in.strings.colRss, rssColRight,
                procTheadY);

        Snapshot.Proc[] procs = s.procs.top;
        int rows = Math.min(procs.length, procMaxRows);
        if (rows == 0) {
            pText.setColor(theme.textDim);
            pText.setTextSize(procFontSize);
            Draw.text(canvas, pText, in.strings.msgNoProcs, procNameX,
                    procRowsTop + procFontSize);
            return;
        }
        pText.setTextSize(procFontSize);
        for (int i = 0; i < rows; i++) {
            Snapshot.Proc p = procs[i];
            float top = procRowsTop + i * procRowH;
            boolean hot = frame.procHot[i];
            if (hot) {
                pFill.setColor(theme.accentTint);
                canvas.drawRect(procX + 2f, top + 0.5f,
                        procX + procW - 2f, top + procRowH - 0.5f, pFill);
            }
            float base = top + procRowH * 0.76f;
            sb1.setLength(0);
            sb1.append(p.pid);
            pText.setColor(theme.text);
            Draw.text(canvas, pText, sb1, pidColX, base);
            sb1.setLength(0);
            if (p.name != null) {
                sb1.append(p.name);
            } else {
                sb1.append(Draw.DASH);
            }
            pText.setColor(hot ? theme.text : theme.textDim);
            Draw.text(canvas, pText, sb1, procNameX, base);
            sb2.setLength(0);
            Draw.fmtFixed(sb2, p.cpuPct, 1);
            pText.setColor(theme.text);
            Draw.textRight(canvas, pText, sb2, cpuColRight, base);
            sb2.setLength(0);
            Draw.fmtFixed(sb2, p.memPct, 1);
            Draw.textRight(canvas, pText, sb2, ramColRight, base);
            sb2.setLength(0);
            Draw.fmtFixed(sb2, p.rssMib, 1);
            Draw.textRight(canvas, pText, sb2, rssColRight, base);
        }
    }

    /** Hot row: the rig daemons (strata / comfyui in name or cmd). */
    public static boolean isHotProc(Snapshot.Proc p) {
        return containsHot(p.name) || containsHot(p.cmd);
    }

    /** Case-insensitive substring check without allocations (audit B.5):
     *  the old toLowerCase() made two Strings per process per snapshot. */
    private static boolean containsHot(String s) {
        if (s == null) {
            return false;
        }
        return containsIgnoreCase(s, "strata")
                || containsIgnoreCase(s, "comfyui");
    }

    private static boolean containsIgnoreCase(String hay, String needle) {
        int hl = hay.length();
        int nl = needle.length();
        for (int i = 0; i + nl <= hl; i++) {
            if (hay.regionMatches(true, i, needle, 0, nl)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------- row 3: Диск

    private void drawDiskCard(Canvas canvas, Snapshot s) {
        pBorder.setColor(theme.border);
        Draw.card(canvas, pCard, pBorder, diskX, row3Y, diskW, row3H, cardR,
                borderW);
        drawCardHeadAt(canvas, diskX, diskW, row3Y, in.strings.lblDisk, null,
                TONE_DIM);

        // filesystem rows (none on a host without mounted fs: no rows drawn)
        Snapshot.DiskFs[] fss = s.disk.fs;
        int fsRows = Math.min(fss.length, fsMaxRows);
        float ix = diskX + innerPad;
        float rightX = diskX + diskW - innerPad;
        for (int i = 0; i < fsRows; i++) {
            Snapshot.DiskFs f = fss[i];
            float top = fsTop + i * fsRowH;
            float cy = top + fsRowH / 2f;
            int barCol = !Double.isNaN(f.pct) && f.pct >= 90
                    ? theme.errSolid
                    : (!Double.isNaN(f.pct) && f.pct >= 75
                            ? theme.warnSolid : theme.accent);
            pText.setColor(theme.textDim);
            pText.setTextSize(fTiny * 0.95f);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText,
                    f.mount != null ? f.mount : Draw.DASH,
                    ix, cy + fTiny * 0.35f);
            float barX = ix + fsMountW;
            float spaceW = fsPctW + Math.max(60f, 76f * u);
            float barW = Math.max(10f, rightX - spaceW - barX - 2f * fsBarH);
            pTrack.setColor(theme.trackBg);
            pFill.setColor(barCol);
            Draw.bar(canvas, pTrack, pFill, barX, cy - fsBarH / 2f, barW,
                    fsBarH, Double.isNaN(f.pct) ? 0f : (float) (f.pct / 100.0),
                    fsBarH / 2f, theme.border);
            sb1.setLength(0);
            Draw.fmtFixed(sb1, f.freeGib, 1);
            sb1.append(" / ");
            Draw.fmtFixed(sb1, f.totalGib, 1);
            sb1.append(' ').append(in.strings.unitGib);
            pText.setColor(theme.text);
            Draw.textRight(canvas, pText, sb1, rightX - fsPctW - 3f,
                    cy + fTiny * 0.35f);
            sb2.setLength(0);
            Draw.fmtFixed(sb2, f.pct, 0);
            sb2.append(" %");
            pText.setColor(theme.textDim);
            Draw.textRight(canvas, pText, sb2, rightX, cy + fTiny * 0.35f);
        }

        // chart: чтение / запись / %io (own 0-100 axis, dashed amber)
        drawDiskLegend(canvas);
        drawDiskPlot(canvas);
    }

    private void drawDiskLegend(Canvas canvas) {
        float x = diskChartX;
        float y = diskChartY;
        x = drawLegendChipAt(canvas, x, y, theme.cyan,
                in.strings.lgDiskRead, lastVal(in.rDiskRead), 1);
        x = drawLegendChipAt(canvas, x, y, theme.pink,
                in.strings.lgDiskWrite, lastVal(in.rDiskWrite), 1);
        drawLegendChipAt(canvas, x, y, theme.warn, in.strings.lgDiskIo,
                lastVal(in.rDiskIo), 0);
    }

    private void drawDiskPlot(Canvas canvas) {
        float x = diskChartX;
        float y = diskPlotTop;
        float w = diskChartW;
        float h = diskPlotH;
        float gy1 = y + h * 0.25f;
        float gy2 = y + h * 0.5f;
        float gy3 = y + h * 0.75f;
        canvas.drawLine(x, gy1, x + w, gy1, pGrid);
        canvas.drawLine(x, gy2, x + w, gy2, pGrid);
        canvas.drawLine(x, gy3, x + w, gy3, pGrid);

        canvas.save();
        canvas.clipRect(x, y, x + w, y + h);
        float tx = x + (float) ((frame.histAnchor - frame.viewLeft)
                * pxPerSecRow3);
        canvas.translate(tx, y);
        pChartFill.setColor(fillCyan);
        canvas.drawPath(in.pDiskReadFill, pChartFill);
        pChartLine.setColor(theme.cyan);
        canvas.drawPath(in.pDiskReadLine, pChartLine);
        pChartFill.setColor(fillPink);
        canvas.drawPath(in.pDiskWriteFill, pChartFill);
        pChartLine.setColor(theme.pink);
        canvas.drawPath(in.pDiskWriteLine, pChartLine);
        pChartLine.setColor(theme.warn);
        pChartLine.setPathEffect(in.pDash43);
        canvas.drawPath(in.pDiskIoLine, pChartLine);
        pChartLine.setPathEffect(null);
        canvas.restore();

        pText.setColor(theme.textFaint);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        sb1.setLength(0);
        Draw.fmtFixed(sb1, frame.diskYMax, 0);
        Draw.text(canvas, pText, sb1, x + 2f, y + fTiny);
        Draw.text(canvas, pText, "0", x + 2f, y + h - 2f);
    }

    /** Card head at an explicit card origin (row 3 cards). */
    private void drawCardHeadAt(Canvas canvas, float cardX, float cardW,
                                float cardY, String title, String badge,
                                int tone) {
        float headY = cardY + innerPad + fLabel * 0.85f;
        pText.setColor(theme.text);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, title, cardX + innerPad, headY);
        if (badge != null) {
            in.chrome.drawBadge(canvas, badge, tone, cardX + cardW - innerPad,
                    headY - fLabel * 0.30f);
        }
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