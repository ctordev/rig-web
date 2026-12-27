package org.rigweb.kiosk.sys;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/**
 * Pins for the K27 stage-2 capability verdict (user bug 2026-12-27:
 * the phones must go dark like the tablet). The verdict itself lives
 * in ScreenOffMechanism; these tests pin the decision rule so a future
 * change cannot silently wire the rejected lock-now mechanism into the
 * state machine without a real wake path first.
 */
public class ScreenOffMechanismTest {

    @Test
    public void rootDaemonWinsWhenAlive() {
        // the tablet path is untouched: a live daemon is always the mechanism
        assertEquals(ScreenOffMechanism.MECH_ROOT_DAEMON,
                ScreenOffMechanism.mechanismFor(true, false));
        // even if the app were somehow also the device owner
        assertEquals(ScreenOffMechanism.MECH_ROOT_DAEMON,
                ScreenOffMechanism.mechanismFor(true, true));
    }

    @Test
    public void deviceOwnerAloneNeverTurnsIntoTrueOff() {
        // the K27 verdict pin: owner without a wake path must NOT get
        // true-off — lockNow would sleep the phone with no app-reachable
        // wake and break REQUIREMENTS 3.2 (the screen must light up
        // again when the rig answers). If this test ever fails, redo the
        // wake analysis in the ScreenOffMechanism javadoc first.
        assertEquals(ScreenOffMechanism.MECH_NONE,
                ScreenOffMechanism.mechanismFor(false, true));
    }

    @Test
    public void noCapabilityMeansDimOnly() {
        // the phones today: no daemon, no owner — the dim is the floor
        assertEquals(ScreenOffMechanism.MECH_NONE,
                ScreenOffMechanism.mechanismFor(false, false));
    }

    @Test
    public void reservedLockNowIsNeverPicked() {
        // the wake-path flag is the gate: pinned false until a real
        // app wake path exists (see the ScreenOffMechanism javadoc)
        assertFalse(ScreenOffMechanism.DPM_WAKE_PATH_EXISTS);
        boolean[] flags = {false, true};
        for (boolean daemon : flags) {
            for (boolean owner : flags) {
                assertNotEquals(
                        "mechanismFor must never pick the reserved "
                                + "lock-now mechanism without a wake path",
                        ScreenOffMechanism.MECH_DPM_LOCK_NOW,
                        ScreenOffMechanism.mechanismFor(daemon, owner));
            }
        }
    }

    @Test
    public void describeCoversEveryConstant() {
        assertEquals("none",
                ScreenOffMechanism.describe(ScreenOffMechanism.MECH_NONE));
        assertEquals("root-daemon",
                ScreenOffMechanism.describe(
                        ScreenOffMechanism.MECH_ROOT_DAEMON));
        assertEquals("dpm-lock-now",
                ScreenOffMechanism.describe(
                        ScreenOffMechanism.MECH_DPM_LOCK_NOW));
        // an unknown id reads as "none" — the log never invents a mechanism
        assertEquals("none", ScreenOffMechanism.describe(42));
    }
}
