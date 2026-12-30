package io.llmhub.monitor.shell;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure timing core of {@link ScreenPolicy} (plan §17.14 step 8; the
 * rig-web ScreenPolicyTest pattern): the state decisions, the dim
 * threshold, the keep-awake rule and the brightness mapping are static
 * package-private methods, unit-testable off-device — the Activity
 * shell only applies the decisions.
 */
public class ScreenPolicyTest {

    private static final float EPS = 1e-6f;

    // ------------------------------------------------------------ policyValueFor

    @Test
    public void storedValuesMapToModes() {
        assertEquals(ScreenPolicy.MODE_DISABLED,
                ScreenPolicy.policyValueFor(ShellSettings.POLICY_OFF));
        assertEquals(ScreenPolicy.MODE_DIM,
                ScreenPolicy.policyValueFor(ShellSettings.POLICY_DIM));
        assertEquals(ScreenPolicy.MODE_SLEEP,
                ScreenPolicy.policyValueFor(ShellSettings.POLICY_SLEEP));
        // unknown and missing values disable the policy (the
        // conservative reading)
        assertEquals(ScreenPolicy.MODE_DISABLED,
                ScreenPolicy.policyValueFor("bogus"));
        assertEquals(ScreenPolicy.MODE_DISABLED,
                ScreenPolicy.policyValueFor(null));
    }

    // ------------------------------------------------------------ dimThresholdMs

    @Test
    public void dimThresholdNeverBelowThePollPeriod() {
        // a fast poll keeps the 10 s staleness floor
        assertEquals(ScreenPolicy.STALE_MS,
                ScreenPolicy.dimThresholdMs(1_000L));
        // a slow poll raises the threshold (a healthy 60 s poll is not
        // "silent" at 11 s)
        assertEquals(60_000L, ScreenPolicy.dimThresholdMs(60_000L));
        assertEquals(60_001L, ScreenPolicy.dimThresholdMs(60_001L));
    }

    // ------------------------------------------------------------- targetState

    @Test
    public void nothingAnsweredYetStaysLit() {
        // the anchor-0 rule: without a successful poll (or a resume)
        // there is no "last success" to go stale from
        assertEquals(ScreenPolicy.STATE_LIT, ScreenPolicy.targetState(
                999_000L, 0L, 0L, 10_000L, 60_000L, ScreenPolicy.MODE_SLEEP));
    }

    @Test
    public void dimsPastTheThresholdAndOffsPastTheSleepDelay() {
        long pollThreshold = 10_000L;
        long sleepDelay = 60_000L;
        long success = 1_000L;
        // inside the dim window: lit
        assertEquals(ScreenPolicy.STATE_LIT, ScreenPolicy.targetState(
                10_999L, success, 0L, pollThreshold, sleepDelay,
                ScreenPolicy.MODE_SLEEP));
        // past the dim window, inside the sleep delay: dimmed
        assertEquals(ScreenPolicy.STATE_DIMMED, ScreenPolicy.targetState(
                11_001L, success, 0L, pollThreshold, sleepDelay,
                ScreenPolicy.MODE_SLEEP));
        // past the sleep delay: off
        assertEquals(ScreenPolicy.STATE_OFF, ScreenPolicy.targetState(
                61_001L, success, 0L, pollThreshold, sleepDelay,
                ScreenPolicy.MODE_SLEEP));
        // exactly at the sleep delay: still dimmed (strictly past)
        assertEquals(ScreenPolicy.STATE_DIMMED, ScreenPolicy.targetState(
                61_000L, success, 0L, pollThreshold, sleepDelay,
                ScreenPolicy.MODE_SLEEP));
    }

    @Test
    public void dimModeNeverReachesOff() {
        // the dim mode has no off edge: the panel stays on, the window
        // stays dimmed forever
        assertEquals(ScreenPolicy.STATE_DIMMED, ScreenPolicy.targetState(
                9_999_000L, 1_000L, 0L, 10_000L, 60_000L,
                ScreenPolicy.MODE_DIM));
    }

    @Test
    public void disabledModeAlwaysLit() {
        assertEquals(ScreenPolicy.STATE_LIT, ScreenPolicy.targetState(
                9_999_000L, 1_000L, 5_000L, 10_000L, 60_000L,
                ScreenPolicy.MODE_DISABLED));
    }

    @Test
    public void resumeAnchorsTheIdleClock() {
        // a fresh process (no successful poll yet) with a resumed
        // dashboard still dims and offs: the resume anchors the clock
        long resume = 2_000L;
        assertEquals(ScreenPolicy.STATE_LIT, ScreenPolicy.targetState(
                11_999L, 0L, resume, 10_000L, 60_000L, ScreenPolicy.MODE_SLEEP));
        assertEquals(ScreenPolicy.STATE_DIMMED, ScreenPolicy.targetState(
                12_001L, 0L, resume, 10_000L, 60_000L, ScreenPolicy.MODE_SLEEP));
        assertEquals(ScreenPolicy.STATE_OFF, ScreenPolicy.targetState(
                62_001L, 0L, resume, 10_000L, 60_000L, ScreenPolicy.MODE_SLEEP));
    }

    @Test
    public void laterAnchorWins() {
        // the idle clock runs from the LATER of the last success and
        // the last resume: a success after a resume restarts the clock
        assertEquals(ScreenPolicy.STATE_LIT, ScreenPolicy.targetState(
                15_000L, 10_000L, 1_000L, 10_000L, 60_000L,
                ScreenPolicy.MODE_SLEEP));
        // the same elapsed measured from the older anchor would be off
        assertEquals(ScreenPolicy.STATE_LIT, ScreenPolicy.targetState(
                65_000L, 60_000L, 1_000L, 10_000L, 60_000L,
                ScreenPolicy.MODE_SLEEP));
    }

    @Test
    public void successfulPollLightsTheScreenBackUp() {
        // the OFF -> LIT wake: a success past the old dim edge resets
        // the anchor, the target drops back to LIT
        assertEquals(ScreenPolicy.STATE_OFF, ScreenPolicy.targetState(
                100_000L, 1_000L, 0L, 10_000L, 60_000L,
                ScreenPolicy.MODE_SLEEP));
        assertEquals(ScreenPolicy.STATE_LIT, ScreenPolicy.targetState(
                100_001L, 100_000L, 0L, 10_000L, 60_000L,
                ScreenPolicy.MODE_SLEEP));
    }

    // ------------------------------------------------------------ keepAwakeHeld

    @Test
    public void keepAwakeFollowsTheState() {
        // every state holds the lock ...
        assertTrue(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_LIT,
                ScreenPolicy.MODE_SLEEP));
        assertTrue(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_DIMMED,
                ScreenPolicy.MODE_SLEEP));
        assertTrue(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_OFF,
                ScreenPolicy.MODE_DIM));
        assertTrue(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_OFF,
                ScreenPolicy.MODE_DISABLED));
        // ... except the sleep mode's off edge: releasing the lock is
        // the no-root sleep (the system screen timeout takes over)
        assertFalse(ScreenPolicy.keepAwakeHeld(ScreenPolicy.STATE_OFF,
                ScreenPolicy.MODE_SLEEP));
    }

    // --------------------------------------------------------- windowBrightness

    @Test
    public void brightnessIsTheUserValueWhenLitAndZeroBelow() {
        assertEquals(1f, ScreenPolicy.windowBrightness(ScreenPolicy.STATE_LIT,
                255), EPS);
        assertEquals(128 / 255f, ScreenPolicy.windowBrightness(
                ScreenPolicy.STATE_LIT, 128), EPS);
        assertEquals(0f, ScreenPolicy.windowBrightness(ScreenPolicy.STATE_DIMMED,
                255), EPS);
        assertEquals(0f, ScreenPolicy.windowBrightness(ScreenPolicy.STATE_OFF,
                255), EPS);
    }
}
