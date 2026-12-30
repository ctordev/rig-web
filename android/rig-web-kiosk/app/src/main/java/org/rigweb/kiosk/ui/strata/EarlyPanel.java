package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.android.common.Draw;
import org.rigweb.kiosk.ui.Geometry;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The «Состояние инстанса» early-return card (web Strata.tsx:192-240,
 * texts 1:1) — refactor plan §4.2, wave B step s2, moved verbatim from
 * StrataMonitorView (drawEarlyCard/earlyStatLabel/earlyStatValue/
 * wrapLines + the es* geometry). monitorDown=false: engine stopped/
 * unknown EmptyState + Stats [state, модель]; monitorDown=true: warn
 * badge «движок: id» + EmptyState «Монитор недоступен…» + Stats [model_id,
 * state, контекст, слоты]. Stats cells lay out left to right, the group
 * centered (web .stats flex-wrap); values are rebuilt from the snapshot
 * every frame into the reusable builder — no String is allocated.
 *
 * The panel owns the card geometry and the wrapped-hint cache; the Paint
 * and StringBuilder pools, the shared Geometry and the chip-family
 * chrome arrive through the constructor (zero allocations in the draw
 * path). The strata-specific font sizes (fEmptyTitle/fEmptyHint/
 * fStatValue) are facade fields refreshed by setMetrics in the facade
 * onSizeChanged — the base metrics are read from the shared Geometry.
 */
public final class EarlyPanel {

    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pText;
    private final StringBuilder sb1;
    private final Chrome chrome;
    private final Geometry geo;

    // strata-specific font sizes (facade refreshes them per layout)
    private float mEmptyTitle;
    private float mEmptyHint;
    private float mStatValue;
    private float esStatGap;

    // card geometry (panel-owned state)
    private float esCardX;
    private float esCardY;
    private float esCardW;
    private float esCardH;
    private float esLabelY;
    private float esTitleY;
    private float esHintY;
    private float esHintLineH;
    private float esStatLabelY;
    private float esStatValueY;
    private String[] esHintDownLines = new String[0];
    private String[] esHintUnknownLines = new String[0];
    private String[] esHintMonitorLines = new String[0];
    private final float[] esStatW = new float[4];

    // head-line and Stats strings (resource reads; the facade refreshes
    // them on a language switch — E-2, never in the draw path)
    private String strInstanceState;
    private String strEngineBadgePrefix;
    private String strMonitorDownTitle;
    private String strEngineDownTitle;
    private String strEngineUnknownTitle;
    private String strStateStopped;
    private String strStateUnknown;
    private String statState;
    private String statModel;
    private String statModelId;
    private String statContext;
    private String statSlots;

    public EarlyPanel(Paint pCard, Paint pBorder, Paint pText,
                      StringBuilder sb1, Chrome chrome, Geometry geo,
                      String strInstanceState, String strEngineBadgePrefix,
                      String strMonitorDownTitle, String strEngineDownTitle,
                      String strEngineUnknownTitle, String strStateStopped,
                      String strStateUnknown, String statState,
                      String statModel, String statModelId,
                      String statContext, String statSlots) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.sb1 = sb1;
        this.chrome = chrome;
        this.geo = geo;
        setStrings(strInstanceState, strEngineBadgePrefix,
                strMonitorDownTitle, strEngineDownTitle,
                strEngineUnknownTitle, strStateStopped, strStateUnknown,
                statState, statModel, statModelId, statContext, statSlots);
    }

    /** Language-switch refresh (E-2): the facade re-reads the resources
     *  and pushes them in; the draw path only reads the fields. */
    public void setStrings(String strInstanceState,
                           String strEngineBadgePrefix,
                           String strMonitorDownTitle,
                           String strEngineDownTitle,
                           String strEngineUnknownTitle,
                           String strStateStopped, String strStateUnknown,
                           String statState, String statModel,
                           String statModelId, String statContext,
                           String statSlots) {
        this.strInstanceState = strInstanceState;
        this.strEngineBadgePrefix = strEngineBadgePrefix;
        this.strMonitorDownTitle = strMonitorDownTitle;
        this.strEngineDownTitle = strEngineDownTitle;
        this.strEngineUnknownTitle = strEngineUnknownTitle;
        this.strStateStopped = strStateStopped;
        this.strStateUnknown = strStateUnknown;
        this.statState = statState;
        this.statModel = statModel;
        this.statModelId = statModelId;
        this.statContext = statContext;
        this.statSlots = statSlots;
    }

    /** Layout-time refresh of the strata-specific font sizes (facade
     *  onSizeChanged, right after the base metrics are computed). */
    public void setMetrics(float fEmptyTitle, float fEmptyHint,
                           float fStatValue) {
        mEmptyTitle = fEmptyTitle;
        mEmptyHint = fEmptyHint;
        mStatValue = fStatValue;
        esStatGap = Math.max(10f, 18f * geo.u);
    }

    /** Layout-time refresh of the wrapped-hint cache (facade
     *  onSizeChanged): wraps the three static hints for this width;
     *  onDraw draws the cached lines as-is. */
    public void refreshHintLines(float hintMaxW, Paint p,
                                 String down, String unknown,
                                 String monitor) {
        esHintDownLines = wrapLines(down, hintMaxW, p);
        esHintUnknownLines = wrapLines(unknown, hintMaxW, p);
        esHintMonitorLines = wrapLines(monitor, hintMaxW, p);
    }

    /**
     * Geometry of the early-return card: title row, centered EmptyState
     * (title + wrapped hint from the wrap cache) and one Stats row.
     * The facade's computeEarlyContent orchestrator stacks the content
     * height on the returned card height and clamps the scroll; the
     * card itself starts at the facade pad (esCardY == pad).
     */
    public float layout(Snapshot s) {
        float pad = geo.pad;
        float innerPad = geo.innerPad;
        float u = geo.u;
        esCardX = pad;
        esCardY = pad;
        esCardW = geo.viewW - 2 * pad;
        esLabelY = esCardY + innerPad + geo.fLabel * 0.85f;
        float iy = esLabelY + Math.max(6f, 10f * u) + mEmptyTitle * 0.85f;
        esTitleY = iy;
        iy += Math.max(6f, 10f * u) + mEmptyHint * 0.85f;
        esHintY = iy;
        esHintLineH = mEmptyHint * 1.45f;
        String[] lines = !s.engine.up
                ? (s.engine.known ? esHintDownLines : esHintUnknownLines)
                : esHintMonitorLines;
        int nLines = lines.length > 0 ? lines.length : 1;
        iy = esHintY + (nLines - 1) * esHintLineH
                + Math.max(10f, 18f * u) + geo.fTiny * 0.9f;
        esStatLabelY = iy;
        esStatValueY = esStatLabelY + Math.max(2f, 3f * u)
                + mStatValue * 0.9f;
        esCardH = (esStatValueY + mStatValue * 0.25f + innerPad) - esCardY;
        return esCardH;
    }

    /**
     * Draws the card (moved verbatim; the shared border paint is left
     * clean for the next frame's cards).
     */
    public void draw(Canvas canvas, Snapshot s, Theme theme,
                     boolean monitorDown) {
        float innerPad = geo.innerPad;
        float borderW = geo.borderW;
        float fTiny = geo.fTiny;
        Draw.card(canvas, pCard, pBorder, esCardX, esCardY, esCardW, esCardH,
                geo.cardR, borderW);
        float ix = esCardX + innerPad;
        float cx = esCardX + esCardW / 2f;

        pText.setColor(theme.textDim);
        pText.setTextSize(geo.fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, strInstanceState, ix, esLabelY);

        Snapshot.Engine eng = s.engine;
        String title;
        String[] hintLines;
        if (monitorDown) {
            sb1.setLength(0);
            sb1.append(strEngineBadgePrefix).append(' ');
            sb1.append(eng.modelId != null ? eng.modelId : Draw.DASH);
            chrome.drawChip(canvas, sb1, theme.warn,
                    esCardX + esCardW - innerPad, esLabelY);
            title = strMonitorDownTitle;
            hintLines = esHintMonitorLines;
        } else {
            title = eng.known ? strEngineDownTitle : strEngineUnknownTitle;
            hintLines = eng.known ? esHintDownLines : esHintUnknownLines;
        }

        // EmptyState: centered title + wrapped dim hint
        pText.setColor(theme.text);
        pText.setTextSize(mEmptyTitle);
        pText.setTypeface(ScreenFonts.bold());
        Draw.textCenter(canvas, pText, title, cx, esTitleY);
        pText.setColor(theme.textDim);
        pText.setTextSize(mEmptyHint);
        pText.setTypeface(ScreenFonts.regular());
        float y = esHintY;
        for (int i = 0; i < hintLines.length; i++) {
            Draw.textCenter(canvas, pText, hintLines[i], cx, y);
            y += esHintLineH;
        }

        // Stats row: pass 1 measures the cells, pass 2 draws them
        int n = monitorDown ? 4 : 2;
        float total = 0f;
        pText.setTextSize(fTiny);
        for (int i = 0; i < n; i++) {
            CharSequence label = earlyStatLabel(i, monitorDown);
            float lw = pText.measureText(label, 0, label.length());
            pText.setTextSize(mStatValue);
            earlyStatValue(sb1, eng, i, monitorDown);
            float vw = pText.measureText(sb1, 0, sb1.length());
            esStatW[i] = Math.max(lw, vw);
            total += esStatW[i];
        }
        total += esStatGap * (n - 1);
        pText.setTextSize(fTiny);
        float cellX = cx - total / 2f;
        for (int i = 0; i < n; i++) {
            pText.setColor(theme.textFaint);
            Draw.text(canvas, pText, earlyStatLabel(i, monitorDown),
                    cellX, esStatLabelY);
            pText.setTextSize(mStatValue);
            pText.setColor(theme.text);
            earlyStatValue(sb1, eng, i, monitorDown);
            Draw.text(canvas, pText, sb1, cellX, esStatValueY);
            pText.setTextSize(fTiny);
            cellX += esStatW[i] + esStatGap;
        }
        // leave the shared border paint clean for the next frame's cards
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
    }

    /** Label of the early-card Stats cell i (web .stat-label, uppercase). */
    private CharSequence earlyStatLabel(int i, boolean monitorDown) {
        if (!monitorDown) {
            return i == 0 ? statState : statModel;
        }
        return i == 0 ? statModelId
                : i == 1 ? statState
                : i == 2 ? statContext : statSlots;
    }

    /** Value of the early-card Stats cell i (web Strata.tsx:203-236, 1:1). */
    private void earlyStatValue(StringBuilder sb, Snapshot.Engine eng,
                                int i, boolean monitorDown) {
        sb.setLength(0);
        if (!monitorDown) {
            if (i == 0) {
                sb.append(eng.state != null ? eng.state
                        : (eng.known ? strStateStopped : strStateUnknown));
            } else {
                sb.append(eng.modelId != null ? eng.modelId : Draw.DASH);
            }
            return;
        }
        if (i == 0) {
            sb.append(eng.modelId != null ? eng.modelId : Draw.DASH);
        } else if (i == 1) {
            sb.append(eng.state != null ? eng.state : Draw.DASH);
        } else if (i == 2) {
            Draw.fmtContext(sb, eng.context);
        } else {
            sb.append(eng.parallel);
        }
    }

    /**
     * Word wrap for the static EmptyState hints — runs at layout time only
     * (size change), the result is cached; onDraw draws the lines as-is.
     * A single word wider than the line is hard-split. Shared with the
     * slot/live/recent hint pills (the facade calls it for those too):
     * the plan files it here, next to the empty-state hints it wraps.
     */
    public static String[] wrapLines(String text, float maxW, Paint p) {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>(4);
        StringBuilder line = new StringBuilder(64);
        StringBuilder cand = new StringBuilder(96);
        int i = 0;
        int n = text.length();
        while (i < n) {
            while (i < n && text.charAt(i) == ' ') {
                i++;
            }
            if (i >= n) {
                break;
            }
            int wordStart = i;
            while (i < n && text.charAt(i) != ' ') {
                i++;
            }
            cand.setLength(0);
            if (line.length() > 0) {
                cand.append(line).append(' ');
            }
            cand.append(text, wordStart, i);
            if (line.length() == 0
                    || p.measureText(cand, 0, cand.length()) <= maxW) {
                line.setLength(0);
                line.append(cand);
            } else {
                out.add(line.toString());
                line.setLength(0);
                line.append(text, wordStart, i);
            }
            while (line.length() > 1
                    && p.measureText(line, 0, line.length()) > maxW) {
                int fit = p.breakText(line, 0, line.length(), true, maxW, null);
                if (fit < 1) {
                    fit = 1;
                }
                out.add(line.substring(0, fit));
                line.delete(0, fit);
            }
        }
        if (line.length() > 0) {
            out.add(line.toString());
        }
        return out.toArray(new String[out.size()]);
    }
}