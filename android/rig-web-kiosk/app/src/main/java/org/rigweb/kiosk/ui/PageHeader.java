package org.rigweb.kiosk.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.rigweb.kiosk.ui.settings.SettingsSections;
import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.android.common.UiCompat;

/**
 * The custom page header shared by the Models / Strata / Settings screens
 * (K6, user report 2026-12-25: «стандартная кнопка назад и заголовок
 * страницы ... занимает много места на телефонах» → «Отрисовать самим.
 * Выбивается из дизайна»). One helper replaces the three baked copies of
 * the header (the Models header block, StrataActivity's bar and the two
 * duplicated {@code headerU} scale functions): a compact title plus a
 * custom-drawn back control in the app's own design language — the same
 * design on EVERY device including the tablet, sized by the established
 * DPI mechanism.
 *
 * <p>K7 redesign (user feedback 2026-12-26: «Кнопка назад слишком
 * незаметная, сделай текстом, выдели другим цветом, чтобы отличалась от
 * остальных кнопок на странице»): the K6 chevron-square sat in the
 * NEUTRAL pill recipe (card2 fill + border stroke) — exactly what the
 * other buttons on these pages use — so it merged with them. The control
 * is now a TEXT pill in the accent vocabulary: the localized label
 * («Назад» / «Back», the caller's R.string.back / settings_back value)
 * is the prominent element, drawn in the drawn twin of
 * {@link Pill#TONE_ACCENT} — accentTint fill, accent border stroke,
 * accentText ink — unmistakable next to the neutral pills, and pressed
 * it inverts to the solid accent fill with bg ink (the Pill tone swap).
 * The K6 chevron stays as a compact prefix inside the pill (same
 * stroked-chevron glyph language, scaled to the label size), so the
 * directional cue survives the redesign. All colors come from the active
 * Theme; nothing is hardcoded.
 *
 * <p>Design language (drawn, not a standard control): rounded rectangle
 * with the corner radius from {@link Draw#chipRadius} (the same rounding
 * rhythm as every chip/pill), 1u border stroke (the settings-pill rule),
 * bold Noto label measured with the same Paint that draws it, pressed
 * state read from {@link #isPressed()} in {@link #onDraw}. The label sits
 * at the K1 physical text floor — {@code LABEL_DP x max(density,
 * w/1024)} — because the control scale must NEVER shrink text below its
 * reference physical size (the K1 lesson: the width-only scale rendered
 * the 13 px settings label at 4.6 dp on phones). The padding carries the
 * control scale instead; the chevron scales with the label.
 *
 * <p>Sizing (the K3/K4 rule, unchanged): one physical-width control scale
 * {@code uC = clamp((w/density)/1024, CONTROL_FLOOR, 1)} — the
 * {@link SettingsSections.CONTROL_FLOOR} precedent — so the 1024-dp
 * reference tablet renders the reference sizes (uC = 1) and phones render
 * compact (uC 0.7..0.85). The pill width derives from the measured label
 * (+ chevron prefix) plus the horizontal padding scaled by uC; the height
 * stays in the compact header band: {@code max(PILL_H_DP x uC, label ink
 * clearance, HIT_MIN_DP)} x density. The TOUCH target never falls below
 * {@link SettingsSections.TOUCH_MIN_DP} (24 dp) in either axis: the view
 * measures to the hit size and draws the smaller pill centered (the K6
 * measured-size/drawn-size merge). The title keeps the reference 20 dp on
 * the tablet and scales down with the same uC on phones (20 x uC sp),
 * single line + ellipsised: it takes the remainder after the back pill +
 * gap, so no header overflows even at 360 dp with the longest localized
 * title («Настройки»).
 *
 * <p>Press feedback needs no touch override: the control is clickable, so
 * the stock {@link View} touch handling owns the pressed state and the
 * click, and {@link #onDraw} reads {@link #isPressed()} — one state
 * source, no duplicated gesture code (and no accessibility lint trap).
 */
public final class PageHeader {

    /** Reference title size in dp at uC = 1 (the old reference-grid value;
     *  phones now carry 20 x uC sp instead of the pixel-ratio-inflated one). */
    public static final float TITLE_SP = 20f;
    /** Reference back-label size in dp at the K1 physical text floor: the
     *  label renders at {@code LABEL_DP x max(density, w/1024)} px, so it
     *  keeps its reference physical size on every device (the same 13 dp
     *  the old baked Pill back carried; the control scale never touches
     *  text sizes — the K1 lesson). */
    public static final float LABEL_DP = 13f;
    /** Reference drawn pill height in dp at uC = 1 (the compact header
     *  band; phones may drop to the 24 dp touch floor). */
    public static final float PILL_H_DP = 30f;
    /** Horizontal padding per pill side in dp at uC = 1 (scaled by uC —
     *  the settings pillWidth rhythm, 11 dp per side). */
    public static final float PAD_X_DP = 11f;
    /** Title-to-pill gap in dp at uC = 1 (scaled by uC). */
    public static final float GAP_DP = 8f;
    /** Control-scale floor — reused from the settings body (variant A). */
    public static final float CONTROL_FLOOR = SettingsSections.CONTROL_FLOOR;
    /** Absolute touch-target floor — reused from settings. */
    public static final float HIT_MIN_DP = SettingsSections.TOUCH_MIN_DP;

    // The compact chevron prefix, in fractions of the label px (K6 glyph
    // language scaled down: height 0.60 em, horizontal span 0.33 em, gap
    // to the label 0.26 em). The TEXT is the prominent element (K7); the
    // chevron only keeps the directional cue.
    /** Chevron height, x labelPx. */
    public static final float CHEV_H = 0.60f;
    /** Chevron horizontal span (vertex to arm tips), x labelPx. */
    public static final float CHEV_W = 0.33f;
    /** Chevron-to-label gap, x labelPx. */
    public static final float CHEV_GAP = 0.26f;

    private PageHeader() {
    }

    /**
     * The header control scale (pure, unit-tested): the physical screen
     * width in dp against the 1024-dp reference grid, clamped to
     * [CONTROL_FLOOR, 1]. w/density IS the dpi-aware px-to-dp conversion,
     * so the reference tablet (1024 dp wide) resolves 1.0 and a 360-dp
     * phone resolves the floor.
     */
    public static float controlScale(float widthPx, float density) {
        if (density <= 0f) {
            return 1f;
        }
        float u = widthPx / density / 1024f;
        if (u < CONTROL_FLOOR) {
            return CONTROL_FLOOR;
        }
        return u > 1f ? 1f : u;
    }

    /**
     * The label text scale (the K1 physical floor, the settings fLabel
     * rule): the LARGER of the density — design px x density keeps every
     * glyph at its reference-grid dp size on any display — and the width
     * ratio (the reference proportion on screens wider than 1024 dp).
     */
    public static float labelScale(float density, float widthPx) {
        return Math.max(density, widthPx / 1024f);
    }

    /** The label text size in px: LABEL_DP x labelScale. */
    public static float labelPx(float density, float widthPx) {
        return LABEL_DP * labelScale(density, widthPx);
    }

    /**
     * The drawn pill height in px: the compact header band
     * (PILL_H_DP x uC x density), never below the label ink clearance
     * ({@link Draw#chipH} on the label Paint — the caller must have set
     * the final text size on it) and never below the physical 24 dp touch
     * floor.
     */
    public static float pillH(float uC, float density, float widthPx,
                              Paint pLabel) {
        float uT = labelScale(density, widthPx);
        float padV = Math.max(3f, 2f * uC * density);
        float borderW = Math.max(1f, uT);
        float h = PILL_H_DP * uC * density;
        float ink = Draw.chipH(pLabel, padV, borderW);
        if (ink > h) {
            h = ink;
        }
        float floor = HIT_MIN_DP * density;
        return h > floor ? h : floor;
    }

    /**
     * The drawn pill width in px: 2 x the uC-scaled horizontal padding +
     * the chevron prefix + the gap + the label measured with {@code
     * pLabel} (the caller must have set the final text size — labelPx —
     * on it). Text-driven by design (K7): the label is the prominent
     * element, the pill wraps whatever the dictionary says.
     */
    public static float pillW(float uC, float density, float widthPx,
                              Paint pLabel, CharSequence label) {
        float textPx = labelPx(density, widthPx);
        float padX = PAD_X_DP * uC * density;
        float content = pLabel.measureText(label, 0, label.length());
        return 2f * padX + (CHEV_W + CHEV_GAP) * textPx + content;
    }

    /**
     * The touch target for a drawn size in px: never below the physical
     * {@link #HIT_MIN_DP} floor — the measured-size/drawn-size merge that
     * lets the view measure to the hit area and draw the smaller pill
     * centered.
     */
    public static float touchSize(float drawnPx, float density) {
        float floor = HIT_MIN_DP * density;
        return drawnPx > floor ? drawnPx : floor;
    }

    /**
     * Builds the header bar: title left (weight 1, single line,
     * ellipsised), custom back control right. The caller places the
     * returned view in its tree and re-builds it on theme/rotation
     * changes (the palette and the scale bake at build time — the same
     * contract as the old baked headers).
     *
     * @param padded whether the bar carries its own side padding: the
     *               (12, 6, 6, 6) x uC recipe of the new header (the
     *               legacy Strata/Settings headers used the same shape
     *               at a fixed dp(12), un-scaled). Screens whose header
     *               sits inside an already inset body container (Models'
     *               scrolling content) pass false so the header aligns
     *               with the rows below it instead of doubling the inset.
     * @param backLabel the localized back label («Назад» / «Back» — the
     *                  screen's R.string.back / settings_back value):
     *                  drawn inside the pill (K7) AND set as the view's
     *                  content description, so TalkBack announces exactly
     *                  what the user sees
     */
    public static LinearLayout build(Context ctx, Theme theme, int titleRes,
                                      CharSequence backLabel,
                                      View.OnClickListener onBack,
                                      boolean padded) {
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        float uC = controlScale(dm.widthPixels, dm.density);

        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        // The band carries the palette itself (K10, backlog #44, user
        // report 2026-12-26: in the LIGHT theme the header band rendered
        // black with the dark title ink on it). The safe-edge frame
        // (UiCompat.applySafeEdges) paints its root fully black whenever a
        // margin is enabled — the trimmed band reads as a black frame by
        // design (user request 2026-12-23) — and Settings places this
        // header directly on that root, outside the themed scroll surface,
        // so a transparent band showed the root black behind the title.
        // Models/Strata keep the header inside their theme.bg surface and
        // were unaffected, but the band must never depend on whatever is
        // behind it: paint the active background here, once at build time
        // (the palette bakes with the rest of the header; no per-frame
        // cost). Dark theme: theme.bg is the same black that was behind
        // the band anyway — no visual change.
        header.setBackgroundColor(theme.bg);
        if (padded) {
            int pad = dp(ctx, 12f * uC);
            header.setPadding(pad, pad / 2, pad / 2, pad / 2);
        }

        TextView title = new TextView(ctx);
        title.setText(titleRes);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, TITLE_SP * uC);
        title.setTypeface(ScreenFonts.bold());
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTextColor(theme.text);
        header.addView(title, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        BackButton back = new BackButton(ctx, theme, uC, backLabel);
        back.setContentDescription(backLabel);
        back.setOnClickListener(onBack);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        backLp.setMarginStart(dp(ctx, GAP_DP * uC));
        header.addView(back, backLp);
        return header;
    }

    private static int dp(Context ctx, float v) {
        return (int) (ctx.getResources().getDisplayMetrics().density * v
                + 0.5f);
    }

    /**
     * The custom back control (K7): a drawn TEXT pill — accentTint fill,
     * accent border, accentText label with a compact chevron prefix —
     * measures to the touch-target size (>= 24 dp physical on both axes)
     * and draws the pill centered, so a finger landing beside the pill
     * still presses it. Pressed inverts to the solid accent fill with bg
     * ink (the {@link Pill#TONE_ACCENT} recipe: tint stroke kept, tone
     * swap); all colors from the active Theme. The geometry (label
     * measurement included) resolves once at construction — the same
     * bake-at-build contract as the palette — and onDraw only paints.
     *
     * <p>Built programmatically only — the app has no layout XML anywhere
     * — so the tools-visible (Context) constructor this lint looks for
     * can never be used; the theme, scale and label arrive from the
     * builder.
     */
    @SuppressLint("ViewConstructor") // never inflated from XML
    static final class BackButton extends View {

        private final Theme theme;
        private final float uC;
        private final CharSequence label;
        private final float density;
        private final float widthPx;
        private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pChev = new Paint(Paint.ANTI_ALIAS_FLAG);
        /** Per-view scratch for the pill body (no allocation in onDraw). */
        private final RectF box = new RectF();
        // Resolved geometry (constructor): the drawn pill and its content
        // layout. onMeasure/onDraw read these fields, never re-derive.
        private float pillW;
        private float pillH;
        private float padX;
        private float chevW;
        private float chevH;
        private float chevGap;
        private float chevStroke;
        private float radius;
        private float borderW;

        BackButton(Context ctx, Theme theme, float uC, CharSequence label) {
            super(ctx);
            this.theme = theme;
            this.uC = uC;
            this.label = label;
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            this.density = dm.density;
            this.widthPx = dm.widthPixels;
            setClickable(true);
            pStroke.setStyle(Paint.Style.STROKE);
            pChev.setStyle(Paint.Style.STROKE);
            pChev.setStrokeCap(Paint.Cap.ROUND);
            pChev.setStrokeJoin(Paint.Join.ROUND);
            pText.setTypeface(ScreenFonts.bold());
            pText.setTextSize(labelPx(density, widthPx));
            resolve();
        }

        /** Resolves the drawn geometry once (the label measurement is the
         *  only non-trivial term); runs before any measure/draw. */
        private void resolve() {
            float uT = labelScale(density, widthPx);
            float textPx = labelPx(density, widthPx);
            pillW = PageHeader.pillW(uC, density, widthPx, pText, label);
            pillH = PageHeader.pillH(uC, density, widthPx, pText);
            padX = PAD_X_DP * uC * density;
            chevW = CHEV_W * textPx;
            chevH = CHEV_H * textPx;
            chevGap = CHEV_GAP * textPx;
            chevStroke = Math.max(2f, 2f * uC * density);
            radius = Draw.chipRadius(pillH, uT);
            borderW = Math.max(1f, uT);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            // measured-size/drawn-size merge (the K6 pattern): the view
            // measures to the touch target (>= 24 dp physical per axis)
            // and draws the smaller pill centered.
            setMeasuredDimension(
                    (int) (touchSize(pillW, density) + 0.5f),
                    (int) (touchSize(pillH, density) + 0.5f));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            // center the drawn pill inside the (possibly larger) hit area
            float ox = (getWidth() - pillW) / 2f;
            float oy = (getHeight() - pillH) / 2f;
            float cy = oy + pillH / 2f;
            boolean pressed = isPressed();

            // pill body: the accent tint fill + accent border (the drawn
            // Pill.TONE_ACCENT recipe); pressed swaps the fill to the
            // solid accent — the tone inversion, border kept
            box.set(ox, oy, ox + pillW, oy + pillH);
            pFill.setColor(pressed ? theme.accent : theme.accentTint);
            canvas.drawRoundRect(box, radius, radius, pFill);
            float hw = borderW / 2f;
            pStroke.setColor(theme.accent);
            pStroke.setStrokeWidth(borderW);
            Draw.roundRect(canvas, pStroke, box.left + hw, oy + hw,
                    box.right - hw, oy + pillH - hw, radius, radius);

            int ink = pressed ? theme.bg : theme.accentText;

            // compact chevron prefix (the K6 glyph language scaled to the
            // label): vertex left, arms opening right, round caps
            pChev.setColor(ink);
            pChev.setStrokeWidth(chevStroke);
            float vx = ox + padX;
            float ax = vx + chevW;
            float ay = chevH / 2f;
            canvas.drawLine(ax, cy - ay, vx, cy, pChev);
            canvas.drawLine(vx, cy, ax, cy + ay, pChev);

            // the label: the prominent element, optically centered like
            // every Draw.chip text (baselineOptical), left edge after the
            // chevron + gap
            pText.setColor(ink);
            Draw.text(canvas, pText, label, ox + padX + chevW + chevGap,
                    Draw.baselineOptical(pText, cy));
        }
    }
}
