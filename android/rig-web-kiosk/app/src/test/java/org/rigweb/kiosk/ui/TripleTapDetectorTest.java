package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Contract tests for the triple-tap detector behind the settings
 * gesture (batch K16, user decision 2026-12-26): the window, the
 * inter-tap radius, the inclusive boundaries and the chain semantics
 * the view relies on — a fired triple never re-arms itself (the next
 * double tap pairs from scratch, the quick panel stays instant), a
 * broken chain restarts at the next tap, and the production constants
 * keep the documented values (the double tap's own window stays the
 * quick panel's; the triple only watches the same stream).
 */
public class TripleTapDetectorTest {

    private static final long WINDOW = 350L;
    private static final float RADIUS = 100f;

    private static TripleTapDetector detector() {
        return new TripleTapDetector(WINDOW, RADIUS);
    }

    /** One qualifying tap; returns whether it completed the triple. */
    private static boolean tap(TripleTapDetector d, long now, float x, float y) {
        return d.tap(now, x, y);
    }

    @Test
    public void twoTapsDoNotFire() {
        TripleTapDetector d = detector();
        assertFalse(tap(d, 1000L, 100f, 100f));
        assertFalse(tap(d, 1200L, 102f, 99f));
    }

    @Test
    public void threeQuickTapsFire() {
        TripleTapDetector d = detector();
        assertFalse(tap(d, 1000L, 100f, 100f));
        assertFalse(tap(d, 1200L, 102f, 99f));
        assertTrue(tap(d, 1400L, 101f, 100f));
    }

    @Test
    public void windowBoundaryIsInclusive() {
        TripleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        tap(d, 1200L, 100f, 100f);
        // the third tap exactly AT the window still fires
        assertTrue(tap(d, 1200L + WINDOW, 100f, 100f));
    }

    @Test
    public void beyondWindowRestartsTheChain() {
        TripleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        tap(d, 1200L, 100f, 100f);
        // one ms past the window: no fire, the chain restarts here
        long restart = 1200L + WINDOW + 1L;
        assertFalse(tap(d, restart, 100f, 100f));
        assertFalse(tap(d, restart + 200L, 100f, 100f));
        assertTrue(tap(d, restart + 400L, 100f, 100f));
    }

    @Test
    public void radiusBoundaryIsInclusive() {
        TripleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        tap(d, 1200L, 100f, 100f);
        // exactly AT the radius (60/80 against 100): still fires
        assertTrue(tap(d, 1400L, 160f, 180f));
    }

    @Test
    public void beyondRadiusRestartsTheChain() {
        TripleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        tap(d, 1200L, 100f, 100f);
        // one px past the radius (60/81 against 100): no fire, the
        // chain restarts at the far tap and needs two more of its own
        assertFalse(tap(d, 1400L, 160f, 181f));
        assertFalse(tap(d, 1600L, 160f, 181f));
        assertTrue(tap(d, 1800L, 160f, 181f));
    }

    @Test
    public void firedTripleDoesNotRearm() {
        TripleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        tap(d, 1200L, 100f, 100f);
        assertTrue(tap(d, 1400L, 100f, 100f));   // fires on the third
        // the fired chain is consumed: two fresh taps stay below the
        // triple — they are the next double tap's pair, not a triple
        assertFalse(tap(d, 1600L, 100f, 100f));
        assertFalse(tap(d, 1800L, 100f, 100f));
        // a third fresh tap fires again: a new chain from scratch
        assertTrue(tap(d, 2000L, 100f, 100f));
    }

    @Test
    public void slowTapsNeverFire() {
        TripleTapDetector d = detector();
        // every gap past the window: each tap restarts the chain
        assertFalse(tap(d, 0L, 100f, 100f));
        assertFalse(tap(d, WINDOW + 1L, 100f, 100f));
        assertFalse(tap(d, 2L * (WINDOW + 1L), 100f, 100f));
        assertFalse(tap(d, 3L * (WINDOW + 1L), 100f, 100f));
    }

    @Test
    public void farApartTapsDoNotContinueTheChain() {
        TripleTapDetector d = detector();
        assertFalse(tap(d, 1000L, 100f, 100f));
        assertFalse(tap(d, 1200L, 100f, 100f));
        // far beyond the radius: the closing-tap case the trade-off
        // accepts — no fire, the chain restarts at the far tap
        assertFalse(tap(d, 1400L, 900f, 100f));
        assertFalse(tap(d, 1600L, 900f, 100f));
        assertTrue(tap(d, 1800L, 900f, 100f));
    }

    @Test
    public void resetBreaksTheChain() {
        TripleTapDetector d = detector();
        tap(d, 1000L, 100f, 100f);
        tap(d, 1200L, 100f, 100f);
        d.reset();   // a press that is not a tap, or a multi-finger one
        assertFalse(tap(d, 1400L, 100f, 100f));
        assertFalse(tap(d, 1600L, 100f, 100f));
        assertTrue(tap(d, 1800L, 100f, 100f));
    }

    @Test
    public void withinToleranceIsThePureGate() {
        // both gaps exactly at the boundary: inclusive
        assertTrue(TripleTapDetector.withinTolerance(
                WINDOW, 60f, 80f, WINDOW, RADIUS));
        // one ms past the window, one px past the radius: out
        assertFalse(TripleTapDetector.withinTolerance(
                WINDOW + 1L, 0f, 0f, WINDOW, RADIUS));
        assertFalse(TripleTapDetector.withinTolerance(
                0L, 60f, 81f, WINDOW, RADIUS));
    }

    @Test
    public void productionConstantsMatchTheDocumentedGesture() {
        assertEquals(350L, TripleTapDetector.TRIPLE_WINDOW_MS);
        assertEquals(100f, TripleTapDetector.TRIPLE_RADIUS_DP, 0f);
        // the dp-to-px conversion is a plain density multiplication
        assertEquals(200f, TripleTapDetector.radiusPx(2f), 0f);
    }
}
