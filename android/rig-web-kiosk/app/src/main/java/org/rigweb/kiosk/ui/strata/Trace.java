package org.rigweb.kiosk.ui.strata;

import android.graphics.Path;

/**
 * The web spline tracing (spline.ts) shared by the speed charts and the
 * per-slot decode sparklines — refactor plan §4.2, wave B step s8:
 * traceSeries left the facade as a pure static helper because two
 * consumers remain after the split (the speed card until s9 moves it, and
 * SlotsPanel.traceSparks). The body is verbatim from
 * StrataMonitorView.traceSeries; no facade state, no allocation.
 */
public final class Trace {

    private Trace() {
    }

    /**
     * One smoothed run as the web spline (spline.ts): moveTo the first
     * point, hold the second, quadTo midpoints from the third, close with a
     * straight segment into the last sample; the fill closes down to the
     * plot floor. NaN samples break the run (a gap, never a zero line).
     * The series is read as {@code vals[offset + i * stride]} against the
     * {@code tsArr[i]} stamps — stride 1 for the speed ring, the column
     * stride for the per-slot history ring. The y mapping is
     * {@code (v - yLo) / ySpan} over the plot height.
     */
    public static void series(Path line, Path fill, boolean filled,
                       double[] tsArr, int n, double[] vals,
                       int stride, int offset,
                       double from, float pxPerSec,
                       float left, float top, float h,
                       double yLo, double ySpan) {
        line.reset();
        if (fill != null) {
            fill.reset();
        }
        boolean pen = false;
        int run = 0;
        float startX = 0f;
        float lastX = 0f;
        float lastY = 0f;
        for (int i = 0; i < n; i++) {
            double ts = tsArr[i];
            if (ts < from) {
                continue;
            }
            double v = vals[offset + i * stride];
            if (Double.isNaN(v)) {
                pen = false;
                continue;
            }
            float x = left + (float) ((ts - from) * pxPerSec);
            float y = top + h - (float) ((v - yLo) / ySpan) * h;
            if (!pen) {
                line.moveTo(x, y);
                if (filled) {
                    fill.moveTo(x, top + h);
                    fill.lineTo(x, y);
                }
                startX = x;
                pen = true;
                run = 1;
            } else if (run == 1) {
                run = 2; // held: the first quad needs the next point
            } else {
                float mx = (lastX + x) * 0.5f;
                float my = (lastY + y) * 0.5f;
                line.quadTo(lastX, lastY, mx, my);
                if (filled) {
                    fill.quadTo(lastX, lastY, mx, my);
                }
            }
            lastX = x;
            lastY = y;
        }
        if (pen && run >= 2) {
            line.lineTo(lastX, lastY);
            if (filled) {
                fill.lineTo(lastX, lastY);
                fill.lineTo(lastX, top + h);
                fill.lineTo(startX, top + h);
                fill.close();
            }
        }
    }
}