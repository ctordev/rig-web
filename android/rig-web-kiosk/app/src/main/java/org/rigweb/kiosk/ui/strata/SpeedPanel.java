package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.android.common.Draw;
import org.rigweb.kiosk.ui.Geometry;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The «Скорость» card (web Strata.tsx:437-481, refactor plan §4.2, wave B
 * s9): stats row, CtxBar and the mini-chart grid (answer+mean / prefill /
 * active-requests / PCIe). The panel owns the card and the grid geometry;
 * the series state, the viewport-edge crawl and the path rebuild live in
 * SpeedCharts, which reads the grid geometry through the panel reference
 * (package-private) and the draw reads the tracer output (paths, y
 * ceilings, gutters, legend values) through the charts reference.
 *
 * <p>The grid follows the web .speed-mini-grid BASE rule — four columns
 * above 900 px, two below — and DEVIATES from the web's 1201-1599 px
 * two-column band on purpose (user decision 2026-12-27, kiosk bug: the
 * speed charts must stay on ONE row). The web stacks 2×2 there because
 * the card stretches to the CPU card's height and four narrow cells
 * would leave a quarter of it empty; that rationale does not apply to
 * the kiosk — the Strata page is a scrollable canvas, the speed card
 * keeps its natural height (layout() returns spH, nothing stretches it
 * to a neighbour) and plotH is fixed, so four columns only narrow the
 * cells, no empty quarter. The 16:9 rule holds: plotH = max(44, 68u)
 * stays far below 9/16 of the narrowed cells (Huawei 1440 px: ~341 px
 * cells, cap ~192 px vs plotH 76.5 px at u = 1.125). The active chart
 * hides on a one-slot engine, the PCIe chart only where a card reports
 * throughput counters (web pcieOk).</p>
 */
public final class SpeedPanel {

    private static final String strEllipsis = "…";

    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pText;
    private final Paint pFill;
    private final Paint pStroke;
    private final Paint pTrack;
    private final StringBuilder sb1;
    private final StringBuilder sb2;
    private final StringBuilder sb3;
    private final Chrome chrome;
    private final Geometry geo;

    // card + stats-row geometry (layout output, read by the draw)
    float spX;
    private float spY;
    float spW;
    private float spH;
    private float spLabelY;
    private float spStatLabelY;
    private float spValueY;
    private float spCellW;
    private float spCtxHeadY;
    private float spCtxBarY;
    // chart-grid geometry: spCols columns of spChartCellW, gap spGridGap;
    // each chart index (0 answer / 1 prefill / 2 active / 3 pcie) maps to
    // one grid cell (spChartCol/spChartRow), -1 = hidden this shape. The
    // grid arrays are package-private: SpeedCharts.rebuild traces into the
    // cells laid out here.
    private int spCols;
    float spGridGap;
    float spChartCellW;
    final int[] spChartCol = new int[4];
    private final int[] spChartRow = new int[4];
    private final float[] spLegendY = new float[4];
    final float[] spPlotY = new float[4];
    final float[] spPlotH = new float[4];

    // strata-specific metrics (computeLayout): the stats-row value size
    // (shared with the instance/queue cards) and the legend chip size
    // (shared with the slot legend)
    private float mStatValue;
    private float mLegendF;

    // card strings (resource reads; the facade refreshes them on a
    // language switch — E-2, never in the draw path)
    private String strCardSpeed;
    private String statAnswerTok;
    private String statPrefillTok;
    private String statWindow;
    private String lblCtxLabel;
    private String lblOutputTotal;
    private String lgAnswer;
    private String lgMeanToks;
    private String lgPrefill;
    private String lgActive;
    private String lgPcie;
    private String lgMeanMib;
    private String strUnitS;

    private SpeedCharts charts;

    public SpeedPanel(Paint pCard, Paint pBorder, Paint pText, Paint pFill,
                      Paint pStroke, Paint pTrack, StringBuilder sb1,
                      StringBuilder sb2, StringBuilder sb3, Chrome chrome,
                      Geometry geo, String strCardSpeed, String statAnswerTok,
                      String statPrefillTok, String statWindow,
                      String lblCtxLabel, String lblOutputTotal,
                      String lgAnswer, String lgMeanToks, String lgPrefill,
                      String lgActive, String lgPcie, String lgMeanMib,
                      String strUnitS) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.pFill = pFill;
        this.pStroke = pStroke;
        this.pTrack = pTrack;
        this.sb1 = sb1;
        this.sb2 = sb2;
        this.sb3 = sb3;
        this.chrome = chrome;
        this.geo = geo;
        setStrings(strCardSpeed, statAnswerTok, statPrefillTok, statWindow,
                lblCtxLabel, lblOutputTotal, lgAnswer, lgMeanToks,
                lgPrefill, lgActive, lgPcie, lgMeanMib, strUnitS);
    }

    /** Language-switch refresh (E-2): the facade re-reads the resources
     *  and pushes them in; the draw path only reads the fields. */
    public void setStrings(String strCardSpeed, String statAnswerTok,
                           String statPrefillTok, String statWindow,
                           String lblCtxLabel, String lblOutputTotal,
                           String lgAnswer, String lgMeanToks,
                           String lgPrefill, String lgActive, String lgPcie,
                           String lgMeanMib, String strUnitS) {
        this.strCardSpeed = strCardSpeed;
        this.statAnswerTok = statAnswerTok;
        this.statPrefillTok = statPrefillTok;
        this.statWindow = statWindow;
        this.lblCtxLabel = lblCtxLabel;
        this.lblOutputTotal = lblOutputTotal;
        this.lgAnswer = lgAnswer;
        this.lgMeanToks = lgMeanToks;
        this.lgPrefill = lgPrefill;
        this.lgActive = lgActive;
        this.lgPcie = lgPcie;
        this.lgMeanMib = lgMeanMib;
        this.strUnitS = strUnitS;
    }

    /** Facade wiring hook: the tracer the draw reads (set right after
     *  both panels are constructed). */
    public void setCharts(SpeedCharts charts) {
        this.charts = charts;
    }

    /** Facade metrics hook (computeLayout). */
    public void setMetrics(float fStatValue, float spLegendF) {
        mStatValue = fStatValue;
        mLegendF = spLegendF;
    }

    /**
     * Lays out the card at `y` and returns its height. The card is never
     * hidden on the main page, the stack always advances by height + gap.
     */
    public float layout(Snapshot s, float y, float cardW, float innerW) {
        spX = geo.pad;
        spW = cardW;
        spY = y;
        spLabelY = spY + geo.innerPad + geo.fLabel * 0.85f;
        spCellW = (spW - 2 * geo.innerPad) / 3f;
        float sy = spLabelY + Math.max(5f, 8f * geo.u);
        spStatLabelY = sy + geo.fTiny * 0.9f;
        spValueY = spStatLabelY + Math.max(2f, 3f * geo.u)
                + mStatValue * 0.9f;
        sy = spValueY + mStatValue * 0.25f + Math.max(6f, 10f * geo.u);
        spCtxHeadY = sy;
        // +2u over the old max(3, 5u) (user decision 2026-12-20): the ctx
        // label and the bar must not merge; same bump as the dashboard
        // CtxBar — one rhythm for this control type everywhere
        spCtxBarY = sy + geo.fLabel + Math.max(5f, 7f * geo.u);
        sy = spCtxBarY + geo.barH + Math.max(6f, 10f * geo.u);
        boolean solo = DevicesPanel.soloEngine(s);
        boolean pcieOk = SpeedCharts.pcieCountersAny(s);
        int nCharts = 2 + (solo ? 0 : 1) + (pcieOk ? 1 : 0);
        // base rule only: the web's 1201-1599 px two-column band is NOT
        // mirrored here (class javadoc — user decision 2026-12-27)
        int mediaCols = geo.viewW <= 900f ? 2 : 4;
        spCols = Math.min(nCharts, mediaCols);
        spGridGap = Math.max(6f, 10f * geo.u);
        spChartCellW = (innerW - (spCols - 1) * spGridGap) / spCols;
        // chart index -> grid cell in visible order (the web DOM order:
        // answer, prefill, active, pcie)
        int v = 0;
        for (int i = 0; i < 4; i++) {
            boolean visible = i < 2 || (i == 2 && !solo) || (i == 3 && pcieOk);
            spChartCol[i] = visible ? v % spCols : -1;
            spChartRow[i] = visible ? v / spCols : 0;
            if (visible) {
                v++;
            }
        }
        // the legend band holds TWO chip lines (the web Strata legend stacks
        // one chip per line): row 1 baseline at 0.95 em, row 2 at 2.2 em.
        // The band must also clear the plot TOP: the second line's descender
        // ink sits 0.586 em below its centre (Draw.baseline centring, Noto
        // Sans metrics) and the top gridline's tick digits rise 0.378 em
        // above the plot top, so both reserves go into legendH plus a real
        // gap — the old fixed max(4, 6u) shrank faster than the fonts and
        // let «среднее, …» collide with the «150» tick (E-4 rank 1,
        // confirmed by crop-str-speedcard.png)
        float legendH = mLegendF * 2.2f
                + 0.586f * mLegendF
                + 0.378f * charts.spAxisF
                + Math.max(3f, 4f * geo.u);
        float plotH = Math.max(44f, 68f * geo.u);
        int spRows = (nCharts + spCols - 1) / spCols;
        for (int row = 0; row < spRows; row++) {
            // one plotTop/plotH for the whole row (queue item 12): every
            // column of a row shares the legend and plot bands
            for (int i = 0; i < 4; i++) {
                if (spChartCol[i] < 0 || spChartRow[i] != row) {
                    continue;
                }
                spLegendY[i] = sy + mLegendF * 0.95f;
                spPlotY[i] = sy + legendH;
                spPlotH[i] = plotH;
            }
            sy += legendH + plotH + Math.max(5f, 8f * geo.u);
        }
        spH = (sy - Math.max(5f, 8f * geo.u) + geo.innerPad) - spY;
        return spH;
    }

    /** Viewport culling (wave E E-1 R1): true while the visible content
     *  band [top, bottom) intersects this card's cached rect. */
    public boolean visible(float top, float bottom) {
        return spY < bottom && spY + spH > top;
    }

    public void draw(Canvas canvas, Snapshot s, Theme theme) {
        drawSpeedCard(canvas, s, theme);
    }

    /**
     * The «Скорость» card (web Strata.tsx:437-481): badge «output всего: N»
     * (ok while slots are busy, dim when idle), the three rate stats, the
     * CtxBar and the mini-chart grid (drawSpeedCharts).
     */
    private void drawSpeedCard(Canvas canvas, Snapshot s, Theme theme) {
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(geo.borderW);
        Draw.card(canvas, pCard, pBorder, spX, spY, spW, spH, geo.cardR,
                geo.borderW);
        float ix = spX + geo.innerPad;

        pText.setColor(theme.textDim);
        pText.setTextSize(geo.fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, strCardSpeed, ix, spLabelY);

        Snapshot.Rates r = s.rates;
        sb1.setLength(0);
        sb1.append(lblOutputTotal).append(": ");
        Draw.fmtCount(sb1,
                r != null ? r.outputTokensServerCounter : Double.NaN);
        chrome.drawBadge(canvas, sb1, QueuePanel.activeSlotCount(s) > 0
                ? theme.ok : theme.textDim,
                spX + spW - geo.innerPad, spLabelY);

        // stats row: answer / prefill / measurement window
        sb1.setLength(0);
        Draw.fmtFixed(sb1, r != null ? r.answerTokS : Double.NaN, 1);
        chrome.drawStatCell(canvas, ix, spStatLabelY, spValueY,
                statAnswerTok, sb1);
        sb1.setLength(0);
        Draw.fmtFixed(sb1, r != null ? r.prefillTokS : Double.NaN, 1);
        chrome.drawStatCell(canvas, ix + spCellW, spStatLabelY, spValueY,
                statPrefillTok, sb1);
        sb1.setLength(0);
        if (r != null && !Double.isNaN(r.answerWindowS)) {
            Draw.fmtFixed(sb1, r.answerWindowS, 1);
            sb1.append(' ').append(strUnitS);
        } else {
            sb1.append(Draw.DASH);
        }
        chrome.drawStatCell(canvas, ix + 2 * spCellW, spStatLabelY,
                spValueY, statWindow, sb1);

        drawSpeedCtxBar(canvas, s, theme);
        drawSpeedCharts(canvas, s, theme);
    }

    /** CtxBar (web CtxBar.tsx + derive.ts ctxFill): the fullest busy slot
     *  in multi mode, the engine's live operation when nothing sits in a
     *  slot; red at >= 90 % (a context that close starts evicting). */
    private void drawSpeedCtxBar(Canvas canvas, Snapshot s, Theme theme) {
        pText.setColor(theme.textDim);
        pText.setTextSize(geo.fLabel * 0.9f);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, lblCtxLabel, spX + geo.innerPad,
                Draw.baseline(pText, spCtxHeadY));

        double max = s.engine.context;
        double used = Double.NaN;
        Snapshot.Slot[] slots = s.slots;
        for (int i = 0; i < slots.length; i++) {
            Snapshot.Slot sl = slots[i];
            String st = sl.state;
            if (st == null || "idle".equals(st) || "unloaded".equals(st)) {
                continue;
            }
            long p;
            if (sl.promptTokensKnown) {
                p = sl.promptTokens;
            } else if (sl.promptReadKnown) {
                p = sl.promptRead;
            } else {
                continue; // no prompt counter at all -> slot does not count
            }
            double v = p + sl.generated;
            if (Double.isNaN(used) || v > used) {
                used = v;
            }
        }
        Snapshot.Live lv = s.live;
        if (Double.isNaN(used) && lv != null && lv.state != null
                && !"idle".equals(lv.state) && !"unloaded".equals(lv.state)) {
            long p = 0;
            boolean have = false;
            if (lv.promptTokensKnown) {
                p = lv.promptTokens;
                have = true;
            } else if (lv.promptReadKnown) {
                p = lv.promptRead;
                have = true;
            }
            if (have) {
                used = p + lv.generated;
            }
        }
        double pct = (!Double.isNaN(used) && max > 0) ? used / max * 100.0
                : Double.NaN;

        sb2.setLength(0);
        if (Double.isNaN(used)) {
            sb2.append(Draw.DASH);
        } else {
            Draw.fmtCount(sb2, used);
            sb2.append(" / ");
            Draw.fmtCount(sb2, max);
            if (!Double.isNaN(pct)) {
                sb2.append(" (");
                Draw.fmtFixed(sb2, pct, 1);
                sb2.append(" %)");
            }
        }
        pText.setColor(theme.text);
        pText.setTextSize(geo.fLabel);
        Draw.textRight(canvas, pText, sb2, spX + spW - geo.innerPad,
                Draw.baseline(pText, spCtxHeadY));

        pTrack.setColor(theme.trackBg);
        pFill.setColor(!Double.isNaN(pct) && pct >= 90.0
                ? theme.errSolid : theme.accent);
        Draw.bar(canvas, pTrack, pFill, spX + geo.innerPad, spCtxBarY,
                spW - 2 * geo.innerPad, geo.barH,
                Double.isNaN(pct) ? -1f : (float) (pct / 100.0),
                geo.barH / 2f, theme.border);
    }

    /**
     * The mini-chart grid (web .speed-mini-grid): answer (+ 30 s mean),
     * prefill, active requests (hidden on a one-slot engine) and PCIe io
     * (+ 30 s mean, hidden without throughput counters). Each cell: legend
     * chips over a y-ticked plot with a smoothed filled trace; every cell
     * carries its own gutter (the y axis of a narrow cell cannot share the
     * full-width axis of the old stack).
     */
    private void drawSpeedCharts(Canvas canvas, Snapshot s, Theme theme) {
        int n = 2 + (DevicesPanel.soloEngine(s) ? 0 : 1)
                + (SpeedCharts.pcieCountersAny(s) ? 1 : 0);
        for (int i = 0; i < n; i++) {
            float cellX = spX + geo.innerPad
                    + spChartCol[i] * (spChartCellW + spGridGap);
            float left = cellX + charts.spGutter[i];
            float plotW = spChartCellW - charts.spGutter[i];
            float top = spPlotY[i];
            float h = spPlotH[i];
            double yMax = charts.spYMax[i];

            // y ticks + gridlines (faint, right-aligned labels in the gutter)
            double step = SpeedCharts.niceStep(yMax / 3.0);
            int dec = yMax >= 10 ? 0 : 1;
            pBorder.setColor(theme.borderSoft);
            pBorder.setStrokeWidth(1f);
            pText.setColor(theme.textFaint);
            pText.setTextSize(charts.spAxisF);
            pText.setTypeface(ScreenFonts.regular());
            for (double v = 0; v <= yMax + 1e-9; v += step) {
                float gy = top + h - (float) (v / yMax) * h;
                canvas.drawLine(left, gy, left + plotW, gy, pBorder);
                sb3.setLength(0);
                Draw.fmtFixed(sb3, v, dec);
                Draw.textRight(canvas, pText, sb3, left - 4f * geo.u,
                        Draw.baseline(pText, gy));
            }
            pBorder.setStrokeWidth(geo.borderW);

            // traces — clipped to the plot rect: points newer than the
            // viewport edge (up to the poll latency) stay hidden past the
            // right boundary exactly like uPlot's clip, and the fill can
            // never bleed over the card edge. Plain save/restore pair
            // (restoreToCount is API 21, this view must stay API-19-safe).
            canvas.save();
            canvas.clipRect(left, top, left + plotW, top + h);
            int color = i == 0 ? theme.ok
                    : (i == 1 || i == 3) ? theme.cyan : theme.warn;
            pStroke.setColor(color);
            canvas.drawPath(charts.spLine(i), pStroke);
            pFill.setColor(Draw.withAlpha(color, 0x22));
            canvas.drawPath(charts.spFill(i), pFill);
            if (i == 0) {
                pStroke.setColor(theme.warn);
                canvas.drawPath(charts.spMean0, pStroke);
            } else if (i == 3) {
                // amber mean, solid like the answer chart's (PCIE_AVG_SPEC)
                pStroke.setColor(theme.warn);
                canvas.drawPath(charts.spMean3, pStroke);
            }
            canvas.restore();

            // legend chips above the plot: the web Strata speed legend is a
            // one-column grid (styles.css .speed-card .chart-legend) — one
            // chip per line, ellipsised at the cell width. The row band is
            // two lines tall (computeContent reserves it); single-chip
            // charts leave the second line empty, plot tops stay row-aligned
            float cx = cellX;
            float cy1 = spLegendY[i];
            float cy2 = cy1 + mLegendF * 1.25f;
            if (i == 0) {
                drawLegendChip(canvas, cx, cy1, theme.ok, lgAnswer,
                        charts.lastVal(charts.spAns, charts.winFrom()),
                        1, spChartCellW, theme);
                drawLegendChip(canvas, cx, cy2, theme.warn, lgMeanToks,
                        charts.lastVal(charts.spMean, charts.winFrom()),
                        1, spChartCellW, theme);
            } else if (i == 1) {
                drawLegendChip(canvas, cx, cy1, theme.cyan, lgPrefill,
                        charts.lastVal(charts.spPre, charts.winFrom()),
                        0, spChartCellW, theme);
            } else if (i == 2) {
                drawLegendChip(canvas, cx, cy1, theme.warn, lgActive,
                        charts.lastVal(charts.spAct, charts.winFrom()),
                        0, spChartCellW, theme);
            } else {
                drawLegendChip(canvas, cx, cy1, theme.cyan, lgPcie,
                        charts.lastVal(charts.spPcie, charts.winFrom()),
                        0, spChartCellW, theme);
                drawLegendChip(canvas, cx, cy2, theme.warn, lgMeanMib,
                        charts.lastVal(charts.spPcieMean, charts.winFrom()),
                        0, spChartCellW, theme);
            }
        }
    }

    /** One legend chip: colour square + label + last value, ellipsised at
     *  the cell width (web .legend-chip: block, max-width 100%, text-overflow
     *  ellipsis — a narrow grid column cannot fit a long label, and nowrap
     *  alone would spill over the neighbouring chart). */
    private void drawLegendChip(Canvas canvas, float x, float cy, int color,
                                 String label, double val, int digits,
                                 float maxW, Theme theme) {
        float sq = mLegendF * 0.85f;
        pFill.setColor(color);
        Draw.legendSquare(canvas, pFill, x, cy, sq);
        sb1.setLength(0);
        sb1.append(label).append(' ');
        if (Double.isNaN(val)) {
            sb1.append(Draw.DASH);
        } else {
            Draw.fmtFixed(sb1, val, digits);
        }
        pText.setColor(theme.textDim);
        pText.setTextSize(mLegendF);
        pText.setTypeface(ScreenFonts.regular());
        float tx = x + sq + 4f * geo.u;
        float budget = maxW - sq - 4f * geo.u;
        if (pText.measureText(sb1, 0, sb1.length()) <= budget) {
            Draw.text(canvas, pText, sb1, tx, Draw.baseline(pText, cy));
            return;
        }
        // ellipsis: breakText measures the prefix, no substring allocation
        float ellW = pText.measureText(strEllipsis, 0, 1);
        int fit = pText.breakText(sb1, 0, sb1.length(), true,
                Math.max(1f, budget - ellW), null);
        if (fit < 1) {
            fit = 1;
        }
        float baseline = Draw.baseline(pText, cy);
        canvas.drawText(sb1, 0, fit, tx, baseline, pText);
        canvas.drawText(strEllipsis, 0, 1,
                tx + pText.measureText(sb1, 0, fit), baseline, pText);
    }
}
