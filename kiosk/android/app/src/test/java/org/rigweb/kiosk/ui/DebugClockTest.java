package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

/**
 * JVM unit tests for {@link DebugClock} (refactor plan §4.4.2).
 *
 * Only the override paths and the wall-clock platform path are
 * unit-testable here: SystemClock.uptimeMillis() is not mocked in JVM
 * unit tests (no returnDefaultValues in the build), so the monotonic
 * platform path is covered by the on-device pixel diff instead.
 */
public class DebugClockTest {

    @After
    public void restoreOverrides() {
        DebugClock.nowMsOverride = -1L;
        DebugClock.upMsOverride = -1L;
    }

    @Test
    public void defaultNowMsReadsThePlatformClock() {
        DebugClock.nowMsOverride = -1L;
        long before = System.currentTimeMillis();
        long v = DebugClock.nowMs();
        long after = System.currentTimeMillis();
        assertTrue("nowMs must sit between the two platform reads",
                v >= before && v <= after);
    }

    @Test
    public void nowMsOverrideWins() {
        DebugClock.nowMsOverride = 1734690000123L;
        assertEquals(1734690000123L, DebugClock.nowMs());
    }

    @Test
    public void negativeOverrideFallsBackToThePlatformClock() {
        DebugClock.nowMsOverride = -5L;
        long before = System.currentTimeMillis();
        long v = DebugClock.nowMs();
        assertTrue(v >= before);
    }

    @Test
    public void upMsOverrideWins() {
        DebugClock.upMsOverride = 424242L;
        assertEquals(424242L, DebugClock.upMs());
    }

    @Test
    public void upMsZeroOverrideIsHonored() {
        // 0 is a valid frozen time (>= 0 means "override"); the diff
        // fixtures never use it, but the boundary must be unambiguous.
        DebugClock.upMsOverride = 0L;
        assertEquals(0L, DebugClock.upMs());
    }
}
