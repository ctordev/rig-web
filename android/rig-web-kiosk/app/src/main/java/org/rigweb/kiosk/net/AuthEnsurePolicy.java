package org.rigweb.kiosk.net;

/**
 * K31 (user requirement 2026-12-27: «должно сразу подключиться как
 * задается токен» — the kiosk session must be established AT THE
 * MOMENT the token is set AND at startup): the trigger/backoff policy
 * of RigClient's passive ensure-login hook. The kiosk holds the device
 * secret but must not wait for the first mutation to log in — the poll
 * worker runs ONE ensure-login attempt (AuthSession.ensure) within a
 * tick whenever a trigger armed one, so the tick's auth-status probe
 * already answers authed=true.
 *
 * <p>Decision logic kept here, pure and Android-free (the
 * RigClientTest off-device pattern), so the JVM tests pin it without a
 * device:
 * <ul>
 * <li>SINGLE FLIGHT — a trigger ({@link #arm}) sets one pending flag;
 *  concurrent triggers collapse into the ONE pending attempt, and a
 *  successful session is never re-established (AuthSession.ensure
 *  short-circuits on the held cookie).</li>
 * <li>BOUNDED BACKOFF — a failed attempt re-arms with a delay: the
 *  first retry waits out the server error window (the login rate
 *  limit counts failures per 60 s — server/auth.py RATE_WINDOW_SEC /
 *  RATE_BLOCK_SEC), then doubles per attempt up to the 5-minute cap
 *  ({@value #RETRY_FIRST_MS} → 120 s → 240 s → {@value #RETRY_MAX_MS}
 *  → ...). Attempts only ever run on poll ticks, so they never come
 *  faster than the poll period (the configured period tops out at the
 *  same 60 s floor as the first retry).</li>
 * <li>TRIGGER WINS — every arm bumps the epoch; an attempt's outcome
 *  handler checks the epoch, so a secret change (or a fresh startup)
 *  firing WHILE an attempt runs is never swallowed by that attempt's
 *  backoff: the fresh attempt stays due immediately.</li>
 * <li>TERMINAL GATE — READY / NO_SECRET / DISABLED call
 *  {@link #onTerminal} and never retry: the auth-disabled rig (the
 *  server answers 404 = AuthSession.DISABLED) degrades silently and
 *  re-arms only on the next trigger — a secret change or the next
 *  poll startup.</li>
 * </ul>
 *
 * <p>Threading: every method is synchronized — the trigger side runs
 * on the main thread (the secret-set moments) or the caller of
 * start(), the attempt side on the single poll worker; the monitor is
 * held only for the bookkeeping, never across the network.
 */
final class AuthEnsurePolicy {

    /** The first retry waits out the server error window: the login
     *  rate limit counts failures per RATE_WINDOW_SEC = 60 s and blocks
     *  the IP for RATE_BLOCK_SEC = 60 s (server/auth.py) — a retry
     *  sooner would only burn the window. */
    static final long RETRY_FIRST_MS = 60000L;

    /** The backoff cap: five minutes. */
    static final long RETRY_MAX_MS = 300000L;

    /** The attempt index the schedule caps at (the delays beyond it all
     *  equal {@link #RETRY_MAX_MS}). */
    static final int MAX_ATTEMPTS = 4;

    /** True while an attempt is armed (immediately due or waiting for
     *  its backoff deadline). */
    private boolean pending;
    /** The earliest wall-clock instant the pending attempt may run
     *  (0 = now). */
    private long retryAtMs;
    /** The consecutive failure count driving {@link #retryDelayMs}. */
    private int attempts;
    /** The trigger generation: bumped by every {@link #arm}, checked by
     *  the outcome handlers so a newer trigger outranks an in-flight
     *  attempt's outcome. */
    private long epoch;

    /**
     * The trigger (poll startup with a stored secret, the QR
     * provisioning success, the settings secret-save): arm ONE attempt,
     * due immediately, with a fresh backoff schedule. Concurrent arms
     * collapse into the same single pending attempt.
     */
    synchronized void arm() {
        pending = true;
        retryAtMs = 0;
        attempts = 0;
        epoch++;
    }

    /**
     * Takes the pending attempt when it is due; returns the epoch the
     * attempt belongs to (hand it back to {@link #onTerminal} /
     * {@link #onFailure}), or -1 when nothing is pending or the backoff
     * deadline has not passed yet.
     */
    synchronized long takeAttempt(long nowMs) {
        if (!pending || nowMs < retryAtMs) {
            return -1;
        }
        pending = false;
        return epoch;
    }

    /**
     * Terminal outcome (READY — the session is up; NO_SECRET — nothing
     * configured; DISABLED — the server answered 404, authorization is
     * off there): disarm, no retry. Unless a newer arm fired during the
     * attempt — that trigger's pending attempt survives.
     */
    synchronized void onTerminal(long attemptEpoch) {
        if (attemptEpoch != epoch) {
            return;
        }
        pending = false;
        attempts = 0;
    }

    /**
     * Failed attempt (a rejected/rate-limited/unexpected login answer
     * or a socket failure): re-arm with the bounded backoff — unless a
     * newer arm fired during the attempt, whose immediate re-arm wins
     * over this stale backoff.
     */
    synchronized void onFailure(long nowMs, long attemptEpoch) {
        if (attemptEpoch != epoch) {
            return;
        }
        if (attempts < MAX_ATTEMPTS) {
            attempts++;
        }
        pending = true;
        retryAtMs = nowMs + retryDelayMs(attempts);
    }

    /**
     * The delay after the given (1-based) failed attempt: the first
     * retry waits the 60 s error window, then doubles per attempt up to
     * the 5-minute cap — 60 s, 120 s, 240 s, 300 s, 300 s, ...
     */
    static long retryDelayMs(int attempt) {
        long ms = RETRY_FIRST_MS;
        for (int i = 1; i < attempt; i++) {
            ms = Math.min(ms * 2, RETRY_MAX_MS);
        }
        return ms;
    }
}
