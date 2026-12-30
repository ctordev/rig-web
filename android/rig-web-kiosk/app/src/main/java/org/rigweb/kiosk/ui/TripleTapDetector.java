package org.rigweb.kiosk.ui;

/**
 * Triple-tap detection for raising the nav panel (batch K16, user
 * decision 2026-12-26; revised in K17 after the live test): three
 * stationary taps — every consecutive pair within the window AND
 * within the inter-tap radius — raise the nav panel the same way the
 * horizontal swipe does: the view hides the quick panel and calls
 * showNavPanel(), the swipe's own action; Settings remain reachable
 * through the panel's own settings button. The user requires the
 * triple NOT to conflict with the double tap: the quick panel stays
 * instant (the pair fires on the second tap, unchanged), and the
 * triple only watches the same qualifying-tap stream from the side —
 * it never consumes, delays or reorders a pair.
 *
 * <p>Chain semantics: every qualifying tap extends the chain when
 * BOTH gaps to the chain's last tap hold (inclusive boundaries), and
 * restarts the chain at itself otherwise; the third chain tap fires
 * the triple and consumes the chain, so a fired triple never re-arms
 * itself and the next double tap pairs from scratch. The view feeds
 * only qualifying taps (a press that moved, a swipe, a scroll or a
 * multi-finger press never reaches {@link #tap}); anything else calls
 * {@link #reset()} and breaks the chain.
 *
 * <p>Trade-off (agreed with the user): the tap that closes the quick
 * panel is itself a qualifying tap (the K14 #60 closing touch), so a
 * closing tap inside the window AND radius IS the third tap and
 * raises the nav panel like any third tap does — the gate cannot
 * tell the two apart. The window + radius pair is what keeps the
 * gestures apart in practice: a closing tap that comes later or
 * farther does not fire, it breaks the chain instead.
 *
 * <p>Pure logic, no Android imports (the clock is the caller's
 * monotonic one, so the gaps never go negative); API ≤ 19; no
 * allocations.
 */
public final class TripleTapDetector {

    /** Window between consecutive taps, ms (inclusive): the second
     *  and the third tap must each land within this many ms of their
     *  predecessor. Slightly wider than the double tap's 300 ms
     *  window (MonitorView.DOUBLE_TAP_TIMEOUT_MS): a deliberate
     *  triple gets a comfortable pace, while two accidental taps on
     *  unrelated interactions still fall outside it. */
    public static final long TRIPLE_WINDOW_MS = 350L;

    /** Inter-tap radius in physical dp (inclusive): every consecutive
     *  pair of taps must land within this distance of each other.
     *  Wider than the double tap's 2x-touch-slop tolerance — the
     *  third tap of a deliberate triple may drift with the finger —
     *  narrow enough that a tap aimed elsewhere on the dashboard does
     *  not complete it. */
    public static final float TRIPLE_RADIUS_DP = 100f;

    private final long windowMs;
    private final float radiusPx;

    /** Length of the current chain of qualifying taps: 0 = none
     *  recorded, 3 fires and consumes itself. */
    private int chain;
    /** The chain's latest tap — the one the next tap is compared
     *  against. */
    private long lastMs;
    private float lastX;
    private float lastY;

    /**
     * @param windowMs the inter-tap window in ms (inclusive)
     * @param radiusPx the inter-tap radius in px (inclusive); resolve
     *                 it from {@link #TRIPLE_RADIUS_DP} with
     *                 {@link #radiusPx(float)} once per view, like
     *                 the double tap's touch slop
     */
    public TripleTapDetector(long windowMs, float radiusPx) {
        this.windowMs = windowMs;
        this.radiusPx = radiusPx;
    }

    /** The inter-tap radius in px for a display density: the one
     *  dp-to-px conversion of the gesture. */
    public static float radiusPx(float density) {
        return TRIPLE_RADIUS_DP * density;
    }

    /**
     * Pure tolerance predicate: the gap ({@code dtMs}, {@code dx},
     * {@code dy}) from the chain's last tap continues the chain when
     * BOTH gaps are within tolerance. Boundaries are inclusive — a
     * gap exactly AT the window or exactly AT the radius still
     * counts (the same contract as DoubleTapDetector's window and
     * slop); squared compare, no sqrt, like MonitorView's hold gate.
     */
    public static boolean withinTolerance(long dtMs, float dx, float dy,
                                          long windowMs, float radiusPx) {
        return dtMs <= windowMs
                && dx * dx + dy * dy <= radiusPx * radiusPx;
    }

    /**
     * A qualifying stationary tap at ({@code x}, {@code y}) at
     * {@code nowMs}. Returns true when this tap completes the triple:
     * two qualifying taps are already on the chain and both gaps
     * hold. A fired triple consumes the chain (it never re-arms
     * itself), so the next double tap pairs from scratch.
     */
    public boolean tap(long nowMs, float x, float y) {
        boolean continues = chain > 0 && withinTolerance(
                nowMs - lastMs, x - lastX, y - lastY, windowMs, radiusPx);
        chain = continues ? chain + 1 : 1;
        lastMs = nowMs;
        lastX = x;
        lastY = y;
        if (chain >= 3) {
            reset();
            return true;
        }
        return false;
    }

    /** The gesture pipeline broke (a press that is not a tap, a
     *  multi-finger press): the chain restarts from the next tap. */
    public void reset() {
        chain = 0;
    }
}
