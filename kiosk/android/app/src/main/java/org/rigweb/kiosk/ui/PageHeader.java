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
 * <p>Design language (drawn, not a standard control): the back control is
 * a softly-rounded square in the pill family's vocabulary — card2 fill,
 * border stroke, corner radius from {@link Draw#chipRadius} (the same
 * rounding rhythm as every chip/pill), pressed state swapping to the
 * border fill with bg ink (the {@link Pill} neutral press recipe). The
 * glyph is a stroked chevron (‹) with round caps/joins, drawn from plain
 * Canvas lines — API 19 safe, no text widget, no Holo chrome. Neutral
 * tones on purpose: amber in this app means warn/loading (Theme.warn), so
 * a back control in amber would mis-signal state; the accent green stays
 * reserved for actions, exactly as the old neutral Pill back was.
 *
 * <p>Sizing (the K3/K4 rule): one physical-width control scale
 * {@code uC = clamp((w/density)/1024, CONTROL_FLOOR, 1)} — the
 * {@link SettingsSections.CONTROL_FLOOR} precedent — so the 1024-dp
 * reference tablet renders the reference sizes (uC = 1) and phones render
 * compact (uC 0.7..0.85). The drawn button edge is 30 dp x uC; the TOUCH
 * target never falls below {@link SettingsSections.TOUCH_MIN_DP} (24 dp):
 * the drawn glyph may be smaller than the hit area, so the view measures
 * to the hit size and draws the smaller button centered. The title keeps
 * the reference 20 dp on the tablet and scales down with the same uC on
 * phones (20 x uC sp) — the old headers baked 20 x headerU sp, where
 * headerU was a pixel-ratio unit that inflated the title on phones.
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
    /** Reference drawn back-button edge in dp at uC = 1. */
    public static final float DRAWN_DP = 30f;
    /** Control-scale floor — reused from the settings body (variant A). */
    public static final float CONTROL_FLOOR = SettingsSections.CONTROL_FLOOR;
    /** Absolute touch-target floor — reused from settings. */
    public static final float HIT_MIN_DP = SettingsSections.TOUCH_MIN_DP;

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

    /** The drawn button edge in px: DRAWN_DP x uC x density. */
    public static float drawnPx(float uC, float density) {
        return DRAWN_DP * uC * density;
    }

    /** The touch target in px: max(DRAWN_DP x uC, HIT_MIN_DP) x density —
     *  the hit area never falls below the physical 24 dp floor even when
     *  the drawn glyph shrinks with uC. */
    public static float hitPx(float uC, float density) {
        float dp = DRAWN_DP * uC < HIT_MIN_DP ? HIT_MIN_DP : DRAWN_DP * uC;
        return dp * density;
    }

    /**
     * Builds the header bar: title left (weight 1, single line,
     * ellipsised), custom back control right. The caller places the
     * returned view in its tree and re-builds it on theme/rotation
     * changes (the palette and the scale bake at build time — the same
     * contract as the old baked headers).
     *
     * @param padded whether the bar carries its own side padding (the
     *               (12, 6, 6, 6) x uC recipe the Strata/Settings headers
     *               had). Screens whose header sits inside an already
     *               inset body container (Models' scrolling content)
     *               pass false so the header aligns with the rows below
     *               it instead of doubling the inset.
     * @param backLabel accessibility label of the back control (the
     *                  screen's R.string.back / settings_back value)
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

        BackButton back = new BackButton(ctx, theme, uC);
        back.setContentDescription(backLabel);
        back.setOnClickListener(onBack);
        header.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return header;
    }

    private static int dp(Context ctx, float v) {
        return (int) (ctx.getResources().getDisplayMetrics().density * v
                + 0.5f);
    }

    /**
     * The custom back control: a drawn rounded square with a stroked
     * chevron. Measures to the touch-target size (>= 24 dp physical) and
     * draws the smaller button centered, so a finger landing beside the
     * glyph still presses it. Press feedback mirrors the Pill neutral
     * recipe (border fill, bg ink); all colors from the active Theme.
     *
     * <p>Built programmatically only — the app has no layout XML anywhere
     * — so the tools-visible (Context) constructor this lint looks for
     * can never be used; the theme and scale arrive from the builder.
     */
    @SuppressLint("ViewConstructor") // never inflated from XML
    static final class BackButton extends View {

        private final Theme theme;
        private final float uC;
        private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pGlyph = new Paint(Paint.ANTI_ALIAS_FLAG);
        /** Per-view scratch for the round rect (no allocation in onDraw). */
        private final RectF box = new RectF();

        BackButton(Context ctx, Theme theme, float uC) {
            super(ctx);
            this.theme = theme;
            this.uC = uC;
            setClickable(true);
            pStroke.setStyle(Paint.Style.STROKE);
            pGlyph.setStyle(Paint.Style.STROKE);
            pGlyph.setStrokeCap(Paint.Cap.ROUND);
            pGlyph.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            float density = getResources().getDisplayMetrics().density;
            int hit = (int) (hitPx(uC, density) + 0.5f);
            setMeasuredDimension(hit, hit);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float density = getResources().getDisplayMetrics().density;
            float drawn = drawnPx(uC, density);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float half = drawn / 2f;
            float r = Draw.chipRadius(drawn, uC * density);
            boolean pressed = isPressed();

            // button body: pill-family fill + border stroke
            box.set(cx - half, cy - half, cx + half, cy + half);
            pFill.setColor(pressed ? theme.border : theme.card2);
            canvas.drawRoundRect(box, r, r, pFill);
            float sw = Math.max(1f, 1.2f * uC);
            pStroke.setColor(theme.border);
            pStroke.setStrokeWidth(sw);
            Draw.roundRect(canvas, pStroke, box.left + sw, cy - half + sw,
                    box.right - sw, cy + half - sw, r, r);

            // chevron ‹ : vertex left, arms opening right, round caps
            float gw = drawn * 0.46f;
            float gh = drawn * 0.56f;
            float vx = cx - gw * 0.10f;
            float ax = cx + gw * 0.42f;
            float ay = gh * 0.5f;
            pGlyph.setColor(pressed ? theme.bg : theme.textDim);
            pGlyph.setStrokeWidth(Math.max(2f, uC * density));
            canvas.drawLine(ax, cy - ay, vx, cy, pGlyph);
            canvas.drawLine(vx, cy, ax, cy + ay, pGlyph);
        }
    }
}