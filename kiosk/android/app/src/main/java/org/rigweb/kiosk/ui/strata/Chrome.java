package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;

/**
 * The chip pill of the Strata chip family, exposed to the strata panels
 * (refactor plan §4.2, wave B): the chip family stays with the facade —
 * it is shared chrome (the early-card warn badge and the progress-card
 * banners draw the same pill) — and the panels reach it through this
 * one-method interface instead of reaching into the facade's privates.
 * StrataMonitorView implements it; the draw code is unchanged, only the
 * visibility moved (wave-A Chrome.java pattern, dash package).
 */
public interface Chrome {

    /** Right-aligned chip pill, vertically centered on the head line. */
    void drawChip(Canvas canvas, CharSequence text, int color,
                  float xRight, float baseline);

    /** Web .badge pill: soft tone background, bold text, no dot, no
     *  border (ui.tsx Badge). */
    void drawBadge(Canvas canvas, CharSequence text, int color,
                   float xRight, float baseline);

    /** One faint-label + bright-value stat cell (web .stat). */
    void drawStatCell(Canvas canvas, float x, float labelY, float valueY,
                      CharSequence label, CharSequence value);

    /** One hint pill (div.hint: card-2 surface under 12.5px text-faint
     *  lines); {@code top} anchors the text area the layout computed. */
    void drawHintPill(Canvas canvas, float ix, float rightX,
                      String[] lines, float top);

    /** One-line hint pill: the same geometry as {@link #drawHintPill}
     *  for a single line, taking the text directly so a one-line caller
     *  never builds a String[] per frame. */
    void drawHintPillLine(Canvas c, float ix, float rightX,
                          CharSequence line, float top);

    /** Left-anchored badge pill; returns its width. */
    float drawBadgeLeft(Canvas canvas, CharSequence text, int color,
                        float xLeft, float cy);
}