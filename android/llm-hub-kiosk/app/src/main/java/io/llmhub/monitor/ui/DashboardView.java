package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import org.rigweb.android.common.Draw;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.llmhub.monitor.R;

/**
 * The dashboard screen (plan §13.3) as one custom-canvas view
 * (R2 phase 2, Q35/Q39): gateway blocks, model load, routes, the live
 * charts and the recent switches are all drawn with the common Draw
 * primitives in the 4B palette; the interactive controls are pill
 * children (nav, chart windows, all-switches) and the ChartView
 * children of the chart cards. The widget layout
 * (activity_dashboard.xml) is gone — res/layout/ was deleted with the
 * port.
 *
 * <p>The view measures itself at its full content height and the
 * activity wraps it in a ScrollView — the rig-web kiosk SettingsView /
 * ModelsActivity pattern (no internal scroll state; children are laid
 * out in content coordinates and the platform routes their touches).
 * Interpretation in the batch report: the old header row was fixed
 * above the scroll area; here the whole screen scrolls as one canvas
 * (every control stays reachable — navigation parity holds).</p>
 *
 * <p>Zero per-frame allocations (§13.4): every Paint is a field built
 * once, the row strings and colors are prebuilt by the activity at
 * data-update time, and {@link #onDraw} only issues draw calls. The
 * layout item list is rebuilt in {@link #onMeasure} — a data-update
 * frequency, never a frame frequency.</p>
 */
public final class DashboardView extends ViewGroup {

    /** One gateway card's prepared content (built by the activity). */
    public static final class GatewayRow {
        public String name;
        public String status;
        public int statusColor;
        public String stats;
        public boolean paid;
        public boolean external;
    }

    /** One model card's prepared content (built by the activity). */
    public static final class ModelRow {
        public String id;
        public String status;
        public int statusColor;
        public String load;
        public boolean active;
    }

    /** The screen's interactive callbacks (implemented by the activity). */
    public interface Listener {
        void onStats();

        void onSwitches();

        void onModels();

        void onAllSwitches();

        /** The hidden settings entry (§13.3): long press on the title. */
        void onTitleLongPress();

        /** A chart-window pill was tapped (index into the window list). */
        void onWindow(int index);
    }

    // ---- item kinds of the layout walk --------------------------------------

    private static final int K_SECTION = 0;
    private static final int K_GATEWAY = 1;
    private static final int K_MODEL = 2;
    private static final int K_ROUTE = 3;
    private static final int K_SWITCH = 4;
    private static final int K_CHART = 5;
    private static final int K_EMPTY = 6;
    private static final int K_ALLSW = 7;

    private static final class Item {
        int kind;
        int index;
        int stringRes;
        float y;
        float h;
    }

    private final Palette palette;
    private Listener listener;

    // ---- children -------------------------------------------------------------

    private final Pill[] navPills = new Pill[3];
    private final Pill[] windowPills = new Pill[4];
    private final Pill allSwitchesPill;
    private final List<ChartView> charts = new ArrayList<ChartView>();

    // ---- data -------------------------------------------------------------------

    private String statusText = "";
    /** The optional version line under the status line (the installed
     *  app version + the connected hub's version; empty hides it —
     *  owner directive 2026-12-31). */
    private String versionText = "";
    private GatewayRow[] gateways = new GatewayRow[0];
    private ModelRow[] models = new ModelRow[0];
    private String[] routes = new String[0];
    private String[] switches = new String[0];

    // ---- paints and metrics (built once; onDraw never allocates) ----------------

    private final Paint pTitle = paint(18f, true);
    private final Paint pCaption = paint(12f, false);
    private final Paint pSection = paint(14f, true);
    private final Paint pName = paint(15f, true);
    private final Paint pModelId = paint(14f, true);
    private final Paint pBody12 = paint(12f, false);
    private final Paint pBody13 = paint(13f, false);
    private final Paint pBadge = paint(10f, false);
    private final Paint pCardFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pCardBorder = strokePaint();
    private final Paint pBadgeFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBadgeBorder = strokePaint();

    private String titleText = "";
    private String captionText = "";
    private float titleLineH;
    private float captionLineH;
    private float sectionLineH;
    private float nameLineH;
    private float modelIdLineH;
    private float body12LineH;
    private float body13LineH;
    private float badgeLineH;
    private float titleWidth;

    // ---- layout cache (computed in onMeasure; draw and layout cannot diverge) ---

    private final List<Item> items = new ArrayList<Item>();
    private float pad;
    private float cardPad;
    private float gap;
    private float badgePadH;
    private float badgePadV;
    private float sectionTop;
    private float sectionBottom;
    private float titleTop;
    private float statusTop;
    private float versionBaseline;
    private float contentY;
    private float titleBaseline;
    private float statusBaseline;
    private float windowRowY;
    private float navPillY;
    private float windowPillY;
    private float windowPillsX;
    private float chartW;

    // ---- the hidden settings gesture ----------------------------------------------

    private final Runnable titleLongPress = new Runnable() {
        @Override
        public void run() {
            if (listener != null) {
                listener.onTitleLongPress();
            }
        }
    };
    private int longPressSlop;
    private boolean longPressPending;
    private float downX;
    private float downY;

    public DashboardView(Context context, Palette palette) {
        super(context);
        this.palette = palette;
        // the view draws its own content and carries no background
        setWillNotDraw(false);
        longPressSlop = ViewConfiguration.get(context)
                .getScaledTouchSlop();

        pad = px(R.dimen.screen_padding);
        cardPad = px(R.dimen.card_padding);
        gap = px(R.dimen.card_gap);
        badgePadH = px(R.dimen.badge_padding_h);
        badgePadV = px(R.dimen.badge_padding_v);
        sectionTop = px(R.dimen.section_padding_top);
        sectionBottom = px(R.dimen.section_padding_bottom);
        titleTop = cardPad;   // the old header row padded card_padding on top

        pTitle.setColor(palette.text);
        pCaption.setColor(palette.text3);
        pSection.setColor(palette.text);
        pName.setColor(palette.text);
        pModelId.setColor(palette.text);
        pCardFill.setColor(palette.panel);
        pCardBorder.setColor(palette.border);
        pCardBorder.setStrokeWidth(px(1f));
        pBadgeBorder.setStrokeWidth(px(1f));

        titleText = context.getString(R.string.app_name);
        titleLineH = lineH(pTitle);
        titleWidth = pTitle.measureText(titleText, 0, titleText.length());
        // The caption tier renders small caps (the old CaptionLabel
        // style's textAllCaps): upper-cased once here, not per frame.
        captionText = context.getString(R.string.chart_window_label)
                .toUpperCase(Locale.ROOT);
        captionLineH = lineH(pCaption);
        sectionLineH = lineH(pSection);
        nameLineH = lineH(pName);
        modelIdLineH = lineH(pModelId);
        body12LineH = lineH(pBody12);
        body13LineH = lineH(pBody13);
        badgeLineH = lineH(pBadge);

        String[] navLabels = {
                context.getString(R.string.nav_stats),
                context.getString(R.string.nav_switches),
                context.getString(R.string.nav_models),
        };
        for (int i = 0; i < navPills.length; i++) {
            final int which = i;
            navPills[i] = new Pill(context, palette, 12f, navLabels[i],
                    Pill.TONE_NEUTRAL);
            navPills[i].setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (listener == null) {
                        return;
                    }
                    if (which == 0) {
                        listener.onStats();
                    } else if (which == 1) {
                        listener.onSwitches();
                    } else {
                        listener.onModels();
                    }
                }
            });
            addView(navPills[i]);
        }
        String[] windowLabels = {
                context.getString(R.string.win_60),
                context.getString(R.string.win_300),
                context.getString(R.string.win_900),
                context.getString(R.string.win_3600),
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
        allSwitchesPill = new Pill(context, palette, 12f,
                context.getString(R.string.btn_all_switches),
                Pill.TONE_NEUTRAL);
        allSwitchesPill.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (listener != null) {
                    listener.onAllSwitches();
                }
            }
        });
        addView(allSwitchesPill);
    }

    // ---- data API (the activity; allocations here are data-update, not frames) --

    public void setListener(Listener l) {
        listener = l;
    }

    public void setStatusText(String text) {
        statusText = text == null ? "" : text;
        invalidate();
    }

    /** The version line under the status line; an empty text hides the
     *  line (the hub version is absent until the first state poll, the
     *  app version is always shown). */
    public void setVersionText(String text) {
        versionText = text == null ? "" : text;
        invalidate();
    }

    public void setGatewayRows(GatewayRow[] rows) {
        gateways = rows == null ? new GatewayRow[0] : rows;
        requestLayout();
    }

    public void setModelRows(ModelRow[] rows) {
        models = rows == null ? new ModelRow[0] : rows;
        requestLayout();
    }

    public void setRouteRows(String[] rows) {
        routes = rows == null ? new String[0] : rows;
        requestLayout();
    }

    public void setSwitchRows(String[] rows) {
        switches = rows == null ? new String[0] : rows;
        requestLayout();
    }

    /** Adds a chart child (gateway chart first, then the model charts). */
    public void addChart(ChartView chart) {
        if (chart == null || charts.contains(chart)) {
            return;
        }
        charts.add(chart);
        addView(chart);
        requestLayout();
    }

    /** Removes a chart child (a model went inactive). */
    public void removeChart(ChartView chart) {
        if (chart == null || !charts.remove(chart)) {
            return;
        }
        removeView(chart);
        requestLayout();
    }

    /** Highlights the selected window pill (alpha parity with the old buttons). */
    public void setSelectedWindow(int index) {
        for (int i = 0; i < windowPills.length; i++) {
            windowPills[i].setAlpha(i == index ? 1.0f : 0.5f);
        }
    }

    // ---- measurement --------------------------------------------------------------

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        if (w <= 0) {
            w = getResources().getDisplayMetrics().widthPixels;
        }
        for (int i = 0; i < navPills.length; i++) {
            navPills[i].measure(MeasureSpec.makeMeasureSpec(0,
                    MeasureSpec.UNSPECIFIED),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }
        for (int i = 0; i < windowPills.length; i++) {
            windowPills[i].measure(MeasureSpec.makeMeasureSpec(0,
                    MeasureSpec.UNSPECIFIED),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }
        allSwitchesPill.measure(MeasureSpec.makeMeasureSpec(0,
                MeasureSpec.UNSPECIFIED),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        chartW = w - 2f * (pad + cardPad);
        if (chartW < 1f) {
            chartW = 1f;
        }
        int chartSpecW = (int) chartW;
        for (int i = 0; i < charts.size(); i++) {
            ChartView chart = charts.get(i);
            chart.measure(MeasureSpec.makeMeasureSpec(chartSpecW,
                    MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }

        // ---- header geometry ------------------------------------------------------
        float navH = 0f;
        for (Pill pill : navPills) {
            navH = Math.max(navH, pill.getMeasuredHeight());
        }
        float winH = 0f;
        for (Pill pill : windowPills) {
            winH = Math.max(winH, pill.getMeasuredHeight());
        }
        float headerH = titleTop + Math.max(titleLineH, navH);
        // The optional version line adds one body line under the status
        // line while its text is non-empty (owner directive 2026-12-31).
        float versionH = versionText.isEmpty() ? 0f : body12LineH;
        float statusH = statusTop + body12LineH + versionH;
        float windowH = Math.max(captionLineH, winH);

        contentY = headerH + statusH + windowH + pad;
        titleBaseline = titleTop + titleLineH / 2f;
        statusBaseline = headerH + statusTop + body12LineH / 2f;
        versionBaseline = headerH + statusTop + body12LineH + versionH / 2f;
        windowRowY = headerH + statusH;
        navPillY = titleTop + (Math.max(titleLineH, navH) - navH) / 2f;
        windowPillY = windowRowY + (windowH - winH) / 2f;
        windowPillsX = pad + pCaption.measureText(captionText, 0,
                captionText.length()) + gap;

        // ---- the content walk (single source of truth for draw and layout) --------
        items.clear();
        float y = contentY;

        y = addSection(y, R.string.section_gateways);
        if (gateways.length == 0) {
            y = addEmpty(y, R.string.empty_no_gateways);
        } else {
            for (int i = 0; i < gateways.length; i++) {
                float h = 2f * cardPad + nameLineH + body12LineH
                        + body13LineH;
                addItem(K_GATEWAY, i, 0, y, h);
                y += h + gap;
            }
        }

        y = addSection(y, R.string.section_models);
        if (models.length == 0) {
            y = addEmpty(y, R.string.empty_no_models);
        } else {
            for (int i = 0; i < models.length; i++) {
                float h = 2f * cardPad + modelIdLineH + 2f * body12LineH;
                addItem(K_MODEL, i, 0, y, h);
                y += h + gap;
            }
        }

        y = addSection(y, R.string.section_routes);
        if (routes.length == 0) {
            y = addEmpty(y, R.string.empty_none);
        } else {
            for (int i = 0; i < routes.length; i++) {
                float h = 2f * cardPad + body13LineH;
                addItem(K_ROUTE, i, 0, y, h);
                y += h + gap;
            }
        }

        y = addSection(y, R.string.section_charts);
        for (int i = 0; i < charts.size(); i++) {
            float h = 2f * cardPad + charts.get(i).getMeasuredHeight();
            addItem(K_CHART, i, 0, y, h);
            y += h + gap;
        }

        y = addSection(y, R.string.section_recent_switches);
        if (switches.length == 0) {
            y = addEmpty(y, R.string.empty_no_switches);
        } else {
            for (int i = 0; i < switches.length; i++) {
                float h = 2f * cardPad + body12LineH;
                addItem(K_SWITCH, i, 0, y, h);
                y += h + gap;
            }
        }

        float swY = y + gap;   // the old button's marginTop: card_gap
        addItem(K_ALLSW, 0, 0, swY, allSwitchesPill.getMeasuredHeight());
        y = swY + allSwitchesPill.getMeasuredHeight() + pad;

        setMeasuredDimension(w, Math.max(1, (int) Math.ceil(y)));
    }

    /**
     * Appends a section-label item at the cursor and returns the new
     * cursor. The block carries the SectionLabel style's padding:
     * 16dp top, the label line, 6dp bottom.
     */
    private float addSection(float y, int stringRes) {
        float h = sectionTop + sectionLineH + sectionBottom;
        addItem(K_SECTION, 0, stringRes, y, h);
        return y + h;
    }

    /** Appends an empty-state label item and returns the new cursor. */
    private float addEmpty(float y, int stringRes) {
        float h = 2f * cardPad + body13LineH;
        addItem(K_EMPTY, 0, stringRes, y, h);
        return y + h + gap;
    }

    private void addItem(int kind, int index, int stringRes, float y,
                         float h) {
        Item item = new Item();
        item.kind = kind;
        item.index = index;
        item.stringRes = stringRes;
        item.y = y;
        item.h = h;
        items.add(item);
    }

    // ---- layout ---------------------------------------------------------------------

    @Override
    protected void onLayout(boolean changed, int left, int top, int right,
                            int bottom) {
        int w = right - left;
        // header pills: nav right-aligned, window pills after the caption
        float navRight = w - pad;
        for (int i = navPills.length - 1; i >= 0; i--) {
            Pill pill = navPills[i];
            int pw = pill.getMeasuredWidth();
            int ph = pill.getMeasuredHeight();
            navRight -= pw;
            pill.layout((int) navRight, (int) navPillY,
                    (int) navRight + pw, (int) navPillY + ph);
            navRight -= gap;
        }
        float wx = windowPillsX;
        for (int i = 0; i < windowPills.length; i++) {
            Pill pill = windowPills[i];
            int pw = pill.getMeasuredWidth();
            int ph = pill.getMeasuredHeight();
            pill.layout((int) wx, (int) windowPillY, (int) wx + pw,
                    (int) windowPillY + ph);
            wx += pw + gap;
        }
        // the content items position the chart children and the pill
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            if (item.kind == K_CHART) {
                ChartView chart = charts.get(item.index);
                int ch = chart.getMeasuredHeight();
                int cy = (int) item.y;
                int cx = (int) (pad + cardPad);
                chart.layout(cx, cy, cx + (int) chartW, cy + ch);
            } else if (item.kind == K_ALLSW) {
                int pw = allSwitchesPill.getMeasuredWidth();
                int ph = allSwitchesPill.getMeasuredHeight();
                allSwitchesPill.layout((int) pad, (int) item.y,
                        (int) pad + pw, (int) item.y + ph);
            }
        }
    }

    // ---- draw ------------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        // header: title (the hidden settings gesture target), status,
        // the optional version line, caption
        Draw.text(canvas, pTitle, titleText, pad,
                Draw.baseline(pTitle, titleBaseline));
        Draw.text(canvas, pBody12, statusText, pad,
                Draw.baseline(pBody12, statusBaseline));
        if (!versionText.isEmpty()) {
            // pCaption carries the fixed dim tier color (set once in the
            // constructor; nothing mutates it), so the line needs no
            // color juggling here.
            Draw.text(canvas, pCaption, versionText, pad,
                    Draw.baseline(pCaption, versionBaseline));
        }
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
                case K_GATEWAY:
                    drawGateway(canvas, item);
                    break;
                case K_MODEL:
                    drawModel(canvas, item);
                    break;
                case K_ROUTE:
                    drawSimpleCard(canvas, item, routes[item.index], pBody13,
                            body13LineH, palette.text);
                    break;
                case K_SWITCH:
                    drawSimpleCard(canvas, item, switches[item.index],
                            pBody12, body12LineH, palette.text);
                    break;
                case K_CHART:
                    drawCard(canvas, pad, item.y, getWidth() - 2f * pad,
                            item.h, palette.panel, palette.border);
                    break;
                case K_EMPTY:
                    pBody13.setColor(palette.text2);
                    Draw.text(canvas, pBody13,
                            getContext().getString(item.stringRes),
                            pad + cardPad,
                            Draw.baseline(pBody13, item.y + cardPad
                                    + body13LineH / 2f));
                    break;
                default:
                    break;   // K_ALLSW: the pill child draws itself
            }
        }
    }

    private void drawGateway(Canvas canvas, Item item) {
        GatewayRow row = gateways[item.index];
        float x = pad;
        float w = getWidth() - 2f * pad;
        drawCard(canvas, x, item.y, w, item.h, palette.panel, palette.border);
        float tx = x + cardPad;
        float nameCy = item.y + cardPad + nameLineH / 2f;
        Draw.text(canvas, pName, row.name, tx, Draw.baseline(pName, nameCy));
        float bx = tx + pName.measureText(row.name, 0, row.name.length())
                + gap;
        if (row.paid) {
            bx = drawBadge(canvas, bx, nameCy,
                    getContext().getString(R.string.badge_paid),
                    palette.badgePaidInk, palette.badgePaidTint,
                    palette.badgePaidBorder);
        }
        if (row.external) {
            drawBadge(canvas, bx, nameCy,
                    getContext().getString(R.string.badge_external),
                    palette.badgeExternalInk, palette.badgeExternalTint,
                    palette.badgeExternalBorder);
        }
        float statusCy = item.y + cardPad + nameLineH + body12LineH / 2f;
        pBody12.setColor(row.statusColor);
        Draw.text(canvas, pBody12, row.status, tx,
                Draw.baseline(pBody12, statusCy));
        pBody12.setColor(palette.text2);
        float statsCy = item.y + cardPad + nameLineH + body12LineH
                + body13LineH / 2f;
        Draw.text(canvas, pBody13, row.stats, tx,
                Draw.baseline(pBody13, statsCy));
    }

    private void drawModel(Canvas canvas, Item item) {
        ModelRow row = models[item.index];
        float x = pad;
        float w = getWidth() - 2f * pad;
        // inactive models dim to 50 % (§12.1) — the old card alpha, now
        // alpha-composed colors (no per-frame layer)
        int alpha = row.active ? 255 : 128;
        drawCard(canvas, x, item.y, w, item.h,
                Draw.withAlpha(palette.panel, alpha),
                Draw.withAlpha(palette.border, alpha));
        float tx = x + cardPad;
        float idCy = item.y + cardPad + modelIdLineH / 2f;
        pModelId.setColor(Draw.withAlpha(palette.text, alpha));
        Draw.text(canvas, pModelId, row.id, tx,
                Draw.baseline(pModelId, idCy));
        float statusCy = item.y + cardPad + modelIdLineH + body12LineH / 2f;
        pBody12.setColor(Draw.withAlpha(row.statusColor, alpha));
        Draw.text(canvas, pBody12, row.status, tx,
                Draw.baseline(pBody12, statusCy));
        pBody12.setColor(palette.text2);
        float loadCy = item.y + cardPad + modelIdLineH + 2f * body12LineH / 2f;
        Draw.text(canvas, pBody12, row.load, tx,
                Draw.baseline(pBody12, loadCy));
    }

    private void drawSimpleCard(Canvas canvas, Item item, String text,
                                Paint textPaint, float lineH, int color) {
        float x = pad;
        float w = getWidth() - 2f * pad;
        drawCard(canvas, x, item.y, w, item.h, palette.panel, palette.border);
        textPaint.setColor(color);
        float cy = item.y + cardPad + lineH / 2f;
        Draw.text(canvas, textPaint, text, x + cardPad,
                Draw.baseline(textPaint, cy));
    }

    private float drawBadge(Canvas canvas, float x, float cy, String text,
                            int ink, int tint, int borderCol) {
        float tw = pBadge.measureText(text, 0, text.length());
        float w = 2f * badgePadH + tw;
        float h = badgeLineH + 2f * badgePadV;
        float top = cy - h / 2f;
        // the badge_*_bg drawables' fixed 8dp chip corners (token parity)
        float radius = px(8f);
        pBadgeFill.setColor(tint);
        Draw.roundRect(canvas, pBadgeFill, x, top, x + w, top + h, radius,
                radius);
        pBadgeBorder.setColor(borderCol);
        float hw = px(1f) / 2f;
        Draw.roundRect(canvas, pBadgeBorder, x + hw, top + hw, x + w - hw,
                top + h - hw, radius, radius);
        pBadge.setColor(ink);
        Draw.text(canvas, pBadge, text, x + badgePadH,
                Draw.baseline(pBadge, cy));
        return x + w + gap;
    }

    private void drawCard(Canvas canvas, float x, float y, float w, float h,
                          int fill, int borderCol) {
        pCardFill.setColor(fill);
        pCardBorder.setColor(borderCol);
        float radius = px(14f);   // the card_bg drawables' corner radius
        Draw.card(canvas, pCardFill, pCardBorder, x, y, w, h, radius,
                px(1f));
    }

    // ---- the hidden settings gesture --------------------------------------------------

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getX();
                downY = ev.getY();
                if (inTitleRect(downX, downY)) {
                    longPressPending = true;
                    postDelayed(titleLongPress,
                            ViewConfiguration.getLongPressTimeout());
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (longPressPending
                        && (Math.abs(ev.getX() - downX) > longPressSlop
                        || Math.abs(ev.getY() - downY) > longPressSlop
                        || !inTitleRect(ev.getX(), ev.getY()))) {
                    cancelTitleLongPress();
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                cancelTitleLongPress();
                break;
            default:
                break;
        }
        return super.onTouchEvent(ev);
    }

    private void cancelTitleLongPress() {
        if (longPressPending) {
            longPressPending = false;
            removeCallbacks(titleLongPress);
        }
    }

    private boolean inTitleRect(float x, float y) {
        return x >= pad && x <= titleWidth + pad + gap
                && y >= titleTop && y <= titleTop + titleLineH;
    }

    // ---- small helpers -------------------------------------------------------------------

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
