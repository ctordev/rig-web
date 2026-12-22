package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.ui.Draw;
import org.rigweb.kiosk.ui.Geometry;
import org.rigweb.kiosk.ui.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The «Последние запросы» card (S9, web Strata.tsx:787-854) — refactor
 * plan §4.2, wave B step s6, moved verbatim from StrataMonitorView
 * (drawRecentRequests + the rc* geometry). The recent ring — ten columns
 * (время / id / статус / длит. / prompt / кэш-повтор / output / prefill,
 * t/s / decode, t/s / 1-й токен), ten rows, the статус cell a Badge pill
 * (the web FINISH map: label + tone; an unknown finish prints its raw word
 * dim). The web Disclosure wrapper stays expanded (task decision).
 *
 * The время cells are wall-clock formats (Calendar allocates), cached on
 * the shape path in the facade (rcTime) and read verbatim here; the
 * counter strings (strRecentBadge / strRecentShown) stay in the facade
 * too — the panel receives them per draw.
 */
public final class RecentReqPanel {

    /** Web recent ring size (Strata.tsx:787): ten rows. */
    public static final int RECENT_ROWS = 10;

    /** Recent table column fractions (web Strata.tsx:793-806): время / id /
     *  статус take the head shares, the numeric columns (web th.num) are
     *  right-aligned. */
    private static final float[] RC_COL_FRAC =
            {0.085f, 0.155f, 0.13f, 0.075f, 0.095f, 0.095f,
             0.085f, 0.095f, 0.09f, 0.095f};

    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pText;
    private final Paint pSoftFill;
    private final StringBuilder sb1;
    private final Chrome chrome;
    private final Geometry geo;

    // strata-specific layout inputs (facade refreshes them per layout)
    private float mHintLineH;

    // card geometry (panel-owned state)
    private float rcX;
    private float rcY;
    private float rcW;
    private float rcH;
    private float rcLabelY;
    private float rcHeadY;
    private float rcRowsTop;
    private float rcRowH;
    private float rcIdBudget;
    private final float[] rcColX = new float[10];
    private final float[] rcColW = new float[10];
    private float rcShownTop;   // -1: the ring holds ten rows or fewer
    private float rcHintTop;
    private String[] rcHintLines = new String[0];
    private final String[] rcCols;

    // head/column labels (resource reads; the facade refreshes them on
    // a language switch — E-2, never in the draw path)
    private String strRecentTitle;
    private String strRecentEmpty;
    private String strRecentHintReuse;
    private String finStop;
    private String finLength;
    private String finCancel;
    private String finDisconnect;
    private String finError;
    private String finTimeout;
    private String strUnitS;

    public RecentReqPanel(Paint pCard, Paint pBorder, Paint pText,
                          Paint pSoftFill, StringBuilder sb1, Chrome chrome,
                          Geometry geo, String strRecentTitle,
                          String strRecentEmpty, String strRecentHintReuse,
                          String finStop, String finLength, String finCancel,
                          String finDisconnect, String finError,
                          String finTimeout, String strUnitS, String[] rcCols) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.pSoftFill = pSoftFill;
        this.sb1 = sb1;
        this.chrome = chrome;
        this.geo = geo;
        this.rcCols = rcCols;
        setStrings(strRecentTitle, strRecentEmpty, strRecentHintReuse,
                finStop, finLength, finCancel, finDisconnect, finError,
                finTimeout, strUnitS, rcCols);
    }

    /** Language-switch refresh (E-2): the facade re-reads the resources
     *  and pushes them in; the draw path only reads the fields. The
     *  column array is mutated in place (the reference stays final). */
    public void setStrings(String strRecentTitle, String strRecentEmpty,
                           String strRecentHintReuse, String finStop,
                           String finLength, String finCancel,
                           String finDisconnect, String finError,
                           String finTimeout, String strUnitS,
                           String[] rcCols) {
        this.strRecentTitle = strRecentTitle;
        this.strRecentEmpty = strRecentEmpty;
        this.strRecentHintReuse = strRecentHintReuse;
        this.finStop = finStop;
        this.finLength = finLength;
        this.finCancel = finCancel;
        this.finDisconnect = finDisconnect;
        this.finError = finError;
        this.finTimeout = finTimeout;
        this.strUnitS = strUnitS;
        for (int i = 0; i < rcCols.length && i < this.rcCols.length; i++) {
            this.rcCols[i] = rcCols[i];
        }
    }

    /** Layout-time refresh of the hint line height (slHintLineH). */
    public void setMetrics(float hintLineH) {
        mHintLineH = hintLineH;
    }

    /** Wrap the static hint for this width (layout time only). */
    public void refreshHintLines(float maxW, Paint p) {
        rcHintLines = EarlyPanel.wrapLines(strRecentHintReuse, maxW, p);
    }

    /**
     * Card geometry at the stacking cursor y (moved verbatim from the
     * facade computeContent); returns the card height. The время cells and
     * the counter strings stay on the facade shape path; `shown` is
     * strRecentShown != null (it drives the «показаны…» pill geometry).
     */
    public float layout(Snapshot s, float y, float cardW, float innerW,
                        int nRec, boolean shown) {
        float innerPad = geo.innerPad;
        float u = geo.u;
        float fLabel = geo.fLabel;
        float fTiny = geo.fTiny;
        float fValue = geo.fValue;
        rcX = geo.pad;
        rcW = cardW;
        float rcx = rcX + innerPad;
        for (int i = 0; i < 10; i++) {
            rcColW[i] = innerW * RC_COL_FRAC[i];
            rcColX[i] = rcx;
            rcx += rcColW[i];
        }
        rcRowH = Math.max(20f, 25f * u);   // fits the статус badge pill
        rcY = y;
        rcLabelY = rcY + innerPad + fLabel * 0.85f;
        rcHeadY = rcLabelY + Math.max(5f, 8f * u) + fTiny * 0.9f;
        rcRowsTop = rcHeadY + fLabel + Math.max(3f, 5f * u);
        rcIdBudget = Math.max(4f, (int) ((rcColW[1] - 4f * u)
                / (fTiny * 0.62f)));
        int rcShown = Math.min(nRec, RECENT_ROWS);
        float rcTableBottom = nRec == 0
                ? rcRowsTop + fValue
                : rcRowsTop + rcShown * rcRowH;
        float hintGap = Math.max(4f, 6f * u);
        float hintPadY = Math.max(3f, 4f * u);
        rcShownTop = shown ? rcTableBottom + hintGap : -1f;
        float yHints = rcTableBottom + hintGap;
        if (shown) {
            yHints += mHintLineH + 2 * hintPadY + hintGap;
        }
        rcHintTop = yHints;
        float rcHintH = rcHintLines.length * mHintLineH + 2 * hintPadY;
        rcH = (rcHintTop + rcHintH + innerPad) - rcY;
        return rcH;
    }

    /** Viewport culling gate (wave E E-1 R1): true while the visible
     *  content band [top, bottom) intersects this card's cached rect;
     *  the facade skips a card that sits fully outside the viewport. */
    public boolean visible(float top, float bottom) {
        return rcY < bottom && rcY + rcH > top;
    }

    /** Draws the card (moved verbatim). */
    public void draw(Canvas canvas, Snapshot s, Theme theme,
                     String[] rcTime, String strRecentBadge,
                     String strRecentShown) {
        float innerPad = geo.innerPad;
        float borderW = geo.borderW;
        float u = geo.u;
        pBorder.setColor(theme.border); // slot cells re-color it per frame
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, rcX, rcY, rcW, rcH, geo.cardR,
                borderW);
        float ix = rcX + innerPad;
        float rightX = rcX + rcW - innerPad;

        // title + counter badge (web Card badge, tone dim)
        pText.setColor(theme.textDim);
        pText.setTextSize(geo.fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, strRecentTitle, ix, rcLabelY);
        chrome.drawBadge(canvas, strRecentBadge, theme.textDim, rightX,
                rcLabelY);

        // header row: faint tiny caps, the numeric columns right-aligned
        pText.setColor(theme.textFaint);
        pText.setTextSize(geo.fTiny);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, rcCols[0], rcColX[0], rcHeadY);
        Draw.text(canvas, pText, rcCols[1], rcColX[1], rcHeadY);
        Draw.text(canvas, pText, rcCols[2], rcColX[2], rcHeadY);
        Draw.textRight(canvas, pText, rcCols[3], rcColX[3] + rcColW[3], rcHeadY);
        Draw.textRight(canvas, pText, rcCols[4], rcColX[4] + rcColW[4], rcHeadY);
        Draw.textRight(canvas, pText, rcCols[5], rcColX[5] + rcColW[5], rcHeadY);
        Draw.textRight(canvas, pText, rcCols[6], rcColX[6] + rcColW[6], rcHeadY);
        Draw.textRight(canvas, pText, rcCols[7], rcColX[7] + rcColW[7], rcHeadY);
        Draw.textRight(canvas, pText, rcCols[8], rcColX[8] + rcColW[8], rcHeadY);
        Draw.textRight(canvas, pText, rcCols[9], rcColX[9] + rcColW[9], rcHeadY);

        Snapshot.RecentEntry[] rec = s.recent;
        int n = rec.length;
        if (n == 0) {
            // the web muted empty row (a colSpan cell)
            pText.setColor(theme.textFaint);
            pText.setTextSize(geo.fValue);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, strRecentEmpty, ix,
                    rcRowsTop + geo.fValue);
            chrome.drawHintPill(canvas, ix, rightX, rcHintLines, rcHintTop);
            return;
        }

        int rows = Math.min(n, RECENT_ROWS);
        pText.setTextSize(geo.fTiny);
        pText.setTypeface(ScreenFonts.regular());
        for (int i = 0; i < rows; i++) {
            Snapshot.RecentEntry r = rec[i];
            float base = rcRowsTop + i * rcRowH + rcRowH * 0.72f;
            float cy = rcRowsTop + i * rcRowH + rcRowH / 2f;
            pText.setColor(theme.text);

            // время: the cached wall-clock cell (the shape path formats it)
            Draw.text(canvas, pText,
                    rcTime[i] != null ? rcTime[i] : Draw.DASH,
                    rcColX[0], base);

            // id (truncated to the column)
            String id = r.id != null ? r.id : Draw.DASH;
            if (id.length() > rcIdBudget) {
                sb1.setLength(0);
                sb1.append(id, 0, (int) rcIdBudget).append('\u2026');
                Draw.text(canvas, pText, sb1, rcColX[1], base);
            } else {
                Draw.text(canvas, pText, id, rcColX[1], base);
            }

            // статус: the web FINISH map (label + tone); an unknown finish
            // prints its raw word in a dim pill
            String fin;
            int tone;
            if ("stop".equals(r.finish)) {
                fin = finStop;
                tone = theme.ok;
            } else if ("length".equals(r.finish)) {
                fin = finLength;      // web badge-info: cyan
                tone = theme.cyan;
            } else if ("cancel".equals(r.finish)) {
                fin = finCancel;
                tone = theme.warn;
            } else if ("disconnect".equals(r.finish)) {
                fin = finDisconnect;
                tone = theme.warn;
            } else if ("timeout".equals(r.finish)) {
                fin = finTimeout;
                tone = theme.warn;
            } else if ("error".equals(r.finish)) {
                fin = finError;
                tone = theme.err;
            } else {
                fin = r.finish != null ? r.finish : Draw.DASH;
                tone = theme.textDim;
            }
            chrome.drawBadgeLeft(canvas, fin, tone, rcColX[2], cy);
            // drawBadgeLeft left the badge paint settings on pText
            pText.setColor(theme.text);
            pText.setTextSize(geo.fTiny);
            pText.setTypeface(ScreenFonts.regular());

            // длит.
            sb1.setLength(0);
            if (!Double.isNaN(r.durationS)) {
                Draw.fmtFixed(sb1, r.durationS, 1);
                sb1.append(' ').append(strUnitS);
            } else {
                sb1.append(Draw.DASH);
            }
            Draw.textRight(canvas, pText, sb1, rcColX[3] + rcColW[3], base);

            // prompt
            sb1.setLength(0);
            Draw.fmtCount(sb1,
                    r.promptTokensKnown ? r.promptTokens : Double.NaN);
            Draw.textRight(canvas, pText, sb1, rcColX[4] + rcColW[4], base);

            // кэш-повтор: clamped share of the prompt tokens (the web clamp
            // keeps an engine anomaly — reused > prompt — from printing a
            // fake «120 %»)
            sb1.setLength(0);
            if (r.promptTokensKnown && r.promptTokens > 0 && r.reusedKnown) {
                double reuse = (double) r.reused / r.promptTokens * 100.0;
                if (reuse < 0) {
                    reuse = 0;
                } else if (reuse > 100) {
                    reuse = 100;
                }
                Draw.fmtFixed(sb1, reuse, 0);
                sb1.append(" %");
            } else {
                sb1.append(Draw.DASH);
            }
            Draw.textRight(canvas, pText, sb1, rcColX[5] + rcColW[5], base);

            // output
            sb1.setLength(0);
            Draw.fmtCount(sb1,
                    r.outputTokensKnown ? r.outputTokens : Double.NaN);
            Draw.textRight(canvas, pText, sb1, rcColX[6] + rcColW[6], base);

            // prefill, t/s: fresh tokens over the prefill window (an unknown
            // reused count makes fresh unknown, not full)
            sb1.setLength(0);
            double fresh = r.promptTokensKnown && r.reusedKnown
                    ? Math.max(0, r.promptTokens - r.reused) : -1;
            if (fresh > 0 && !Double.isNaN(r.promptMs) && r.promptMs != 0) {
                Draw.fmtFixed(sb1, fresh / (r.promptMs / 1000.0), 0);
            } else {
                sb1.append(Draw.DASH);
            }
            Draw.textRight(canvas, pText, sb1, rcColX[7] + rcColW[7], base);

            // decode, t/s: the output tokens over the decode window
            sb1.setLength(0);
            if (r.outputTokensKnown && !Double.isNaN(r.decodeMs)
                    && r.decodeMs != 0) {
                Draw.fmtFixed(sb1, r.outputTokens / (r.decodeMs / 1000.0), 1);
            } else {
                sb1.append(Draw.DASH);
            }
            Draw.textRight(canvas, pText, sb1, rcColX[8] + rcColW[8], base);

            // 1-й токен
            sb1.setLength(0);
            if (!Double.isNaN(r.firstEngineTokenS)) {
                Draw.fmtFixed(sb1, r.firstEngineTokenS, 2);
                sb1.append(' ').append(strUnitS);
            } else {
                sb1.append(Draw.DASH);
            }
            Draw.textRight(canvas, pText, sb1, rcColX[9] + rcColW[9], base);

            // row separator: none under the last row (web tr:last-child)
            if (i < rows - 1) {
                pBorder.setColor(theme.borderSoft);
                canvas.drawLine(ix, rcRowsTop + (i + 1) * rcRowH,
                        rightX, rcRowsTop + (i + 1) * rcRowH, pBorder);
            }
        }
        pBorder.setColor(theme.border);

        // the «показаны последние 10…» pill (web div.hint, dynamic)
        if (strRecentShown != null) {
            float padY = Math.max(3f, 4f * u);
            float pillH = mHintLineH + 2 * padY;
            pSoftFill.setColor(theme.card2);
            Draw.roundRect(canvas, pSoftFill,
                    ix, rcShownTop - Math.max(2f, 3f * u),
                    rightX, rcShownTop + pillH, 6f * u, 6f * u);
            pText.setColor(theme.textFaint);
            pText.setTextSize(geo.fTiny);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, strRecentShown,
                    ix + Math.max(7f, 9f * u),
                    rcShownTop + padY + geo.fTiny * 0.9f);
        }
        chrome.drawHintPill(canvas, ix, rightX, rcHintLines, rcHintTop);
    }
}