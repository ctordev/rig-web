package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.ViewGroup;

import org.rigweb.android.common.Draw;

import io.llmhub.monitor.R;

/**
 * The switch history screen (plan §13.3) as one custom-canvas view
 * (R2 phase 2, Q35/Q39): one card row per recent route switch —
 * timestamp, from → to, alias + reason — drawn with the common Draw
 * primitives in the 4B palette; the refresh control is a pill child.
 * The widget layout (activity_switch_history.xml) is gone.
 *
 * <p>The view measures itself at its full content height; the activity
 * wraps it in a ScrollView (the kiosk ModelsActivity pattern). The row
 * strings are prebuilt by the activity at data-update time; onDraw
 * only draws (zero per-frame allocations, §13.4).</p>
 */
public final class SwitchHistoryView extends ViewGroup {

    /** One switch card's prepared content (built by the activity). */
    public static final class Row {
        public String ts;
        public String route;
        public String reason;
    }

    private final Palette palette;
    private final Pill refreshPill;
    private Row[] rows = new Row[0];
    private String emptyText;   // null: hidden

    private final Paint pTitle = paint(18f, true);
    private final Paint pTs = paint(12f, false);
    private final Paint pRoute = paint(14f, false);
    private final Paint pReason = paint(12f, false);
    private final Paint pEmpty = paint(13f, false);
    private final Paint pCardFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pCardBorder = strokePaint();

    private String titleText = "";
    private float titleLineH;
    private float tsLineH;
    private float routeLineH;
    private float reasonLineH;
    private float emptyLineH;

    private float pad;
    private float cardPad;
    private float gap;
    private float titleTop;
    private float titleBaseline;
    private float contentY;

    public SwitchHistoryView(Context context, Palette palette) {
        super(context);
        this.palette = palette;
        setWillNotDraw(false);

        pad = px(R.dimen.screen_padding);
        cardPad = px(R.dimen.card_padding);
        gap = px(R.dimen.card_gap);
        titleTop = cardPad;

        pTitle.setColor(palette.text);
        pTs.setColor(palette.text2);
        pRoute.setColor(palette.text);
        pReason.setColor(palette.text2);
        pEmpty.setColor(palette.text2);
        pCardFill.setColor(palette.panel);
        pCardBorder.setColor(palette.border);
        pCardBorder.setStrokeWidth(px(1f));

        titleText = context.getString(R.string.switches_title);
        titleLineH = lineH(pTitle);
        tsLineH = lineH(pTs);
        routeLineH = lineH(pRoute);
        reasonLineH = lineH(pReason);
        emptyLineH = lineH(pEmpty);

        refreshPill = new Pill(context, palette, 12f,
                context.getString(R.string.btn_refresh), Pill.TONE_NEUTRAL);
        addView(refreshPill);
    }

    // ---- data API ------------------------------------------------------------------

    public void setRows(Row[] switchRows) {
        rows = switchRows == null ? new Row[0] : switchRows;
        requestLayout();
    }

    /** Shows the status line (loading / errors / empty); null hides it. */
    public void setEmptyText(String text) {
        emptyText = text;
        requestLayout();
    }

    public Pill refreshPill() {
        return refreshPill;
    }

    // ---- measurement ------------------------------------------------------------------

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        if (w <= 0) {
            w = getResources().getDisplayMetrics().widthPixels;
        }
        refreshPill.measure(MeasureSpec.makeMeasureSpec(0,
                MeasureSpec.UNSPECIFIED),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        float headerH = titleTop
                + Math.max(titleLineH, refreshPill.getMeasuredHeight());
        contentY = headerH + pad;
        titleBaseline = titleTop + titleLineH / 2f;

        float y = contentY;
        if (emptyText != null) {
            y += 2f * pad + emptyLineH;
        }
        for (int i = 0; i < rows.length; i++) {
            y += 2f * cardPad + tsLineH + routeLineH + reasonLineH + gap;
        }
        y += pad;
        setMeasuredDimension(w, Math.max(1, (int) Math.ceil(y)));
    }

    // ---- layout -------------------------------------------------------------------------

    @Override
    protected void onLayout(boolean changed, int left, int top, int right,
                            int bottom) {
        int w = right - left;
        int pw = refreshPill.getMeasuredWidth();
        int ph = refreshPill.getMeasuredHeight();
        int py = (int) (titleTop
                + (Math.max(titleLineH, ph) - ph) / 2f);
        refreshPill.layout((int) (w - pad - pw), py, (int) (w - pad),
                py + ph);
    }

    // ---- draw ------------------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        Draw.text(canvas, pTitle, titleText, pad,
                Draw.baseline(pTitle, titleBaseline));
        float w = getWidth() - 2f * pad;
        float y = contentY;
        if (emptyText != null) {
            Draw.text(canvas, pEmpty, emptyText, pad,
                    Draw.baseline(pEmpty, y + pad + emptyLineH / 2f));
            y += 2f * pad + emptyLineH;
        }
        for (int i = 0; i < rows.length; i++) {
            Row row = rows[i];
            float h = 2f * cardPad + tsLineH + routeLineH + reasonLineH;
            pCardFill.setColor(palette.panel);
            pCardBorder.setColor(palette.border);
            Draw.card(canvas, pCardFill, pCardBorder, pad, y, w, h, px(14f),
                    px(1f));
            float tx = pad + cardPad;
            float tsCy = y + cardPad + tsLineH / 2f;
            Draw.text(canvas, pTs, row.ts, tx, Draw.baseline(pTs, tsCy));
            float routeCy = y + cardPad + tsLineH + routeLineH / 2f;
            Draw.text(canvas, pRoute, row.route, tx,
                    Draw.baseline(pRoute, routeCy));
            float reasonCy = y + cardPad + tsLineH + routeLineH + reasonLineH
                    / 2f;
            Draw.text(canvas, pReason, row.reason, tx,
                    Draw.baseline(pReason, reasonCy));
            y += h + gap;
        }
    }

    // ---- small helpers ----------------------------------------------------------------------

    private Paint paint(float sizeSp, boolean bold) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, sizeSp,
                getResources().getDisplayMetrics()));
        p.setTypeface(bold ? Fonts.bold() : Fonts.regular());
        return p;
    }

    private static Paint strokePaint() {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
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
