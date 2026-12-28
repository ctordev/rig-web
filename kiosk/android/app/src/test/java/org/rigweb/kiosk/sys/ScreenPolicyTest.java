package org.rigweb.kiosk.sys;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure timing core of ScreenPolicy (stage-2 wave, 2026-12-20; K33
 * keep-awake release, 2026-12-28): the state machine decisions live in
 * static package-private methods, so they are unit-testable off-device —
 * the Activity-dependent shell around them only applies the decisions
 * made here (window brightness, control file, keep-awake lock).
 */
public class ScreenPolicyTest {

    private static final long DIM = ScreenPolicy.dimThresholdMs(1000);

    @Test
    public void dimThresholdNeverBelowPollPeriod() {
        assertEquals(10_000L, ScreenPolicy.dimThresholdMs(1000));
        assertEquals(10_000L, ScreenPolicy.dimThresholdMs(0));
        assertEquals(10_000L, ScreenPolicy.dimThresholdMs(5000));
        // a 60 s poll is not "silent" at 11 s
        assertEquals(60_000L, ScreenPolicy.dimThresholdMs(60_000));
    }

    @Test
    public void neverDimsWithoutASuccessOrTouch() {
        // anchor 0: nothing answered, nothing touched — stay readable
        assertEquals(ScreenPolicy.STATE_LIT,
                ScreenPolicy.targetState(999_000, 0, 0, DIM, 60_000));
    }

    @Test
    public void dimAfterStaleWindowOnly() {
        // 9 s since the last success: still lit (debounce)
        assertEquals(ScreenPolicy.STATE_LIT,
                ScreenPolicy.targetState(100_000, 91_000, 0, DIM, 60_000));
        // 11 s: past the 10 s window -> dimmed, stage 2 not yet
        assertEquals(ScreenPolicy.STATE_DIMMED,
                ScreenPolicy.targetState(100_000, 89_000, 0, DIM, 60_000));
    }

    @Test
    public void offAfterConfiguredDelay() {
        // 61 s silent, off=60 s -> really off
        assertEquals(ScreenPolicy.STATE_OFF,
                ScreenPolicy.targetState(100_000, 39_000, 0, DIM, 60_000));
        // 59 s: still only dimmed
        assertEquals(ScreenPolicy.STATE_DIMMED,
                ScreenPolicy.targetState(100_000, 41_000, 0, DIM, 60_000));
    }

    @Test
    public void offDisabledMeansDimOnly() {
        // offMs=0: stage 2 disabled, the dim stays forever
        assertEquals(ScreenPolicy.STATE_DIMMED,
                ScreenPolicy.targetState(999_000, 1_000, 0, DIM, 0));
        assertEquals(ScreenPolicy.STATE_LIT,
                ScreenPolicy.targetState(100_000, 95_000, 0, DIM, 0));
    }

    @Test
    public void offCanSkipDimWhenPollIsSlower() {
        // poll 60 s -> dim window 60 s; off=30 s fires first: straight to
        // OFF without an intermediate DIMMED state
        assertEquals(ScreenPolicy.STATE_OFF,
                ScreenPolicy.targetState(100_000, 60_000, 0,
                        ScreenPolicy.dimThresholdMs(60_000), 30_000));
    }

    @Test
    public void touchRestartsTheIdleClock() {
        // rig silent since 30 s, touched 5 s ago: the clock runs from
        // the touch, so the screen is lit
        assertEquals(ScreenPolicy.STATE_LIT,
                ScreenPolicy.targetState(100_000, 70_000, 95_000, DIM, 60_000));
        // 11 s after the touch (rig still silent): dims again
        assertEquals(ScreenPolicy.STATE_DIMMED,
                ScreenPolicy.targetState(100_000, 70_000, 89_000, DIM, 60_000));
    }

    @Test
    public void controlActionsOnlyOnStageTwoEdges() {
        assertEquals("off", ScreenPolicy.controlActionFor(
                ScreenPolicy.STATE_DIMMED, ScreenPolicy.STATE_OFF));
        assertEquals("off", ScreenPolicy.controlActionFor(
                ScreenPolicy.STATE_LIT, ScreenPolicy.STATE_OFF));
        assertEquals("on", ScreenPolicy.controlActionFor(
                ScreenPolicy.STATE_OFF, ScreenPolicy.STATE_LIT));
        assertNull(ScreenPolicy.controlActionFor(
                ScreenPolicy.STATE_LIT, ScreenPolicy.STATE_DIMMED));
        assertNull(ScreenPolicy.controlActionFor(
                ScreenPolicy.STATE_DIMMED, ScreenPolicy.STATE_LIT));
        assertNull(ScreenPolicy.controlActionFor(
                ScreenPolicy.STATE_OFF, ScreenPolicy.STATE_OFF));
    }

    @Test
    public void keepAwakeHeldEverywhereButTheOffEdgeWithoutAMechanism() {
        // LIT and DIMMED always hold the lock: the dim must stay a dim
        // (touch reaches the app, userWake restarts the idle clock)
        assertTrue(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_LIT,
                ScreenOffMechanism.MECH_NONE));
        assertTrue(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_DIMMED,
                ScreenOffMechanism.MECH_NONE));
        // the OFF edge on a device without a true-off mechanism releases
        // it (K33): the system screen timeout powers the panel down
        assertFalse(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_OFF,
                ScreenOffMechanism.MECH_NONE));
        // the rooted-daemon OFF keeps the flag: the control file already
        // does the real off (the K27 path stays untouched)
        assertTrue(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_OFF,
                ScreenOffMechanism.MECH_ROOT_DAEMON));
        assertTrue(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_LIT,
                ScreenOffMechanism.MECH_ROOT_DAEMON));
        assertTrue(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_DIMMED,
                ScreenOffMechanism.MECH_ROOT_DAEMON));
    }

    @Test
    public void wakeGateOnlyBlocksAndroid10WithoutTheOverlayPermission() {
        // below Android 10 there are no background-start restrictions
        assertTrue(ScreenPolicy.wakeAttemptAllowed(28, false));
        assertTrue(ScreenPolicy.wakeAttemptAllowed(19, false));
        // Android 10+ needs the overlay exemption
        assertTrue(ScreenPolicy.wakeAttemptAllowed(29, true));
        assertFalse(ScreenPolicy.wakeAttemptAllowed(29, false));
        assertFalse(ScreenPolicy.wakeAttemptAllowed(34, false));
        assertTrue(ScreenPolicy.wakeAttemptAllowed(34, true));
    }
}
