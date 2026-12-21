package org.rigweb.kiosk.ui;

/**
 * Double-tap detection for the dashboard quick panel (user feature
 * 2026-12-21): two stationary presses within the double-tap timeout —
 * and within the inter-tap tolerance of each other — count as one
 * double tap. Any movement past the tap slop cancels the press (a
 * swipe or a scroll is never a tap), and a cancelled or unpaired press
 * clears the recorded tap, so a stray single tap can never pair with a
 * much later one.
 *
 * <p>Pure logic, no Android imports: the view feeds it down/move/up
 * events with an explicit clock, so the semantics are unit-testable
 * like the rest of the gesture pipeline. The multi-finger exclusion
 * (the three-finger settings hold owns those gestures) is the caller's
 * bookkeeping — the view simply never feeds a multi-finger press.
 *
 * <p>API ≤ 19; no allocations.
 */
public final class DoubleTapDetector {

    private final long timeoutMs;
    private final float tapSlop;
    private final float doubleSlop;

    /** A press is armed between its down and its up. */
    private boolean armed;
    /** The armed press moved past the tap slop: it is not a tap. */
    private boolean moved;
    /** A clean single tap is recorded, waiting for its pair. */
    private boolean hasTap;
    /** The armed press's starting point (movement tolerance). */
    private float downX;
    private float downY;
    /** The recorded tap's lift point (inter-tap tolerance). */
    private long lastTapMs;
    private float lastTapX;
    private float lastTapY;

    /**
     * @param timeoutMs  the double-tap window: the second tap must land
     *                   within this many ms of the first (inclusive)
     * @param tapSlop    movement tolerance of a single press (the
     *                   device-calibrated touch slop)
     * @param doubleSlop how far apart the two taps may be (inclusive);
     *                   usually a multiple of the tap slop
     */
    public DoubleTapDetector(long timeoutMs, float tapSlop, float doubleSlop) {
        this.timeoutMs = timeoutMs;
        this.tapSlop = tapSlop;
        this.doubleSlop = doubleSlop;
    }

    /** A finger went down at ({@code x}, {@code y}): track this press. */
    public void down(float x, float y) {
        armed = true;
        moved = false;
        downX = x;
        downY = y;
    }

    /**
     * Feed every move of the armed press: movement past the tap slop
     * marks the press as moved (the view's swipe/scroll arbitration
     * keeps its own thresholds; this one only answers "is it a tap").
     */
    public void move(float x, float y) {
        if (!armed || moved) {
            return;
        }
        float dx = x - downX;
        float dy = y - downY;
        if (dx * dx + dy * dy > tapSlop * tapSlop) {
            moved = true;
        }
    }

    /** True when the armed press moved past the tap slop. */
    public boolean moved() {
        return moved;
    }

    /**
     * The press lifted. Returns true when this up completes a double
     * tap: the previous clean tap is within the timeout AND within the
     * inter-tap tolerance. A fired pair consumes its first tap; a
     * cancelled press or an unpaired up clears the record.
     */
    public boolean up(long nowMs, float x, float y) {
        boolean wasArmed = armed;
        armed = false;
        if (!wasArmed || moved) {
            hasTap = false;
            return false;
        }
        boolean doubleTap = hasTap
                && nowMs - lastTapMs <= timeoutMs
                && distance(x, y, lastTapX, lastTapY) <= doubleSlop;
        hasTap = !doubleTap;
        lastTapMs = nowMs;
        lastTapX = x;
        lastTapY = y;
        return doubleTap;
    }

    /** Gesture aborted (ACTION_CANCEL) or owned by another gesture:
     *  nothing is armed and no tap is recorded. */
    public void reset() {
        armed = false;
        moved = false;
        hasTap = false;
    }

    private static float distance(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }
}
