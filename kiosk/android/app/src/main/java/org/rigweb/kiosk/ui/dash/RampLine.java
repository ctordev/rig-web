package org.rigweb.kiosk.ui.dash;

import android.graphics.Path;

import org.rigweb.kiosk.ui.Theme;

/**
 * Ramp line: one Path per LUT bucket, so a heat/temp-coloured line is
 * drawn as at most LUT_STEPS drawPath calls with a solid color each —
 * the HW-canvas alternative to a per-segment gradient (layers.ts
 * gradAlongX). Rebuilt on data change only.
 *
 * Moved verbatim from MonitorView's nested class (refactor plan §4.2,
 * wave A step 2).
 */
public final class RampLine {
    public final Path[] paths = new Path[Theme.LUT_STEPS];
    /** area fill per bucket run (web ramp charts fill under the line at
     *  the theme alpha); reset together with the line paths */
    public final Path[] fills = new Path[Theme.LUT_STEPS];

    public RampLine() {
        for (int i = 0; i < Theme.LUT_STEPS; i++) {
            paths[i] = new Path();
            fills[i] = new Path();
        }
    }

    public void reset() {
        for (int i = 0; i < Theme.LUT_STEPS; i++) {
            paths[i].reset();
            fills[i].reset();
        }
    }
}