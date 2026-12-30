package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Contract tests for the double-tap detector behind the dashboard quick
 * panel (user feature 2026-12-21): the tap window, the movement
 * cancellation, the inter-tap distance and the reset semantics the view
 * relies on — a swipe, a scroll or a cancelled press never opens the
 * panel, and a fired pair never fires twice.
 */
public class DoubleTapDetectorTest {

    private static final long TIMEOUT = 300L;
    private static final float SLOP = 24f;
    private static final float DOUBLE_SLOP = 48f;

    private static DoubleTapDetector detector() {
        return new DoubleTapDetector(TIMEOUT, SLOP, DOUBLE_SLOP);
    }

    /** One stationary press + lift; returns whether it completed a pair. */
    private static boolean tap(DoubleTapDetector d, long now, float x, float y) {
        d.down(x, y);
        return d.up(now, x, y);
    }

    @Test
    public void singleTapNeverFires() {
        DoubleTapDetector d = detector();
        assertFalse(tap(d, 1000L, 100f, 100f));
        // the record went stale: the window passed
        assertFalse(tap(d, 1000L + TIMEOUT + 1L, 100f, 100f));
    }

    @Test
    public void twoQuickTapsFire() {
        DoubleTapDetector d = detector();
        assertFalse(tap(d, 1000L, 100f, 100f));
        assertTrue(tap(d, 1200L, 102f, 99f));
    }

    @Test
    public void timeoutBoundaryIsInclusive() {
        DoubleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        assertTrue(tap(d, 1000L + TIMEOUT, 100f, 100f));
    }

    @Test
    public void firedPairConsumesItsFirstTap() {
        DoubleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        assertTrue(tap(d, 1200L, 100f, 100f));
        // the next tap starts a fresh record: single, then a pair
        assertFalse(tap(d, 1400L, 100f, 100f));
        assertTrue(tap(d, 1600L, 100f, 100f));
    }

    @Test
    public void movementCancelsThePress() {
        DoubleTapDetector d = detector();
        d.down(100f, 100f);
        d.move(100f + SLOP + 1f, 100f);
        assertTrue(d.moved());
        assertFalse(d.up(1000L, 100f + SLOP + 1f, 100f));
    }

    @Test
    public void movementWithinSlopDoesNotCancel() {
        DoubleTapDetector d = detector();
        d.down(100f, 100f);
        d.move(100f + SLOP - 1f, 100f);
        assertFalse(d.moved());
        assertFalse(d.up(1000L, 100f, 100f));   // records tap one
        assertTrue(tap(d, 1100L, 100f, 100f));  // tap two: the pair fires
    }

    @Test
    public void movedPressClearsTheRecordedTap() {
        DoubleTapDetector d = detector();
        assertFalse(tap(d, 1000L, 100f, 100f));       // tap one recorded
        d.down(100f, 100f);
        d.move(100f + SLOP + 1f, 100f);
        assertFalse(d.up(1200L, 200f, 100f));         // cancelled: no fire
        // the record is cleared: the next tap alone stays single
        assertFalse(tap(d, 1400L, 100f, 100f));
    }

    @Test
    public void farApartTapsDoNotFire() {
        DoubleTapDetector d = detector();
        assertFalse(tap(d, 1000L, 100f, 100f));
        assertFalse(tap(d, 1100L, 100f + DOUBLE_SLOP + 1f, 100f));
    }

    @Test
    public void distanceBoundaryIsInclusive() {
        DoubleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        assertTrue(tap(d, 1100L, 100f + DOUBLE_SLOP, 100f));
    }

    @Test
    public void resetClearsTheRecord() {
        DoubleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        d.reset();
        assertFalse(tap(d, 1100L, 100f, 100f));
    }

    @Test
    public void upWithoutDownIsIgnored() {
        DoubleTapDetector d = detector();
        assertFalse(d.up(1000L, 100f, 100f));
        assertFalse(d.up(1100L, 100f, 100f));
    }

    @Test
    public void moveWithoutDownIsIgnored() {
        DoubleTapDetector d = detector();
        d.move(500f, 500f);
        assertFalse(d.moved());
    }
}
