package org.rigweb.kiosk.ui;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.TextView;

/**
 * Flat pill button in the app's canvas language: tinted fully-rounded
 * background, 1u stroke in the tone color, bold Noto text and a tone swap
 * while pressed — the view-tree twin of SettingsView.drawPill / Draw.chip.
 *
 * <p>Shared by every screen that builds controls programmatically (user
 * rule 2026-12-20: no Holo widgets anywhere in the app). The corner radius
 * is pinned to half the laid-out height in {@link #onSizeChanged}, the same
 * stadium shape the canvas pills draw.
 */
public class Pill extends TextView {

    /** Neutral tone: card2 fill, border stroke, dim text. */
    public static final int TONE_NEUTRAL = 0;
    /** Accent tone: accentTint fill, accent stroke, accent text. */
    public static final int TONE_ACCENT = 1;
    /** Error tone: errTint fill, err stroke, err text. */
    public static final int TONE_ERR = 2;

    private final GradientDrawable normalBg = new GradientDrawable();
    private final GradientDrawable pressBg = new GradientDrawable();
    private final int normalFg;
    private final int pressFg;
    private final float u;

    /**
     * Button corner radius, the gentle family the chip writer applies
     * across Draw/MonitorView/StrataMonitorView/SettingsView (user
     * 2026-12-20: «скругление на кнопках должно быть менее выраженным»):
     * radius = clamp(0.3·h, 3u, 8u) — at h≈24 that is ~7 px, visibly less
     * round than the old stadium (h/2) but the same family as the chips.
     */
    public static float corner(float h, float u) {
        return Math.min(Math.max(0.3f * h, 3f * u), 8f * u);
    }

    public Pill(Context ctx, Theme theme, float u, CharSequence s, int tone,
                float sizeSp) {
        super(ctx);
        int bg;
        int stroke;
        int pbg;
        switch (tone) {
            case TONE_ACCENT:
                bg = theme.accentTint;
                stroke = theme.accent;
                pbg = theme.accent;
                break;
            case TONE_ERR:
                bg = theme.errTint;
                stroke = theme.err;
                pbg = theme.err;
                break;
            default:
                bg = theme.card2;
                stroke = theme.border;
                pbg = theme.border;
                break;
        }
        normalFg = tone == TONE_NEUTRAL ? theme.textDim
                : (tone == TONE_ACCENT ? theme.accentText : theme.errText);
        pressFg = theme.bg;   // pressed: solid tone fill, window-bg text
        setText(s);
        setTypeface(ScreenFonts.bold());
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp * u);
        setTextColor(normalFg);
        setGravity(Gravity.CENTER);
        setSingleLine(true);
        int padX = dp(ctx, 14f * u);
        int padY = dp(ctx, 7f * u);
        setPadding(padX, padY, padX, padY);
        int sw = (int) Math.max(1f, u);
        this.u = u;
        normalBg.setColor(bg);
        normalBg.setStroke(sw, stroke);
        pressBg.setColor(pbg);
        pressBg.setStroke(sw, stroke);
        setBackgroundDrawable(normalBg);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (h > 0) {
            float r = corner(h, u);
            normalBg.setCornerRadius(r);
            pressBg.setCornerRadius(r);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                setState(true);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                setState(false);
                break;
            default:
                break;
        }
        return super.onTouchEvent(ev);
    }

    private void setState(boolean pressed) {
        if (!isEnabled()) {
            return;
        }
        setBackgroundDrawable(pressed ? pressBg : normalBg);
        setTextColor(pressed ? pressFg : normalFg);
    }

    static int dp(Context ctx, float v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }
}