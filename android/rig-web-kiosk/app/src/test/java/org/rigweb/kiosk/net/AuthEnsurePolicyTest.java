package org.rigweb.kiosk.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * K31 (user requirement 2026-12-27: the session must be established AT
 * THE MOMENT the token is set AND at startup): the passive ensure-login
 * trigger/backoff policy — the pure decision logic of RigClient's
 * ensure hook, driven without a device (the RigClientTest off-device
 * pattern). Pins: trigger collapsing (concurrent triggers = ONE
 * attempt, due immediately), the bounded backoff schedule (the first
 * retry after the 60 s server error window — server/auth.py
 * RATE_WINDOW_SEC/RATE_BLOCK_SEC — then doubling to the 5-minute cap),
 * the re-arm on secret change (a newer trigger outranks an in-flight
 * attempt's outcome) and the terminal gate (READY/DISABLED/NO_SECRET
 * never retry: the auth-disabled rig degrades silently and re-arms
 * only on the next trigger — startup or secret change).
 */
public class AuthEnsurePolicyTest {

    @Test
    public void nothingIsPendingBeforeAnyTrigger() {
        AuthEnsurePolicy p = new AuthEnsurePolicy();
        assertEquals("the inert path: nothing armed, nothing runs",
                -1, p.takeAttempt(0L));
        assertEquals(-1, p.takeAttempt(Long.MAX_VALUE / 2));
    }

    @Test
    public void armMakesOneAttemptImmediatelyDue() {
        AuthEnsurePolicy p = new AuthEnsurePolicy();
        p.arm();
        long epoch = p.takeAttempt(1000L);
        assertTrue("the attempt carries a trigger epoch", epoch > 0);
        assertEquals("the attempt is single-flight",
                -1, p.takeAttempt(1000L));
    }

    @Test
    public void concurrentTriggersCollapseIntoOneAttempt() {
        // a secret-set trigger firing while a startup trigger is
        // pending: both collapse into the ONE pending attempt, and the
        // collapse keeps it due immediately — a re-arm never delays the
        // user-facing login («сразу», within a poll tick)
        AuthEnsurePolicy p = new AuthEnsurePolicy();
        p.arm();
        p.arm();
        long epoch = p.takeAttempt(1000L);
        assertTrue(epoch > 0);
        assertEquals("still exactly one attempt",
                -1, p.takeAttempt(1000L));
    }

    @Test
    public void firstRetryWaitsTheServerErrorWindow() {
        // server/auth.py: the login rate limit counts failures per
        // RATE_WINDOW_SEC = 60 s and blocks the IP for RATE_BLOCK_SEC
        // = 60 s — the first retry must not fire inside the window, and
        // the schedule caps at five minutes
        assertEquals(60000L, AuthEnsurePolicy.RETRY_FIRST_MS);
        assertEquals(300000L, AuthEnsurePolicy.RETRY_MAX_MS);
        assertEquals(60000L, AuthEnsurePolicy.retryDelayMs(1));
        assertEquals(120000L, AuthEnsurePolicy.retryDelayMs(2));
        assertEquals(240000L, AuthEnsurePolicy.retryDelayMs(3));
        assertEquals(300000L, AuthEnsurePolicy.retryDelayMs(4));
        assertEquals(300000L, AuthEnsurePolicy.retryDelayMs(5));
        assertEquals(300000L, AuthEnsurePolicy.retryDelayMs(99));
    }

    @Test
    public void failureRearmsWithTheBoundedBackoff() {
        AuthEnsurePolicy p = new AuthEnsurePolicy();
        p.arm();
        long epoch = p.takeAttempt(0L);
        p.onFailure(1000L, epoch);
        // not due inside the 60 s error window...
        assertEquals(-1, p.takeAttempt(60999L));
        // ...due exactly at its end (the same trigger generation)
        assertEquals(epoch, p.takeAttempt(61000L));
        // a second failure doubles the window
        p.onFailure(61000L, epoch);
        assertEquals(-1, p.takeAttempt(180999L));
        assertEquals(epoch, p.takeAttempt(181000L));
    }

    @Test
    public void failureScheduleCapsAtFiveMinutes() {
        AuthEnsurePolicy p = new AuthEnsurePolicy();
        p.arm();
        long epoch = p.takeAttempt(0L);
        long now = 0L;
        long[] delays = {60000L, 120000L, 240000L, 300000L, 300000L};
        for (int i = 0; i < delays.length; i++) {
            p.onFailure(now, epoch);
            now += delays[i];
            assertEquals("retry after failure " + (i + 1)
                    + " due at " + now, epoch, p.takeAttempt(now));
        }
        // the cap holds: every further failure waits the full 5 min
        p.onFailure(now, epoch);
        assertEquals(-1, p.takeAttempt(now + 299999L));
        assertEquals(epoch, p.takeAttempt(now + 300000L));
    }

    @Test
    public void terminalOutcomeNeverRetries() {
        // READY / DISABLED / NO_SECRET disarm the policy — the
        // auth-disabled rig (the server answers 404 = AuthSession.
        // DISABLED) degrades silently and re-arms ONLY on the next
        // trigger: a secret change or the next poll startup
        AuthEnsurePolicy p = new AuthEnsurePolicy();
        p.arm();
        long epoch = p.takeAttempt(0L);
        p.onTerminal(epoch);
        assertEquals(-1, p.takeAttempt(1000000L));
        // the next startup (or secret-set moment) re-arms it
        p.arm();
        assertTrue(p.takeAttempt(1000001L) > 0);
    }

    @Test
    public void secretChangeDuringAnAttemptOutranksItsOutcome() {
        // the in-flight attempt belongs to the OLD secret; a secret-set
        // trigger firing mid-attempt (arm) must not be swallowed by
        // that attempt's failure backoff — the fresh attempt stays due
        // at once (the user's demand: the login happens «сразу»)
        AuthEnsurePolicy p = new AuthEnsurePolicy();
        p.arm();
        long oldEpoch = p.takeAttempt(0L);
        p.arm();                     // secret change while the login runs
        p.onFailure(500L, oldEpoch); // stale outcome: no backoff applied
        assertEquals("the fresh trigger wins immediately",
                oldEpoch + 1, p.takeAttempt(500L));
        // and a stale terminal cannot swallow a newer trigger either
        p.arm();
        long fresh = p.takeAttempt(600L);
        assertEquals(oldEpoch + 2, fresh);
        p.arm();                     // yet another trigger mid-attempt
        p.onTerminal(fresh);         // stale outcome: the newest arm lives
        assertTrue(p.takeAttempt(600L) > fresh);
    }
}
