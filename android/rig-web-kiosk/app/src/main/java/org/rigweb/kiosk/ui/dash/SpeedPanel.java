package org.rigweb.kiosk.ui.dash;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The Strata · скорость card (refactor plan §4.2, wave A step 6): the
 * head badge, CtxBar, state chips, token ledger and the mini charts.
 * The shared data references (rings, series paths, layer arrays, the
 * dash state, the string holder) arrive through Inputs; every draw
 * resource (Paints, StringBuilder, theme, host services) arrives per
 * draw through the PanelCtx context (kiosk-perf 0.6.27 design §3.2), so
 * the same code runs on the main thread and on the bake worker. The
 * chart blit block is a separate seam ({@link #drawCharts}): after the
 * body bake it blits over the body bitmap, the inline path runs it
 * right after the card body — one order, both threads. The slide
 * mechanism stays with the facade: the GPU row blits through the same
 * helpers (one owner).
 */
public final class SpeedPanel {

    /** Immutable shared data references the panel draws with. */
    public static final class Inputs {
        public final Ring rAnsPlot;
        public final Ring rAnsMean;
        public final Ring rPrePlot;
        public final Ring rPcie;
        public final Ring rPcieMean;
        public final Path pAnsLine;
        public final Path pAnsFill;
        public final Path pAnsMeanLine;
        public final Path pPreLine;
        public final Path pPreFill;
        public final Path pPcieLine;
        public final Path pPcieFill;
        public final Path pPcieMeanLine;
        public final ChartLayer[] spdChrome;
        public final ChartLayer[] spdLegend;
        public final ChartLayer[] spdSeries;
        public final DashState dash;
        public final GpuPanel gpu;
        public final Strings strings;

        public Inputs(Ring rAnsPlot, Ring rAnsMean, Ring rPrePlot,
                      Ring rPcie, Ring rPcieMean, Path pAnsLine,
                      Path pAnsFill, Path pAnsMeanLine, Path pPreLine,
                      Path pPreFill, Path pPcieLine, Path pPcieFill,
                      Path pPcieMeanLine, ChartLayer[] spdChrome,
                      ChartLayer[] spdLegend, ChartLayer[] spdSeries,
                      DashState dash, GpuPanel gpu, Strings strings) {
            this.rAnsPlot = rAnsPlot;
            this.rAnsMean = rAnsMean;
            this.rPrePlot = rPrePlot;
            this.rPcie = rPcie;
            this.rPcieMean = rPcieMean;
            this.pAnsLine = pAnsLine;
            this.pAnsFill = pAnsFill;
            this.pAnsMeanLine = pAnsMeanLine;
            this.pPreLine = pPreLine;
            this.pPreFill = pPreFill;
            this.pPcieLine = pPcieLine;
            this.pPcieFill = pPcieFill;
            this.pPcieMeanLine = pPcieMeanLine;
            this.spdChrome = spdChrome;
            this.spdLegend = spdLegend;
            this.spdSeries = spdSeries;
            this.dash = dash;
            this.gpu = gpu;
            this.strings = strings;
        }
    }

    /** The speed card's string resources: the facade reads them once in
     *  its constructor into this holder (the panel keeps the reference,
     *  the fields are filled after construction). */
    public static final class Strings {
        public String lblStrataSpeed;
        public String lblCtx;
        public String tokOutput;
        public String tokInput;
        public String tokCache;
        public String tokRequests;
        public String chipIdle;
        public String chipQueued;
        public String chipReading;
        public String chipThinking;
        public String chipGenerating;
        public String chipError;
        public String chipLive;
        public String lgAnswer;
        public String lgMeanToks;
        public String lgPrefill;
        public String lgMeanMib;
        public String lgPcie;
    }

    private final Inputs in;
    private final Ring rAnsPlot;
    private final Ring rAnsMean;
    private final Ring rPrePlot;
    private final Ring rPcie;
    private final Ring rPcieMean;
    private final Path pAnsLine;
    private final Path pAnsFill;
    private final Path pAnsMeanLine;
    private final Path pPreLine;
    private final Path pPreFill;
    private final Path pPcieLine;
    private final Path pPcieFill;
    private final Path pPcieMeanLine;
    private final ChartLayer[] spdChrome;
    private final ChartLayer[] spdLegend;
    private final ChartLayer[] spdSeries;
    private final DashState dash;
    private final GpuPanel gpu;
    private final Strings strings;

    // card interior geometry (panel-owned, refreshed by compute)
    private float spdHeadY;
    private float spdBodyTop;
    private float ctxHeadY;
    private float ctxBarY;
    private float ctxBarH;
    private float tokY;
    private float tokF;
    private float tokBgPadX;
    private float tokBgPadY;
    private final RectF tokBgRect = new RectF();
    private float chipsCY;
    private float chipsH;
    private float spdChartTop;
    private float spdChartBot;
    private int spdChartN = 2;
    private final float[] spdChartX = new float[3];
    private final float[] spdChartW = new float[3];
    private final float[] spdPlotTop = new float[3];
    private final float[] spdPlotH = new float[3];
    private float pxPerSecSpd;
    private float spdLegendRowH;
    private float spdAxisF;
    private float spdLegendF;

    // layout inputs refreshed by compute (the facade recomputes them in
    // computeLayout before calling in)
    private float spdX;
    private float spdY;
    private float spdW;
    private float spdH;
    private float innerPad;
    private float fLabel;
    private float fTiny;
    private float fLegend;
    private float u;
    private float chartLegPad;
    private float axisGutterW;
    private float cardR;
    private float borderW;

    public SpeedPanel(Inputs in) {
        this.in = in;
        rAnsPlot = in.rAnsPlot;
        rAnsMean = in.rAnsMean;
        rPrePlot = in.rPrePlot;
        rPcie = in.rPcie;
        rPcieMean = in.rPcieMean;
        pAnsLine = in.pAnsLine;
        pAnsFill = in.pAnsFill;
        pAnsMeanLine = in.pAnsMeanLine;
        pPreLine = in.pPreLine;
        pPreFill = in.pPreFill;
        pPcieLine = in.pPcieLine;
        pPcieFill = in.pPcieFill;
        pPcieMeanLine = in.pPcieMeanLine;
        spdChrome = in.spdChrome;
        spdLegend = in.spdLegend;
        spdSeries = in.spdSeries;
        dash = in.dash;
        gpu = in.gpu;
        strings = in.strings;
    }

    /** Facade accessors: the bake worker (kiosk-perf iteration 3) and the
     *  eco-mode frame skip read the chart numbers through these. */
    public float pxPerSecSpd() {
        return pxPerSecSpd;
    }

    public float plotHAt(int i) {
        return spdPlotH[i];
    }

    public float chartWAt(int i) {
        return spdChartW[i];
    }

    /** Plot left edge of chart i — the exact value the old inline bake
     *  used for its translate; the worker reproduces it so the baked
     *  pixels stay bit-identical (kiosk-perf iteration 3). */
    public float plotXAt(int i) {
        return spdChartX[i] + axisGutterW;
    }

    public int chartN() {
        return spdChartN;
    }

    /** The full inline pass: card body + chart blits, in the original
     *  order (transition frames, fixtures, today's steady state until
     *  the body bake lands). */
    public void draw(Canvas canvas, PanelCtx ctx, Snapshot s, long nowMs) {
        drawSpeedCard(canvas, ctx, s, nowMs, true);
    }

    /** The body-only pass (0.6.27 §3.1): everything except the chart
     *  blits — what the bake worker rasterizes into the body bitmap. */
    public void drawCardBody(Canvas canvas, PanelCtx ctx, Snapshot s,
                             long nowMs) {
        drawSpeedCard(canvas, ctx, s, nowMs, false);
    }

    /** Strata · скорость card interior: badge, CtxBar, chips, tok line,
     *  charts. The rect (spdX/spdY/spdW/spdH) and the type/pad scalars
     *  arrive from the facade layout; the panel owns the interior. */
    public void compute(PanelCtx ctx, float spdX, float spdY, float spdW,
                        float spdH, float innerPad, float fLabel,
                        float fTiny, float fLegend, float u,
                        float chartLegPad, float axisGutterW, float cardR,
                        float borderW) {
        Paint pText = ctx.pText();
        this.spdX = spdX;
        this.spdY = spdY;
        this.spdW = spdW;
        this.spdH = spdH;
        this.innerPad = innerPad;
        this.fLabel = fLabel;
        this.fTiny = fTiny;
        this.fLegend = fLegend;
        this.u = u;
        this.chartLegPad = chartLegPad;
        this.axisGutterW = axisGutterW;
        this.cardR = cardR;
        this.borderW = borderW;
        // web hierarchy (styles.css: .card-head margin-bottom 8px, .task-chips
        // gap 8px / margin-bottom 6-10px, .hint 12.5px two-tone): the 7"
        // panel gets u-scaled air and larger chip/ledger type so the stack
        // stops reading as a smear (user: «текст слипается»)
        spdHeadY = spdY + innerPad + fLabel * 0.85f;
        spdBodyTop = spdHeadY + Math.max(6f, 8f * u);

        ctxHeadY = spdBodyTop + fLabel * 0.8f;
        ctxBarH = Math.max(6f, 8f * u);
        // air from and to the ctx bar (user: «текст прилипает к бару»):
        // the head text keeps ~9u above the bar, the next row ~10u below
        // +2u over the old max(7, 9u) (user decision 2026-12-20, second
        // note): the ctx label and the bar must not merge at tablet scale
        // +2 more (user 2026-12-21: the right-aligned digits still read
        // «впритык» over the track) — the chart below is bottom-anchored
        // and absorbs the shift, nothing clips
        ctxBarY = ctxHeadY + Math.max(11f, 13f * u);
        float bodyTop2 = ctxBarY + ctxBarH + Math.max(8f, 10f * u);

        // chip height from the REAL chip font metrics (descender-safe on
        // API 19 Noto Sans, user report 2026-12-20), never below the old
        // fixed box so accepted layouts stay identical where they fit
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.regular());
        chipsH = Math.max(17f, Math.max(21f * u,
                Draw.chipH(pText, Math.max(3f * u, 3f), borderW)));
        chipsCY = bodyTop2 + chipsH / 2f;
        float bodyTop3 = bodyTop2 + chipsH + Math.max(5f, 7f * u);

        tokF = fLabel * 0.9f;
        // ledger band (web div.hint.tok-hints: raised --card-2 surface,
        // 2x9 px pad, 6 px radius, no border) — the kiosk band keeps the
        // same idea at u-scale with its own air above/below so the row
        // reads as one block (user: «немножко выделить», «не слипается»)
        tokBgPadX = Math.max(7f, 9f * u);
        tokBgPadY = Math.max(2f, 3f * u);
        tokY = bodyTop3 + tokBgPadY + tokF * 0.8f;
        tokBgRect.set(spdX + innerPad, bodyTop3, spdX + spdW - innerPad,
                tokY + tokF * 0.28f + tokBgPadY);
        float bodyTop4 = tokY + tokF * 0.28f + tokBgPadY + Math.max(5f, 7f * u);

        spdChartTop = bodyTop4;
        spdChartBot = spdY + spdH - innerPad;
        spdLegendRowH = fLegend + Math.max(2f, 3f * u);
        computeCharts();
    }

    /**
     * Speed-card chart geometry: the n columns (2, or 3 with the PCIe
     * column when the card reports it), each capped at the web 16:9 ratio;
     * the free height the cap leaves goes to the legend rows and the axis
     * type bump, and the plot rects center what is left.
     */
    public void computeCharts() {
        int n;
        float ix = spdX + innerPad;
        float iw = spdW - 2 * innerPad;
        float cg = Math.max(14f, 22f * u);
        float legendPad = chartLegPad + Math.max(2f, 3f * u);
        spdChartN = n = gpu.lastPcieOk() ? 3 : 2;
        float cw = (iw - (n - 1) * cg) / n;
        float capH = cw * 0.5625f;
        int legendReserve = 2;
        float baseRowH = fLegend + Math.max(2f, 3f * u);
        float top0 = spdChartTop + legendReserve * baseRowH + legendPad;
        float availH = spdChartBot - top0;
        float plotH = Math.min(availH, capH);
        float freeMax = Math.max(0f, availH - plotH);
        float bump = Math.min(2f, Math.max(1f, freeMax * 0.16f));
        spdAxisF = fTiny + bump;
        spdLegendF = fLegend + bump;
        spdLegendRowH = spdLegendF + Math.max(2f, 3f * u);
        top0 = spdChartTop + legendReserve * spdLegendRowH + legendPad;
        availH = spdChartBot - top0;
        plotH = Math.min(availH, capH);
        float freeH = Math.max(0f, availH - plotH);
        // the bottom tick label pokes 0.594 em below the plot bottom; when
        // the 16:9 cap leaves no free height the plot sits right on
        // spdChartBot and its «0» label crosses the card trim (E-4 3.3).
        // Lift the plot by the deficit so the poke always has room.
        float deficit = 0.6f * spdAxisF - freeH;
        if (deficit > 0f) {
            plotH = Math.max(20f, plotH - deficit);
            freeH = Math.max(0f, availH - plotH);
        }
        float plotTop = top0 + freeH * 0.5f;
        float plotHF = Math.max(20f, plotH);
        for (int i = 0; i < n; i++) {
            spdChartX[i] = ix + i * (cw + cg);
            spdChartW[i] = cw;
            spdPlotTop[i] = plotTop;
            spdPlotH[i] = plotHF;
        }
        pxPerSecSpd = (float) ((cw - axisGutterW) / dash.windowSec);
    }

    private void drawSpeedCard(Canvas canvas, PanelCtx ctx, Snapshot s,
                               long nowMs, boolean charts) {
        Theme theme = ctx.theme();
        Paint pBorder = ctx.pBorder();
        Paint pCard = ctx.pCard();
        StringBuilder sb1 = ctx.sb1();
        pBorder.setColor(theme.border);
        Draw.card(canvas, pCard, pBorder, spdX, spdY, spdW, spdH, cardR, borderW);
        // The head carries the served model name (user request
        // 2026-12-23) as an amber tail after «Strata · скорость»: the
        // name drops out entirely when the engine has none (down/
        // unknown). Title and tail share the facade head budget against
        // the badge pill (E-4 3.4); the amber tail gives way first
        // (ellipsis, then drop) when it does not fit. The badge text/tone
        // ride the context: the bake context carries the captured copies
        // (design §6.1), the main context the live dash state.
        sb1.setLength(0);
        String name = modelName(s);
        if (name != null) {
            sb1.append(" · ").append(name);
        }
        ctx.drawCardHeadTail(canvas, spdX, spdW, spdHeadY,
                strings.lblStrataSpeed, sb1, theme.warn,
                ctx.speedBadgeText(), ctx.speedBadgeTone());

        drawCtxBar(canvas, ctx, s);
        drawTaskChips(canvas, ctx, s, nowMs);
        drawTokHints(canvas, ctx, s);
        if (charts) {
            drawCharts(canvas, ctx);
        }
    }

    /**
     * The served model name the head title carries: monitor.model.id
     * (the loaded model) first, engine.model_id (the served id) second;
     * null when the engine has none (down / unknown / not loaded yet).
     * The snapshot owns both strings — the draw path only reads
     * references (zero allocations). */
    static String modelName(Snapshot s) {
        Snapshot.ModelInfo mi = s.model;
        if (mi != null && mi.id != null && mi.id.length() > 0) {
            return mi.id;
        }
        String id = s.engine.modelId;
        return (id != null && id.length() > 0) ? id : null;
    }

    /** CtxBar: how much of the context window the busiest request holds. */
    private void drawCtxBar(Canvas canvas, PanelCtx ctx, Snapshot s) {
        Theme theme = ctx.theme();
        Paint pText = ctx.pText();
        Paint pTrack = ctx.pTrack();
        Paint pFill = ctx.pFill();
        StringBuilder sb1 = ctx.sb1();
        pText.setColor(theme.textDim);
        pText.setTextSize(fLabel * 0.9f);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, strings.lblCtx, spdX + innerPad,
                Draw.baseline(pText, ctxHeadY));

        // ctxFill parity (derive.ts:187): on every busy slot
        // p = prompt_tokens ?? prompt_read ?? null, then the live op with
        // the same chain. The *Known flags restore the null-awareness the
        // kiosk contract loses by coercing null counters to 0 — without
        // them a slot whose counters are still null counted as 0 (the bar
        // emptied and the live fallback never ran; web shows the fill).
        // batch-K2 (charts unification): the context TOTAL rides the
        // server ring (engine.context — identical across devices); the
        // USED side stays poll-fed (the compact wire carries no prompt
        // counters), the documented remaining per-device item.
        HistoryPoint ring = ctx.ringLatest();
        double max = ring != null && !Double.isNaN(ring.ctxTokens)
                ? ring.ctxTokens : s.engine.context;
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
                continue; // web: no prompt counter at all -> slot does not count
            }
            double v = p + sl.generated;
            if (Double.isNaN(used) || v > used) {
                used = v;
            }
        }
        if (Double.isNaN(used) && liveActive(s.live)) {
            Snapshot.Live lv = s.live;
            long p = 0;
            boolean have = false;
            if (lv.promptTokensKnown) {
                p = lv.promptTokens;
                have = true;
            } else if (lv.promptReadKnown) {
                p = lv.promptRead;
                have = true;
            }
            // web: no prompt counter at all -> used stays null ("—")
            if (have) {
                used = p + lv.generated;
            }
        }
        double pct = (!Double.isNaN(used) && max > 0) ? used / max * 100.0
                : Double.NaN;

        sb1.setLength(0);
        if (Double.isNaN(used)) {
            sb1.append(Draw.DASH);
        } else {
            Draw.fmtCount(sb1, used);
            sb1.append(" / ");
            Draw.fmtCount(sb1, max);
            if (!Double.isNaN(pct)) {
                sb1.append(" (");
                Draw.fmtFixed(sb1, pct, 1);
                sb1.append(" %)");
            }
        }
        pText.setColor(theme.text);
        pText.setTextSize(fLabel);
        Draw.textRight(canvas, pText, sb1, spdX + spdW - innerPad,
                Draw.baseline(pText, ctxHeadY));

        // progress bar: accent, danger-solid at >= 90 % (CtxBar FULL)
        pTrack.setColor(theme.trackBg);
        pFill.setColor(!Double.isNaN(pct) && pct >= 90.0
                ? theme.errSolid : theme.accent);
        Draw.bar(canvas, pTrack, pFill, spdX + innerPad, ctxBarY,
                spdW - 2 * innerPad, ctxBarH,
                Double.isNaN(pct) ? -1f : (float) (pct / 100.0),
                ctxBarH / 2f, theme.border);
    }

    /** TaskChips row: the engine's own words, lit by the derived states. */
    private void drawTaskChips(Canvas canvas, PanelCtx ctx, Snapshot s,
                               long nowMs) {
        Theme theme = ctx.theme();
        StringBuilder sb1 = ctx.sb1();
        // batch-K2 (charts unification): once the server ring has answered,
        // the state counts ride its newest point (work.slots[] states —
        // identical across devices for the same ring point). The queued
        // and Error lamps, the idle decision and the think hold keep their
        // poll inputs: the compact wire carries no queue table and no
        // recent rows (documented remaining per-device items). Before the
        // first ring answer everything falls back to the poll (the old
        // effRequestState path, verbatim).
        HistoryPoint ring = ctx.ringLatest();
        int reading = 0;
        int generating = 0;
        int thinking = 0;
        if (ring != null) {
            reading = ring.slotReadCount;
            generating = ring.slotGenCount;
            thinking = ring.slotThinkCount;
        } else {
            // effective states (effRequestState): queued keeps its own state; the
            // slot-less live state is lent only to the tracked (newest admitted)
            // request
            double newestAdmitted = -1;   // admittedAt is a double epoch second
            int newestIdx = -1;
            Snapshot.RequestRow[] reqs = s.requests;
            for (int i = 0; i < reqs.length; i++) {
                if (reqs[i].admittedAt > newestAdmitted) {
                    newestAdmitted = reqs[i].admittedAt;
                    newestIdx = i;
                }
            }
            boolean opActive0 = liveActive(s.live);
            for (int i = 0; i < reqs.length; i++) {
                Snapshot.RequestRow r = reqs[i];
                String eff = r.state;
                if ("queued".equals(eff)) {
                    // keeps its own state
                } else if (i == newestIdx && r.slot < 0 && opActive0
                        && s.live != null) {
                    eff = s.live.state;
                }
                if ("reading".equals(eff)) {
                    reading++;
                } else if ("decoding".equals(eff) || "generating".equals(eff)) {
                    generating++;
                } else if ("thinking".equals(eff)) {
                    thinking++;
                }
            }
            if (thinking == 0 && reqs.length == 0 && opActive0
                    && s.live != null && "thinking".equals(s.live.phase)) {
                thinking = 1;   // the slot-less solo path names its phase in live
            }
        }
        boolean opActive = liveActive(s.live);
        boolean idle = s.engine.up && !opActive && s.requests.length == 0
                && s.queue.queued == 0;
        int inflight;
        if (ring != null && !Double.isNaN(ring.activeNow)) {
            inflight = (int) ring.activeNow;
        } else {
            inflight = s.queue.active > 0 ? s.queue.active : s.requests.length;
        }
        int slotCount = s.queue.slotsEffective > 0 ? s.queue.slotsEffective
                : (s.engine.parallel > 0 ? s.engine.parallel : s.slots.length);
        boolean solo = slotCount <= 1;
        // single frame tick (user A4 sync): the think-hold reads the same
        // wall-clock now as the chart edge and the stale counters — one
        // (lastSnapshot, now) pair per frame, no second clock read here
        long nowUp = nowMs;
        // ctx.thinkHoldUntil() is maintained by updateThinkHold() (snapshot
        // path); the draw path only reads it — drawing stays allocation-
        // and state-free.
        boolean thinkShown = thinking > 0 || nowUp < ctx.thinkHoldUntil();

        float x = spdX + innerPad;
        float rightX = spdX + spdW - innerPad;
        // web .state-chip: 14 px type, 7 px dot, 4x11 padding, 8 px gap
        float dotR = Math.max(2.5f, 3.2f * u);
        float chipGap = Math.max(7f, 9f * u);
        float padX = Math.max(8f, 10f * u);
        float h = chipsH;

        x = drawStateChip(canvas, ctx, x, rightX, strings.chipIdle, idle,
                theme.ok, dotR, chipGap, padX, h);
        sb1.setLength(0);
        sb1.append(strings.chipQueued);
        if (s.queue.queued > 0) {
            sb1.append(" ×").append(s.queue.queued);
        }
        x = drawStateChip(canvas, ctx, x, rightX, sb1, s.queue.queued > 0,
                theme.warn, dotR, chipGap, padX, h);
        sb1.setLength(0);
        sb1.append(strings.chipReading);
        if (reading > 1) {
            sb1.append(" ×").append(reading);
        }
        x = drawStateChip(canvas, ctx, x, rightX, sb1, reading > 0,
                theme.accent, dotR, chipGap, padX, h);
        sb1.setLength(0);
        sb1.append(strings.chipThinking);
        if (thinkShown && ctx.thinkHoldSlot() >= 0) {
            sb1.append(" · S").append(ctx.thinkHoldSlot());
        }
        x = drawStateChip(canvas, ctx, x, rightX, sb1, thinkShown, theme.cyan,
                dotR, chipGap, padX, h);
        sb1.setLength(0);
        sb1.append(strings.chipGenerating);
        if (generating > 1) {
            sb1.append(" ×").append(generating);
        }
        x = drawStateChip(canvas, ctx, x, rightX, sb1, generating > 0,
                theme.ok, dotR, chipGap, padX, h);
        // Error lamp (A-14): monitor.recent rows that finished with an
        // error in the last 120 s (ctx.errors120() > 0). Like on the web it
        // is an independent lamp — no priority interaction with the state
        // chips.
        x = drawStateChip(canvas, ctx, x, rightX, strings.chipError,
                ctx.errors120() > 0, theme.err, dotR, chipGap, padX, h);
        if (!solo) {
            sb1.setLength(0);
            sb1.append(strings.chipLive).append(": ").append(inflight);
            x = drawStateChip(canvas, ctx, x, rightX, sb1, inflight > 0,
                    theme.warn, dotR, chipGap, padX, h);
        }
    }

    /**
     * One state chip (styles.css .state-chip): dot + text, border/text/dot
     * in the state color when ON, dim when OFF. Returns the x after the
     * chip; chips past {@code rightX} are skipped (kiosk fixed row).
     */
    private float drawStateChip(Canvas canvas, PanelCtx ctx, float x,
                                float rightX, CharSequence text, boolean on,
                                int color, float dotR, float gap, float padX,
                                float h) {
        Theme theme = ctx.theme();
        Paint pText = ctx.pText();
        Paint pFill = ctx.pFill();
        Paint pBorder = ctx.pBorder();
        Paint pDot = ctx.pDot();
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.regular());
        float tw = pText.measureText(text, 0, text.length());
        // +2u chip width (user 2026-12-20: the text must not ride onto the
        // border), split symmetrically: +1u left margin, +1u right margin
        // (the content shifts 1u right; the drop rule keeps the new width)
        float w = 2 * padX + 2 * dotR + gap + tw + 2f * u;
        if (x + w > rightX) {
            return x;
        }
        float cy = chipsCY;
        float r = Draw.chipRadius(h, u);
        if (on) {
            pFill.setColor(Draw.withAlpha(color, 0x14));
            Draw.roundRect(canvas, pFill, x, cy - h / 2f, x + w, cy + h / 2f,
                    r, r);
            pBorder.setColor(Draw.withAlpha(color, 0x80));
            pText.setColor(color);
            pDot.setColor(color);
        } else {
            pBorder.setColor(theme.border);
            pText.setColor(theme.textDim);
            pDot.setColor(Draw.withAlpha(theme.textDim, 0x60));
        }
        pBorder.setStrokeWidth(borderW);
        Draw.roundRect(canvas, pBorder, x + borderW / 2f, cy - h / 2f + borderW / 2f,
                x + w - borderW / 2f, cy + h / 2f - borderW / 2f, r, r);
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        float dotCx = x + padX + u + dotR;   // +1u: symmetric widening
        canvas.drawCircle(dotCx, cy, dotR, pDot);
        Draw.text(canvas, pText, text, dotCx + dotR + gap,
                Draw.baselineOptical(pText, cy));
        return x + w + gap;
    }

    /** Engine IO ledger line: output / input / cache / requests. */
    private void drawTokHints(Canvas canvas, PanelCtx ctx, Snapshot s) {
        Theme theme = ctx.theme();
        Paint pText = ctx.pText();
        Paint pSoftFill = ctx.pSoftFill();
        // raised band behind the ledger (theme.card2 == web --card-2)
        pSoftFill.setColor(theme.card2);
        canvas.drawRoundRect(tokBgRect, Math.max(4f, 6f * u),
                Math.max(4f, 6f * u), pSoftFill);
        float x = spdX + innerPad + tokBgPadX;
        float y = tokY;
        pText.setTextSize(tokF);
        pText.setTypeface(ScreenFonts.regular());

        // word (amber) + value (text) + separator, drawn in run
        x = drawTokRun(canvas, ctx, x, y, strings.tokOutput, s.rates != null
                ? s.rates.outputTokensServerCounter : Double.NaN);
        x = drawTokSep(canvas, ctx, x, y);
        x = drawTokRun(canvas, ctx, x, y, strings.tokInput,
                s.totals != null ? s.totals.promptTokens : 0);
        x = drawTokSep(canvas, ctx, x, y);
        x = drawTokRun(canvas, ctx, x, y, strings.tokCache, tokCacheSum(s));
        x = drawTokSep(canvas, ctx, x, y);
        drawTokRun(canvas, ctx, x, y, strings.tokRequests,
                s.totals != null ? s.totals.requests : 0);
    }

    private double tokCacheSum(Snapshot s) {
        // cache is summed only when every slot reports it — a partial sum
        // must not read as the whole (Dashboard.tsx tokCache); the kiosk
        // contract carries held_tokens as a plain long (0 when missing)
        Snapshot.Slot[] slots = s.slots;
        if (slots.length == 0) {
            return Double.NaN;
        }
        double sum = 0;
        for (int i = 0; i < slots.length; i++) {
            sum += slots[i].heldTokens;
        }
        return sum;
    }

    private float drawTokRun(Canvas canvas, PanelCtx ctx, float x, float y,
                             String word, double value) {
        Theme theme = ctx.theme();
        Paint pText = ctx.pText();
        StringBuilder sb1 = ctx.sb1();
        pText.setColor(theme.warn);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, word, x, y);
        x += pText.measureText(word) + 4f * u;
        sb1.setLength(0);
        Draw.fmtCount(sb1, value);
        pText.setColor(theme.text);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, sb1, x, y);
        return x + pText.measureText(sb1, 0, sb1.length());
    }

    private float drawTokSep(Canvas canvas, PanelCtx ctx, float x, float y) {
        Theme theme = ctx.theme();
        Paint pText = ctx.pText();
        pText.setColor(theme.textFaint);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, "  ·  ", x, y);
        return x + pText.measureText("  ·  ");
    }

    /** The three (or two) speed mini charts with stacked legends — legend,
     *  chrome and series as offscreen-layer blits (see blitSpeedChart).
     *  The live chart block: after the body bake (0.6.27 §3.1) it blits
     *  over the body bitmap; the inline path runs it right after the card
     *  body — the same order as before. */
    public void drawCharts(Canvas canvas, PanelCtx ctx) {
        Theme theme = ctx.theme();
        // answer: raw + 30 s mean
        blitSpeedChart(canvas, ctx, 0, dash.ansYMax, pAnsFill, pAnsLine,
                ctx.fillGreen(), theme.ok, pAnsMeanLine, theme.warn);
        // prefill
        blitSpeedChart(canvas, ctx, 1, dash.preYMax, pPreFill, pPreLine,
                ctx.fillCyan(), theme.cyan, null, 0);
        // pcie io (only where a card has a throughput source)
        if (spdChartN == 3) {
            blitSpeedChart(canvas, ctx, 2, dash.pcieYMax, pPcieFill,
                    pPcieLine, ctx.fillCyan(), theme.cyan, pPcieMeanLine,
                    theme.warn);
        }
    }

    /** One speed chart cell: legend strip, y-axis chrome and series, each
     *  a layer blit. Bakes run lazily on their trigger state (geometry via
     *  ctx.layersDirty(), data via ChartLayer.valid, chrome additionally on
     *  a y-range change), so the steady-state frame only blits. */
    private void blitSpeedChart(Canvas canvas, PanelCtx ctx, int i,
                                double yMax, Path fill, Path line,
                                int fillCol, int lineCol, Path mean,
                                int meanCol) {
        float x = spdChartX[i];
        float cw = spdChartW[i];
        float plotX = x + axisGutterW;
        float plotW = cw - axisGutterW;
        float plotY = spdPlotTop[i];
        float plotH = spdPlotH[i];
        blitSpeedLegend(canvas, ctx, i);
        ctx.blitChromeLayer(canvas, spdChrome, i, x, plotY - chartLegPad, cw,
                plotH + 2 * chartLegPad, plotX, plotY, plotW, plotH, 0.0,
                yMax, spdAxisF, true);
        ctx.blitPlainSeries(canvas, spdSeries, i, plotX, plotY, plotW,
                plotH, pxPerSecSpd, fill, line, fillCol, lineCol, mean,
                meanCol);
    }

    /** Legend strip layer of one speed chart: the stacked rows above the
     *  plot (swatch + label + live value), rebaked per snapshot. */
    private void blitSpeedLegend(Canvas canvas, PanelCtx ctx, int i) {
        // +0.25 em tail: the second row's baseline sits at yTop + font, so
        // its descender ink reaches 1.244 em below the row top while the old
        // 2-row bitmap ended at 1.0 em + the row gap — the «р» of «среднее»
        // got cropped (E-4 3.1). The tail stays far above the chart top
        // (legendPad separates the bitmap from the chrome layer).
        float legendH = 2 * spdLegendRowH + 0.25f * spdLegendF;
        if (!ctx.rectVisible(spdChartTop, legendH)) {
            return;
        }
        ChartLayer lg = ChartLayer.at(spdLegend, i, Math.round(spdChartW[i]),
                Math.round(legendH));
        if (!lg.valid || ctx.layersDirty()) {
            bakeSpeedLegend(ctx, lg, i);
            lg.valid = true;
        }
        canvas.drawBitmap(lg.bmp, spdChartX[i], spdChartTop, null);
    }

    /** Bakes one speed chart's legend rows into its layer canvas. */
    private void bakeSpeedLegend(PanelCtx ctx, ChartLayer lg, int i) {
        Theme theme = ctx.theme();
        lg.clear();
        Canvas c = lg.cnv;
        c.save();
        c.translate(-spdChartX[i], -spdChartTop);
        if (i == 0) {
            ctx.drawLegendChip(c, spdChartX[0], spdChartTop, theme.ok,
                    strings.lgAnswer, Ring.lastVal(rAnsPlot), 1, spdLegendF);
            ctx.drawLegendChip(c, spdChartX[0],
                    spdChartTop + spdLegendRowH, theme.warn,
                    strings.lgMeanToks, Ring.lastVal(rAnsMean), 1, spdLegendF);
        } else if (i == 1) {
            ctx.drawLegendChip(c, spdChartX[1], spdChartTop, theme.cyan,
                    strings.lgPrefill, Ring.lastVal(rPrePlot), 0, spdLegendF);
        } else {
            ctx.drawLegendChip(c, spdChartX[2], spdChartTop, theme.cyan,
                    strings.lgPcie, Ring.lastVal(rPcie), 0, spdLegendF);
            ctx.drawLegendChip(c, spdChartX[2],
                    spdChartTop + spdLegendRowH, theme.warn,
                    strings.lgMeanMib, Ring.lastVal(rPcieMean), 0, spdLegendF);
        }
        c.restore();
    }

    /** Live operation flag (== MonitorView liveActive): a state that is
     *  neither null nor idle nor unloaded. */
    private static boolean liveActive(Snapshot.Live live) {
        String st = live != null ? live.state : null;
        return st != null && !"idle".equals(st) && !"unloaded".equals(st);
    }
}
