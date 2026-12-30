package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;

import org.rigweb.android.common.Draw;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.llmhub.monitor.R;

/**
 * The statistics screen (plan §13.3) as one custom-canvas view
 * (R2 phase 2, Q35/Q39): windows, totals, the two charts, the tables
 * by model/gateway/agent class, tools and cost — all drawn with the
 * common Draw primitives in the 4B palette; the window/refresh
 * controls are pill children and the charts are ChartView children of
 * their cards. The widget layout (activity_statistics.xml) is gone.
 *
 * <p>Rows are plain text lines (the old container TextViews), drawn
 * one per line with the row_padding_v rhythm; the trailing note row of
 * the totals and cost blocks draws one step smaller (11sp), matching
 * the 4B typography the old code applied per row. The view measures
 * itself at its full content height; the activity wraps it in a
 * ScrollView (the kiosk SettingsView / ModelsActivity pattern).</p>
 *
 * <p>Zero per-frame allocations (§13.4): the Paints are fields, the
 * row strings are prebuilt by the activity, onDraw only draws.</p>
 */
public final class StatisticsView extends ViewGroup {

    /** The screen's interactive callbacks (implemented by the activity). */
    public interface Listener {
        void onRefresh();

        void onWindow(int index);
    }

    private static final int K_SECTION = 0;
    private static final int K_ROW = 1;
    private static final int K_CHART = 3;
    private static final int K_EMPTY = 4;

    private static final class Item {
        int kind;
        int index;
        int block;      // which String[] the row belongs to
        int stringRes;
        float y;
        float h;
    }

    private final Palette palette;
    private Listener listener;

    private final Pill[] windowPills = new Pill[3];
    private final Pill refreshPill;
    private final List<ChartView> charts = new ArrayList<ChartView>();

    private String[] totals = new String[0];
    private String[] gwTable = new String[0];
    private String[] modelTable = new String[0];
    private String[] classTable = new String[0];
    private String[] toolTable = new String[0];
    private String[] cost = new String[0];
    private String emptyText;   // null: hidden

    private final Paint pTitle = paint(18f, true);
    private final Paint pCaption = paint(12f, false);
    private final Paint pSection = paint(14f, true);
    private final Paint pRow12 = paint(12f, false);
    private final Paint pRow13 = paint(13f, false);
    private final Paint pRow11 = paint(11f, false);

    private String titleText = "";
    private String captionText = "";
    private float titleLineH;
    private float captionLineH;
    private float sectionLineH;
    private float row11LineH;
    private float row12LineH;
    private float row13LineH;

    private final List<Item> items = new ArrayList<Item>();
    private float pad;
    private float cardPad;
    private float gap;
    private float rowPadV;
    private float sectionTop;
    private float sectionBottom;
    private float titleTop;
    private float contentY;
    private float titleBaseline;
    private float windowRowY;
    private float navPillY;
    private float windowPillY;
    private float windowPillsX;
    private float chartW;

    public StatisticsView(Context context, Palette palette) {
        super(context);
        this.palette = palette;
        setWillNotDraw(false);

        pad = px(R.dimen.screen_padding);
        cardPad = px(R.dimen.card_padding);
        gap = px(R.dimen.card_gap);
        rowPadV = px(R.dimen.row_padding_v);
        sectionTop = px(R.dimen.section_padding_top);
        sectionBottom = px(R.dimen.section_padding_bottom);
        titleTop = cardPad;

        pTitle.setColor(palette.text);
        pCaption.setColor(palette.text3);
        pSection.setColor(palette.text);
        pRow12.setColor(palette.text);
        pRow13.setColor(palette.text);
        pRow11.setColor(palette.text);

        titleText = context.getString(R.string.stats_title);
        titleLineH = lineH(pTitle);
        captionText = context.getString(R.string.stats_window_label)
                .toUpperCase(Locale.ROOT);
        captionLineH = lineH(pCaption);
        sectionLineH = lineH(pSection);
        row11LineH = lineH(pRow11);
        row12LineH = lineH(pRow12);
        row13LineH = lineH(pRow13);

        String[] windowLabels = {
                context.getString(R.string.win_today),
                context.getString(R.string.win_week),
                context.getString(R.string.win_month),
        };
        for (int i = 0; i < windowPills.length; i++) {
            final int index = i;
            windowPills[i] = new Pill(context, palette, 12f, windowLabels[i],
                    Pill.TONE_NEUTRAL);
            windowPills[i].setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (listener != null) {
                        listener.onWindow(index);
                    }
                }
            });
            addView(windowPills[i]);
        }
        refreshPill = new Pill(context, palette, 12f,
                context.getString(R.string.btn_refresh), Pill.TONE_NEUTRAL);
        refreshPill.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (listener != null) {
                    listener.onRefresh();
                }
            }
        });
        addView(refreshPill);
    }

    // ---- data API -------------------------------------------------------------------

    public void setListener(Listener l) {
        listener = l;
    }

    public void setTotals(String[] rows) {
        totals = rows == null ? new String[0] : rows;
        requestLayout();
    }

    public void setGwTable(String[] rows) {
        gwTable = rows == null ? new String[0] : rows;
        requestLayout();
    }

    public void setModelTable(String[] rows) {
        modelTable = rows == null ? new String[0] : rows;
        requestLayout();
    }

    public void setClassTable(String[] rows) {
        classTable = rows == null ? new String[0] : rows;
        requestLayout();
    }

    public void setToolTable(String[] rows) {
        toolTable = rows == null ? new String[0] : rows;
        requestLayout();
    }

    public void setCost(String[] rows) {
        cost = rows == null ? new String[0] : rows;
        requestLayout();
    }

    /** Shows the status line (loading / errors); null hides it. */
    public void setEmptyText(String text) {
        emptyText = text;
        requestLayout();
    }

    /** Adds a chart child (gateway chart first, then the model chart). */
    public void addChart(ChartView chart) {
        if (chart == null || charts.contains(chart)) {
            return;
        }
        charts.add(chart);
        addView(chart);
        requestLayout();
    }

    /** Highlights the selected window pill (alpha parity with the old buttons). */
    public void setSelectedWindow(int index) {
        for (int i = 0; i < windowPills.length; i++) {
            windowPills[i].setAlpha(i == index ? 1.0f : 0.5f);
        }
    }

    // ---- measurement -------------------------------------------------------------------

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        if (w <= 0) {
            w = getResources().getDisplayMetrics().widthPixels;
        }
        for (int i = 0; i < windowPills.length; i++) {
            windowPills[i].measure(MeasureSpec.makeMeasureSpec(0,
                    MeasureSpec.UNSPECIFIED),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }
        refreshPill.measure(MeasureSpec.makeMeasureSpec(0,
                MeasureSpec.UNSPECIFIED),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        chartW = w - 2f * pad;   // the old charts spanned the full content width
        if (chartW < 1f) {
            chartW = 1f;
        }
        int chartSpecW = (int) chartW;
        for (int i = 0; i < charts.size(); i++) {
            charts.get(i).measure(MeasureSpec.makeMeasureSpec(chartSpecW,
                    MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }

        float winH = 0f;
        for (Pill pill : windowPills) {
            winH = Math.max(winH, pill.getMeasuredHeight());
        }
        float headerH = titleTop + Math.max(titleLineH,
                refreshPill.getMeasuredHeight());
        float windowH = Math.max(captionLineH, winH);
        contentY = headerH + windowH + pad;
        titleBaseline = titleTop + titleLineH / 2f;
        windowRowY = headerH;
        navPillY = titleTop
                + (Math.max(titleLineH, refreshPill.getMeasuredHeight())
                - refreshPill.getMeasuredHeight()) / 2f;
        windowPillY = windowRowY + (windowH - winH) / 2f;
        windowPillsX = pad + pCaption.measureText(captionText, 0,
                captionText.length()) + gap;

        items.clear();
        float y = contentY;
        if (emptyText != null) {
            float h = 2f * pad + row13LineH;
            addItem(K_EMPTY, 0, -1, 0, y, h);
            y += h;
        }

        y = addSection(y, R.string.stats_totals);
        y = addRows(y, totals, 0, true, row13LineH);
        y = addSection(y, R.string.section_charts);
        for (int i = 0; i < charts.size(); i++) {
            // card-less charts: the item height is the chart height
            float h = charts.get(i).getMeasuredHeight();
            addItem(K_CHART, i, -1, 0, y, h);
            y += h + gap;
        }
        y = addSection(y, R.string.table_gateways);
        y = addRows(y, gwTable, 1, false, row12LineH);
        y = addSection(y, R.string.table_models);
        y = addRows(y, modelTable, 2, false, row12LineH);
        y = addSection(y, R.string.table_classes);
        y = addRows(y, classTable, 3, false, row12LineH);
        y = addSection(y, R.string.table_tools);
        y = addRows(y, toolTable, 4, false, row12LineH);
        y = addSection(y, R.string.cost_title);
        y = addRows(y, cost, 5, true, row13LineH);

        y += pad;
        setMeasuredDimension(w, Math.max(1, (int) Math.ceil(y)));
    }

    private float addSection(float y, int stringRes) {
        float h = sectionTop + sectionLineH + sectionBottom;
        addItem(K_SECTION, 0, stringRes, 0, y, h);
        return y + h;
    }

    /**
     * Appends the rows of one block at the base line height; the
     * trailing row of the note blocks (totals, cost) draws at 11sp
     * (the old per-row size).
     */
    private float addRows(float y, String[] rows, int block,
                          boolean noteTail, float baseLineH) {
        if (rows.length == 0) {
            return y;
        }
        for (int i = 0; i < rows.length; i++) {
            boolean note = noteTail && i == rows.length - 1;
            float lineH = note ? row11LineH : baseLineH;
            float h = lineH + 2f * rowPadV;
            addItem(K_ROW, i, note ? 1 : 0, block, y, h);
            y += h;
        }
        return y + gap;
    }

    private void addItem(int kind, int index, int stringRes, int block,
                         float y, float h) {
        Item item = new Item();
        item.kind = kind;
        item.index = index;
        item.stringRes = stringRes;
        item.block = block;
        item.y = y;
        item.h = h;
        items.add(item);
    }

    // ---- layout ----------------------------------------------------------------------------

    @Override
    protected void onLayout(boolean changed, int left, int top, int right,
                            int bottom) {
        int w = right - left;
        int pw = refreshPill.getMeasuredWidth();
        int ph = refreshPill.getMeasuredHeight();
        refreshPill.layout((int) (w - pad - pw), (int) navPillY,
                (int) (w - pad), (int) navPillY + ph);
        float wx = windowPillsX;
        for (int i = 0; i < windowPills.length; i++) {
            Pill pill = windowPills[i];
            int pww = pill.getMeasuredWidth();
            int pph = pill.getMeasuredHeight();
            pill.layout((int) wx, (int) windowPillY, (int) wx + pww,
                    (int) windowPillY + pph);
            wx += pww + gap;
        }
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            if (item.kind == K_CHART) {
                ChartView chart = charts.get(item.index);
                int ch = chart.getMeasuredHeight();
                int cy = (int) item.y;
                chart.layout((int) pad, cy, (int) (pad + chartW), cy + ch);
            }
        }
    }

    // ---- draw --------------------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        Draw.text(canvas, pTitle, titleText, pad,
                Draw.baseline(pTitle, titleBaseline));
        Draw.text(canvas, pCaption, captionText, pad,
                Draw.baseline(pCaption, windowRowY + captionLineH / 2f));

        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            switch (item.kind) {
                case K_SECTION:
                    Draw.text(canvas, pSection,
                            getContext().getString(item.stringRes), pad,
                            Draw.baseline(pSection, item.y + sectionTop
                                    + sectionLineH / 2f));
                    break;
                case K_EMPTY:
                    pRow13.setColor(palette.text2);
                    Draw.text(canvas, pRow13, emptyText, pad,
                            Draw.baseline(pRow13, item.y + pad
                                    + row13LineH / 2f));
                    pRow13.setColor(palette.text);
                    break;
                case K_ROW:
                    drawRow(canvas, item);
                    break;
                case K_CHART:
                    // no card: the old statistics layout placed the
                    // ChartViews bare on the window background (the
                    // chart paints its own plot layer); the item only
                    // positions the child.
                    break;
                default:
                    break;
            }
        }
    }

    private void drawRow(Canvas canvas, Item item) {
        String[] rows = blockOf(item.block);
        if (rows == null || item.index >= rows.length) {
            return;
        }
        // the note flag marks the trailing 11sp row; the totals and
        // cost blocks run at 13sp, the tables at 12sp (old sizes)
        boolean note = item.stringRes == 1;
        Paint p = note ? pRow11
                : (item.block == 0 || item.block == 5 ? pRow13 : pRow12);
        float lineH = note ? row11LineH
                : (item.block == 0 || item.block == 5 ? row13LineH
                        : row12LineH);
        Draw.text(canvas, p, rows[item.index], pad,
                Draw.baseline(p, item.y + rowPadV + lineH / 2f));
    }

    private String[] blockOf(int block) {
        switch (block) {
            case 0:
                return totals;
            case 1:
                return gwTable;
            case 2:
                return modelTable;
            case 3:
                return classTable;
            case 4:
                return toolTable;
            default:
                return cost;
        }
    }

    // ---- small helpers ------------------------------------------------------------------------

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
