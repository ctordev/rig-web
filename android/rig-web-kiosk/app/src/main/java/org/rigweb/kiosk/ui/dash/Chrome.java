package org.rigweb.kiosk.ui.dash;

import android.graphics.Canvas;

/**
 * The badge pill of the chip family (styles.css .badge), exposed to the
 * dashboard panels (refactor plan §4.2, wave A): the chip family stays
 * with the facade — it is shared chrome across the CPU/speed/GPU/row-3
 * cards — and the panels reach it through this one-method interface
 * instead of reaching into the facade's privates. MonitorView
 * implements it; the draw code is unchanged, only the visibility moved.
 */
public interface Chrome {

    /** Right-aligned badge pill, vertically centered on the head line. */
    void drawBadge(Canvas canvas, CharSequence text, int tone,
                   float rightX, float cy);
}