package io.llmhub.monitor.ui;

import io.llmhub.monitor.R;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.View;

import java.util.Locale;
import org.rigweb.android.common.ChartEngine;

/**
 * The dashboard chart view (plan §13.4, §12.2): a pure-canvas, zero
 * external dependency, hardware-accelerated chart.
 *
 * <p>Performance contract (§13.4), and how this view meets it:</p>
 * <ul>
 *   <li>Zero allocations in {@code onDraw}: every Paint, Path, RectF and
 *       StringBuilder is an object field; label strings are cached and
 *       rebuilt only when the y scale changes (a data change, never a
 *       frame change).</li>
 *   <li>ONE preallocated Path per series per geometry (line + fill):
 *       paths are reset and refilled only when the data revision changes
 *       or the viewport re-anchors backwards — never per frame. The
 *       smooth slide between arriving points is a canvas translation:
 *       paths are built in edge-relative coordinates and slid with
 *       {@code canvas.translate} (interpretation in the batch report).</li>
 *   <li>Static layers (plot background, frame, x grid, relative-time
 *       labels, title) are baked into an offscreen bitmap and blitted;
 *       the bitmap is recreated only on size change (and on an explicit
 *       window/title configuration change, which is a size-class event
 *       for the chart).</li>
 *   <li>Redraws are capped at ~10 Hz and run only while the view is
 *       visible: a {@link Handler} ticker gated by {@link
 *       #setLiveVisible(boolean)} (the activities drive it from their
 *       lifecycle) plus an {@code isShown()} check.</li>
 *   <li>All geometry is precomputed in {@code onSizeChanged}: base unit
 *       {@code u = min(w/1024, h/600)}, fonts, grids, steps; the view
 *       measures itself 16:9 (§13.4 chart blocks).</li>
 *   <li>No software layers, no shadows/blur, no saveLayer — hardware
 *       acceleration stays on (§13.2).</li>
 * </ul>
 *
 * <p>Viewport: the right edge slides along real time at now − 1.2 s
 * (§12.2, the rules live in {@link ChartEngine#edgeMs}); null values and
 * time breaks break the line — a value is never drawn as zero.</p>
 */
public final class ChartView extends View {

    /** The redraw cap: ~10 Hz (§13.4). */
    private static final long FRAME_MS = 100L;
    /** Points up to this far past the right edge are built (slide-in). */
    private static final double RIGHT_MARGIN_S = 4.0;
    /** The y grid divisions (5 lines including the floor). */
    private static final int Y_DIVISIONS = 4;
    /** The area-fill alpha: ~22 % dark / ~10 % light (standard). */
    private static final int FILL_ALPHA_DARK = 0x38;
    private static final int FILL_ALPHA_LIGHT = 0x1A;

    private ChartEngine engine;
    private String title = "";
    private String emptyText = "";

    // ---- paints (fields — zero allocations in onDraw) -----------------------
    private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // ---- preallocated paths (rebuilt only when data changes, §13.4) ---------
    private Path[] linePaths = new Path[0];
    private Path[] fillPaths = new Path[0];
    private final RectF plotRect = new RectF();
    private final RectF clipRect = new RectF();

    // ---- static layer (baked; bitmap recreated only on size change) ---------
    private Bitmap staticBmp;
    private Canvas staticCanvas;
    private double bakedWindowS = -1.0;
    private String bakedTitle = null;

    // ---- geometry, precomputed in onSizeChanged (§13.4) ---------------------
    private float u = 1.0f;
    private float padL;
    private float padR;
    private float padT;
    private float padB;
    private float plotW;
    private float plotH;
    private float plotBottom;
    private float pxPerSec;
    private float xLabelBaseline;
    private float titleBaseline;
    private int gridXCount;
    private float[] gridXPx = new float[0];
    private String[] gridXLabels = new String[0];
    private final float[] yGridPx = new float[Y_DIVISIONS + 1];
    private String[] y1Labels = new String[Y_DIVISIONS + 1];
    private String[] y2Labels = new String[Y_DIVISIONS + 1];
    private float[] legendX = new float[0];
    private float legendBaseline;
    private final StringBuilder sb = new StringBuilder();

    // ---- smoothing scratch buffers (per series, allocated once) -------------
    private double[][] srcTs = new double[0][];
    private double[][] srcVal = new double[0][];
    private double[][] meanTs = new double[0][];
    private double[][] meanVal = new double[0][];
    private int[][] runStart = new int[0][];
    private int[][] runEnd = new int[0][];
    private int[] buildColors = new int[0];

    // ---- draw state ----------------------------------------------------------
    private long builtRev = Long.MIN_VALUE;
    private double builtEdgeSec = 0.0;
    private boolean builtValid = false;
    private double lastEdgeSec = 0.0;
    private boolean haveLastEdge = false;
    private long drawnRev = Long.MIN_VALUE;
    private double yMax1 = 1.0;
    private double yMax2 = 1.0;
    private boolean hasAxis2 = false;
    private int axis2Color = 0xFF888888;
    private int bgColor = 0xFF000000;
    private int textColorPrimary = 0xFFFFFFFF;
    private int textColorSecondary = 0xFF888888;
    private int textColorFaint = 0xFF888888;
    private int fillAlpha = FILL_ALPHA_DARK;
    private boolean lightTheme = false;

    // ---- ticker (≤ 10 Hz, only while visible) --------------------------------
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean liveVisible = false;
    private boolean emptyDrawn = false;
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!liveVisible) {
                return;
            }
            // The frame gate lives HERE, not in onDraw: a hardware view
            // that is invalidated but draws nothing goes blank, so a
            // parked chart simply does not get invalidated (§12.2: with
            // no new data the edge parks and frames are not drawn).
            if (isShown() && shouldRedraw()) {
                invalidate();
            }
            handler.postDelayed(this, FRAME_MS);
        }
    };

    /** True when a frame must be drawn (new data or a moving edge). */
    private boolean shouldRedraw() {
        if (engine == null || engine.seriesCount() == 0) {
            return !emptyDrawn;
        }
        double frontier = engine.frontierSec();
        if (frontier <= 0.0) {
            return !emptyDrawn;
        }
        emptyDrawn = false;
        if (!builtValid || !haveLastEdge) {
            return true;
        }
        if (engine.revision() != drawnRev) {
            return true;
        }
        double nowMs = (double) System.currentTimeMillis();
        double edgeSec = ChartEngine.edgeMs(nowMs, frontier * 1000.0,
                lastEdgeSec * 1000.0, false) / 1000.0;
        return edgeSec != lastEdgeSec;
    }

    public ChartView(Context context) {
        this(context, null);
    }

    public ChartView(Context context, AttributeSet attrs) {
        super(context, attrs);
        initPaints();
    }

    private void initPaints() {
        bgColor = Themes.themeAttr(getContext(), android.R.attr.colorBackground);
        textColorPrimary = Themes.themeAttr(getContext(), android.R.attr.textColorPrimary);
        textColorSecondary = Themes.themeAttr(getContext(), android.R.attr.textColorSecondary);
        textColorFaint = Themes.themeAttr(getContext(), R.attr.llmhubTextFaint);
        lightTheme = Themes.themeIndex(getContext()) == Themes.LIGHT;
        fillAlpha = lightTheme ? FILL_ALPHA_LIGHT : FILL_ALPHA_DARK;
        Fonts.ensure(getContext());
        framePaint.setColor(Themes.withAlpha(textColorSecondary, 0x66));
        // The grid/hairlines use the soft-border token (standard).
        gridPaint.setColor(Themes.themeAttr(getContext(), R.attr.llmhubBorderSoft));
        // Ticks and captions are the faint tier; the title the primary
        // tier in bold — the one bundled type set on every screen.
        axisTextPaint.setColor(textColorFaint);
        axisTextPaint.setTypeface(Fonts.regular());
        titlePaint.setColor(textColorPrimary);
        titlePaint.setTypeface(Fonts.bold());
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeCap(Paint.Cap.ROUND);
        fillPaint.setStyle(Paint.Style.FILL);
        dotPaint.setStyle(Paint.Style.FILL);
    }

    // ---- public configuration -------------------------------------------------

    /** Attach the data engine (series + rings); null detaches. */
    public void setEngine(ChartEngine newEngine) {
        this.engine = newEngine;
        builtValid = false;
        haveLastEdge = false;
        emptyDrawn = false;
        ensureBuffers();
        bakeStatic();
        invalidate();
    }

    public ChartEngine getEngine() {
        return engine;
    }

    /** The chart title, baked into the static layer. */
    public void setTitle(String newTitle) {
        this.title = newTitle == null ? "" : newTitle;
        bakeStatic();
        invalidate();
    }

    /** The localized "no data" plate text (§12.2 degradation plate). */
    public void setEmptyText(String text) {
        this.emptyText = text == null ? "" : text;
        invalidate();
    }

    /**
     * The chart window changed ({@link ChartEngine#setWindowSeconds}):
     * recompute the geometry and re-bake the static layer.
     */
    public void windowChanged() {
        int w = getWidth();
        int h = getHeight();
        if (w > 0 && h > 0) {
            computeGeometry(w, h);
            bakeStatic();
            builtValid = false;
            haveLastEdge = false;
            invalidate();
        }
    }

    /**
     * Gate the ticker: true while the hosting screen is visible
     * (the activities call this from onResume/onPause — §13.4 redraws
     * only while the screen is visible).
     */
    public void setLiveVisible(boolean visible) {
        liveVisible = visible;
        handler.removeCallbacks(ticker);
        if (visible && isAttachedToWindow()) {
            handler.postDelayed(ticker, FRAME_MS);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (liveVisible) {
            handler.postDelayed(ticker, FRAME_MS);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacks(ticker);
        super.onDetachedFromWindow();
    }

    // ---- measurement: 16:9 chart blocks (§13.4) -------------------------------

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h;
        if (MeasureSpec.getMode(heightSpec) == MeasureSpec.EXACTLY) {
            h = MeasureSpec.getSize(heightSpec);
        } else {
            if (w <= 0) {
                w = getResources().getDisplayMetrics().widthPixels;
            }
            h = w * 9 / 16;
        }
        setMeasuredDimension(w, Math.max(h, 1));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) {
            return;
        }
        computeGeometry(w, h);
        bakeStatic();
        builtValid = false;
        haveLastEdge = false;
        invalidate();
    }

    private void computeGeometry(int w, int h) {
        u = Math.min(w / 1024.0f, h / 600.0f);
        if (u < 0.2f) {
            u = 0.2f;
        }
        padL = 34.0f * u;
        padR = 34.0f * u;
        padT = 20.0f * u;
        padB = 16.0f * u;
        plotW = Math.max(1.0f, w - padL - padR);
        plotH = Math.max(1.0f, h - padT - padB);
        plotBottom = padT + plotH;
        double window = engine == null
                ? ChartEngine.DEFAULT_WINDOW_S : engine.windowSeconds();
        pxPerSec = (float) (plotW / Math.max(1.0, window));
        linePaint.setStrokeWidth(Math.max(1.5f, 1.75f * u));
        gridPaint.setStrokeWidth(Math.max(0.75f, u));
        framePaint.setStrokeWidth(Math.max(1.0f, u));
        axisTextPaint.setTextSize(Math.max(8.0f, 9.5f * u));
        titlePaint.setTextSize(Math.max(10.0f, 12.0f * u));
        xLabelBaseline = plotBottom + axisTextPaint.getTextSize() + 1.5f * u;
        titleBaseline = padT - 4.0f * u;
        legendBaseline = titleBaseline;
        plotRect.set(padL, padT, padL + plotW, plotBottom);
        clipRect.set(padL, padT, padL + plotW + 1.0f, plotBottom + 1.0f);
        for (int i = 0; i <= Y_DIVISIONS; i++) {
            yGridPx[i] = plotBottom - plotH * i / (float) Y_DIVISIONS;
        }
        ensureBuffers();
    }

    private void ensureBuffers() {
        int n = engine == null ? 0 : engine.seriesCount();
        int cap = engine == null ? ChartEngine.DEFAULT_CAPACITY : engine.capacity();
        if (linePaths.length != n) {
            linePaths = new Path[n];
            fillPaths = new Path[n];
            buildColors = new int[n];
            for (int i = 0; i < n; i++) {
                linePaths[i] = new Path();
                fillPaths[i] = new Path();
            }
        }
        if (srcTs.length != n) {
            srcTs = new double[n][];
            srcVal = new double[n][];
            meanTs = new double[n][];
            meanVal = new double[n][];
            runStart = new int[n][];
            runEnd = new int[n][];
            for (int i = 0; i < n; i++) {
                srcTs[i] = new double[cap];
                srcVal[i] = new double[cap];
                meanTs[i] = new double[cap];
                meanVal[i] = new double[cap];
                runStart[i] = new int[cap];
                runEnd[i] = new int[cap];
            }
        }
    }

    // ---- static layer ----------------------------------------------------------

    private void bakeStatic() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || engine == null) {
            return;
        }
        double window = engine.windowSeconds();
        boolean sizeChanged = staticBmp == null
                || staticBmp.getWidth() != w || staticBmp.getHeight() != h;
        boolean configChanged = sizeChanged || window != bakedWindowS
                || !title.equals(bakedTitle);
        if (!configChanged) {
            return;
        }
        if (sizeChanged) {
            // The bitmap is recreated only on size change (§13.4).
            staticBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            staticCanvas = new Canvas(staticBmp);
        }
        bakedWindowS = window;
        bakedTitle = title;

        staticCanvas.drawColor(bgColor);
        computeGridX();
        staticCanvas.drawRect(plotRect, framePaint);
        axisTextPaint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < gridXCount; i++) {
            float x = gridXPx[i];
            staticCanvas.drawLine(x, padT, x, plotBottom, gridPaint);
            staticCanvas.drawText(gridXLabels[i], x, xLabelBaseline, axisTextPaint);
        }
        axisTextPaint.setTextAlign(Paint.Align.LEFT);
        staticCanvas.drawText(title, padL, titleBaseline, titlePaint);
        invalidate();
    }

    private void computeGridX() {
        double window = engine == null
                ? ChartEngine.DEFAULT_WINDOW_S : engine.windowSeconds();
        int step = ChartEngine.timeTickStep(window);
        int count = (int) (window / step) + 1;
        if (gridXPx.length < count) {
            gridXPx = new float[count * 2];
            gridXLabels = new String[count * 2];
        }
        gridXCount = count;
        for (int i = 0; i < count; i++) {
            gridXPx[i] = padL + plotW - i * step * pxPerSec;
            gridXLabels[i] = ChartEngine.formatRelativeSeconds((long) i * step);
        }
    }

    // ---- drawing -----------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        // A full frame is always drawn when onDraw runs: the "draw nothing
        // while parked" decision lives in the ticker (shouldRedraw), see
        // the ticker comment.
        if (staticBmp != null) {
            canvas.drawBitmap(staticBmp, 0.0f, 0.0f, null);
        }
        if (engine == null || engine.seriesCount() == 0 || engine.frontierSec() <= 0.0) {
            drawEmptyPlate(canvas);
            emptyDrawn = true;
            return;
        }
        double nowMs = (double) System.currentTimeMillis();
        double frontier = engine.frontierSec();
        double edgeSec = ChartEngine.edgeMs(nowMs, frontier * 1000.0,
                haveLastEdge ? lastEdgeSec * 1000.0 : nowMs,
                !haveLastEdge) / 1000.0;

        boolean dataChanged = !builtValid
                || engine.revision() != builtRev
                || edgeSec < builtEdgeSec; // a backward re-anchor rebuilds
        boolean yChanged = computeYMaxes();
        if (dataChanged || yChanged) {
            rebuildPaths(edgeSec);
            builtRev = engine.revision();
            builtEdgeSec = edgeSec;
            builtValid = true;
        }
        if (yChanged) {
            refreshYLabels();
        }

        drawYAxis(canvas);

        // Slide: paths are built in edge-relative coordinates; the frame
        // offset is a translation — no per-frame path work (§13.4).
        float dx = (float) ((builtEdgeSec - edgeSec) * pxPerSec);
        int n = engine.seriesCount();
        canvas.save();
        canvas.clipRect(clipRect);
        canvas.translate(dx, 0.0f);
        for (int i = 0; i < n; i++) {
            int color = buildColors[i];
            fillPaint.setColor(Themes.withAlpha(color, fillAlpha));
            canvas.drawPath(fillPaths[i], fillPaint);
        }
        for (int i = 0; i < n; i++) {
            linePaint.setColor(buildColors[i]);
            canvas.drawPath(linePaths[i], linePaint);
        }
        canvas.restore();
        drawLegend(canvas);

        emptyDrawn = false;
        lastEdgeSec = edgeSec;
        haveLastEdge = true;
        drawnRev = engine.revision();
    }

    private void drawEmptyPlate(Canvas canvas) {
        if (emptyText.isEmpty()) {
            return;
        }
        axisTextPaint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(emptyText, padL + plotW / 2.0f,
                padT + plotH / 2.0f, axisTextPaint);
        axisTextPaint.setTextAlign(Paint.Align.LEFT);
    }

    /** Scan the visible window for the y maxima; true when a scale changed. */
    private boolean computeYMaxes() {
        double max1 = 0.0;
        double max2 = 0.0;
        hasAxis2 = false;
        axis2Color = 0xFF888888;
        double window = engine.windowSeconds();
        double leftTs = engine.frontierSec() - window - ChartEngine.BREAK_GAP_S;
        double rightTs = engine.frontierSec() + ChartEngine.VIEW_DELAY_S + RIGHT_MARGIN_S;
        int n = engine.seriesCount();
        for (int i = 0; i < n; i++) {
            ChartEngine.SeriesState s = engine.series(i);
            ChartEngine.RingSeries ring = s.ring;
            int count = ring.size();
            int lo = 0;
            int hi = count;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (ring.tsAt(mid) < leftTs) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            for (int k = lo; k < count; k++) {
                double t = ring.tsAt(k);
                if (t > rightTs) {
                    break;
                }
                double v = ring.valAt(k);
                if (Double.isNaN(v) || Double.isInfinite(v) || v <= 0.0) {
                    continue;
                }
                if (s.axis == 1) {
                    hasAxis2 = true;
                    if (axis2Color == 0xFF888888) {
                        axis2Color = s.colorRgb | 0xFF000000;
                    }
                    if (v > max2) {
                        max2 = v;
                    }
                } else if (v > max1) {
                    max1 = v;
                }
            }
        }
        double newY1 = ChartEngine.niceYMax(max1, 0.0, 0.0);
        double newY2 = ChartEngine.niceYMax(max2, 0.0, 0.0);
        if (newY1 <= 0.0) {
            newY1 = 1.0;
        }
        if (newY2 <= 0.0) {
            newY2 = 1.0;
        }
        boolean changed = Math.abs(newY1 - yMax1) > 1e-9 || Math.abs(newY2 - yMax2) > 1e-9;
        yMax1 = newY1;
        yMax2 = newY2;
        return changed;
    }

    private void refreshYLabels() {
        for (int i = 0; i <= Y_DIVISIONS; i++) {
            y1Labels[i] = formatAxisValue((float) (yMax1 * i / Y_DIVISIONS));
            y2Labels[i] = formatAxisValue((float) (yMax2 * i / Y_DIVISIONS));
        }
    }

    private String formatAxisValue(float value) {
        sb.setLength(0);
        if (value <= 0.0f) {
            sb.append('0');
        } else if (value >= 100.0f) {
            sb.append(String.format(Locale.ROOT, "%.0f", value));
        } else {
            sb.append(String.format(Locale.ROOT, "%.1f", value));
        }
        return sb.toString();
    }

    private void drawYAxis(Canvas canvas) {
        axisTextPaint.setTextSize(Math.max(8.0f, 9.0f * u));
        for (int i = 0; i <= Y_DIVISIONS; i++) {
            float y = yGridPx[i];
            if (i > 0) {
                canvas.drawLine(padL, y, padL + plotW, y, gridPaint);
            }
            axisTextPaint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(y1Labels[i] == null ? "" : y1Labels[i],
                    padL - 3.0f * u, y + axisTextPaint.getTextSize() * 0.35f,
                    axisTextPaint);
            if (hasAxis2) {
                axisTextPaint.setColor(axis2Color);
                axisTextPaint.setTextAlign(Paint.Align.LEFT);
                canvas.drawText(y2Labels[i] == null ? "" : y2Labels[i],
                        padL + plotW + 3.0f * u,
                        y + axisTextPaint.getTextSize() * 0.35f, axisTextPaint);
                axisTextPaint.setColor(textColorFaint);
            }
        }
        axisTextPaint.setTextAlign(Paint.Align.LEFT);
        axisTextPaint.setTextSize(Math.max(8.0f, 9.5f * u));
    }

    private void drawLegend(Canvas canvas) {
        int n = engine.seriesCount();
        float dotR = Math.max(2.0f, 2.5f * u);
        float gap = 3.0f * u;
        float spacing = 10.0f * u;
        axisTextPaint.setTextSize(Math.max(8.0f, 9.0f * u));
        // Lay the entries out right to left; skip them when they do not fit.
        float x = padL + plotW;
        ensureLegendLayout(n);
        for (int i = n - 1; i >= 0; i--) {
            String label = engine.series(i).label;
            float textW = label == null ? 0.0f : axisTextPaint.measureText(label);
            x -= textW;
            if (x < padL) {
                break; // no room for the remaining entries
            }
            legendX[i] = x - dotR * 2.0f - gap;
            dotPaint.setColor(buildColors[i]);
            canvas.drawCircle(legendX[i] + dotR,
                    legendBaseline - axisTextPaint.getTextSize() * 0.3f, dotR, dotPaint);
            axisTextPaint.setColor(textColorSecondary);
            canvas.drawText(label == null ? "" : label, x, legendBaseline, axisTextPaint);
            x -= spacing;
        }
        axisTextPaint.setTextSize(Math.max(8.0f, 9.5f * u));
    }

    private void ensureLegendLayout(int n) {
        if (legendX.length < n) {
            legendX = new float[Math.max(n, 4)];
        }
    }

    /**
     * Refill the preallocated paths: gather the visible records, split
     * them into runs (null/time breaks), run the §12.2 pipeline per run
     * (causal moving average + bucket decimation) and lay the quadratic
     * spline over the mean points. Coordinates are edge-relative (built
     * at {@code builtEdgeSec}); the fill closes each run to the plot
     * floor. Called only when the data revision changed (§13.4).
     */
    private void rebuildPaths(double edgeSec) {
        builtEdgeSec = edgeSec;
        int n = engine.seriesCount();
        double window = engine.windowSeconds();
        double maWindow = Math.max(1.0, window / 120.0);
        double bucket = ChartEngine.decimationStep(plotW, window);
        double leftTs = edgeSec - window - ChartEngine.BREAK_GAP_S;
        double rightTs = edgeSec + ChartEngine.VIEW_DELAY_S + RIGHT_MARGIN_S;
        for (int i = 0; i < n; i++) {
            ChartEngine.SeriesState s = engine.series(i);
            ChartEngine.RingSeries ring = s.ring;
            Path line = linePaths[i];
            Path fill = fillPaths[i];
            line.reset();
            fill.reset();

            // Heat coloring: the series' newest finite value on the ramp
            // (interpretation in the batch report — per-segment coloring
            // would need unbounded path churn).
            if (s.heat) {
                buildColors[i] = ChartEngine.heatColor(ring.latestValue(),
                        s.heatRef, lightTheme);
            } else {
                buildColors[i] = s.colorRgb | 0xFF000000;
            }

            // Gather the visible records (ascending ts).
            double[] st = srcTs[i];
            double[] sv = srcVal[i];
            int count = ring.size();
            int lo = 0;
            int hi = count;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (ring.tsAt(mid) < leftTs) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            int m = 0;
            for (int k = lo; k < count; k++) {
                double t = ring.tsAt(k);
                if (t > rightTs) {
                    break;
                }
                st[m] = t;
                sv[m] = ring.valAt(k);
                m++;
            }

            // Runs + the §12.2 pipeline, then the spline.
            int runs = ChartEngine.splitRuns(st, sv, m, runStart[i], runEnd[i]);
            double[] mt = meanTs[i];
            double[] mv = meanVal[i];
            for (int r = 0; r < runs; r++) {
                int outN = ChartEngine.smoothAndDecimate(st, sv,
                        runStart[i][r], runEnd[i][r], maWindow, bucket, mt, mv);
                appendRun(line, fill, mt, mv, outN, s.axis);
            }
        }
    }

    /** Append one run's spline to the line and fill paths. */
    private void appendRun(Path line, Path fill, double[] mts, double[] mvs,
                           int n, int axis) {
        if (n <= 0) {
            return;
        }
        float floorY = plotBottom;
        float x0 = xOf(mts[0]);
        float y0 = yOf(mvs[0], axis);
        if (n == 1) {
            // A single mean point: a stub segment so it stays visible.
            float stub = linePaint.getStrokeWidth();
            line.moveTo(x0 - stub / 2.0f, y0);
            line.lineTo(x0 + stub / 2.0f, y0);
            return;
        }
        line.moveTo(x0, y0);
        fill.moveTo(x0, floorY);
        fill.lineTo(x0, y0);
        appendCurve(line, mts, mvs, n, axis);
        appendCurve(fill, mts, mvs, n, axis);
        // Both paths now end at the last mean point; close the fill to the
        // run floor (§12.2: the fill is the curve closed to the run floor).
        fill.lineTo(xOf(mts[n - 1]), floorY);
        fill.close();
    }

    /**
     * The quadratic spline over the mean points (§12.2): a point is the
     * control point, the curve end is the midpoint of the neighboring
     * segment; a two-point run is a straight line. The caller positions
     * the path at the first point.
     */
    private void appendCurve(Path path, double[] mts, double[] mvs,
                             int n, int axis) {
        if (n == 2) {
            path.lineTo(xOf(mts[1]), yOf(mvs[1], axis));
            return;
        }
        for (int i = 1; i <= n - 2; i++) {
            float cx = xOf(mts[i]);
            float cy = yOf(mvs[i], axis);
            float mx = (cx + xOf(mts[i + 1])) * 0.5f;
            float my = (cy + yOf(mvs[i + 1], axis)) * 0.5f;
            path.quadTo(cx, cy, mx, my);
        }
        path.lineTo(xOf(mts[n - 1]), yOf(mvs[n - 1], axis));
    }

    private float xOf(double tsSec) {
        return (float) (padL + plotW + (tsSec - builtEdgeSec) * pxPerSec);
    }

    private float yOf(double value, int axis) {
        double v = value;
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            v = 0.0; // unreachable for runs (they exclude nulls)
        }
        if (v < 0.0) {
            v = 0.0;
        }
        double yMax = axis == 1 ? yMax2 : yMax1;
        if (yMax <= 0.0) {
            yMax = 1.0;
        }
        if (v > yMax) {
            v = yMax;
        }
        return plotBottom - (float) (v / yMax * plotH);
    }
}
