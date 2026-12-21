package org.rigweb.kiosk.ui;

import android.graphics.Canvas;
import org.rigweb.kiosk.net.Snapshot;

/** One block of a monitor screen. A plain object, never a View: the
 * facade view owns the Canvas, the ticker and the input; panels own
 * their geometry and their drawing.
 *
 * Lifecycle per facade view:
 *  - onSizeChanged(...) — after the facade layout assigned this panel's
 *    rect, and again whenever the panel's shape inputs changed;
 *  - onDraw(...) — once per frame, in the facade's draw order.
 *
 * Rules: onSizeChanged may allocate (it runs at size/shape changes at
 * most); onDraw must not allocate (REQUIREMENTS 1.6). API 19 compatible,
 * HW-canvas primitives only. Code and comments in English.
 */
public interface Panel {

    /** Compute phase: this panel's geometry and caches. Allocation
     * allowed here; nothing may allocate in onDraw. */
    void onSizeChanged(Geometry geo, float x, float y, float w, float h);

    /** Draw phase: one frame, zero allocation. `snapshot` may be null
     * (waiting state) — panels handle it exactly as today. */
    void onDraw(Canvas canvas, Theme theme, Snapshot snapshot,
                Geometry geo, Frame frame);
}
