package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.ui.Draw;
import org.rigweb.kiosk.ui.Geometry;
import org.rigweb.kiosk.ui.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The «Прогресс текущей задачи» card (web Strata.tsx:483-589) — refactor
 * plan §4.2, wave B step s7, moved verbatim from StrataMonitorView
 * (drawProgressCard + drawTaskChips + drawStateChip + drawTaskRows +
 * drawTaskRow + the pg and chip geometry). Badge «N в работе» / «простой»
 * (the connectivity chips win the title row when the link is broken — the
 * kiosk has no topbar state), the TaskChips lamp row and the live-request
 * rows with the «R<replica>/S<slot>» route detail.
 *
 * The activity counters (actIdle/actReading/actThinking/actGenerating/
 * actTrackedIdx/actThinkingIdx/thinkHoldSlot/thinkHoldUntilMs/
 * errors120/connectionErrors) are facade snapshot-path state; they ride
 * the draw signature so onDraw never reads view fields. The chip and row
 * geometry is panel-owned and recomputed in setMetrics from the shared
 * Geometry (the chipH measurement needs the live Paint, so the panel does
 * it with its own pText reference).
 */
public final class ProgressPanel {

    /** Web Strata.tsx:46 stale rule: a snapshot older than this is stale. */
    private static final long STALE_AFTER_SEC = 10L;

    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pText;
    private final Paint pFill;
    private final Paint pTrack;
    private final Paint pStroke;
    private final Paint pDot;
    private final StringBuilder sb1;
    private final StringBuilder sb2;
    private final Chrome chrome;
    private final Geometry geo;

    // chip lamp family metrics (dashboard chip family, setMetrics)
    private float chipF;
    private float chipsH;
    private float chipDotR;
    private float mChipGap;
    private float chipPadX;

    // card geometry (panel-owned state)
    private float pgX;
    private float pgY;
    private float pgW;
    private float pgH;
    private float pgLabelY;
    private float pgChipsCY;
    private float pgRowsTop;
    private float pgRowH;
    private float pgRowW;
    private float pgRowGap;
    private int pgPerLine = 2;

    // labels (resource reads; the facade refreshes them on a language
    // switch — E-2, never in the draw path)
    private String strCardProgress;
    private String badgeInWork;
    private String idleSimple;
    private String chipIdle;
    private String chipQueued;
    private String chipReading;
    private String chipThinking;
    private String chipGenerating;
    private String chipError;
    private String strBannerNoConn;
    private String strBannerStale;
    private String unitTokens;
    private String lblPrompt;
    private String strUnitS;

    public ProgressPanel(Paint pCard, Paint pBorder, Paint pText,
                         Paint pFill, Paint pTrack, Paint pStroke, Paint pDot,
                         StringBuilder sb1, StringBuilder sb2, Chrome chrome,
                         Geometry geo, String strCardProgress,
                         String badgeInWork, String idleSimple,
                         String chipIdle, String chipQueued,
                         String chipReading, String chipThinking,
                         String chipGenerating, String chipError,
                         String strBannerNoConn, String strBannerStale,
                         String unitTokens, String lblPrompt,
                         String strUnitS) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.pFill = pFill;
        this.pTrack = pTrack;
        this.pStroke = pStroke;
        this.pDot = pDot;
        this.sb1 = sb1;
        this.sb2 = sb2;
        this.chrome = chrome;
        this.geo = geo;
        setStrings(strCardProgress, badgeInWork, idleSimple, chipIdle,
                chipQueued, chipReading, chipThinking, chipGenerating,
                chipError, strBannerNoConn, strBannerStale, unitTokens,
                lblPrompt, strUnitS);
    }

    /** Language-switch refresh (E-2): the facade re-reads the resources
     *  and pushes them in; the draw path only reads the fields. */
    public void setStrings(String strCardProgress, String badgeInWork,
                           String idleSimple, String chipIdle,
                           String chipQueued, String chipReading,
                           String chipThinking, String chipGenerating,
                           String chipError, String strBannerNoConn,
                           String strBannerStale, String unitTokens,
                           String lblPrompt, String strUnitS) {
        this.strCardProgress = strCardProgress;
        this.badgeInWork = badgeInWork;
        this.idleSimple = idleSimple;
        this.chipIdle = chipIdle;
        this.chipQueued = chipQueued;
        this.chipReading = chipReading;
        this.chipThinking = chipThinking;
        this.chipGenerating = chipGenerating;
        this.chipError = chipError;
        this.strBannerNoConn = strBannerNoConn;
        this.strBannerStale = strBannerStale;
        this.unitTokens = unitTokens;
        this.lblPrompt = lblPrompt;
        this.strUnitS = strUnitS;
    }

    /**
     * Layout-time refresh of the chip lamp family and the task-row grid
     * (moved verbatim from the facade computeLayout; the chipH
     * measurement needs the live Paint metrics, API 19 Noto Sans descends
     * deeper than fixed ratios).
     */
    public void setMetrics(float chipGap) {
        float u = geo.u;
        chipF = Math.max(15f, 14.5f * u);
        pText.setTextSize(chipF);
        pText.setTypeface(ScreenFonts.regular());
        chipsH = Math.max(17f, Math.max(21f * u,
                Draw.chipH(pText, Math.max(3f * u, 3f), geo.borderW)));
        chipDotR = Math.max(2.5f, 3.2f * u);
        mChipGap = chipGap;
        chipPadX = Math.max(8f, 10f * u);
        pgRowH = geo.fLabel + Math.max(3f, 5f * u) + geo.barH
                + Math.max(5f, 8f * u);
        float listW = geo.viewW - 2 * geo.pad - 2 * geo.innerPad;
        float listGap = 18f * u;
        float natural = Math.max(330f * u, listW / 4f - 13.5f * u);
        pgPerLine = Math.max(1, Math.min(4,
                (int) ((listW + listGap) / (natural + listGap))));
        pgRowGap = Math.max(6f, 9f * u);
        pgRowW = (listW - (pgPerLine - 1) * pgRowGap) / pgPerLine;
    }

    /**
     * Card geometry at the stacking cursor y (moved verbatim from the
     * facade computeContent); returns the card height.
     */
    public float layout(float y, float cardW, int nReq) {
        float innerPad = geo.innerPad;
        float u = geo.u;
        float fLabel = geo.fLabel;
        pgX = geo.pad;
        pgW = cardW;
        pgY = y;
        pgLabelY = pgY + innerPad + fLabel * 0.85f;
        pgChipsCY = pgLabelY + Math.max(6f, 9f * u) + chipsH / 2f;
        pgRowsTop = pgChipsCY + chipsH / 2f + Math.max(6f, 10f * u);
        int nRows = nReq == 0 ? 1 : (nReq + pgPerLine - 1) / pgPerLine;
        pgH = (pgRowsTop
                + nRows * (pgRowH + pgRowGap) - pgRowGap + innerPad) - pgY;
        return pgH;
    }

    /** elapsedSince (web Strata.tsx:46): the engine's own stamp against the
     *  snapshot clock; anything out of range is null. */
    private static double elapsedSince(double stamp, double now) {
        double v = now - stamp;
        return v >= 0 && v < 86400 ? v : -1;
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    /** Viewport culling gate (wave E E-1 R1): true while the visible
     *  content band [top, bottom) intersects this card's cached rect;
     *  the facade skips a card that sits fully outside the viewport. */
    public boolean visible(float top, float bottom) {
        return pgY < bottom && pgY + pgH > top;
    }

    /**
     * Draws the card (moved verbatim). The connectivity chips win the
     * title row when the link is broken (the kiosk has no topbar state).
     */
    public void draw(Canvas canvas, Snapshot s, Theme theme, long nowMs,
                     long upMs, int connectionErrors, boolean actIdle,
                     int actReading, int actGenerating, int actThinking,
                     int actThinkingIdx, int actTrackedIdx,
                     int thinkHoldSlot, long thinkHoldUntilMs,
                     int errors120) {
        float innerPad = geo.innerPad;
        float borderW = geo.borderW;
        float u = geo.u;
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, pgX, pgY, pgW, pgH, geo.cardR,
                borderW);
        float ix = pgX + innerPad;
        float rightX = pgX + pgW - innerPad;

        pText.setColor(theme.textDim);
        pText.setTextSize(geo.fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, strCardProgress, ix, pgLabelY);

        long age = (long) (nowMs / 1000L - s.ts);
        if (age < 0) {
            age = 0;
        }
        if (connectionErrors >= 2) {
            chrome.drawChip(canvas, strBannerNoConn, theme.err, rightX,
                    pgLabelY);
        } else if (age > STALE_AFTER_SEC) {
            chrome.drawChip(canvas, strBannerStale, theme.warn, rightX,
                    pgLabelY);
        } else {
            int n = s.requests.length;
            if (n > 0) {
                sb1.setLength(0);
                sb1.append(n).append(' ').append(badgeInWork);
                chrome.drawBadge(canvas, sb1, theme.ok, rightX, pgLabelY);
            } else {
                chrome.drawBadge(canvas, idleSimple, theme.textDim, rightX,
                        pgLabelY);
            }
        }

        drawTaskChips(canvas, s, theme, upMs, actIdle, actReading,
                actGenerating, actThinking, actTrackedIdx, actThinkingIdx,
                thinkHoldSlot, thinkHoldUntilMs, errors120);
        drawTaskRows(canvas, s, theme, actTrackedIdx, actThinking,
                actThinkingIdx);
    }

    /** TaskChips lamp row (web TaskChips.tsx): the engine's own words. */
    private void drawTaskChips(Canvas canvas, Snapshot s, Theme theme,
                               long upMs, boolean actIdle, int actReading,
                               int actGenerating, int actThinking,
                               int actTrackedIdx, int actThinkingIdx,
                               int thinkHoldSlot, long thinkHoldUntilMs,
                               int errors120) {
        boolean thinkShown = actThinking > 0 || upMs < thinkHoldUntilMs;
        float x = pgX + geo.innerPad;
        float rightX = pgX + pgW - geo.innerPad;

        x = drawStateChip(canvas, x, rightX, chipIdle, actIdle, theme.ok, theme);
        sb1.setLength(0);
        sb1.append(chipQueued);
        if (s.queue.queued > 0) {
            sb1.append(" ×").append(s.queue.queued);
        }
        x = drawStateChip(canvas, x, rightX, sb1, s.queue.queued > 0,
                theme.warn, theme);
        sb1.setLength(0);
        sb1.append(chipReading);
        if (actReading > 1) {
            sb1.append(" ×").append(actReading);
        }
        x = drawStateChip(canvas, x, rightX, sb1, actReading > 0,
                theme.accent, theme);
        sb1.setLength(0);
        sb1.append(chipThinking);
        if (thinkShown && thinkHoldSlot >= 0) {
            sb1.append(" · S").append(thinkHoldSlot);
        }
        x = drawStateChip(canvas, x, rightX, sb1, thinkShown, theme.cyan,
                theme);
        sb1.setLength(0);
        sb1.append(chipGenerating);
        if (actGenerating > 1) {
            sb1.append(" ×").append(actGenerating);
        }
        x = drawStateChip(canvas, x, rightX, sb1, actGenerating > 0,
                theme.ok, theme);
        x = drawStateChip(canvas, x, rightX, chipError, errors120 > 0,
                theme.err, theme);
        // no in-flight lamp here: the web Strata tab does not pass the live
        // count to TaskChips (only the dashboard does), so parity is six lamps
    }

    /** One lamp (styles.css .state-chip): dot + text, tinted when on, dim
     *  when off. Returns the x after the chip; chips past rightX drop.
     *  The width carries +2u over the bare padding (user decision
     *  2026-12-20): the text must keep clear of the frame — at the bare
     *  padding a descender rides onto it. */
    private float drawStateChip(Canvas canvas, float x, float rightX,
                                CharSequence text, boolean on, int color,
                                Theme theme) {
        pText.setTextSize(chipF);
        pText.setTypeface(ScreenFonts.regular());
        float tw = pText.measureText(text, 0, text.length());
        float w = 2 * chipPadX + 2 * chipDotR + mChipGap + tw + 2 * geo.u;
        if (x + w > rightX) {
            return x;
        }
        float cy = pgChipsCY;
        float top = cy - chipsH / 2f;
        float bottom = cy + chipsH / 2f;
        // user 2026-12-20: less pill-like rounding, one rhythm family-wide
        float r = Draw.chipRadius(chipsH, geo.u);
        if (on) {
            pFill.setColor(withAlpha(color, 0x14));
            Draw.roundRect(canvas, pFill, x, top, x + w, bottom, r, r);
            pBorder.setColor(withAlpha(color, 0x80));
            pText.setColor(color);
            pDot.setColor(color);
        } else {
            pBorder.setColor(theme.border);
            pText.setColor(theme.textDim);
            pDot.setColor(withAlpha(theme.textDim, 0x60));
        }
        // stroke inset by half its width, like every other pill on both
        // pages: the chipH box (which adds borderW per side) clears it
        pBorder.setStrokeWidth(geo.borderW);
        float hw = geo.borderW / 2f;
        Draw.roundRect(canvas, pBorder, x + hw, top + hw, x + w - hw,
                bottom - hw, r, r);
        // the extra width splits +1u per side: the dot (and the text after
        // it) shift one pixel-unit right of the bare padding
        float dotX = x + chipPadX + geo.u + chipDotR;
        canvas.drawCircle(dotX, cy, chipDotR, pDot);
        Draw.text(canvas, pText, text, dotX + chipDotR + mChipGap,
                Draw.baselineOptical(pText, cy));
        return x + w + mChipGap;
    }

    /** The live-request rows: two per line, the idle state as one stub row. */
    private void drawTaskRows(Canvas canvas, Snapshot s, Theme theme,
                              int actTrackedIdx, int actThinking,
                              int actThinkingIdx) {
        if (s.requests.length == 0) {
            drawTaskRow(canvas, s, theme, -1, pgX + geo.innerPad, pgRowsTop,
                    true, actTrackedIdx, actThinking, actThinkingIdx);
            return;
        }
        for (int r = 0; r < s.requests.length; r++) {
            float rowX = pgX + geo.innerPad
                    + (r % pgPerLine) * (pgRowW + pgRowGap);
            float rowY = pgRowsTop
                    + (r / pgPerLine) * (pgRowH + pgRowGap);
            drawTaskRow(canvas, s, theme, r, rowX, rowY,
                    r == s.requests.length - 1, actTrackedIdx, actThinking,
                    actThinkingIdx);
        }
    }

    /** One progress row (web Strata.tsx:518-586): state badge + the mono
     *  line + the progress track + the «S<slot>» tail. */
    private void drawTaskRow(Canvas canvas, Snapshot s, Theme theme, int idx,
                             float rowX, float rowY, boolean lastRow,
                             int actTrackedIdx, int actThinking,
                             int actThinkingIdx) {
        float u = geo.u;
        Snapshot.Live live = s.live;
        String state;
        long total = 0;
        long read = 0;
        long gen = 0;
        long maxTok = 0;
        boolean haveRead = false;
        boolean haveGen = false;
        double rate = Double.NaN;
        int slot = -1;
        if (idx < 0) {
            state = "idle";
        } else {
            Snapshot.RequestRow r = s.requests[idx];
            slot = r.slot;
            boolean lvUse = idx == actTrackedIdx && r.slot < 0
                    && !"queued".equals(r.state)
                    && LiveReqPanel.liveActive(live);
            boolean isThinking = actThinking > 0 && idx == actThinkingIdx;
            state = isThinking ? "thinking"
                    : LiveReqPanel.effState(s, idx, actTrackedIdx);
            total = r.promptTokens;
            read = r.promptRead;
            gen = r.generated;
            haveRead = r.promptRead > 0
                    || (lvUse && live != null && live.promptReadKnown);
            if (lvUse && live != null) {
                if (total <= 0) {
                    total = live.promptTotal > 0 ? live.promptTotal
                            : live.promptTokens;
                }
                if (read <= 0) {
                    read = live.promptRead;
                }
                if (gen <= 0) {
                    gen = live.generated;
                }
                maxTok = live.maxTokens;
                rate = live.tokS;
            }
            haveGen = gen > 0;
            if (slot >= 0) {
                // the slot's own tok/s is the rate for a slotted request
                // (web: slots.find(...)?.tok_s ?? null), independent of any
                // previous value
                Snapshot.Slot[] sl = s.slots;
                for (int i = 0; i < sl.length; i++) {
                    if (sl[i].slot == slot && sl[i].requestId != null
                            && sl[i].requestId.equals(r.id)) {
                        rate = sl[i].tokS;
                        break;
                    }
                }
            }
        }

        int readPct = -1;
        int genPct = -1;
        if (total > 0 && haveRead) {
            readPct = (int) Math.min(100, Math.round(read * 100.0 / total));
        }
        if (maxTok > 0) {
            genPct = (int) Math.min(100, Math.round(gen * 100.0 / maxTok));
        }
        double waitedS = -1;
        if ("queued".equals(state) && s.requests.length > idx) {
            waitedS = elapsedSince(s.requests[idx].queuedAt, s.ts);
        } else if (("reading".equals(state) || "admitted".equals(state))
                && s.requests.length > idx) {
            waitedS = elapsedSince(s.requests[idx].admittedAt, s.ts);
        }

        float numsY = rowY + geo.fLabel * 0.95f;
        float barY = numsY + Math.max(3f, 5f * u);
        // state badge (left): tone per taskTone, word capitalised
        int tone = "generating".equals(state) || "decoding".equals(state)
                ? theme.ok
                : ("reading".equals(state) || "thinking".equals(state)
                        ? theme.blue : theme.textDim);
        String label = idx < 0 ? chipIdle : LiveReqPanel.capState(state);
        float badgeW = chrome.drawBadgeLeft(canvas, label, tone, rowX,
                (numsY + barY + geo.barH) / 2f);

        float bodyX = rowX + badgeW + 8f * u;
        float tailW = 34f * u;
        float bodyW = pgRowW - badgeW - 8f * u - tailW;
        // the mono line (web .task-nums)
        sb1.setLength(0);
        boolean haveNums = false;
        if ("reading".equals(state) && total > 0 && haveRead && readPct >= 0) {
            Draw.fmtCount(sb1, read);
            sb1.append(" / ");
            Draw.fmtCount(sb1, total);
            sb1.append(' ').append(unitTokens).append(" · ").append(readPct)
                    .append(" %");
            haveNums = true;
        } else if (haveGen && gen > 0) {
            Draw.fmtCount(sb1, gen);
            sb1.append(' ').append(unitTokens);
            if (maxTok > 0) {
                sb1.append(" / ");
                Draw.fmtCount(sb1, maxTok);
            }
            if (!Double.isNaN(rate)) {
                sb1.append(" · ");
                Draw.fmtFixed(sb1, rate, 1);
                sb1.append(" t/s");
            }
            haveNums = true;
        } else if (total > 0 || waitedS >= 0) {
            if (total > 0) {
                Draw.fmtCount(sb1, total);
                sb1.append(' ').append(lblPrompt);
                if (waitedS >= 0) {
                    sb1.append(" · ");
                }
            }
            if (waitedS >= 0) {
                Draw.fmtFixed(sb1, waitedS, 1);
                sb1.append(' ').append(strUnitS);
            }
            haveNums = true;
        }
        if (haveNums) {
            pText.setColor(theme.textDim); // web .task-nums: --text-dim
            pText.setTextSize(geo.fLabel);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, sb1, bodyX, numsY);
        }
        // the track is always there (web: the row must not grow mid-flight);
        // the web fill is the .progress accent→violet gradient — solid accent
        // here (the kiosk bar convention; no per-frame shader allocation)
        pTrack.setColor(theme.trackBg);
        pFill.setColor(theme.accent);
        int bar = -1;
        if ("reading".equals(state) && readPct >= 0) {
            bar = readPct;
        } else if (genPct >= 0
                && ("generating".equals(state) || "thinking".equals(state))) {
            bar = genPct;
        }
        Draw.bar(canvas, pTrack, pFill, bodyX, barY, bodyW, geo.barH,
                bar < 0 ? -1f : bar / 100f, geo.barH / 2f, theme.border);
        // row separator (web .task-row border-bottom: --border-soft; the
        // last row keeps none)
        if (!lastRow) {
            float sepY = barY + geo.barH + Math.max(4f, 6f * u);
            pStroke.setColor(theme.borderSoft);
            pStroke.setStrokeWidth(Math.max(1f, u));
            canvas.drawLine(rowX, sepY, rowX + pgRowW, sepY, pStroke);
        }
        // «S<slot>» tail (replica/group are not on the kiosk wire)
        if (slot >= 0) {
            sb2.setLength(0);
            sb2.append('S').append(slot);
            pText.setColor(theme.textFaint); // web .task-route: --text-faint
            pText.setTextSize(geo.fTiny);
            Draw.textRight(canvas, pText, sb2, rowX + pgRowW, numsY);
        }
    }
}