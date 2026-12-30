package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.TextView;

import org.rigweb.android.common.Draw;

/**
 * Flat pill button in the app's canvas language (R2 phase 2): the
 * llm-hub twin of the rig-web kiosk Pill (Q39 — the reference
 * architecture's view-tree control): tinted fully-rounded background,
 * 1dp stroke in the tone color, bold Noto text and a tone swap while
 * pressed. Shared by every screen that builds controls programmatically
 * — the widget Buttons of the old XML layouts are gone (res/layout/
 * deleted with the canvas port).
 *
 * <p>The corner radius comes from {@link Draw#chipRadius} (applied in
 * {@link #onSizeChanged}), the same rounding rhythm the canvas chrome
 * draws. Unlike the kiosk twin the monitor keeps its fixed-dp design
 * language (the 4B layouts scaled in dp/sp, not in a width unit), so
 * the padding, stroke and radius are dp constants at density 1:1.</p>
 */
public class Pill extends TextView {

    /** Neutral tone: card2 fill, border stroke, faint text. */
    public static final int TONE_NEUTRAL = 0;
    /** Accent tone: accentTint fill, accent stroke, accent text. */
    public static final int TONE_ACCENT = 1;
    /** Error tone: down-tint fill, down stroke, down text. */
    public static final int TONE_ERR = 2;

    private final GradientDrawable normalBg = new GradientDrawable();
    private final GradientDrawable pressBg = new GradientDrawable();
    private final int normalFg;
    private final int pressFg;

    public Pill(Context ctx, Palette palette, float sizeSp, CharSequence s,
                int tone) {
        super(ctx);
        int bg;
        int stroke;
        int pbg;
        switch (tone) {
            case TONE_ACCENT:
                bg = palette.accentTint;
                stroke = palette.accent;
                pbg = palette.accent;
                break;
            case TONE_ERR:
                bg = palette.errTint;
                stroke = palette.err;
                pbg = palette.err;
                break;
            default:
                bg = palette.card2;
                stroke = palette.border;
                pbg = palette.border;
                break;
        }
        normalFg = tone == TONE_NEUTRAL ? palette.text3
                : (tone == TONE_ACCENT ? palette.accentText : palette.err);
        pressFg = palette.bg;   // pressed: solid tone fill, window-bg text
        setText(s);
        setTypeface(Fonts.bold());
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        setTextColor(normalFg);
        setGravity(Gravity.CENTER);
        setSingleLine(true);
        int padX = dp(ctx, 14f);
        int padY = dp(ctx, 7f);
        setPadding(padX, padY, padX, padY);
        // The old HeaderButton style carried a 40dp minimum height; the
        // pill keeps that touch rhythm (user rule: comfortable tap
        // targets on the kiosk tablets).
        setMinHeight(dp(ctx, 40f));
        int sw = dp(ctx, 1f);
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
            // u = density keeps the chip rhythm in dp (see the class
            // note: the monitor scales in dp, not in a width unit).
            float r = Draw.chipRadius(h,
                    getResources().getDisplayMetrics().density);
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
