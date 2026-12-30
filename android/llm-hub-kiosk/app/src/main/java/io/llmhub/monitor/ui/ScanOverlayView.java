package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.TypedValue;
import android.widget.FrameLayout;

import org.rigweb.android.common.Draw;

import java.util.List;

import io.llmhub.monitor.R;

/**
 * The QR scanner overlay (plan §13.3, §13.10; R2 phase 2, Q35/Q39):
 * the translucent plate under the camera preview with the hint and the
 * manual-entry / close buttons, drawn per the reference — the rig-web
 * kiosk ScanActivity draws its overlay the same way (SurfaceView
 * preview + drawn overlay + pill children). The widget layout
 * (activity_scan_qr.xml) is gone; the Camera2 preview stays a
 * SurfaceView sibling (camera output is not UI canvas content, §2.3
 * of the batch brief).
 *
 * <p>The plate ink is the theme-invariant translucent black of the old
 * overlay_bg drawable (#AA000000) and the hint the fixed light ink
 * (llmhub_overlay_ink) — token-identical through the port (visual
 * standard §1). The hint wraps at size-change time; onDraw only draws
 * (zero per-frame allocations, §13.4).</p>
 */
public final class ScanOverlayView extends FrameLayout {

    /** The old overlay_bg.xml plate solid (#AA000000, both themes). */
    private static final int PLATE_COLOR = 0xAA000000;

    private final Pill manualPill;
    private final Pill closePill;
    private final Paint pPlate = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pHint = paint(14f, false);

    private String hintText = "";
    private float hintLineH;
    private float pad;
    private float gap;
    private List<String> hintLines;
    private int hintWidth = -1;

    public ScanOverlayView(Context context, Palette palette) {
        super(context);
        setWillNotDraw(false);

        pad = px(R.dimen.screen_padding);
        gap = px(R.dimen.card_gap);
        pPlate.setColor(PLATE_COLOR);
        pHint.setColor(palette.overlayInk);
        hintText = context.getString(R.string.qr_scanning);
        hintLineH = lineH(pHint);

        manualPill = new Pill(context, palette, 14f,
                context.getString(R.string.btn_manual_entry),
                Pill.TONE_ACCENT);
        addView(manualPill);
        closePill = new Pill(context, palette, 14f,
                context.getString(R.string.btn_close), Pill.TONE_NEUTRAL);
        addView(closePill);
    }

    /** Sets the hint line (the scanner state texts). */
    public void setHint(String text) {
        hintText = text == null ? "" : text;
        hintWidth = -1;   // force a rewrap
        requestLayout();
        invalidate();
    }

    public Pill manualPill() {
        return manualPill;
    }

    public Pill closePill() {
        return closePill;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        int w = MeasureSpec.getSize(widthSpec);
        if (w > 0) {
            rewrap(w);
        }
    }

    private void rewrap(int w) {
        int maxWidth = Math.max(1, w - 2 * (int) pad);
        if (maxWidth == hintWidth && hintLines != null) {
            return;
        }
        hintWidth = maxWidth;
        hintLines = TextWrap.wrap(hintText, pHint, maxWidth);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right,
                            int bottom) {
        int w = right - left;
        int h = bottom - top;
        rewrap(w);
        int lines = hintLines == null ? 1 : hintLines.size();
        // the pill row sits at the plate bottom; the hint above it
        int rowH = Math.max(manualPill.getMeasuredHeight(),
                closePill.getMeasuredHeight());
        int rowY = h - (int) pad - rowH;
        float hintBottom = rowY - gap;
        float hintTop = hintBottom - lines * hintLineH;
        int mw = manualPill.getMeasuredWidth();
        int ch = closePill.getMeasuredHeight();
        int cw = closePill.getMeasuredWidth();
        int rowW = mw + (int) gap + cw;
        int x = (w - rowW) / 2;
        manualPill.layout(x, rowY, x + mw, rowY
                + manualPill.getMeasuredHeight());
        closePill.layout(x + mw + (int) gap, rowY, x + mw + (int) gap + cw,
                rowY + ch);
        // keep the hint metrics for the draw pass
        hintDrawTop = hintTop;
        hintDrawLines = lines;
    }

    private float hintDrawTop;
    private int hintDrawLines = 1;

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        int lines = hintDrawLines;
        int rowH = Math.max(manualPill.getMeasuredHeight(),
                closePill.getMeasuredHeight());
        float plateTop = h - pad - rowH - gap - lines * hintLineH - pad;
        canvas.drawRect(0f, plateTop, w, h, pPlate);
        for (int i = 0; i < lines; i++) {
            Draw.textCenter(canvas, pHint, hintLines.get(i), w / 2f,
                    Draw.baseline(pHint, hintDrawTop + i * hintLineH
                            + hintLineH / 2f));
        }
    }

    private Paint paint(float sizeSp, boolean bold) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, sizeSp,
                getResources().getDisplayMetrics()));
        p.setTypeface(bold ? Fonts.bold() : Fonts.regular());
        return p;
    }

    private static float lineH(Paint p) {
        Paint.FontMetrics fm = p.getFontMetrics();
        return fm.bottom - fm.top;
    }

    private float px(float dp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
                getResources().getDisplayMetrics());
    }
}
