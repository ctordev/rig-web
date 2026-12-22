package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.ui.Draw;
import org.rigweb.kiosk.ui.Fmt;
import org.rigweb.kiosk.ui.Geometry;
import org.rigweb.kiosk.ui.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The «Инстанс · модель» card (web Strata.tsx:333-369) — refactor plan
 * §4.2, wave B step s3, moved verbatim from StrataMonitorView
 * (drawInstanceCard + the in* geometry + the uptime/boot-time cache of
 * the snapshot path). Two stat rows of five cells; the uptime/boot-time
 * values are cached on the snapshot path (formatting allocates, onDraw
 * must not).
 *
 * The panel owns the card geometry and the snapshot-path cache; the Paint
 * and StringBuilder pools, the shared Geometry and the shared badge /
 * stat-cell chrome arrive through the constructor (zero allocations in
 * the draw path). The strata-specific fStatValue is a facade field
 * refreshed by setMetrics; the base metrics are read from the shared
 * Geometry. The snapshot-path entry point (deriveInstance body) lives
 * here so the cache and its formatters move with their state; the facade
 * keeps the feed-path call point.
 */
public final class InstancePanel {

    private static final String strEllipsis = "…";

    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pText;
    private final StringBuilder sb1;
    private final Chrome chrome;
    private final Geometry geo;

    // strata-specific font size (facade refreshes it per layout)
    private float mStatValue;

    // Card-local readability font sizes (user 2026-12-21: the block text
    // was practically unreadable at the shared strata sizes; sanctioned
    // deviation, geometry only). Resolved in setMetrics from the shared
    // metrics, so layout() and draw() agree on one source.
    private float mTitleF;
    private float mLabelF;
    private float mValueF;

    // card geometry (panel-owned state)
    private float inX;
    private float inY;
    private float inW;
    private float inH;
    private float inLabelY;
    private float inRow1LabelY;
    private float inRow1ValueY;
    private float inRow2LabelY;
    private float inRow2ValueY;

    // uptime/boot-time cache (snapshot path; formatting allocates)
    private String inUptime = Draw.DASH;
    private String inBootTime = Draw.DASH;
    private double inBootLast = Double.NaN;

    // head-line and cell labels (resource reads; the facade refreshes
    // them on a language switch — E-2, never in the draw path)
    private String strCardInstance;
    private String badgeLoaded;
    private String badgeNotLoaded;
    private String badgeUnknown;
    private String statIdModel;
    private String statContext;
    private String statSlots;
    private String statGroups;
    private String statUptime;
    private String statRequestsSince;
    private String statPromptToks;
    private String statOutputToks;
    private String statBootTime;
    private String statSource;
    private String strUnitS;
    private String strUnitD;
    private String strUnitH;
    private String strUnitMin;

    public InstancePanel(Paint pCard, Paint pBorder, Paint pText,
                         StringBuilder sb1, Chrome chrome, Geometry geo,
                         String strCardInstance, String badgeLoaded,
                         String badgeNotLoaded, String badgeUnknown,
                         String statIdModel, String statContext,
                         String statSlots, String statGroups,
                         String statUptime, String statRequestsSince,
                         String statPromptToks, String statOutputToks,
                         String statBootTime, String statSource,
                         String strUnitS, String strUnitD, String strUnitH,
                         String strUnitMin) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.sb1 = sb1;
        this.chrome = chrome;
        this.geo = geo;
        setStrings(strCardInstance, badgeLoaded, badgeNotLoaded,
                badgeUnknown, statIdModel, statContext, statSlots,
                statGroups, statUptime, statRequestsSince, statPromptToks,
                statOutputToks, statBootTime, statSource, strUnitS,
                strUnitD, strUnitH, strUnitMin);
    }

    /** Language-switch refresh (E-2): the facade re-reads the resources
     *  and pushes them in; the draw path only reads the fields. */
    public void setStrings(String strCardInstance, String badgeLoaded,
                           String badgeNotLoaded, String badgeUnknown,
                           String statIdModel, String statContext,
                           String statSlots, String statGroups,
                           String statUptime, String statRequestsSince,
                           String statPromptToks, String statOutputToks,
                           String statBootTime, String statSource,
                           String strUnitS, String strUnitD,
                           String strUnitH, String strUnitMin) {
        this.strCardInstance = strCardInstance;
        this.badgeLoaded = badgeLoaded;
        this.badgeNotLoaded = badgeNotLoaded;
        this.badgeUnknown = badgeUnknown;
        this.statIdModel = statIdModel;
        this.statContext = statContext;
        this.statSlots = statSlots;
        this.statGroups = statGroups;
        this.statUptime = statUptime;
        this.statRequestsSince = statRequestsSince;
        this.statPromptToks = statPromptToks;
        this.statOutputToks = statOutputToks;
        this.statBootTime = statBootTime;
        this.statSource = statSource;
        this.strUnitS = strUnitS;
        this.strUnitD = strUnitD;
        this.strUnitH = strUnitH;
        this.strUnitMin = strUnitMin;
    }

    /** Layout-time refresh of the strata-specific font size. */
    public void setMetrics(float fStatValue) {
        mStatValue = fStatValue;
        // Readability scale for this card only (user 2026-12-21): the
        // labels carry the shared fTiny (8-10 px), which the user could
        // not read on the tablet. Floors keep 800x480 readable; the
        // hierarchy (title > value > label) survives at every u.
        mTitleF = Math.max(13f, 1.25f * geo.fLabel);
        mLabelF = Math.max(12f, 1.4f * geo.fTiny);
        mValueF = Math.max(14f, 1.15f * fStatValue);
    }

    /**
     * The snapshot-path cache (moved verbatim from the facade
     * deriveInstance): uptime and boot-time strings, rebuilt only while
     * the boot stamp moves.
     */
    public void deriveInstance(Snapshot s) {
        if (s == null || s.instance == null
                || Double.isNaN(s.instance.bootTime)
                || s.instance.bootTime <= 0) {
            inUptime = Draw.DASH;
            inBootTime = Draw.DASH;
            inBootLast = Double.NaN;
            return;
        }
        double boot = s.instance.bootTime;
        if (boot != inBootLast) {
            inBootLast = boot;
            inBootTime = Fmt.fmtClockRu(boot);
        }
        inUptime = fmtDuration(s.ts - boot);
    }

    /** web fmtDuration (format.ts): days+hours, hours+minutes,
     *  minutes+seconds or bare seconds; the unit abbreviations are the
     *  str_unit_* resources (E-2), the seconds stay inside the minute
     *  range. */
    private String fmtDuration(double sec) {
        if (Double.isNaN(sec) || sec < 0) {
            return Draw.DASH;
        }
        long s = Math.max(0, Math.round(sec));
        long d = s / 86400L;
        long h = (s % 86400L) / 3600L;
        long m = (s % 3600L) / 60L;
        StringBuilder sb = new StringBuilder(24);
        if (d > 0) {
            sb.append(d).append(' ').append(strUnitD).append(' ')
                    .append(h).append(' ').append(strUnitH);
        } else if (h > 0) {
            sb.append(h).append(' ').append(strUnitH).append(' ')
                    .append(m).append(' ').append(strUnitMin);
        } else if (m > 0) {
            sb.append(m).append(' ').append(strUnitMin).append(' ')
                    .append(s % 60L).append(' ').append(strUnitS);
        } else {
            sb.append(s).append(' ').append(strUnitS);
        }
        return sb.toString();
    }

    /**
     * Card geometry at the stacking cursor y (moved verbatim from the
     * facade computeContent); returns the card height so the facade can
     * advance its cursor in the same order.
     */
    public float layout(float y, float cardW) {
        float innerPad = geo.innerPad;
        float u = geo.u;
        inX = geo.pad;
        inW = cardW;
        inY = y;
        // the card-local fonts (setMetrics) drive every vertical step, so
        // the taller text keeps its air instead of clipping
        inLabelY = inY + innerPad + mTitleF * 0.85f;
        float iy = inLabelY + Math.max(5f, 8f * u);
        inRow1LabelY = iy + mLabelF * 0.9f;
        inRow1ValueY = inRow1LabelY + Math.max(2f, 3f * u)
                + mValueF * 0.9f;
        iy = inRow1ValueY + Math.max(6f, 10f * u);
        inRow2LabelY = iy + mLabelF * 0.9f;
        inRow2ValueY = inRow2LabelY + Math.max(2f, 3f * u)
                + mValueF * 0.9f;
        inH = (inRow2ValueY + mValueF * 0.25f + innerPad) - inY;
        return inH;
    }

    /** Viewport culling gate (wave E E-1 R1): true while the visible
     *  content band [top, bottom) intersects this card's cached rect;
     *  the facade skips a card that sits fully outside the viewport. */
    public boolean visible(float top, float bottom) {
        return inY < bottom && inY + inH > top;
    }

    /**
     * Draws the card (moved verbatim). The model badge mirrors
     * monitor.model.loaded (the 2026-12-20 contract carries the whole
     * model block): loaded true → ok «загружена», false → warn
     * «модель не загружена», absent (null block or absent key) → dim
     * «неизвестно» — the web's three-way model?.loaded rule. The
     * «Стандартный монитор ↗» link stays out (the contract drops
     * engine.port and the kiosk never opens external links).
     */
    public void draw(Canvas canvas, Snapshot s, Theme theme) {
        float innerPad = geo.innerPad;
        float borderW = geo.borderW;
        float u = geo.u;
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, inX, inY, inW, inH, geo.cardR,
                borderW);
        float ix = inX + innerPad;

        pText.setColor(theme.textDim);
        pText.setTextSize(mTitleF);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, strCardInstance, ix, inLabelY);

        Snapshot.ModelInfo mi = s.model;
        String badge;
        int tone;
        if (mi == null || !mi.loadedKnown) {
            badge = badgeUnknown;
            tone = theme.textDim;
        } else if (mi.loaded) {
            badge = badgeLoaded;
            tone = theme.ok;
        } else {
            badge = badgeNotLoaded;
            tone = theme.warn;
        }
        sb1.setLength(0);
        sb1.append(badge);
        chrome.drawBadge(canvas, sb1, tone, inX + inW - innerPad, inLabelY);

        Snapshot.Engine eng = s.engine;
        // Column geometry (user 2026-12-21: the model id was cut at a fifth
        // of the card while the right side sat empty). Cells 1..4 size to
        // the widest of their two rows' label/value and pack right-to-left;
        // cell 0 — the one unbounded string (the model id) — takes
        // whatever is left, so it is ellipsised only when the remainder
        // really runs out. Paint.measureText/breakText only: no allocations.
        float innerW = inW - 2 * innerPad;
        float colGap = Math.max(8f, 12f * u);
        int ctx = mi != null && mi.context > 0 ? mi.context : eng.context;
        int effective = s.queue.slotsEffective > 0
                ? s.queue.slotsEffective : eng.parallel;
        String modelId = mi != null && mi.id != null ? mi.id : eng.modelId;
        String source = s.source != null ? s.source : Draw.DASH;
        // measure pass — labels (bold) and values (regular) of both rows
        pText.setTypeface(ScreenFonts.bold());
        pText.setTextSize(mLabelF);
        float w1 = Math.max(pText.measureText(statContext, 0,
                        statContext.length()),
                pText.measureText(statPromptToks, 0,
                        statPromptToks.length()));
        float w2 = Math.max(pText.measureText(statSlots, 0,
                        statSlots.length()),
                pText.measureText(statOutputToks, 0,
                        statOutputToks.length()));
        float w3 = Math.max(pText.measureText(statGroups, 0,
                        statGroups.length()),
                pText.measureText(statBootTime, 0, statBootTime.length()));
        float w4 = Math.max(pText.measureText(statUptime, 0,
                        statUptime.length()),
                pText.measureText(statSource, 0, statSource.length()));
        pText.setTypeface(ScreenFonts.regular());
        pText.setTextSize(mValueF);
        sb1.setLength(0);
        Draw.fmtContext(sb1, ctx);
        w1 = Math.max(w1, pText.measureText(sb1, 0, sb1.length()));
        sb1.setLength(0);
        sb1.append(effective).append(" / ").append(eng.parallel);
        w2 = Math.max(w2, pText.measureText(sb1, 0, sb1.length()));
        sb1.setLength(0);
        sb1.append(s.queue.groups);
        w3 = Math.max(w3, pText.measureText(sb1, 0, sb1.length()));
        w3 = Math.max(w3, pText.measureText(inBootTime, 0,
                inBootTime.length()));
        w4 = Math.max(w4, pText.measureText(inUptime, 0, inUptime.length()));
        sb1.setLength(0);
        sb1.append(source);
        w4 = Math.max(w4, pText.measureText(sb1, 0, sb1.length()));
        float x4 = ix + innerW - w4;
        float x3 = x4 - colGap - w3;
        float x2 = x3 - colGap - w2;
        float x1 = x2 - colGap - w1;
        // the bounded columns keep the remainder far above any real id at
        // the kiosk widths; a pathological remainder only shortens the id
        // (the ellipsis below), it never pushes the columns out
        float idAvail = x1 - colGap - ix - 4f * u;
        // row 1: id модели / контекст / слоты / групп / аптайм
        pText.setColor(theme.textFaint);
        pText.setTextSize(mLabelF);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, statIdModel, ix, inRow1LabelY);
        pText.setColor(theme.text);
        pText.setTextSize(mValueF);
        pText.setTypeface(ScreenFonts.regular());
        sb1.setLength(0);
        sb1.append(modelId != null ? modelId : Draw.DASH);
        float ellW = pText.measureText(strEllipsis, 0, 1);
        if (pText.measureText(sb1, 0, sb1.length()) <= idAvail) {
            Draw.text(canvas, pText, sb1, ix, inRow1ValueY);
        } else {
            int fit = pText.breakText(sb1, 0, sb1.length(), true,
                    idAvail - ellW, null);
            if (fit < 1) {
                fit = 1;
            }
            canvas.drawText(sb1, 0, fit, ix, inRow1ValueY, pText);
            canvas.drawText(strEllipsis, 0, 1,
                    ix + pText.measureText(sb1, 0, fit), inRow1ValueY,
                    pText);
        }
        sb1.setLength(0);
        Draw.fmtContext(sb1, ctx);
        drawCell(canvas, theme, x1, inRow1LabelY, inRow1ValueY, statContext,
                sb1);
        sb1.setLength(0);
        sb1.append(effective).append(" / ").append(eng.parallel);
        drawCell(canvas, theme, x2, inRow1LabelY, inRow1ValueY, statSlots,
                sb1);
        sb1.setLength(0);
        sb1.append(s.queue.groups);
        drawCell(canvas, theme, x3, inRow1LabelY, inRow1ValueY, statGroups,
                sb1);
        drawCell(canvas, theme, x4, inRow1LabelY, inRow1ValueY, statUptime,
                inUptime);
        // row 2: запросов с загрузки / prompt / output токенов / boot time /
        // источник — the same column boundaries as row 1
        sb1.setLength(0);
        Draw.fmtCount(sb1, s.totals.requests);
        drawCell(canvas, theme, ix, inRow2LabelY, inRow2ValueY,
                statRequestsSince, sb1);
        sb1.setLength(0);
        Draw.fmtCount(sb1, s.totals.promptTokens);
        drawCell(canvas, theme, x1, inRow2LabelY, inRow2ValueY, statPromptToks,
                sb1);
        sb1.setLength(0);
        Draw.fmtCount(sb1, s.totals.outputTokens);
        drawCell(canvas, theme, x2, inRow2LabelY, inRow2ValueY, statOutputToks,
                sb1);
        drawCell(canvas, theme, x3, inRow2LabelY, inRow2ValueY, statBootTime,
                inBootTime);
        sb1.setLength(0);
        sb1.append(source);
        drawCell(canvas, theme, x4, inRow2LabelY, inRow2ValueY, statSource,
                sb1);
    }

    /** One stat cell in this card's readability fonts (the shared
     *  drawStatCell chrome draws at the screen-wide sizes the user could
     *  not read on this block — 2026-12-21). The value is a caller-owned
     *  StringBuilder, consumed by this call. */
    private void drawCell(Canvas canvas, Theme theme, float x,
                          float labelY, float valueY, CharSequence label,
                          CharSequence value) {
        pText.setColor(theme.textFaint);
        pText.setTextSize(mLabelF);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, label, x, labelY);
        pText.setColor(theme.text);
        pText.setTextSize(mValueF);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, value, x, valueY);
    }
}