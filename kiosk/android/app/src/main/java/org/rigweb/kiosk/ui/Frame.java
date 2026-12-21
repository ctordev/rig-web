package org.rigweb.kiosk.ui;

/** Per-frame values, filled once per frame by the facade BEFORE any
 * panel draws: one wall-clock read and one monotonic read per frame
 * (existing invariant — panels must never read System.currentTimeMillis()
 * themselves, curves and legend chips must not mix clocks). The facade
 * reads the two clocks through {@link DebugClock} so the pixel-diff
 * fixtures can freeze them; {@link #chartLeft}/{@link #chartRight} stay
 * facade-only values (dashboard chart viewport edge). */
public final class Frame {
    public long nowMs;            // System.currentTimeMillis()
    public long upMs;             // SystemClock.uptimeMillis()
    public long nowSec;           // nowMs / 1000
    public double chartLeft;      // dashboard chart viewport edge only
    public double chartRight;
}
