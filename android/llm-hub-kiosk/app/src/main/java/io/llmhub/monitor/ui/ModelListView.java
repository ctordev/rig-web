package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.ViewGroup;

import org.rigweb.android.common.Draw;

import io.llmhub.monitor.R;

/**
 * The model list screen (plan §13.3) as one custom-canvas view
 * (R2 phase 2, Q35/Q39): one card row per known model — id, gateway +
 * status line, load line — drawn with the common Draw primitives in
 * the 4B palette; the refresh control is a pill child. The widget
 * layout (activity_model_list.xml) is gone.
 *
 * <p>The view measures itself at its full content height; the activity
 * wraps it in a ScrollView (the kiosk ModelsActivity pattern). The row
 * strings and status colors are prebuilt by the activity at
 * data-update time; onDraw only draws (zero per-frame allocations,
 * §13.4).</p>
 */
public final class ModelListView extends ViewGroup {

    /** One model card's prepared content (built by the activity). */
    public static final class Row {
        public String id;
        public String status;
        public int statusColor;
        public String load;
    }

    private final Palette palette;
    private final Pill refreshPill;
    private Row[] rows = new Row[0];
    private String emptyText;   // null: hidden

    private final Paint pTitle = paint(18f, true);
    private final Paint pId = paint(14f, false);
    private final Paint pBody12 = paint(12f, false);
    private final Paint pEmpty = paint(13f, false);
    private final Paint pCardFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pCardBorder = strokePaint();

    private String titleText = "";
    private float titleLineH;
    private float idLineH;
    private float body12LineH;
    private float emptyLineH;

    private float pad;
    private float cardPad;
    private float gap;
    private float titleTop;
    private float titleBaseline;
    private float contentY;

    public ModelListView(Context context, Palette palette) {
        super(context);
        this.palette = palette;
        setWillNotDraw(false);

        pad = px(R.dimen.screen_padding);
        cardPad = px(R.dimen.card_padding);
        gap = px(R.dimen.card_gap);
        titleTop = cardPad;

        pTitle.setColor(palette.text);
        pId.setColor(palette.text);
        pBody12.setColor(palette.text2);
        pEmpty.setColor(palette.text2);
        pCardFill.setColor(palette.panel);
        pCardBorder.setColor(palette.border);
        pCardBorder.setStrokeWidth(px(1f));

        titleText = context.getString(R.string.models_title);
        titleLineH = lineH(pTitle);
        idLineH = lineH(pId);
        body12LineH = lineH(pBody12);
        emptyLineH = lineH(pEmpty);

        refreshPill = new Pill(context, palette, 12f,
                context.getString(R.string.btn_refresh), Pill.TONE_NEUTRAL);
        addView(refreshPill);
    }

    // ---- data API ------------------------------------------------------------------

    public void setRows(Row[] modelRows) {
        rows = modelRows == null ? new Row[0] : modelRows;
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
            y += 2f * cardPad + idLineH + 2f * body12LineH + gap;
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
        refreshPill.layout((int) (w - pad - pw),
                (int) (titleTop + (Math.max(titleLineH, ph) - ph) / 2f),
                (int) (w - pad),
                (int) (titleTop + (Math.max(titleLineH, ph) - ph) / 2f) + ph);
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
            float h = 2f * cardPad + idLineH + 2f * body12LineH;
            pCardFill.setColor(palette.panel);
            pCardBorder.setColor(palette.border);
            Draw.card(canvas, pCardFill, pCardBorder, pad, y, w, h, px(14f),
                    px(1f));
            float tx = pad + cardPad;
            float idCy = y + cardPad + idLineH / 2f;
            Draw.text(canvas, pId, row.id, tx, Draw.baseline(pId, idCy));
            float statusCy = y + cardPad + idLineH + body12LineH / 2f;
            pBody12.setColor(row.statusColor);
            Draw.text(canvas, pBody12, row.status, tx,
                    Draw.baseline(pBody12, statusCy));
            pBody12.setColor(palette.text2);
            float loadCy = y + cardPad + idLineH + 2f * body12LineH / 2f;
            Draw.text(canvas, pBody12, row.load, tx,
                    Draw.baseline(pBody12, loadCy));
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
