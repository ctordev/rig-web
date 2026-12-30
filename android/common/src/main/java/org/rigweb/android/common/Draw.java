package org.rigweb.android.common;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/**
 * Shared drawing primitives for the kiosk screens (MonitorView,
 * StrataMonitorView): rounded cards, bars, the GPU side-bar icons, status
 * pills, outlined state chips, legend markers, text placement and
 * zero-allocation number formatting.
 *
 * Rules (ARCHITECTURE «Рендеринг», REQUIREMENTS 1.6):
 * - every method takes PRECOMPUTED geometry and reusable Paint/StringBuilder
 *   parameters — no allocation and no layout computation inside;
 * - HW-canvas friendly primitives only: drawRect/drawRoundRect/drawLine/
 *   drawText/drawPath. No shadow layers, no MaskFilter/BlurMaskFilter, no
 *   saveLayer, no Xfermode — those would force a software layer;
 * - text is drawn from reusable StringBuilders via drawText(CharSequence) —
 *   never converted to String per frame.
 */
public final class Draw {

    /** Stand-in for a missing sensor reading (NaN / null). The ui-layer
     *  twin of StatsMath.DASH (the net layer stays android-free for the
     *  JVM tests, hence the duplication): change one, change the other. */
    public static final String DASH = "\u2014";

    private static final long[] POW10 = {
            1L, 10L, 100L, 1000L, 10000L, 100000L, 1000000L,
    };

    /**
     * API-19-safe rounded rect: the 7-float Canvas.drawRoundRect overload
     * requires API 21, the RectF overload exists since API 1. The scratch
     * is per-thread (kiosk-perf cycle 1 race fix): the bake worker
     * rasterizes card bodies into bitmaps while the UI thread draws the
     * screen, and both go through here — one shared RectF let a worker
     * rewrite the bounds between set() and drawRoundRect(). One object
     * per thread keeps the draw path allocation-free.
     */
    private static final ThreadLocal<RectF> sRound =
            new ThreadLocal<RectF>() {
                @Override
                protected RectF initialValue() {
                    return new RectF();
                }
            };

    public static void roundRect(Canvas c, Paint p,
                                 float left, float top, float right, float bottom,
                                 float rx, float ry) {
        RectF r = sRound.get();
        r.set(left, top, right, bottom);
        c.drawRoundRect(r, rx, ry, p);
    }

    /** Alpha-composed copy of a color (kiosk-perf cycle 2 dedup: seven
     *  identical private copies lived in the dash and strata panels). */
    public static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private Draw() {
    }

    // ----------------------------------------------------------------- text

    /** Baseline y for text of paint {@code p} vertically centered on {@code cy}. */
    public static float baseline(Paint p, float cy) {
        return cy - (p.ascent() + p.descent()) / 2f;
    }

    /**
     * Optical vertical centering for pill/chip text: baseline y that
     * centers the VISIBLE ink on {@code cy}, CONSTANT for every string —
     * neighbouring chips in one row must share a single baseline line (the
     * earlier per-word descender detection split the row, user report
     * 2026-12-20).
     *
     * <p>baseline = cy + (capH - 0.5 * descent) / 2 with capH =
     * 0.72 * textSize. capH is a constant because API 19 has no
     * getCapHeight: 0.72 em is the Noto Sans cap height (calibrated on
     * the tablet 2026-12-20); a typeface change needs a re-calibration.
     *
     * <p>The 0.5 factor on descent splits the difference between the two
     * word classes: with the full descent (s=1) descending words center
     * but cap-only words ride high by ~descent/2; with none (s=0, plain
     * band center) the opposite happens. s=0.5 keeps BOTH classes within
     * ~descent/4 of the box center (tablet pixel check 2026-12-20:
     * <= 2 px top-vs-bottom on 10 px and 15 px type), and chipH adds
     * padV + borderW per side so the descender bottom stays >= padV off
     * the frame.
     */
    public static float baselineOptical(Paint p, float cy) {
        float capH = 0.72f * p.getTextSize();
        return cy + (capH - 0.5f * p.descent()) / 2f;
    }

    /**
     * Pill/chip height from the text paint's REAL font metrics: the ink
     * band (ascent..descent) plus an explicit clear pad on each side, so
     * descenders keep off the frame on every device. The old fixed ratios
     * (fontSize * 1.7..1.8) under-counted descent on the API 19 tablet
     * (Noto Sans metrics differ from the emulator's) — user report
     * 2026-12-20. padV is the ink-to-edge clearance; borderW is added per
     * side because a stroked border eats into the box.
     */
    public static float chipH(Paint text, float padV, float borderW) {
        return (text.descent() - text.ascent()) + 2f * (padV + borderW);
    }

    /** Draws {@code s} with its left edge at x, baseline at y. */
    public static void text(Canvas c, Paint p, CharSequence s, float x, float y) {
        // Indexed overload: the only drawText accepting a CharSequence.
        c.drawText(s, 0, s.length(), x, y, p);
    }

    /** Draws {@code s} right-aligned: its right edge sits at {@code xRight}. */
    public static void textRight(Canvas c, Paint p, CharSequence s, float xRight, float y) {
        float w = p.measureText(s, 0, s.length());
        c.drawText(s, 0, s.length(), xRight - w, y, p);
    }

    /** Draws {@code s} horizontally centered on {@code cx}, baseline at y. */
    public static void textCenter(Canvas c, Paint p, CharSequence s, float cx, float y) {
        float w = p.measureText(s, 0, s.length());
        c.drawText(s, 0, s.length(), cx - w / 2f, y, p);
    }

    // ---------------------------------------------------------------- cards

    /**
     * Rounded card: filled body + optional thin inset border (no shadows —
     * HW-canvas constraint; contrast comes from the border).
     */
    public static void card(Canvas c, Paint fill, Paint border,
                            float x, float y, float w, float h,
                            float radius, float borderWidth) {
        Draw.roundRect(c, fill, x, y, x + w, y + h, radius, radius);
        if (border != null && borderWidth > 0f) {
            float hw = borderWidth / 2f;
            Draw.roundRect(c, border, x + hw, y + hw, x + w - hw, y + h - hw, radius, radius);
        }
    }

    // ----------------------------------------------------------------- bars

    /**
     * Horizontal bar: track + fill for {@code frac} clamped to [0, 1].
     * The fill is skipped entirely at ~zero so idle bars stay clean.
     */
    /** Scratch stroke paint for the bar outline (per-thread scratch, like
     *  {@link #sRound}: the bake worker and the UI thread both draw bars). */
    private static final ThreadLocal<Paint> sBarStroke =
            new ThreadLocal<Paint>() {
                @Override
                protected Paint initialValue() {
                    return new Paint(Paint.ANTI_ALIAS_FLAG);
                }
            };

    public static void bar(Canvas c, Paint track, Paint fill,
                           float x, float y, float w, float h,
                           float frac, float radius) {
        bar(c, track, fill, x, y, w, h, frac, radius, 0);
    }

    /** The same bar with an optional barely-visible outline around the
     *  track (strokeCol 0 = none). User decision 2026-12-21: the outline
     *  reads the border token (user correction 2026-12-21: borderSoft
     *  sits 1–3 steps from the track in both themes and read as no
     *  outline at all; border gives a barely-visible edge that is
     *  actually there). */
    public static void bar(Canvas c, Paint track, Paint fill,
                           float x, float y, float w, float h,
                           float frac, float radius, int strokeCol) {
        Draw.roundRect(c, track, x, y, x + w, y + h, radius, radius);
        if (strokeCol != 0) {
            Paint st = sBarStroke.get();
            st.setColor(strokeCol);
            st.setStyle(Paint.Style.STROKE);
            st.setStrokeWidth(1f);
            Draw.roundRect(c, st, x, y, x + w, y + h, radius, radius);
        }
        float f = frac;
        if (f < 0f) {
            f = 0f;
        } else if (f > 1f) {
            f = 1f;
        }
        if (f > 0.004f) {
            Draw.roundRect(c, fill, x, y, x + w * f, y + h, radius, radius);
        }
    }

    /**
     * Vertical bar (the GPU card's memory / power side bars, Dashboard.tsx
     * GpuBar): track plus a fill growing from the BOTTOM for {@code frac}
     * clamped to [0, 1]. A missing sensor must read as an empty track, never
     * as a zero fill pretending to be data — the caller passes a negative
     * frac and nothing is drawn.
     */
    public static void vbar(Canvas c, Paint track, Paint fill,
                            float x, float yTop, float w, float h,
                            float frac, float radius) {
        vbar(c, track, fill, x, yTop, w, h, frac, radius, 0);
    }

    /** The same vertical bar with the optional barely-visible track
     *  outline (strokeCol 0 = none; see {@link #bar}). */
    public static void vbar(Canvas c, Paint track, Paint fill,
                            float x, float yTop, float w, float h,
                            float frac, float radius, int strokeCol) {
        Draw.roundRect(c, track, x, yTop, x + w, yTop + h, radius, radius);
        if (strokeCol != 0) {
            Paint st = sBarStroke.get();
            st.setColor(strokeCol);
            st.setStyle(Paint.Style.STROKE);
            st.setStrokeWidth(1f);
            Draw.roundRect(c, st, x, yTop, x + w, yTop + h,
                    radius, radius);
        }
        if (frac < 0f) {
            return;
        }
        float f = frac;
        if (f > 1f) {
            f = 1f;
        }
        if (f > 0.004f) {
            float fh = h * f;
            Draw.roundRect(c, fill, x, yTop + h - fh, x + w, yTop + h, radius, radius);
        }
    }

    // ---------------------------------------------------------------- icons
    // The GPU side bars carry an icon instead of a label (Dashboard.tsx
    // CHIP_ICON / BOLT_ICON, 16x16 viewBox). The unit paths are built once;
    // the scale transform keeps the draw allocation-free.

    private static final Path sChipIcon = new Path();
    private static final Path sBoltIcon = new Path();
    private static final Path sSunIcon = new Path();
    private static final Path sMoonIcon = new Path();
    private static final Path sBulbIcon = new Path();
    private static final Path sGearIcon = new Path();
    private static final Path sPersonIcon = new Path();
    /** Scratch oval for {@link Path#arcTo(RectF, float, float)} during
     *  the static path construction (the crescent and the bulb glass);
     *  kept off the draw path like {@link #sRound}. */
    private static final RectF sMoonArc = new RectF();

    /** API 19 has no Path.addRoundRect (API 21+): the rounded rect is
     *  built from lines and quads, which exist since API 1. */
    private static void addRoundRectPath(Path p, float x1, float y1,
                                         float x2, float y2, float r) {
        p.moveTo(x1 + r, y1);
        p.lineTo(x2 - r, y1);
        p.quadTo(x2, y1, x2, y1 + r);
        p.lineTo(x2, y2 - r);
        p.quadTo(x2, y2, x2 - r, y2);
        p.lineTo(x1 + r, y2);
        p.quadTo(x1, y2, x1, y2 - r);
        p.lineTo(x1, y1 + r);
        p.quadTo(x1, y1, x1 + r, y1);
        p.close();
    }

    static {
        // android.graphics.Path methods return void (not fluent like
        // Path2D): every segment is its own statement
        addRoundRectPath(sChipIcon, 4.5f, 4.5f, 11.5f, 11.5f, 1f);
        sChipIcon.moveTo(6.5f, 1.5f);
        sChipIcon.lineTo(6.5f, 4.5f);
        sChipIcon.moveTo(9.5f, 1.5f);
        sChipIcon.lineTo(9.5f, 4.5f);
        sChipIcon.moveTo(6.5f, 11.5f);
        sChipIcon.lineTo(6.5f, 14.5f);
        sChipIcon.moveTo(9.5f, 11.5f);
        sChipIcon.lineTo(9.5f, 14.5f);
        sChipIcon.moveTo(1.5f, 6.5f);
        sChipIcon.lineTo(4.5f, 6.5f);
        sChipIcon.moveTo(1.5f, 9.5f);
        sChipIcon.lineTo(4.5f, 9.5f);
        sChipIcon.moveTo(11.5f, 6.5f);
        sChipIcon.lineTo(14.5f, 6.5f);
        sChipIcon.moveTo(11.5f, 9.5f);
        sChipIcon.lineTo(14.5f, 9.5f);
        sBoltIcon.moveTo(9.5f, 1f);
        sBoltIcon.lineTo(3.5f, 9f);
        sBoltIcon.lineTo(7f, 9f);
        sBoltIcon.lineTo(6f, 15f);
        sBoltIcon.lineTo(12.5f, 6.5f);
        sBoltIcon.lineTo(9f, 6.5f);
        sBoltIcon.close();
        // Sun icon (quick-panel brightness glyph / switch-to-light
        // theme): stroked centre circle + eight rays, unit 16x16.
        sSunIcon.addCircle(8f, 8f, 3.1f, Path.Direction.CW);
        for (int k = 0; k < 8; k++) {
            double a = Math.PI / 4.0 * k;
            float cx = (float) Math.cos(a);
            float cy = (float) Math.sin(a);
            sSunIcon.moveTo(8f + cx * 4.8f, 8f + cy * 4.8f);
            sSunIcon.lineTo(8f + cx * 6.6f, 8f + cy * 6.6f);
        }
        // Moon icon (quick-panel switch-to-dark theme): the crescent is
        // ONE filled path — the outer arc and the concave bite arc meet
        // at the tips — so no background-coloured "bite" circle is
        // needed and the icon works on any backdrop. The angles come
        // from the two defining circles: outer centre (7.5, 8.5) r 5.6,
        // bite centre (10.3, 5.7) r 5.0; their intersection points are
        // (6.03, 3.10) and (12.90, 9.97).
        sMoonIcon.moveTo(6.03f, 3.1f);
        sMoonArc.set(1.9f, 2.9f, 13.1f, 14.1f);
        sMoonIcon.arcTo(sMoonArc, 254.8f, -239.6f);
        sMoonArc.set(5.3f, 0.7f, 15.3f, 10.7f);
        sMoonIcon.arcTo(sMoonArc, 58.6f, 152.7f);
        sMoonIcon.close();
        // Bulb icon (quick-panel brightness glyph, user 2026-12-21:
        // the slider's sun was confused with the theme button's sun):
        // the glass arc over the top, two neck lines and the screw
        // base — unit 16x16, stroked like the sun. The glass circle is
        // centre (8, 6.5) r 3.5; the neck lines meet it at 110°/70°
        // ((6.80, 9.79) and (9.20, 9.79)).
        sBulbIcon.moveTo(6.8f, 11.5f);
        sBulbIcon.lineTo(6.8f, 9.79f);
        sMoonArc.set(4.5f, 3.0f, 11.5f, 10.0f);
        sBulbIcon.arcTo(sMoonArc, 110f, 320f);
        sBulbIcon.lineTo(9.2f, 11.5f);
        sBulbIcon.moveTo(6.6f, 11.5f);
        sBulbIcon.lineTo(9.4f, 11.5f);
        sBulbIcon.moveTo(7.2f, 13.1f);
        sBulbIcon.lineTo(8.8f, 13.1f);
        // Gear icon (the dashboard settings chip, K14 #56b): toothed
        // rim + hub hole — distinct from the sun (gapped rays) by the
        // teeth touching the rim and the centre hole. Unit 16x16,
        // stroked like the sun.
        sGearIcon.addCircle(8f, 8f, 5f, Path.Direction.CW);
        sGearIcon.addCircle(8f, 8f, 1.8f, Path.Direction.CW);
        for (int k = 0; k < 8; k++) {
            double a = Math.PI / 4.0 * k;
            float cx = (float) Math.cos(a);
            float cy = (float) Math.sin(a);
            sGearIcon.moveTo(8f + cx * 5f, 8f + cy * 5f);
            sGearIcon.lineTo(8f + cx * 7.2f, 8f + cy * 7.2f);
        }
        // Person icon (K22 auth chip, web AuthChip.tsx person svg):
        // the 24x24 viewBox geometry scaled into the 16x16 unit grid
        // (factor 2/3) — head circle centre (8, 5.33) r 2.67, shoulder
        // arc M(2.67, 14) C(2.67, 11.33)(5.07, 9.67)(8, 9.67)
        // C(10.93, 9.67)(13.33, 11.33)(13.33, 14), stroked with round
        // caps like the web (stroke 1.8/24 -> 1.2 unit).
        sPersonIcon.addCircle(8f, 5.33f, 2.67f, Path.Direction.CW);
        sPersonIcon.moveTo(2.67f, 14f);
        sPersonIcon.cubicTo(2.67f, 11.33f, 5.07f, 9.67f, 8f, 9.67f);
        sPersonIcon.cubicTo(10.93f, 9.67f, 13.33f, 11.33f, 13.33f, 14f);
    }

    /** Chip icon (memory bar): stroked square with pin ticks, unit 16x16.
     *  The paint's style and stroke width are restored afterwards — the
     *  caller keeps using the same paint for the bar fill right after. */
    public static void iconChip(Canvas c, Paint p, float cx, float cy, float size) {
        float s = size / 16f;
        Paint.Style prevStyle = p.getStyle();
        float prevW = p.getStrokeWidth();
        c.save();
        c.translate(cx - size / 2f, cy - size / 2f);
        c.scale(s, s);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.3f / s);
        c.drawPath(sChipIcon, p);
        c.restore();
        p.setStyle(prevStyle);
        p.setStrokeWidth(prevW);
    }

    /** Bolt icon (power bar): filled lightning, unit 16x16 (paint restored,
     *  as in iconChip). */
    public static void iconBolt(Canvas c, Paint p, float cx, float cy, float size) {
        float s = size / 16f;
        Paint.Style prevStyle = p.getStyle();
        float prevW = p.getStrokeWidth();
        c.save();
        c.translate(cx - size / 2f, cy - size / 2f);
        c.scale(s, s);
        p.setStyle(Paint.Style.FILL);
        c.drawPath(sBoltIcon, p);
        c.restore();
        p.setStyle(prevStyle);
        p.setStrokeWidth(prevW);
    }

    /** Sun icon (quick-panel brightness glyph / switch-to-light theme):
     *  stroked centre circle + eight rays, unit 16x16 (paint restored,
     *  as iconChip). */
    public static void iconSun(Canvas c, Paint p, float cx, float cy, float size) {
        float s = size / 16f;
        Paint.Style prevStyle = p.getStyle();
        float prevW = p.getStrokeWidth();
        c.save();
        c.translate(cx - size / 2f, cy - size / 2f);
        c.scale(s, s);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.3f / s);
        c.drawPath(sSunIcon, p);
        c.restore();
        p.setStyle(prevStyle);
        p.setStrokeWidth(prevW);
    }

    /** Bulb icon (quick-panel brightness glyph): stroked glass arc +
     *  neck + screw base, unit 16x16 (paint restored, as iconSun). */
    public static void iconBulb(Canvas c, Paint p, float cx, float cy, float size) {
        float s = size / 16f;
        Paint.Style prevStyle = p.getStyle();
        float prevW = p.getStrokeWidth();
        c.save();
        c.translate(cx - size / 2f, cy - size / 2f);
        c.scale(s, s);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.3f / s);
        c.drawPath(sBulbIcon, p);
        c.restore();
        p.setStyle(prevStyle);
        p.setStrokeWidth(prevW);
    }

    /** Moon icon (quick-panel switch-to-dark theme): filled crescent,
     *  unit 16x16 (paint restored, as iconChip). One path, no bite
     *  circle: the icon works on any backdrop. */
    public static void iconMoon(Canvas c, Paint p, float cx, float cy, float size) {
        float s = size / 16f;
        Paint.Style prevStyle = p.getStyle();
        c.save();
        c.translate(cx - size / 2f, cy - size / 2f);
        c.scale(s, s);
        p.setStyle(Paint.Style.FILL);
        c.drawPath(sMoonIcon, p);
        c.restore();
        p.setStyle(prevStyle);
    }

    /** Gear icon (the dashboard settings chip, K14 #56b): toothed rim +
      *  hub hole, unit 16x16 (paint restored, as iconSun). */
    public static void iconGear(Canvas c, Paint p, float cx, float cy, float size) {
        float s = size / 16f;
        Paint.Style prevStyle = p.getStyle();
        float prevW = p.getStrokeWidth();
        c.save();
        c.translate(cx - size / 2f, cy - size / 2f);
        c.scale(s, s);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.3f / s);
        c.drawPath(sGearIcon, p);
        c.restore();
        p.setStyle(prevStyle);
        p.setStrokeWidth(prevW);
    }

    /** Person icon (K22 auth chip): stroked head circle + shoulder
     *  arc, unit 16x16 — the web AuthChip.tsx person svg scaled into
     *  the unit grid. Round caps like the web svg; the paint's style,
     *  stroke width and cap are restored afterwards (as iconSun). */
    public static void iconPerson(Canvas c, Paint p, float cx, float cy,
                                  float size) {
        float s = size / 16f;
        Paint.Style prevStyle = p.getStyle();
        float prevW = p.getStrokeWidth();
        Paint.Cap prevCap = p.getStrokeCap();
        c.save();
        c.translate(cx - size / 2f, cy - size / 2f);
        c.scale(s, s);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.2f / s);
        p.setStrokeCap(Paint.Cap.ROUND);
        c.drawPath(sPersonIcon, p);
        c.restore();
        p.setStyle(prevStyle);
        p.setStrokeWidth(prevW);
        p.setStrokeCap(prevCap);
    }

    // ---------------------------------------------------------------- chips

    /**
     * Pill/chip corner radius (user decision 2026-12-20: «скругление должно
     * быть менее выраженным»): a third of the height, clamped to 3u..8u —
     * noticeably less pill-like than the old h/2, yet still a rounded
     * control. The whole pill family (state chips, lamps, badges, settings
     * pills, nav panel) takes its radius from here, so the app keeps one
     * rounding rhythm; calibrated on the 3x crop (ink and lamps stay clear
     * of the corners at padX >= 8u).
     */
    public static float chipRadius(float h, float u) {
        float r = 0.3f * h;
        float lo = 3f * u;
        float hi = 8f * u;
        return r < lo ? lo : (r > hi ? hi : r);
    }

    /**
     * Outlined state chip with a leading dot (rig-web .state-chip.on /
     * Strata .st-badge): soft-tint rounded fill, 1 px border in the state
     * color, dot + text in the same color, softly rounded ends (radius from
     * {@link #chipRadius}). The caller preconfigures every paint (fill =
     * tint bg, border = state color, dotPaint = state color, text = state
     * color, size/style). Returns the chip width so callers can stack
     * elements after it.
     */
    public static float chip(Canvas c, Paint fill, Paint border, Paint dotPaint,
                             Paint text, CharSequence s,
                             float x, float cy, float h, float padX,
                             float dotR, float gap, float borderW,
                             float radius) {
        float tw = text.measureText(s, 0, s.length());
        float w = 2f * padX + 2f * dotR + gap + tw;
        float top = cy - h / 2f;
        float bottom = cy + h / 2f;
        Draw.roundRect(c, fill, x, top, x + w, bottom, radius, radius);
        if (border != null && borderW > 0f) {
            border.setStrokeWidth(borderW);
            float hw = borderW / 2f;
            Draw.roundRect(c, border, x + hw, top + hw, x + w - hw, bottom - hw,
                    radius, radius);
        }
        float dotCx = x + padX + dotR;
        c.drawCircle(dotCx, cy, dotR, dotPaint);
        c.drawText(s, 0, s.length(), dotCx + dotR + gap,
                baselineOptical(text, cy), text);
        return w;
    }

    /** Small rounded square of a legend chip (rig-web .legend-chip marker). */
    public static void legendSquare(Canvas c, Paint p, float x, float cy, float size) {
        Draw.roundRect(c, p, x, cy - size / 2f, x + size, cy + size / 2f,
                size * 0.3f, size * 0.3f);
    }

    // ----------------------------------------------------------- formatting
    // All formatters append into a caller-owned StringBuilder: no String is
    // created per frame. NaN/Infinity formats as DASH (never as zero).

    /** Fixed-decimal formatting; NaN/Inf -> DASH. The ui-layer twin of
     *  StatsMath.fixed — the two live in different layers on purpose
     *  (the net layer stays android-free for the JVM tests) and DIVERGE
     *  on the boundary cases (-0, absurd magnitudes): change the
     *  rounding here only after checking StatsMath.fixed there. */
    public static void fmtFixed(StringBuilder sb, double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            sb.append(DASH);
            return;
        }
        if (decimals <= 0) {
            // round half-away-from-zero like the fractional path, never
            // truncate (99.9 must not render as "99")
            boolean neg = v < 0;
            if (neg) {
                sb.append('-');
            }
            sb.append(Math.round(Math.abs(v)));
            return;
        }
        if (decimals > POW10.length - 1) {
            decimals = POW10.length - 1;
        }
        long scale = POW10[decimals];
        boolean neg = v < 0;
        long scaled = Math.round(Math.abs(v) * scale);
        if (neg) {
            sb.append('-');
        }
        sb.append(scaled / scale);
        sb.append('.');
        long fr = scaled % scale;
        // the fraction prints with exactly `decimals` digits: leading zeros
        // up to the digit count of fr (append(fr) always yields at least
        // one digit, 0 included), then fr itself
        long digits = 1;
        for (long d = fr; d >= 10; d /= 10) {
            digits++;
        }
        for (long i = decimals - digits; i > 0; i--) {
            sb.append('0');
        }
        sb.append(fr);
    }

    /** Two-digit zero padding (minutes/seconds inside durations). */
    public static void pad2(StringBuilder sb, long v) {
        if (v < 10L) {
            sb.append('0');
        }
        sb.append(v);
    }

    /**
     * Duration in seconds: "5.2s" below 10 s, "42s", "3m 05s", "1h 04m".
     * NaN/negative -> DASH.
     */
    public static void fmtDur(StringBuilder sb, double sec) {
        if (Double.isNaN(sec) || sec < 0) {
            sb.append(DASH);
            return;
        }
        if (sec < 10) {
            fmtFixed(sb, sec, 1);
            sb.append('s');
            return;
        }
        long s = (long) sec;
        if (sec < 60) {
            sb.append(s).append('s');
        } else if (sec < 3600) {
            sb.append(s / 60).append('m');
            pad2(sb, s % 60);
            sb.append('s');
        } else {
            sb.append(s / 3600).append('h');
            pad2(sb, (s % 3600) / 60);
            sb.append('m');
        }
    }

    /**
     * Context window size in binary units (format.ts fmtContext): a «256K»
     * model means 256×1024 tokens, so the divisor is 1024, not 1000. 0 /
     * negative / NaN formats as DASH; ≥1 Mi tokens as M (one decimal unless
     * exact), ≥1 K as K, otherwise the bare number.
     */
    public static void fmtContext(StringBuilder sb, double ctx) {
        if (!(ctx > 0)) {
            sb.append(DASH);
            return;
        }
        if (ctx >= 1048576) {
            boolean exact = ctx % 1048576 == 0;
            fmtFixed(sb, ctx / 1048576, exact ? 0 : 1);
            sb.append('M');
            return;
        }
        if (ctx >= 1024) {
            sb.append(Math.round(ctx / 1024));
            sb.append('K');
            return;
        }
        sb.append((long) ctx);
    }

    /**
     * Integer counters and token counts (format.ts fmtCount): rounded to
     * whole units with digit separators («1 234 567», Intl ru-RU); NaN/Inf
     * formats as DASH. Appends into the caller's StringBuilder.
     */
    public static void fmtCount(StringBuilder sb, double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            sb.append(DASH);
            return;
        }
        long n = Math.round(v);
        if (n < 0) {
            sb.append('-');
            n = -n;
        }
        // digit count, then left-to-right digits with a space after every
        // group of three («1 234 567»)
        int digits = 1;
        long t = n / 10L;
        while (t > 0) {
            digits++;
            t /= 10L;
        }
        long div = 1;
        for (int i = 1; i < digits; i++) {
            div *= 10L;
        }
        for (int i = 0; i < digits; i++) {
            sb.append((char) ('0' + (int) (n / div % 10L)));
            div /= 10L;
            // separator after this digit when three more digit groups follow
            if (div > 0 && (digits - 1 - i) % 3 == 0) {
                sb.append(' ');
            }
        }
    }
}