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

    // head-line and cell labels (resource reads, once by the facade)
    private final String strCardInstance;
    private final String badgeLoaded;
    private final String badgeNotLoaded;
    private final String badgeUnknown;
    private final String statIdModel;
    private final String statContext;
    private final String statSlots;
    private final String statGroups;
    private final String statUptime;
    private final String statRequestsSince;
    private final String statPromptToks;
    private final String statOutputToks;
    private final String statBootTime;
    private final String statSource;
    private final String strUnitS;

    public InstancePanel(Paint pCard, Paint pBorder, Paint pText,
                         StringBuilder sb1, Chrome chrome, Geometry geo,
                         String strCardInstance, String badgeLoaded,
                         String badgeNotLoaded, String badgeUnknown,
                         String statIdModel, String statContext,
                         String statSlots, String statGroups,
                         String statUptime, String statRequestsSince,
                         String statPromptToks, String statOutputToks,
                         String statBootTime, String statSource,
                         String strUnitS) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.sb1 = sb1;
        this.chrome = chrome;
        this.geo = geo;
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
    }

    /** Layout-time refresh of the strata-specific font size. */
    public void setMetrics(float fStatValue) {
        mStatValue = fStatValue;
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
        inUptime = fmtDurationRu(s.ts - boot);
    }

    /** web fmtDuration (format.ts): days+hours, hours+minutes,
     *  minutes+seconds or bare seconds, Russian unit abbreviations; the
     *  seconds stay inside the minute range. */
    private String fmtDurationRu(double sec) {
        if (Double.isNaN(sec) || sec < 0) {
            return Draw.DASH;
        }
        long s = Math.max(0, Math.round(sec));
        long d = s / 86400L;
        long h = (s % 86400L) / 3600L;
        long m = (s % 3600L) / 60L;
        StringBuilder sb = new StringBuilder(24);
        if (d > 0) {
            sb.append(d).append(" д").append(' ').append(h).append(" ч");
        } else if (h > 0) {
            sb.append(h).append(" ч").append(' ').append(m).append(" мин");
        } else if (m > 0) {
            sb.append(m).append(" мин").append(' ').append(s % 60L).append(" с");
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
        inLabelY = inY + innerPad + geo.fLabel * 0.85f;
        float iy = inLabelY + Math.max(5f, 8f * u);
        inRow1LabelY = iy + geo.fTiny * 0.9f;
        inRow1ValueY = inRow1LabelY + Math.max(2f, 3f * u)
                + mStatValue * 0.9f;
        iy = inRow1ValueY + Math.max(6f, 10f * u);
        inRow2LabelY = iy + geo.fTiny * 0.9f;
        inRow2ValueY = inRow2LabelY + Math.max(2f, 3f * u)
                + mStatValue * 0.9f;
        inH = (inRow2ValueY + mStatValue * 0.25f + innerPad) - inY;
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
        float fTiny = geo.fTiny;
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, inX, inY, inW, inH, geo.cardR,
                borderW);
        float ix = inX + innerPad;

        pText.setColor(theme.textDim);
        pText.setTextSize(geo.fLabel);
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
        float cellW = (inW - 2 * innerPad) / 5f;
        // row 1: id модели / контекст / слоты / групп / аптайм. The model
        // id is the one unbounded string of the row: at the kiosk widths a
        // long id overflows into the «контекст» cell, so it gets an
        // ellipsis instead (breakText measurement, no substring allocation;
        // the web .stat-value is nowrap on a wide card and never hits it)
        pText.setColor(theme.textFaint);
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, statIdModel, ix, inRow1LabelY);
        pText.setColor(theme.text);
        pText.setTextSize(mStatValue);
        pText.setTypeface(ScreenFonts.regular());
        sb1.setLength(0);
        String modelId = mi != null && mi.id != null ? mi.id : eng.modelId;
        sb1.append(modelId != null ? modelId : Draw.DASH);
        float idAvail = cellW - 4f * u;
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
        Draw.fmtContext(sb1,
                mi != null && mi.context > 0 ? mi.context : eng.context);
        chrome.drawStatCell(canvas, ix + cellW, inRow1LabelY, inRow1ValueY,
                statContext, sb1);
        int effective = s.queue.slotsEffective > 0
                ? s.queue.slotsEffective : eng.parallel;
        sb1.setLength(0);
        sb1.append(effective).append(" / ").append(eng.parallel);
        chrome.drawStatCell(canvas, ix + 2 * cellW, inRow1LabelY, inRow1ValueY,
                statSlots, sb1);
        sb1.setLength(0);
        sb1.append(s.queue.groups);
        chrome.drawStatCell(canvas, ix + 3 * cellW, inRow1LabelY, inRow1ValueY,
                statGroups, sb1);
        chrome.drawStatCell(canvas, ix + 4 * cellW, inRow1LabelY, inRow1ValueY,
                statUptime, inUptime);
        // row 2: запросов с загрузки / prompt / output токенов / boot time /
        // источник
        sb1.setLength(0);
        Draw.fmtCount(sb1, s.totals.requests);
        chrome.drawStatCell(canvas, ix, inRow2LabelY, inRow2ValueY,
                statRequestsSince, sb1);
        sb1.setLength(0);
        Draw.fmtCount(sb1, s.totals.promptTokens);
        chrome.drawStatCell(canvas, ix + cellW, inRow2LabelY, inRow2ValueY,
                statPromptToks, sb1);
        sb1.setLength(0);
        Draw.fmtCount(sb1, s.totals.outputTokens);
        chrome.drawStatCell(canvas, ix + 2 * cellW, inRow2LabelY, inRow2ValueY,
                statOutputToks, sb1);
        chrome.drawStatCell(canvas, ix + 3 * cellW, inRow2LabelY, inRow2ValueY,
                statBootTime, inBootTime);
        sb1.setLength(0);
        sb1.append(s.source != null ? s.source : Draw.DASH);
        chrome.drawStatCell(canvas, ix + 4 * cellW, inRow2LabelY, inRow2ValueY,
                statSource, sb1);
    }
}