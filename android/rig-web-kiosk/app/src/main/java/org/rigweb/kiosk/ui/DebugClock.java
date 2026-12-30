package org.rigweb.kiosk.ui;

import android.os.SystemClock;

/** Debug-only time source for screenshot diffs (refactor plan §4.4.2).
 *
 * The facade views read their per-frame clocks through here. With both
 * overrides at the default (-1) the behavior is exactly the platform
 * clock — one field read per frame, no allocation; nothing in the app
 * writes the overrides, only debug builds and the diff fixtures do.
 *
 * The overrides mirror the two clocks the views actually read today:
 * wall = System.currentTimeMillis() (both views), monotonic =
 * SystemClock.uptimeMillis() (StrataMonitorView onDraw / think-hold).
 * A pixel-diff capture freezes the clock by setting the overrides to
 * the same value T in the "before" and "after" runs, so age-dependent
 * parts (stale banner, think hold, request ages) and the wall-clock
 * chart edges line up. Both platform calls exist since API 1.
 */
public final class DebugClock {

    /** Wall-clock override in milliseconds; < 0 = use the platform clock. */
    public static long nowMsOverride = -1L;

    /** Monotonic override in milliseconds; < 0 = use the platform clock. */
    public static long upMsOverride = -1L;

    /** Synchronous bake mode (kiosk-perf iteration 3): when true, the
     *  dashboard bakes the chart layers inline on the calling thread
     *  instead of waking the bake worker, so a frozen-clock capture is
     *  deterministic (no race between the pixel diff and the worker).
     *  DebugClockHook turns it on automatically whenever the clock file
     *  pins the clocks; nothing else writes it. */
    public static boolean syncWorkerBake;

    /** Wall-clock now in milliseconds (the Frame.nowMs source). */
    public static long nowMs() {
        long v = nowMsOverride;
        return v >= 0L ? v : System.currentTimeMillis();
    }

    /** Monotonic now in milliseconds (the Frame.upMs source). */
    public static long upMs() {
        long v = upMsOverride;
        return v >= 0L ? v : SystemClock.uptimeMillis();
    }

    private DebugClock() {
    }
}
