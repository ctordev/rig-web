package org.rigweb.kiosk.sys;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.net.SnapshotParser;
import org.rigweb.android.common.UiCompat;

/**
 * Pure timing core of IdleDimPolicy (engine-idle dim, user feature
 * 2026-12-21): the state decisions, the fade target and the fade
 * interpolation live in static package-private methods, so they are
 * unit-testable off-device (the ScreenPolicyTest pattern) — the
 * Activity-dependent shell only applies the decisions made here
 * (window brightness via UiCompat).
 */
public class IdleDimPolicyTest {

    private static final float EPS = 1e-6f;

    // ------------------------------------------------------------ targetState

    @Test
    public void dimsOnlyAfterTheIdleDelay() {
        long since = 1_000L;
        // 59.999 s since the streak start: still bright
        assertEquals(IdleDimPolicy.STATE_BRIGHT, IdleDimPolicy.targetState(
                60_999L, false, since, 0L, false, false, true));
        // 60.000 s: dimmed
        assertEquals(IdleDimPolicy.STATE_DIMMED, IdleDimPolicy.targetState(
                61_000L, false, since, 0L, false, false, true));
    }

    @Test
    public void disabledNeverDims() {
        // the settings toggle off: every window stays bright forever
        assertEquals(IdleDimPolicy.STATE_BRIGHT, IdleDimPolicy.targetState(
                999_000L, false, 1_000L, 0L, false, false, false));
    }

    @Test
    public void holdBackWhileStaleOrStage2() {
        // rig unreachable: the connectivity policy (ScreenPolicy) owns
        // the screen — the idle policy holds back even past the delay
        assertEquals(IdleDimPolicy.STATE_BRIGHT, IdleDimPolicy.targetState(
                999_000L, false, 1_000L, 0L, true, false, true));
        assertEquals(IdleDimPolicy.STATE_BRIGHT, IdleDimPolicy.targetState(
                999_000L, false, 1_000L, 0L, false, true, true));
    }

    @Test
    public void holdBackExitRechecksTheIdleDelay() {
        // the streak restarted while held (the wrapper keeps advancing
        // idleSinceMs during the hold): bright until it grows 60 s again
        assertEquals(IdleDimPolicy.STATE_BRIGHT, IdleDimPolicy.targetState(
                500_000L, false, 450_000L, 0L, false, false, true));
        assertEquals(IdleDimPolicy.STATE_DIMMED, IdleDimPolicy.targetState(
                511_000L, false, 450_000L, 0L, false, false, true));
    }

    @Test
    public void noSnapshotMeansNoDim() {
        // idleSince == 0: nothing observed yet — stay readable (the
        // first-launch URL dialog must not dim); without a snapshot the
        // engine activity is unknown, so the "no data" state must never
        // fade (the ScreenPolicy anchor-0 rule)
        assertEquals(IdleDimPolicy.STATE_BRIGHT, IdleDimPolicy.targetState(
                999_000L, false, 0L, 0L, false, false, true));
        // a touch before the first snapshot does not start a streak
        // either — the countdown begins at the first observed idle
        // snapshot (the wrapper only ever holds idleSince == 0 while no
        // snapshot has arrived)
        assertEquals(IdleDimPolicy.STATE_BRIGHT, IdleDimPolicy.targetState(
                999_000L, false, 0L, 500_000L, false, false, true));
    }

    @Test
    public void engineActivityKeepsTheScreenBright() {
        // an old streak but the engine just showed activity
        assertEquals(IdleDimPolicy.STATE_BRIGHT, IdleDimPolicy.targetState(
                999_000L, true, 1_000L, 0L, false, false, true));
    }

    @Test
    public void touchRestartsTheIdleClock() {
        // streak from 10 s, touched at 50 s: the clock runs from the
        // touch (the later of the two), not from the streak start
        assertEquals(IdleDimPolicy.STATE_BRIGHT, IdleDimPolicy.targetState(
                100_000L, false, 10_000L, 50_000L, false, false, true));
        // 60 s after the touch (engine still silent): dims again
        assertEquals(IdleDimPolicy.STATE_DIMMED, IdleDimPolicy.targetState(
                111_000L, false, 10_000L, 50_000L, false, false, true));
        // a touch OLDER than the streak start does not extend it
        assertEquals(IdleDimPolicy.STATE_DIMMED, IdleDimPolicy.targetState(
                101_000L, false, 40_000L, 10_000L, false, false, true));
    }

    // ------------------------------------------------------------- dimTargetFor

    @Test
    public void dimTargetIsTheMinimumOfSetAndLevel() {
        // default level 20 %: the usual fade down
        assertEquals(0.20f, IdleDimPolicy.dimTargetFor(0.8f, 0.20f), EPS);
        assertEquals(0.20f, IdleDimPolicy.dimTargetFor(1.0f, 0.20f), EPS);
        // at the level: the fade is a no-op (target == set)
        assertEquals(0.20f, IdleDimPolicy.dimTargetFor(0.20f, 0.20f), EPS);
        // below the level: the min keeps the user value (no-op too) —
        // the screen never brightens while the policy runs (user
        // request 2026-12-23 point 1)
        assertEquals(0.10f, IdleDimPolicy.dimTargetFor(0.10f, 0.20f), EPS);
        assertEquals(0.05f, IdleDimPolicy.dimTargetFor(0.05f, 0.20f), EPS);
    }

    @Test
    public void dimTargetFollowsACustomLevel() {
        // a darker configured level dims deeper…
        assertEquals(0.05f, IdleDimPolicy.dimTargetFor(0.8f, 0.05f), EPS);
        assertEquals(0.05f, IdleDimPolicy.dimTargetFor(0.08f, 0.05f), EPS);
        // …but the min still wins over the level: never above the user
        // brightness at any configured level
        assertEquals(0.03f, IdleDimPolicy.dimTargetFor(0.03f, 0.05f), EPS);
        assertEquals(0.8f, IdleDimPolicy.dimTargetFor(0.8f, 1.0f), EPS);
    }

    // --------------------------------------------------------------- fadeValue

    @Test
    public void fadeIsLinearAndClamped() {
        assertEquals(0.8f, IdleDimPolicy.fadeValue(0.8f, 0.2f, 0L), EPS);
        // the midpoint of the 2 s window
        assertEquals(0.5f, IdleDimPolicy.fadeValue(0.8f, 0.2f, 1_000L), EPS);
        assertEquals(0.2f, IdleDimPolicy.fadeValue(0.8f, 0.2f, 2_000L), EPS);
        // clamped after the window
        assertEquals(0.2f, IdleDimPolicy.fadeValue(0.8f, 0.2f, 9_999L), EPS);
        // clamped before the start (a backwards clock delta)
        assertEquals(0.8f, IdleDimPolicy.fadeValue(0.8f, 0.2f, -5L), EPS);
    }

    @Test
    public void fadeIsMonotonicDownwards() {
        float prev = 1.0f;
        for (long t = 0L; t <= IdleDimPolicy.IDLE_DIM_FADE_MS; t += 100L) {
            float v = IdleDimPolicy.fadeValue(0.8f, 0.2f, t);
            assertTrue("fade must not rise at t=" + t, v <= prev + EPS);
            prev = v;
        }
        assertEquals(0.2f, prev, EPS);
    }

    @Test
    public void fadeHandlesTheNoOpTarget() {
        // set at the dim level: from == to — every step stays put
        assertEquals(0.2f, IdleDimPolicy.fadeValue(0.2f, 0.2f, 1_000L), EPS);
    }

    // ------------------------------------------------------------ engineActive

    @Test
    public void engineActiveFollowsQueueSlotsAndRequests() throws Exception {
        assertFalse(IdleDimPolicy.engineActive(null));
        // empty snapshot: every counter zero, no slots, no requests
        assertFalse(IdleDimPolicy.engineActive(SnapshotParser.parse("{}")));
        assertTrue(IdleDimPolicy.engineActive(SnapshotParser.parse(
                "{\"queue\":{\"active\":1}}")));
        assertTrue(IdleDimPolicy.engineActive(SnapshotParser.parse(
                "{\"queue\":{\"waiting\":2}}")));
        assertTrue(IdleDimPolicy.engineActive(SnapshotParser.parse(
                "{\"slots\":[{\"slot\":0,\"state\":\"decoding\"}]}")));
        // idle slots alone (including a stateless one) are not activity
        assertFalse(IdleDimPolicy.engineActive(SnapshotParser.parse(
                "{\"slots\":[{\"slot\":0,\"state\":\"idle\"},"
                        + "{\"slot\":1}]}")));
        assertTrue(IdleDimPolicy.engineActive(SnapshotParser.parse(
                "{\"requests\":[{\"id\":\"r1\"}]}")));
        // the queued counter alone is NOT part of the definition
        // (active/waiting are the queue signals per the spec)
        assertFalse(IdleDimPolicy.engineActive(SnapshotParser.parse(
                "{\"queue\":{\"queued\":3}}")));
    }
}
