package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.android.common.Draw;
import org.rigweb.kiosk.ui.Geometry;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The «Живые запросы» card (S8, web Strata.tsx:705-785) — refactor plan
 * §4.2, wave B step s6, moved verbatim from StrataMonitorView
 * (drawLiveRequests + the lv* geometry). Seven columns (id / state /
 * маршрут / prompt / out / t/s / 1-й токен), up to LIVE_ROWS rows and the
 * «показано» footer. Replaces the legacy REQUESTS card; hidden for a
 * slot-less engine (web {!soloEngine}). Every string is cached on the
 * shape path (computeContent); the row cells build into the shared
 * StringBuilders only — zero allocations.
 *
 * The request-state helpers (liveActive / effState / capState /
 * appendCapState) ride here: they describe the request rows, and the
 * facade + the progress panel read them back (public static). The
 * counter strings (strLiveBadge / strLiveShown) stay in the facade (they
 * are shape-path ctx.getString reads); the panel receives them per draw.
 */
public final class LiveReqPanel {

    /** Web LIVE_REQ_ROWS (Strata.tsx:705): eight rows + the «показано»
     *  footer row. */
    public static final int LIVE_ROWS = 8;

    /** Live table column fractions (web Strata.tsx:712-720): the id column
     *  takes the head share, the numeric columns (web th.num) are
     *  right-aligned. */
    private static final float[] LV_COL_FRAC =
            {0.22f, 0.11f, 0.15f, 0.16f, 0.11f, 0.11f, 0.14f};

    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pText;
    private final StringBuilder sb1;
    private final StringBuilder sb2;
    private final Chrome chrome;
    private final Geometry geo;

    // strata-specific layout inputs (facade refreshes them per layout)
    private float mHintLineH;

    // card geometry (panel-owned state)
    private float lvX;
    private float lvY;
    private float lvW;
    private float lvH;
    private float lvLabelY;
    private float lvHeadY;
    private float lvRowsTop;
    private float lvRowH;
    private float lvIdBudget;
    private final float[] lvColX = new float[7];
    private final float[] lvColW = new float[7];
    private float lvHintTop;
    private String[] lvHintLines = new String[0];

    // head/column labels (resource reads; the facade refreshes them on
    // a language switch — E-2, never in the draw path)
    private String strLiveTitle;
    private String strLiveEmpty;
    private String strLiveHint;
    private String strRouteSolo;
    private String strRouteGroupPrefix;
    private String strUnitS;
    private final String[] lvCols = new String[7];

    public LiveReqPanel(Paint pCard, Paint pBorder, Paint pText,
                        StringBuilder sb1, StringBuilder sb2, Chrome chrome,
                        Geometry geo, String strLiveTitle, String strLiveEmpty,
                        String strLiveHint, String strRouteSolo,
                        String strRouteGroupPrefix, String strUnitS,
                        String lvCol0, String lvCol1, String lvCol2,
                        String lvCol3, String lvCol4, String lvCol5,
                        String lvCol6) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.sb1 = sb1;
        this.sb2 = sb2;
        this.chrome = chrome;
        this.geo = geo;
        setStrings(strLiveTitle, strLiveEmpty, strLiveHint, strRouteSolo,
                strRouteGroupPrefix, strUnitS,
                lvCol0, lvCol1, lvCol2, lvCol3, lvCol4, lvCol5, lvCol6);
    }

    /** Language-switch refresh (E-2): the facade re-reads the resources
     *  and pushes them in; the draw path only reads the fields. The
     *  column array is mutated in place (the reference stays final). */
    public void setStrings(String strLiveTitle, String strLiveEmpty,
                           String strLiveHint, String strRouteSolo,
                           String strRouteGroupPrefix, String strUnitS,
                           String lvCol0, String lvCol1, String lvCol2,
                           String lvCol3, String lvCol4, String lvCol5,
                           String lvCol6) {
        this.strLiveTitle = strLiveTitle;
        this.strLiveEmpty = strLiveEmpty;
        this.strLiveHint = strLiveHint;
        this.strRouteSolo = strRouteSolo;
        this.strRouteGroupPrefix = strRouteGroupPrefix;
        this.strUnitS = strUnitS;
        lvCols[0] = lvCol0;
        lvCols[1] = lvCol1;
        lvCols[2] = lvCol2;
        lvCols[3] = lvCol3;
        lvCols[4] = lvCol4;
        lvCols[5] = lvCol5;
        lvCols[6] = lvCol6;
    }

    /** Layout-time refresh of the hint line height (slHintLineH). */
    public void setMetrics(float hintLineH) {
        mHintLineH = hintLineH;
    }

    /** Wrap the static hint for this width (layout time only). */
    public void refreshHintLines(float maxW, Paint p) {
        lvHintLines = EarlyPanel.wrapLines(strLiveHint, maxW, p);
    }

    /** Web liveActive (derive.ts): an in-flight live block. */
    public static boolean liveActive(Snapshot.Live lv) {
        return lv != null && lv.state != null
                && !"idle".equals(lv.state) && !"unloaded".equals(lv.state);
    }

    /** effRequestState rule (derive.ts): queued keeps its own state; the
     *  slot-less live block is lent only to the tracked (newest admitted)
     *  row while it runs. */
    public static String effState(Snapshot s, int i, int trackedIdx) {
        Snapshot.RequestRow r = s.requests[i];
        String eff = r.state;
        if ("queued".equals(eff)) {
            return eff;
        }
        if (i == trackedIdx && r.slot < 0 && liveActive(s.live)) {
            return s.live.state;
        }
        return eff;
    }

    /** The engine's own state words, capitalised the way the web cap() does
     *  (static constants: no per-frame allocation). */
    public static String capState(String st) {
        if ("queued".equals(st)) return "Queued";
        if ("reading".equals(st)) return "Reading";
        if ("thinking".equals(st)) return "Thinking";
        if ("generating".equals(st)) return "Generating";
        if ("decoding".equals(st)) return "Decoding";
        if ("admitted".equals(st)) return "Admitted";
        if ("idle".equals(st)) return "Idle";
        return st != null ? st : "";
    }

    /** capState into a StringBuilder: the known engine words take the static
     *  capitals; an unknown word capitalises its first char in place (the web
     *  cap(): charAt(0).toUpperCase() + slice(1)) — no per-frame allocation.
     *  A null/empty state appends nothing (the caller prints DASH). */
    public static void appendCapState(StringBuilder sb, String st) {
        if (st == null || st.length() == 0) {
            return;
        }
        String cap = capState(st);
        if (cap != st) {
            sb.append(cap);
            return;
        }
        sb.append(Character.toUpperCase(st.charAt(0)));
        sb.append(st, 1, st.length());
    }

    /**
     * Card geometry at the stacking cursor y (moved verbatim from the
     * facade computeContent); returns the card height (0 for a slot-less
     * engine — the card hides, web {!soloEngine}).
     */
    public float layout(Snapshot s, float y, float cardW, float innerW,
                        int nReq) {
        lvX = geo.pad;
        lvW = cardW;
        if (DevicesPanel.soloEngine(s)) {
            lvH = 0f;
            return lvH;
        }
        float innerPad = geo.innerPad;
        float u = geo.u;
        float fLabel = geo.fLabel;
        float fTiny = geo.fTiny;
        float fValue = geo.fValue;
        float lcx = lvX + innerPad;
        for (int i = 0; i < 7; i++) {
            lvColW[i] = innerW * LV_COL_FRAC[i];
            lvColX[i] = lcx;
            lcx += lvColW[i];
        }
        lvRowH = Math.max(16f, 20f * u);
        lvY = y;
        lvLabelY = lvY + innerPad + fLabel * 0.85f;
        lvHeadY = lvLabelY + Math.max(5f, 8f * u) + fTiny * 0.9f;
        lvRowsTop = lvHeadY + fLabel + Math.max(3f, 5f * u);
        lvIdBudget = Math.max(4f, (int) ((lvColW[0] - 4f * u)
                / (fTiny * 0.62f)));
        int lvShown = Math.min(nReq, LIVE_ROWS);
        int lvDrawn = lvShown + (nReq > LIVE_ROWS ? 1 : 0);
        float lvTableBottom = nReq == 0
                ? lvRowsTop + fValue
                : lvRowsTop + lvDrawn * lvRowH;
        float lvHintH = lvHintLines.length * mHintLineH
                + 2 * Math.max(3f, 4f * u);
        lvHintTop = lvTableBottom + Math.max(4f, 6f * u);
        lvH = (lvHintTop + lvHintH + innerPad) - lvY;
        return lvH;
    }

    /** Viewport culling gate (wave E E-1 R1): true while the visible
     *  content band [top, bottom) intersects this card's cached rect;
     *  the facade skips a card that sits fully outside the viewport. */
    public boolean visible(float top, float bottom) {
        return lvY < bottom && lvY + lvH > top;
    }

    /**
     * Draws the card (moved verbatim). The think-hold state
     * (actThinking / actThinkingIdx / thinkHoldUntilMs / actTrackedIdx)
     * rides the draw signature: it is facade state on the snapshot path,
     * and onDraw must not read fields of the view.
     */
    public void draw(Canvas canvas, Snapshot s, Theme theme, long upMs,
                     String strLiveBadge, String strLiveShown,
                     int actTrackedIdx, int actThinking, int actThinkingIdx,
                     long thinkHoldUntilMs) {
        float innerPad = geo.innerPad;
        float borderW = geo.borderW;
        float u = geo.u;
        if (lvH <= 0f) {
            return;
        }
        pBorder.setColor(theme.border); // slot cells re-color it per frame
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, lvX, lvY, lvW, lvH, geo.cardR,
                borderW);
        float ix = lvX + innerPad;
        float rightX = lvX + lvW - innerPad;

        // title + counter badge (web Card badge: ok while anything runs)
        pText.setColor(theme.textDim);
        pText.setTextSize(geo.fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, strLiveTitle, ix, lvLabelY);
        chrome.drawBadge(canvas, strLiveBadge,
                s.requests.length > 0 ? theme.ok : theme.textDim,
                rightX, lvLabelY);

        // header row: faint tiny caps, the numeric columns right-aligned
        pText.setColor(theme.textFaint);
        pText.setTextSize(geo.fTiny);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, lvCols[0], lvColX[0], lvHeadY);
        Draw.text(canvas, pText, lvCols[1], lvColX[1], lvHeadY);
        Draw.text(canvas, pText, lvCols[2], lvColX[2], lvHeadY);
        Draw.textRight(canvas, pText, lvCols[3], lvColX[3] + lvColW[3], lvHeadY);
        Draw.textRight(canvas, pText, lvCols[4], lvColX[4] + lvColW[4], lvHeadY);
        Draw.textRight(canvas, pText, lvCols[5], lvColX[5] + lvColW[5], lvHeadY);
        Draw.textRight(canvas, pText, lvCols[6], lvColX[6] + lvColW[6], lvHeadY);

        int n = s.requests.length;
        if (n == 0) {
            // the web muted empty row (a colSpan cell)
            pText.setColor(theme.textFaint);
            pText.setTextSize(geo.fValue);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, strLiveEmpty, ix, lvRowsTop + geo.fValue);
            chrome.drawHintPill(canvas, ix, rightX, lvHintLines, lvHintTop);
            return;
        }

        boolean opActive = liveActive(s.live);
        boolean thinkShown = actThinking > 0 || upMs < thinkHoldUntilMs;
        int rows = Math.min(n, LIVE_ROWS);
        pText.setTextSize(geo.fTiny);
        pText.setTypeface(ScreenFonts.regular());
        for (int i = 0; i < rows; i++) {
            Snapshot.RequestRow r = s.requests[i];
            float base = lvRowsTop + i * lvRowH + lvRowH * 0.72f;
            // the slot path reports its own counters; the slot-less path
            // reports them in the live block — tracked request only, never
            // other slot-less rows nor a queued one (web Strata.tsx:735)
            Snapshot.Live lv = i == actTrackedIdx && r.slot < 0
                    && !"queued".equals(r.state) && opActive ? s.live : null;
            // one effective state drives both the text and its tone; the
            // thinking request overrides its own row only
            String eff = actThinkingIdx >= 0 && i == actThinkingIdx
                    && thinkShown ? "thinking" : effState(s, i, actTrackedIdx);

            // id (truncated to the column)
            pText.setColor(theme.text);
            String id = r.id != null ? r.id : Draw.DASH;
            if (id.length() > lvIdBudget) {
                sb1.setLength(0);
                sb1.append(id, 0, (int) lvIdBudget).append('\u2026');
                Draw.text(canvas, pText, sb1, lvColX[0], base);
            } else {
                Draw.text(canvas, pText, id, lvColX[0], base);
            }

            // state: generating/decoding green, reading/thinking amber, the
            // rest dim (web taskTone → tone-ok / tone-warn)
            sb2.setLength(0);
            if (eff == null) {
                sb2.append(Draw.DASH);
            } else {
                appendCapState(sb2, eff);
            }
            pText.setColor("generating".equals(eff) || "decoding".equals(eff)
                    ? theme.ok
                    : "reading".equals(eff) || "thinking".equals(eff)
                            ? theme.warn : theme.textDim);
            Draw.text(canvas, pText, sb2, lvColX[1], base);

            // маршрут: «R<replica>/S<slot>» / «S<slot>» / «solo», the group
            // tail « · G<group>» when the row carries one
            sb1.setLength(0);
            if (r.replicaKnown || r.slot >= 0) {
                if (r.replicaKnown) {
                    sb1.append('R').append(r.replica).append('/');
                }
                sb1.append('S');
                if (r.slot >= 0) {
                    sb1.append(r.slot);
                } else {
                    sb1.append("--");
                }
            } else {
                sb1.append(strRouteSolo);
            }
            if (r.groupKnown) {
                sb1.append(strRouteGroupPrefix).append(r.group);
            }
            pText.setColor(theme.text);
            Draw.text(canvas, pText, sb1, lvColX[2], base);

            // prompt: reading shows «read/total» (web fmtNum, no separators),
            // everything else the total with digit separators (fmtCount); the
            // slot-less path falls back to the live block counters
            long read = r.promptReadKnown ? r.promptRead
                    : lv != null && lv.promptReadKnown ? lv.promptRead : -1;
            long total = r.promptTokensKnown ? r.promptTokens
                    : lv != null && lv.promptTotal > 0 ? lv.promptTotal : -1;
            sb1.setLength(0);
            if ("reading".equals(eff) && read >= 0) {
                Draw.fmtFixed(sb1, read, 0);
                sb1.append('/');
                if (total >= 0) {
                    Draw.fmtFixed(sb1, total, 0);
                } else {
                    sb1.append(Draw.DASH);
                }
            } else {
                Draw.fmtCount(sb1, total >= 0 ? total : Double.NaN);
            }
            Draw.textRight(canvas, pText, sb1, lvColX[3] + lvColW[3], base);

            // out: the row counter, else the live block's (web r.generated
            // ?? lv?.generated)
            long out = r.generatedKnown ? r.generated
                    : lv != null ? lv.generated : -1;
            sb1.setLength(0);
            Draw.fmtCount(sb1, out >= 0 ? out : Double.NaN);
            Draw.textRight(canvas, pText, sb1, lvColX[4] + lvColW[4], base);

            // t/s: the slot's own rate matched by (request_id, slot), else
            // the live block's rate for the slot-less path
            double rate = Double.NaN;
            if (r.slot >= 0) {
                for (int k = 0; k < s.slots.length; k++) {
                    Snapshot.Slot sl = s.slots[k];
                    if (sl.slot == r.slot && r.id != null
                            && r.id.equals(sl.requestId)) {
                        rate = sl.tokS;
                        break;
                    }
                }
            } else if (lv != null) {
                rate = lv.tokS;
            }
            sb1.setLength(0);
            Draw.fmtFixed(sb1, rate, 1);
            Draw.textRight(canvas, pText, sb1, lvColX[5] + lvColW[5], base);

            // 1-й токен
            sb1.setLength(0);
            if (!Double.isNaN(r.firstEngineTokenS)) {
                Draw.fmtFixed(sb1, r.firstEngineTokenS, 2);
                sb1.append(' ').append(strUnitS);
            } else {
                sb1.append(Draw.DASH);
            }
            Draw.textRight(canvas, pText, sb1, lvColX[6] + lvColW[6], base);

            // row separator: border-soft under every row but the last drawn
            // one (web .table tbody tr:last-child td { border-bottom: none })
            if (i < rows - 1 || strLiveShown != null) {
                pBorder.setColor(theme.borderSoft);
                canvas.drawLine(ix, lvRowsTop + (i + 1) * lvRowH,
                        rightX, lvRowsTop + (i + 1) * lvRowH, pBorder);
            }
        }

        // the «показано» footer row (web: a muted colSpan row)
        if (strLiveShown != null) {
            pText.setColor(theme.textFaint);
            pText.setTextSize(geo.fTiny);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, strLiveShown, ix,
                    lvRowsTop + rows * lvRowH + lvRowH * 0.72f);
        }
        pBorder.setColor(theme.border);
        chrome.drawHintPill(canvas, ix, rightX, lvHintLines, lvHintTop);
    }
}