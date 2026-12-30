package org.rigweb.kiosk.ui.dash;

import android.graphics.Canvas;
import android.graphics.Path;

/**
 * The facade services SpeedPanel draws through (refactor plan §4.2,
 * wave A step 6): the shared chart-layer bakes, the legend/head chrome,
 * the theme fill colors and the think-lamp / error-lamp scalars that
 * the snapshot path owns. MonitorView implements it; the panel holds
 * the reference, so the draw path stays allocation-free.
 */
public interface SpeedHost {

    /** True while any layer needs a rebake (the facade resets it at the
     *  end of onDraw). */
    boolean layersDirty();

    /** True when a content-space rect intersects the viewport after the
     *  -scrollY translate (perf 2026-12-24); the panel gates off-screen
     *  legend bakes with it. */
    boolean rectVisible(float y, float h);

    /** The theme-alpha green fill (recomputed per theme change). */
    int fillGreen();

    /** The theme-alpha cyan fill (recomputed per theme change). */
    int fillCyan();

    /** Think-lamp hold deadline (updateThinkHold keeps it fresh; the draw
     *  path only reads it). */
    long thinkHoldUntil();

    /** Slot number shown in the think chip while the hold is active,
     *  -1 when none. */
    int thinkHoldSlot();

    /** Rows that finished with an error in the last 120 s (error lamp). */
    int errors120();

    /** Legend chip (chart/legend.tsx): swatch + label + bold value. */
    void drawLegendChip(Canvas canvas, float x, float yTop, int color,
                        String label, double value, int decimals, float font);

    /** Card head: title + optional badge pill, right-aligned. The title
     *  budgets against the badge and ellipsises when it does not fit. */
    void drawCardHead(Canvas canvas, float cardX, float cardW, float headY,
                      CharSequence title, CharSequence badge, int tone);

    /** Card head with a colored tail: the title plus a tail drawn in
     *  tailColor right after it (the speed card's served model name,
     *  amber). Title and tail share one budget against the badge pill and
     *  ellipsis together — the tail gives way first, the title ellipsises
     *  only when it alone exceeds the budget (E-4 3.4). An empty tail
     *  draws the title alone. */
    void drawCardHeadTail(Canvas canvas, float cardX, float cardW, float headY,
                          CharSequence title, CharSequence tail, int tailColor,
                          CharSequence badge, int tone);

    /** Chrome layer blit (y axis grid + tick labels + optional frame). */
    void blitChromeLayer(Canvas canvas, ChartLayer[] arr, int slot,
                         float x, float y, float w, float h,
                         float plotX, float plotY, float plotW, float plotH,
                         double yMin, double yMax, float font, boolean frame);

    /** Plain series blit (line + fill + optional mean line). */
    void blitPlainSeries(Canvas canvas, ChartLayer[] arr, int slot,
                         float plotX, float plotY, float plotW, float plotH,
                         float pxPerSec, Path fill, Path line, int fillCol,
                         int lineCol, Path mean, int meanCol);
}
