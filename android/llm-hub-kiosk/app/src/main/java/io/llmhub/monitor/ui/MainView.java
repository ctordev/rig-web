package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.ViewGroup;

import org.rigweb.android.common.Draw;

import java.util.List;

import io.llmhub.monitor.R;

/**
 * The provisioning entry screen (plan §17.13 step 1, §13.10) as one
 * custom-canvas view (R2 phase 2, Q35/Q39): the centered title and
 * hint are drawn, the two entry points (scan the provisioning QR /
 * the manual-entry form of settings) are pill children. The widget
 * layout (activity_main.xml) is gone.
 *
 * <p>The hint wraps with {@link TextWrap} at size-change time — the
 * wrapped lines are cached, onDraw only draws (zero per-frame
 * allocations, §13.4).</p>
 */
public final class MainView extends ViewGroup {

    private final Palette palette;
    private final Pill scanPill;
    private final Pill manualPill;

    private final Paint pTitle = paint(18f, true);
    private final Paint pHint = paint(14f, false);

    private String titleText = "";
    private String hintText = "";
    private float titleLineH;
    private float hintLineH;
    private float pad;
    private List<String> hintLines;
    private int hintWidth = -1;

    public MainView(Context context, Palette palette) {
        super(context);
        this.palette = palette;
        setWillNotDraw(false);

        pad = px(R.dimen.screen_padding);
        pTitle.setColor(palette.text);
        pHint.setColor(palette.text2);
        titleText = context.getString(R.string.not_provisioned_title);
        hintText = context.getString(R.string.not_provisioned_hint);
        titleLineH = lineH(pTitle);
        hintLineH = lineH(pHint);

        scanPill = new Pill(context, palette, 14f,
                context.getString(R.string.btn_scan_qr), Pill.TONE_ACCENT);
        addView(scanPill);
        manualPill = new Pill(context, palette, 14f,
                context.getString(R.string.btn_manual_entry),
                Pill.TONE_NEUTRAL);
        addView(manualPill);
    }

    public Pill scanPill() {
        return scanPill;
    }

    public Pill manualPill() {
        return manualPill;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = MeasureSpec.getSize(heightSpec);
        scanPill.measure(MeasureSpec.makeMeasureSpec(0,
                MeasureSpec.UNSPECIFIED),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        manualPill.measure(MeasureSpec.makeMeasureSpec(0,
                MeasureSpec.UNSPECIFIED),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        if (w > 0) {
            rewrap(w);
        }
        setMeasuredDimension(w, h);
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
        float blockH = titleLineH + px(16f) + lines * hintLineH
                + px(24f) + scanPill.getMeasuredHeight() + px(8f)
                + manualPill.getMeasuredHeight();
        float y = (h - blockH) / 2f;
        // title
        // hint
        float hintY = y + titleLineH + px(16f);
        // scan pill (marginTop 24dp), manual pill (marginTop 8dp)
        float scanY = hintY + lines * hintLineH + px(24f);
        float manualY = scanY + scanPill.getMeasuredHeight() + px(8f);
        int sw = scanPill.getMeasuredWidth();
        int sh = scanPill.getMeasuredHeight();
        scanPill.layout((w - sw) / 2, (int) scanY, (w + sw) / 2,
                (int) scanY + sh);
        int mw = manualPill.getMeasuredWidth();
        int mh = manualPill.getMeasuredHeight();
        manualPill.layout((w - mw) / 2, (int) manualY, (w + mw) / 2,
                (int) manualY + mh);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        int lines = hintLines == null ? 1 : hintLines.size();
        float blockH = titleLineH + px(16f) + lines * hintLineH
                + px(24f) + scanPill.getMeasuredHeight() + px(8f)
                + manualPill.getMeasuredHeight();
        float y = (h - blockH) / 2f;
        Draw.textCenter(canvas, pTitle, titleText, w / 2f,
                Draw.baseline(pTitle, y + titleLineH / 2f));
        float hintTop = y + titleLineH + px(16f);
        for (int i = 0; i < lines; i++) {
            Draw.textCenter(canvas, pHint, hintLines.get(i), w / 2f,
                    Draw.baseline(pHint, hintTop + i * hintLineH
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
