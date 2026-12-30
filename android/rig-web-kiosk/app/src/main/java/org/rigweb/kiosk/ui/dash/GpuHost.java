package org.rigweb.kiosk.ui.dash;

import android.graphics.Canvas;
import android.graphics.Path;

/**
 * The facade services GpuPanel draws through (refactor plan §4.2, wave A
 * step 5): the shared chart-layer bakes (the speed card runs the same
 * helpers), the shared chrome pieces and the layer-invalidation hooks.
 * MonitorView implements it; the panel holds the reference, so the draw
 * path stays allocation-free (one virtual call per blit).
 */
public interface GpuHost {

    /** Marks layers for a rebake; geometry=true re-anchors the series
     *  paths (they are scaled by the new px-per-second / plot heights). */
    void invalidateChartLayers(boolean geometry);

    /** True while any layer needs a rebake (the facade resets it at the
     *  end of onDraw). */
    boolean layersDirty();

    /** True when a content-space rect intersects the viewport after the
     *  -scrollY translate (perf 2026-12-24); the panel gates off-screen
     *  legend bakes with it. */
    boolean rectVisible(float y, float h);

    /** The theme-alpha cyan fill (recomputed per theme change). */
    int fillCyan();

    /** The GPU row's bottom moved (the compact grid branch stretches it):
     *  the scroll clamp and the footer read it back. */
    void setRow2H(float row2H);

    /** Legend chip (chart/legend.tsx): swatch + label + bold value. */
    void drawLegendChip(Canvas canvas, float x, float yTop, int color,
                        String label, double value, int decimals, float font);

    /** Card head: title + optional badge pill, right-aligned. The title
     *  budgets against the badge and ellipsises when it does not fit. */
    void drawCardHead(Canvas canvas, float cardX, float cardW, float headY,
                      CharSequence title, CharSequence badge, int tone);

    /** Chrome layer blit (y axis grid + tick labels + optional frame). */
    void blitChromeLayer(Canvas canvas, ChartLayer[] arr, int slot,
                         float x, float y, float w, float h,
                         float plotX, float plotY, float plotW, float plotH,
                         double yMin, double yMax, float font, boolean frame);

    /** Ramp series blit (bucketed washes + strokes under the slide). */
    void blitRampSeries(Canvas canvas, ChartLayer[] arr, int slot,
                        float plotX, float plotY, float plotW, float plotH,
                        float pxPerSec, RampLine ramp, int[] lut,
                        int[] fillLut);

    /** Plain series blit (line + fill + optional mean line). */
    void blitPlainSeries(Canvas canvas, ChartLayer[] arr, int slot,
                         float plotX, float plotY, float plotW, float plotH,
                         float pxPerSec, Path fill, Path line, int fillCol,
                         int lineCol, Path mean, int meanCol);
}
