package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Bounds regression for the Models list scroll-restore clamp (K5 P1, user
 * report 2026-12-25: ghosts/trails/blank patches while scrolling during a
 * model load). The stock ScrollView does NOT clamp a programmatic scrollTo
 * against the post-layout content height: restoring a captured offset
 * across a list teardown could over-scroll into blank space when the
 * rebuilt list is shorter. {@link ScrollClamp} resolves the offset against
 * the REAL post-layout content height; the cases below pin its bounds, the
 * zero-content case and the exact fit — pure math, no Android runtime.
 */
public class ScrollClampTest {

    @Test
    public void wantedInsideRangeSurvives() {
        assertEquals(500, ScrollClamp.clamp(500, 2000, 600));
    }

    @Test
    public void wantedAboveBottomClampsToBottom() {
        assertEquals(1400, ScrollClamp.clamp(5000, 2000, 600));
    }

    @Test
    public void wantedAtExactBottomSurvives() {
        assertEquals(1400, ScrollClamp.clamp(1400, 2000, 600));
    }

    @Test
    public void negativeWantedStaysAtTop() {
        assertEquals(0, ScrollClamp.clamp(-50, 2000, 600));
    }

    @Test
    public void zeroWantedStaysAtTop() {
        assertEquals(0, ScrollClamp.clamp(0, 2000, 600));
    }

    @Test
    public void zeroContentCollapsesToTop() {
        assertEquals(0, ScrollClamp.clamp(500, 0, 600));
    }

    @Test
    public void contentShorterThanViewportCollapsesToTop() {
        assertEquals(0, ScrollClamp.clamp(500, 300, 600));
    }

    @Test
    public void exactFitCollapsesToTop() {
        assertEquals(0, ScrollClamp.clamp(500, 600, 600));
    }

    @Test
    public void shorterRebuildClampsToNewBottom() {
        // the K5 P1 regression itself: a captured offset from the old,
        // taller list must land on the bottom of the shorter rebuilt one,
        // never past it into blank space below the last row
        assertEquals(200, ScrollClamp.clamp(900, 800, 600));
    }
}