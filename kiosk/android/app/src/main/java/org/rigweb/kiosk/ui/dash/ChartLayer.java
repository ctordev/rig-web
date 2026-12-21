package org.rigweb.kiosk.ui.dash;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PorterDuff;

/**
 * One offscreen chart layer: a Bitmap plus the Canvas it was created
 * with (API 19 has no Canvas.setBitmap — the API 21 method — so the
 * canvas is bound once at creation and reused by every later bake).
 * The pixels are rasterized OFF the main drawing path: onDraw only
 * blits the finished bitmap, and a bake runs when the layer's
 * triggering state (geometry, theme, data shape) changed.
 *
 * The bitmap is recreated ONLY when the layer rect changes size
 * (geometry / chart-shape change); the old bitmap is left to the GC
 * (no recycle() anywhere near the draw path).
 *
 * Moved verbatim from MonitorView's nested class (refactor plan §4.2,
 * wave A step 2).
 */
public final class ChartLayer {
    public Bitmap bmp;
    public Canvas cnv;
    public int w;
    public int h;
    /** Pixels match the current trigger state (rebake clears it). */
    public boolean valid;
    /** Chrome layers: the y range the grid/labels were baked for. */
    public double yMin = Double.NaN;
    public double yMax = Double.NaN;

    /** Creates the bitmap + canvas, or recreates them when the layer
     *  rect changed size (geometry / chart-shape change only). A
     *  recreate invalidates the pixels; the caller rebakes. */
    public void ensure(int width, int height) {
        if (bmp == null || w != width || h != height) {
            bmp = Bitmap.createBitmap(width, height,
                    Bitmap.Config.ARGB_8888);
            cnv = new Canvas(bmp);
            w = width;
            h = height;
            valid = false;
        }
    }

    /** Wipes the layer back to fully transparent for a fresh bake. */
    public void clear() {
        cnv.drawColor(0, PorterDuff.Mode.CLEAR);
    }

    /** Returns (creating on first use) the layer at {@code arr[slot]} with
     *  its bitmap ensured; the caller checks {@code valid} and bakes. A
     *  size change recreates the bitmap (geometry / chart-shape change).
     *  Moved to the shared mechanics class in wave A step 5 so the GPU
     *  panel and the facade bakes reach the same helper. */
    public static ChartLayer at(ChartLayer[] arr, int slot, int w, int h) {
        ChartLayer l = arr[slot];
        if (l == null) {
            l = arr[slot] = new ChartLayer();
        }
        l.ensure(w, h);
        return l;
    }
}