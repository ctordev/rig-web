package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.ui.Draw;
import org.rigweb.kiosk.ui.Geometry;
import org.rigweb.kiosk.ui.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The «Слоты (занято A из B)» card (web Strata.tsx:594-703) — refactor
 * plan §4.2, wave B step s8, moved verbatim from StrataMonitorView:
 * title with a legend-chip cluster in the head, the auto-fill plate grid
 * and the two hint pills below. Hidden entirely for a slot-less engine
 * (web {!soloEngine}). The grid cells follow the slots' own numbering
 * (buildSlotOrder, web cells): sorted, spanning lo..hi, missing numbers
 * as phantom plates; every plate carries its 60 s decode sparkline (web
 * slotHist + Sparkline, traced on the snapshot/tick path).
 *
 * The per-slot decode-speed ring (SLH_*) and its trace ride here too —
 * the ring exists only for the plates. The shared spline tracer lives in
 * {@link Trace} (the speed charts use the same helper). Every string is
 * cached on the snapshot path (deriveSlots, change-detected); the row
 * cells build into the shared StringBuilders only — zero allocations in
 * draw. The ctx.getString formats are constructor strings + String.format
 * (byte-identical to Resources.getString(resId, args)).
 */
public final class SlotsPanel {

    // web slotColumn (strataUtils): a slot's grid column is its own number;
    // a malformed huge number must not size an unbounded grid. The server
    // validates parallel in 0..256; leave generous headroom, same constant.
    private static final int MAX_SLOT_INDEX = 512;
    // per-slot decode-speed history (web slotHist, Strata.tsx:112-152):
    // one frame per poll, columns keyed by slot number, 60 s window. The
    // history endpoint carries no per-slot series, so the ring fills from
    // live polls (the first 60 s after a cold start draw nothing).
    // Zero-fill rule as on the web: a measured frame (engine confirmed up
    // AND monitor present) with no slot reading is a real idle tick (0);
    // anywhere else a gap.
    private static final int SLH_CAP = 96;     // frames: ≥ 96 s at 1 s polls
    private static final int SLH_COLS = MAX_SLOT_INDEX + 1;

    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pText;
    private final Paint pFill;
    private final Paint pStroke;
    private final StringBuilder sb1;
    private final StringBuilder sb2;
    private final Chrome chrome;
    private final Geometry geo;

    // strata-specific layout inputs (facade refreshes them per layout)
    private float mHintLineH;
    private float mLegendF;
    private float mBadgeF;
    private float mChipGap;

    // card geometry (panel-owned state)
    private float sgX;
    private float sgY;
    private float sgW;
    private float sgH;

    // slot plate geometry
    private int slCols;
    private float slCellW;
    private float slCellH;
    private float slGap;
    private int slCells;             // grid cells (slot-number span, web cells)
    // grid cells keyed by slot number, sorted (web Strata.tsx:262-279):
    // slCellNum[c] is the cell's slot number, slCellWire[c] its wire index
    // (-1 for a phantom — a number the wire never carried, web ghost column
    // { slot: i, state: "idle" }). Rebuilt on the snapshot path by
    // buildSlotOrder; the phantom label prints its OWN number, never a grid
    // index (the «#13»/«#13» collision, audit 2026-12-20).
    private int[] slCellNum = new int[0];
    private int[] slCellWire = new int[0];
    private final int[] slWireByKey = new int[MAX_SLOT_INDEX + 1];

    private final double[] slhTs = new double[SLH_CAP];
    private final double[] slhVals = new double[SLH_CAP * SLH_COLS];
    private int slhN;
    private double slhLastTs = Double.NaN;
    // traced sparkline paths, one pair per column (allocated on first trace,
    // tick path only — draw never allocates)
    private final Path[] slhLine = new Path[SLH_COLS];
    private final Path[] slhFill = new Path[SLH_COLS];
    // sparkline box inside the plate (web .slot-spark: padding-top 8 px,
    // height 26 px, pinned to the plate bottom by margin-top auto)
    private float slSparkH;
    private float slSparkPadY;
    private float slHintMaxW;
    private float slHintCurvesTop;
    private String[] slHintCurvesLines = new String[0];
    private float slPadX;
    private float slPadY;
    private float slHeadOff;
    private float slBodyTop;
    private float slLineH;
    private String[] slHintLines = new String[0];
    private float slGridTop;
    private float slHintTop;
    private String slTitle = "";
    private int slTitleActive = -1;
    private int slTitleTotal = -1;
    // «solo: N вне слотов» badge (web Card badge, tone info): baked only
    // while the outside-slots count moves; null hides the badge
    private String slSoloBadge;
    private int slSoloBadgeCount = -1;
    private String[] slStateLabel = new String[0];
    // «G<group>» plate heads (web .slot-grp), parallel to slStateLabel;
    // an unknown/absent group prints «G–» (strata_slot_group_none)
    private String[] slGroupLabel = new String[0];
    // change-detection cache for slGroupLabel (key = group, -1 unknown);
    // labels are allocated only while a slot's group actually moves
    private int[] slGroupVal = new int[0];
    private long slCacheTokens = -1;   // -1: not every slot reports held
    private int slActiveCount;

    // plate/legend strings (resource reads; the facade refreshes them
    // on a language switch — E-2, never in the draw path)
    private String slKHeld;
    private String slKToks;
    private String slKPrompt;
    private String slKGen;
    private String slKTime;
    private String slKReq;
    private String slIdleWait;
    private String slLgCache;
    private String slHintCache;
    private String slHintCurves;
    private String strataSoloHintSuffix;
    private String strUnitTok;
    private String lgDecoding;
    private String slotsTitleFmt;
    private String strSoloBadgeFmt;
    private String strSlotGroupFmt;
    private String strSlotGroupNone;   // «G–» (group unknown/absent)
    private String chipIdle;
    private String chipReading;
    private String strUnitS;

    public SlotsPanel(Paint pCard, Paint pBorder, Paint pText, Paint pFill,
                      Paint pStroke, StringBuilder sb1, StringBuilder sb2,
                      Chrome chrome, Geometry geo,
                      String slKHeld, String slKToks, String slKPrompt,
                      String slKGen, String slKTime, String slKReq,
                      String slIdleWait, String slLgCache, String slHintCache,
                      String slHintCurves, String strataSoloHintSuffix,
                      String strUnitTok, String lgDecoding,
                      String slotsTitleFmt, String strSoloBadgeFmt,
                      String strSlotGroupFmt, String strSlotGroupNone,
                      String chipIdle, String chipReading, String strUnitS) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.pFill = pFill;
        this.pStroke = pStroke;
        this.sb1 = sb1;
        this.sb2 = sb2;
        this.chrome = chrome;
        this.geo = geo;
        setStrings(slKHeld, slKToks, slKPrompt, slKGen, slKTime, slKReq,
                slIdleWait, slLgCache, slHintCache, slHintCurves,
                strataSoloHintSuffix, strUnitTok, lgDecoding, slotsTitleFmt,
                strSoloBadgeFmt, strSlotGroupFmt, strSlotGroupNone,
                chipIdle, chipReading, strUnitS);
    }

    /** Language-switch refresh (E-2): the facade re-reads the resources
     *  and pushes them in; the draw path only reads the fields. */
    public void setStrings(String slKHeld, String slKToks,
                           String slKPrompt, String slKGen, String slKTime,
                           String slKReq, String slIdleWait,
                           String slLgCache, String slHintCache,
                           String slHintCurves,
                           String strataSoloHintSuffix, String strUnitTok,
                           String lgDecoding, String slotsTitleFmt,
                           String strSoloBadgeFmt, String strSlotGroupFmt,
                           String strSlotGroupNone, String chipIdle,
                           String chipReading, String strUnitS) {
        this.slKHeld = slKHeld;
        this.slKToks = slKToks;
        this.slKPrompt = slKPrompt;
        this.slKGen = slKGen;
        this.slKTime = slKTime;
        this.slKReq = slKReq;
        this.slIdleWait = slIdleWait;
        this.slLgCache = slLgCache;
        this.slHintCache = slHintCache;
        this.slHintCurves = slHintCurves;
        this.strataSoloHintSuffix = strataSoloHintSuffix;
        this.strUnitTok = strUnitTok;
        this.lgDecoding = lgDecoding;
        this.slotsTitleFmt = slotsTitleFmt;
        this.strSoloBadgeFmt = strSoloBadgeFmt;
        this.strSlotGroupFmt = strSlotGroupFmt;
        this.strSlotGroupNone = strSlotGroupNone;
        this.chipIdle = chipIdle;
        this.chipReading = chipReading;
        this.strUnitS = strUnitS;
    }

    /** Card width anchor (facade layout: sgX = pad, sgW = w - 2 * pad). */
    public void setCard(float x, float w) {
        sgX = x;
        sgW = w;
    }

    /** Layout-time refresh of the shared metrics: the hint line height
     *  (slHintLineH), the legend chip font (spLegendF), the badge font
     *  (fBadge) and the chip gap (chipGap). */
    public void setMetrics(float hintLineH, float legendF, float badgeF,
                           float chipGap) {
        mHintLineH = hintLineH;
        mLegendF = legendF;
        mBadgeF = badgeF;
        mChipGap = chipGap;
    }

    /** Wrap the two slot hints for this width (layout time only; the
     *  curves hint mirrors the solo-badge state so a relayout never drops
     *  the suffix — deriveSlots rebuilds it only while the count moves). */
    public void refreshHintLines(float maxW, Paint p) {
        slHintMaxW = maxW;
        p.setTextSize(geo.fTiny);
        slHintLines = EarlyPanel.wrapLines(slHintCache, maxW, p);
        // the curves hint base text; the solo suffix rides the snapshot path
        // (deriveSlots), rebuilt only while the outside-slots count moves —
        // this wrap mirrors that state so a relayout never drops the suffix
        slHintCurvesLines = EarlyPanel.wrapLines(slSoloBadgeCount > 0
                ? slHintCurves + strataSoloHintSuffix : slHintCurves,
                maxW, p);
    }

    /** Grid cell count (the shape key reads it back). */
    public int cellCount() {
        return slCells;
    }

    /**
     * Card geometry at the stacking cursor y (moved verbatim from the
     * facade computeContent); returns the card height (0 for a slot-less
     * engine — the card hides, web {!soloEngine}). The metrics and the
     * grid order run unconditionally (the shape key and traceSparks read
     * them even while the card hides).
     */
    public float layout(Snapshot s, float y, float cardW, float innerW) {
        float u = geo.u;
        float fLabel = geo.fLabel;
        float innerPad = geo.innerPad;
        slGap = Math.max(5f, 9f * u);
        slPadX = Math.max(7f, 11f * u);
        slPadY = Math.max(6f, 9f * u);
        float slFloor = Math.max(150f, 176f * u);
        slCols = Math.max(1, (int) ((innerW + slGap) / (slFloor + slGap)));
        slCellW = (innerW - (slCols - 1) * slGap) / slCols;
        slHeadOff = slPadY + fLabel * 0.85f;
        slLineH = fLabel + Math.max(2f, 3f * u);
        // The body starts BELOW the head ink, not below the head BASELINE:
        // the head descender reaches descent() under slHeadOff and the
        // first body line rides ascent() above its baseline, so an offset
        // smaller than the ink band put held/tok-s on top of «#N + state»
        // (acceptance P2-2). Reserve the head ink band with REAL font
        // metrics (chip-track lesson, wave 3: API 19 Noto Sans descends
        // deeper than fixed ratios) plus a clear gap.
        pText.setTextSize(fLabel);
        slBodyTop = slHeadOff + (pText.descent() - pText.ascent())
                + Math.max(4f, 6f * u);
        // the decode sparkline at the plate bottom (web .slot-spark:
        // padding-top 8 px, height 26 px)
        slSparkPadY = Math.max(4f, 8f * u);
        slSparkH = Math.max(14f, 26f * u);
        int slMaxLines = DevicesPanel.slotMaxLines(s);
        slCellH = Math.max(Math.max(64f, 86f * u),
                slBodyTop + slMaxLines * slLineH
                        + slSparkPadY + slSparkH + slPadY);
        // the grid spans the slots' own numbering (buildSlotOrder, web
        // Strata.tsx:262-279), not the wire array: a sparse report keeps its
        // column, a missing number becomes a phantom plate, bounded by
        // MAX_SLOT_INDEX so a malformed value cannot size an unbounded grid
        buildSlotOrder(s);
        sgY = y;
        if (DevicesPanel.soloEngine(s)) {
            sgH = 0f;
        } else {
            int slRows = slCells == 0 ? 0 : (slCells + slCols - 1) / slCols;
            float gridH = slRows * (slCellH + slGap) - slGap;
            float titleY = sgY + innerPad + fLabel * 0.85f;
            slGridTop = titleY + fLabel + Math.max(4f, 6f * u);
            slHintTop = slGridTop + gridH + Math.max(4f, 6f * u);
            float hintPadY = Math.max(3f, 4f * u);
            float hint1H = slHintLines.length * mHintLineH + 2 * hintPadY;
            // the second hint pill (web: two div.hint blocks, margin-top 6 px)
            float hintGap = Math.max(4f, 6f * u);
            slHintCurvesTop = slHintTop + hint1H + hintGap;
            float hint2H = slHintCurvesLines.length * mHintLineH
                    + 2 * hintPadY;
            sgH = (slHintCurvesTop + hint2H + innerPad) - sgY;
        }
        return sgH;
    }

    /** Viewport culling gate (wave E E-1 R1): true while the visible
     *  content band [top, bottom) intersects this card's cached rect;
     *  the facade skips a card that sits fully outside the viewport. */
    public boolean visible(float top, float bottom) {
        return sgY < bottom && sgY + sgH > top;
    }

    /**
     * The card (moved verbatim from the facade drawSlotsGrid): title with
     * the legend-chip cluster in the head, the plate grid and the two hint
     * pills below. Hidden entirely for a slot-less engine.
     */
    public void draw(Canvas canvas, Snapshot s, Theme theme) {
        if (sgH <= 0f) {
            return;
        }
        float cardR = geo.cardR;
        float borderW = geo.borderW;
        float innerPad = geo.innerPad;
        float fLabel = geo.fLabel;
        float u = geo.u;
        pBorder.setColor(theme.border); // previous frame's cells may re-color
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, sgX, sgY, sgW, sgH, cardR, borderW);
        float ix = sgX + innerPad;
        float rightX = sgX + sgW - innerPad;
        float titleY = sgY + innerPad + fLabel * 0.85f;

        pText.setColor(theme.textDim);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, slTitle, ix, titleY);
        float titleW = pText.measureText(slTitle, 0, slTitle.length());

        // legend cluster right-aligned; the solo badge (web: Badge tone
        // «info» before the legend chips) sits left of it while a request
        // runs outside the slots, dropped on a collision with the title
        float legendLeft = drawSlotLegend(canvas, rightX,
                titleY - fLabel * 0.3f, s, theme);
        if (slSoloBadge != null) {
            pText.setTextSize(mBadgeF);
            pText.setTypeface(ScreenFonts.bold());
            float bw = pText.measureText(slSoloBadge, 0, slSoloBadge.length());
            // drawBadge family metrics (padX = fBadge * 0.95, +2u pill
            // rule); the old 7u padX underestimated the pill by ~10 px and
            // let the solo badge slide under the legend on a collision
            float badgeW = bw + 2 * (mBadgeF * 0.95f) + 2 * u;
            if (legendLeft - mChipGap - badgeW > ix + titleW + geo.gap) {
                chrome.drawBadge(canvas, slSoloBadge, theme.cyan,
                        legendLeft - mChipGap, titleY);
            }
        }

        for (int c = 0; c < slCells; c++) {
            drawSlotCell(canvas, s, c,
                    ix + (c % slCols) * (slCellW + slGap),
                    slGridTop + (c / slCols) * (slCellH + slGap), theme);
        }
        // leave the paint clean for the cards: the cells tinted pCard per
        // plate (the idle opacity rides in the color), and the live/recent
        // cards draw after this panel while the next frame's cards read it
        // without re-coloring — applyTheme is the only other writer
        pCard.setColor(theme.panel);

        // the two hint pills (web: two div.hint blocks under the grid)
        chrome.drawHintPill(canvas, ix, rightX, slHintTop, slHintLines);
        chrome.drawHintPill(canvas, ix, rightX, slHintCurvesTop,
                slHintCurvesLines);
    }

    /** The head legend chips (web .legend-chip: square + word): Idle,
     *  Reading, Decoding and «кэш N tok» (the total is unknown unless every
     *  slot reports its held tokens). Right-aligned against the head edge;
     *  returns the cluster's left edge (the solo badge anchors against it). */
    private float drawSlotLegend(Canvas canvas, float rightX, float cy,
                                 Snapshot s, Theme theme) {
        float sq = mLegendF * 0.85f;
        float u = geo.u;
        // measure pass: chip width = square + gap + text + trailing gap
        float total = 0f;
        pText.setTextSize(mLegendF);
        pText.setTypeface(ScreenFonts.regular());
        for (int i = 0; i < 4; i++) {
            total += sq + 4f * u + legendTextWidth(i, s) + 14f * u;
        }
        float x = rightX - total;
        x = drawSlotLegendChip(canvas, x, cy, theme.dim, chipIdle, sq, theme);
        x = drawSlotLegendChip(canvas, x, cy, theme.slotRead, chipReading,
                sq, theme);
        x = drawSlotLegendChip(canvas, x, cy, theme.ok, lgDecoding, sq, theme);
        drawSlotLegendChip(canvas, x, cy, theme.violet, sbLegendCache(s), sq,
                theme);
        return rightX - total;
    }

    /** The cache chip text lives in a reused buffer: «кэш N tok» / «кэш — tok».
     *  Returns the buffer itself (never a fresh String). */
    private CharSequence sbLegendCache(Snapshot s) {
        sb2.setLength(0);
        sb2.append(slLgCache).append(' ');
        if (slCacheTokens >= 0) {
            Draw.fmtCount(sb2, slCacheTokens);
        } else {
            sb2.append(Draw.DASH);
        }
        sb2.append(' ').append(strUnitTok);
        return sb2;
    }

    /** Chip text width for the measure pass (same content as the draw pass). */
    private float legendTextWidth(int which, Snapshot s) {
        pText.setTextSize(mLegendF);
        pText.setTypeface(ScreenFonts.regular());
        switch (which) {
            case 0:
                return pText.measureText(chipIdle, 0, chipIdle.length());
            case 1:
                return pText.measureText(chipReading, 0, chipReading.length());
            case 2:
                return pText.measureText(lgDecoding, 0, lgDecoding.length());
            default:
                CharSequence t = sbLegendCache(s);
                return pText.measureText(t, 0, t.length());
        }
    }

    private float drawSlotLegendChip(Canvas canvas, float x, float cy,
                                     int color, CharSequence text, float sq,
                                     Theme theme) {
        pFill.setColor(color);
        Draw.legendSquare(canvas, pFill, x, cy, sq);
        pText.setColor(theme.textDim);
        pText.setTextSize(mLegendF);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, text, x + sq + 4f * geo.u,
                Draw.baseline(pText, cy));
        return x + sq + 4f * geo.u
                + pText.measureText(text, 0, text.length()) + 14f * geo.u;
    }

    /** One state plate (web .slot-cell): head «#N» + UPPERCASE state, the
     *  counter lines of an active slot or the idle body, state-tinted
     *  border, the decode sparkline pinned to the plate bottom. `cell` is
     *  the grid cell index (buildSlotOrder); the wire row it carries is
     *  slCellWire[cell] (-1 for a phantom — a slot number the wire never
     *  carried, web ghost column). Idle plates sit at the web's 62 %
     *  opacity, composed into every color (a paint-level setAlpha would be
     *  reset by the next setColor). */
    private void drawSlotCell(Canvas canvas, Snapshot s, int cell,
                              float cx, float cy, Theme theme) {
        float cardR = geo.cardR;
        float borderW = geo.borderW;
        float fLabel = geo.fLabel;
        float fTiny = geo.fTiny;
        float u = geo.u;
        int wire = slCellWire[cell];
        boolean phantom = wire < 0;
        Snapshot.Slot sl = phantom ? null : s.slots[wire];
        String st = phantom || sl.state == null ? "idle" : sl.state;
        boolean active = !"idle".equals(st);
        int a = active ? 0xFF : 0x9E;   // .slot-idle: opacity .62
        pCard.setColor(withAlpha(theme.card2, a));
        float r = cardR * 0.7f;
        Draw.roundRect(canvas, pCard, cx, cy, cx + slCellW, cy + slCellH, r, r);
        int bc;
        if ("reading".equals(st)) {
            bc = withAlpha(theme.accent, 0x73);
        } else if ("decoding".equals(st)) {
            bc = withAlpha(theme.ok, 0x80);
        } else if (active) {
            bc = withAlpha(theme.warn, 0x73);
        } else {
            bc = withAlpha(theme.border, a);
        }
        pBorder.setColor(bc);
        pBorder.setStrokeWidth(borderW);
        Draw.roundRect(canvas, pBorder, cx, cy, cx + slCellW, cy + slCellH, r, r);

        float ix = cx + slPadX;
        float rightX = cx + slCellW - slPadX;
        float headY = cy + slHeadOff;
        // head (web .slot-head, space-between): «#N» bold left, «G<group>»
        // faint in the middle, the state word right-aligned in the state
        // tint — all three on one baseline. The number is the cell's OWN
        // slot number (web: c.slot ?? ghost number ?? cell index) — never a
        // grid position, so two plates can never print the same «#N»
        pText.setColor(withAlpha(theme.text, a));
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.bold());
        sb1.setLength(0);
        sb1.append('#').append(phantom ? slCellNum[cell]
                : (sl.slot >= 0 ? sl.slot : cell));
        Draw.text(canvas, pText, sb1, ix, headY);
        float numW = pText.measureText(sb1, 0, sb1.length());
        pText.setColor(withAlpha(active
                ? ("reading".equals(st) ? theme.accent
                : "decoding".equals(st) ? theme.ok : theme.warn)
                : theme.textFaint, a));
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.bold());
        CharSequence stateTxt = phantom ? "IDLE" : slStateLabel[wire];
        float stateW = pText.measureText(stateTxt, 0, stateTxt.length());
        Draw.textRight(canvas, pText, stateTxt, rightX, headY);
        // «G<group>» (web .slot-grp: faint 11.5 px regular), centered in
        // the space between «#N» and the state word; dropped when the
        // plate is too narrow to hold all three
        pText.setColor(withAlpha(theme.textFaint, a));
        pText.setTextSize(fTiny);
        pText.setTypeface(ScreenFonts.regular());
        CharSequence grpTxt = phantom ? strSlotGroupNone : slGroupLabel[wire];
        float grpW = pText.measureText(grpTxt, 0, grpTxt.length());
        float zoneL = ix + numW + 6f * u;
        float zoneR = rightX - stateW - 6f * u;
        if (grpW <= zoneR - zoneL) {
            Draw.textCenter(canvas, pText, grpTxt,
                    (zoneL + zoneR) * 0.5f, headY);
        }

        float ly = cy + slBodyTop;
        if (active) {
            pText.setTextSize(fLabel);
            pText.setTypeface(ScreenFonts.regular());
            // held / tok/s / prompt / gen / время / req — each line only when
            // the wire carries the counter (web: null checks per line)
            sb1.setLength(0);
            sb1.append(slKHeld);
            Draw.text(canvas, pText, sb1, ix, ly);
            sb2.setLength(0);
            if (sl.heldTokensKnown) {
                Draw.fmtCount(sb2, sl.heldTokens);
                sb2.append(' ').append(strUnitTok);
            } else {
                sb2.append(Draw.DASH);
            }
            pText.setColor(theme.text);
            Draw.textRight(canvas, pText, sb2, rightX, ly);
            ly += slLineH;

            sb1.setLength(0);
            sb1.append(slKToks);
            pText.setColor(theme.textFaint);
            Draw.text(canvas, pText, sb1, ix, ly);
            sb2.setLength(0);
            Draw.fmtFixed(sb2, sl.tokS, 1);
            pText.setColor(theme.text);
            Draw.textRight(canvas, pText, sb2, rightX, ly);
            ly += slLineH;

            if (sl.promptTokensKnown) {
                sb1.setLength(0);
                sb1.append(slKPrompt);
                pText.setColor(theme.textFaint);
                Draw.text(canvas, pText, sb1, ix, ly);
                sb2.setLength(0);
                Draw.fmtCount(sb2, sl.promptTokens);
                sb2.append(' ').append(strUnitTok);
                pText.setColor(theme.text);
                Draw.textRight(canvas, pText, sb2, rightX, ly);
                ly += slLineH;
            }
            if (sl.generatedKnown) {
                sb1.setLength(0);
                sb1.append(slKGen);
                pText.setColor(theme.textFaint);
                Draw.text(canvas, pText, sb1, ix, ly);
                sb2.setLength(0);
                Draw.fmtCount(sb2, sl.generated);
                sb2.append(' ').append(strUnitTok);
                pText.setColor(theme.text);
                Draw.textRight(canvas, pText, sb2, rightX, ly);
                ly += slLineH;
            }
            if (!Double.isNaN(sl.elapsedS)) {
                sb1.setLength(0);
                sb1.append(slKTime);
                pText.setColor(theme.textFaint);
                Draw.text(canvas, pText, sb1, ix, ly);
                sb2.setLength(0);
                Draw.fmtFixed(sb2, sl.elapsedS, 1);
                sb2.append(' ').append(strUnitS);
                pText.setColor(theme.text);
                Draw.textRight(canvas, pText, sb2, rightX, ly);
                ly += slLineH;
            }
            if (sl.requestId != null) {
                sb1.setLength(0);
                sb1.append(slKReq);
                pText.setColor(theme.textFaint);
                Draw.text(canvas, pText, sb1, ix, ly);
                // web clips the id at 90 px; the clip rect keeps the draw
                // allocation-free
                int save = canvas.save();
                canvas.clipRect(rightX - Math.max(40f, 90f * u) - 8f * u,
                        ly - fLabel, rightX, ly + fLabel * 0.4f);
                pText.setColor(theme.textDim);
                Draw.textRight(canvas, pText, sl.requestId, rightX, ly);
                // one clip level added: plain restore pops it (API 19-safe;
                // restoreToCount is API 21)
                canvas.restore();
            }
        } else if (!phantom && sl.heldTokens > 0) {
            // idle slot keeping a prompt cache: «кэш» over the held count
            pText.setColor(withAlpha(theme.textFaint, a));
            pText.setTextSize(fLabel);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, slLgCache, ix, ly);
            ly += slLineH;
            sb2.setLength(0);
            Draw.fmtCount(sb2, sl.heldTokens);
            sb2.append(' ').append(strUnitTok);
            Draw.text(canvas, pText, sb2, ix, ly);
        } else {
            pText.setColor(withAlpha(theme.textFaint, a));
            pText.setTextSize(fLabel);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, slIdleWait, ix, ly);
        }

        // decode sparkline pinned to the plate bottom (web .slot-spark:
        // margin-top auto, padding-top 8 px, height 26 px; Sparkline in
        // C.green with the green fill). The paths were traced on the
        // snapshot/tick path (traceSparks); draw only clips and draws them
        // — no allocation, no re-trace here.
        Path sparkLine = slhLine[slCellNum[cell]];
        if (sparkLine != null) {
            float sparkTop = cy + slCellH - slPadY - slSparkH;
            canvas.save();
            canvas.clipRect(ix, sparkTop, rightX, sparkTop + slSparkH);
            pStroke.setColor(theme.ok);
            canvas.drawPath(sparkLine, pStroke);
            Path sparkFill = slhFill[slCellNum[cell]];
            if (sparkFill != null) {
                pFill.setColor(withAlpha(theme.ok, 0x22));
                canvas.drawPath(sparkFill, pFill);
            }
            canvas.restore();
        }
    }

    /** web slotColumn (strataUtils.ts:12-19): the slot's grid column is its
     *  own number; a missing number (the parser maps null to -1) falls back
     *  to the wire index; a present but out-of-range number is rejected
     *  (-1) instead of being allowed to size the grid. Returns -1 when the
     *  slot belongs to no column. */
    private static int slotColumnOf(int raw, int fallbackIndex) {
        if (raw < 0) {
            return fallbackIndex >= 0 && fallbackIndex <= MAX_SLOT_INDEX
                    ? fallbackIndex : -1;
        }
        return raw <= MAX_SLOT_INDEX ? raw : -1;
    }

    /**
     * Builds the slot grid order (web Strata.tsx:262-279): cells keyed by
     * the slots' own numbering, sorted, spanning lo..hi — hi extends over
     * the largest key AND at least slotCount cells from lo, bounded by
     * MAX_SLOT_INDEX; a number the wire never carried becomes a phantom
     * cell (web ghost column { slot: i, state: "idle" }). Duplicate keys:
     * the later wire row wins (web Map.set). Runs on the snapshot path and
     * from the shape check; allocation happens only while the cell count
     * moves.
     */
    private void buildSlotOrder(Snapshot s) {
        java.util.Arrays.fill(slWireByKey, -1);
        int n = s != null ? s.slots.length : 0;
        for (int i = 0; i < n; i++) {
            int k = slotColumnOf(s.slots[i].slot, i);
            if (k >= 0) {
                slWireByKey[k] = i;
            }
        }
        int lo = -1;
        int hiKey = -1;
        for (int k = 0; k <= MAX_SLOT_INDEX; k++) {
            if (slWireByKey[k] >= 0) {
                if (lo < 0) {
                    lo = k;
                }
                hiKey = k;
            }
        }
        int gridCount = s != null
                ? Math.min(Math.max(0, DevicesPanel.slotCountOf(s)),
                        MAX_SLOT_INDEX + 1)
                : 0;
        int hi;
        if (lo < 0) {
            lo = 0;
            hi = gridCount - 1;
        } else {
            hi = Math.min(Math.max(hiKey, lo + gridCount - 1),
                    MAX_SLOT_INDEX);
        }
        int count = hi >= lo ? hi - lo + 1 : 0;
        if (slCellNum.length != count) {
            slCellNum = new int[count];
            slCellWire = new int[count];
        }
        for (int c = 0; c < count; c++) {
            int num = lo + c;
            slCellNum[c] = num;
            slCellWire[c] = slWireByKey[num];
        }
        slCells = count;
    }

    /** Slot-plate derived state (snapshot path): the busy count for the
     *  title, the cache total (all slots or unknown), the uppercase state
     *  words and the cached title string. */
    public void deriveSlots(Snapshot s) {
        // grid order first: the cell arrays feed the shape key and the draw
        buildSlotOrder(s);
        if (s == null) {
            slActiveCount = 0;
            slCacheTokens = -1;
            return;
        }
        Snapshot.Slot[] sl = s.slots;
        int active = 0;
        boolean allHeld = sl.length > 0;
        long cache = 0;
        for (int i = 0; i < sl.length; i++) {
            String st = sl[i].state;
            if (st != null && !"idle".equals(st)) {
                active++;
            }
            if (!sl[i].heldTokensKnown) {
                allHeld = false;
            } else {
                cache += sl[i].heldTokens;
            }
        }
        slActiveCount = active;
        slCacheTokens = allHeld ? cache : -1;
        if (slStateLabel.length != sl.length) {
            slStateLabel = new String[sl.length];
        }
        if (slGroupLabel.length != sl.length) {
            slGroupLabel = new String[sl.length];
            slGroupVal = new int[sl.length];
            // fresh cache: MIN_VALUE never matches a wire key, so every
            // label is rebuilt once after a reallocation
            for (int k = 0; k < slGroupVal.length; k++) {
                slGroupVal[k] = Integer.MIN_VALUE;
            }
        }
        for (int i = 0; i < sl.length; i++) {
            slStateLabel[i] = DevicesPanel.upperState(sl[i].state);
            // the group rides the wire since the 2026-12-20 contract wave;
            // an unknown/absent group prints «G–» (web c.group ?? "–").
            // Allocated only while the slot's group actually moves.
            int key = sl[i].groupKnown ? sl[i].group : -1;
            if (slGroupVal[i] != key) {
                slGroupVal[i] = key;
                // String.format: the key is %1$s (read-only strings.xml),
                // a plain integer — web «G» + group parity; byte-identical
                // to ctx.getString(resId, args)
                slGroupLabel[i] = sl[i].groupKnown
                        ? String.format(strSlotGroupFmt,
                                Integer.toString(sl[i].group))
                        : strSlotGroupNone;
            }
        }
        // «solo: N вне слотов» badge: baked only while the count moves
        // (allocations belong to the snapshot path, draw must not).
        // Plain integer — web fmtNum(N, 0) is toFixed without digit
        // separators, so NOT Draw.fmtCount (which groups thousands);
        // Integer.toString also satisfies the %1$s key (read-only strings).
        int outside = s.queue.outsideSlots;
        if (outside != slSoloBadgeCount) {
            slSoloBadgeCount = outside;
            slSoloBadge = outside > 0
                    ? String.format(strSoloBadgeFmt,
                            Integer.toString(outside))
                    : null;
            // the second hint's solo suffix rides the same change (web
            // Strata.tsx:700): the wrapped lines rebuild only while the
            // outside-slots count moves, like the badge
            pText.setTextSize(geo.fTiny);
            slHintCurvesLines = EarlyPanel.wrapLines(outside > 0
                    ? slHintCurves + strataSoloHintSuffix : slHintCurves,
                    slHintMaxW, pText);
        }
        int total = DevicesPanel.slotCountOf(s);
        if (active != slTitleActive || total != slTitleTotal) {
            slTitleActive = active;
            slTitleTotal = total;
            slTitle = String.format(slotsTitleFmt, active, total);
        }
    }

    /** One frame of the per-slot decode-speed ring (web slotHist,
     *  Strata.tsx:112-152): one value per poll, columns keyed by the
     *  slot number (slotColumnOf), the 60 s window kept by the trace
     *  (SLH_CAP frames cover it at any poll rate). Zero-fill rule as on
     *  the web: a measured frame (engine confirmed up AND monitor
     *  present) with no slot reading is a real idle tick (0); anywhere
     *  else a gap (NaN). The history endpoint carries no per-slot
     *  series, so the ring fills from live polls only — the first 60 s
     *  after a cold start draw nothing. */
    public void feedSlotHistory(Snapshot s) {
        double ts = s.ts;
        if (slhN > 0 && ts <= slhLastTs) {
            return; // out of order (same rule as the speed ring)
        }
        if (slhN == SLH_CAP) {
            int drop = SLH_CAP / 4;
            System.arraycopy(slhTs, drop, slhTs, 0, slhN - drop);
            System.arraycopy(slhVals, drop * SLH_COLS, slhVals, 0,
                    (slhN - drop) * SLH_COLS);
            slhN -= drop;
        }
        boolean zeroFill = s.engine.up && s.topology != null;
        int base = slhN * SLH_COLS;
        // gap (or zero-fill) the whole frame first: a column the wire did
        // not carry follows the frame rule, like the web's per-column loop
        java.util.Arrays.fill(slhVals, base, base + SLH_COLS,
                zeroFill ? 0 : Double.NaN);
        Snapshot.Slot[] slots = s.slots;
        for (int i = 0; i < slots.length; i++) {
            int k = slotColumnOf(slots[i].slot, i);
            if (k >= 0 && !Double.isNaN(slots[i].tokS)) {
                slhVals[base + k] = slots[i].tokS;
            }
        }
        slhTs[slhN] = ts;
        slhN++;
        slhLastTs = ts;
    }

    /**
     * The per-slot decode sparklines (web slotHist + Sparkline): one traced
     * path pair per grid cell, into the column paths keyed by the cell's
     * slot number (the same key the ring stores). Y scale: the window's
     * auto-range with 10 % headroom on both sides (the web uPlot auto-range
     * the compact Sparkline rides); a flat series centres with a small
     * absolute margin instead; an all-gap column traces nothing (web: a
     * null series leaves the plate empty). Runs on the snapshot/tick path
     * (rebuildCharts) — never in draw, and the paths allocate once.
     */
    public void traceSparks(double from, double anchor) {
        if (slCells <= 0 || sgH <= 0f) {
            return;
        }
        float cellX0 = sgX + geo.innerPad;
        for (int c = 0; c < slCells; c++) {
            int col = slCellNum[c];
            Path line = slhLine[col];
            if (line == null) {
                line = slhLine[col] = new Path();
                slhFill[col] = new Path();
            }
            // scale over the VISIBLE window only (same rule as the speed
            // charts: points past the edge are clipped at draw time)
            double lo = Double.MAX_VALUE;
            double hi = -Double.MAX_VALUE;
            boolean any = false;
            for (int j = 0; j < slhN; j++) {
                double ts = slhTs[j];
                if (ts < from || ts > anchor) {
                    continue;
                }
                double v = slhVals[j * SLH_COLS + col];
                if (Double.isNaN(v)) {
                    continue;
                }
                any = true;
                if (v < lo) {
                    lo = v;
                }
                if (v > hi) {
                    hi = v;
                }
            }
            if (!any) {
                line.reset();
                slhFill[col].reset();
                continue;
            }
            // cell placement as the grid draw, the spark box pinned to the
            // plate bottom (web .slot-spark: margin-top auto)
            float x = cellX0 + (c % slCols) * (slCellW + slGap);
            float y = slGridTop + (c / slCols) * (slCellH + slGap);
            float left = x + slPadX;
            float w = slCellW - 2 * slPadX;
            float top = y + slCellH - slPadY - slSparkH;
            double span = hi - lo;
            if (span <= 0) {
                // flat series: uPlot centres a constant, a zero span would
                // divide by zero
                lo -= 0.5;
                span = 1.0;
            }
            double m = span * 0.1;
            lo -= m;
            span += 2 * m;
            Trace.series(line, slhFill[col], true, slhTs, slhN, slhVals,
                    SLH_COLS, col, from, w / 60f, left, top, slSparkH,
                    lo, span);
        }
    }

    /** Compose an alpha into a color (the facade's private helper, same
     *  four lines — a paint-level setAlpha would be reset by setColor). */
    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }
}