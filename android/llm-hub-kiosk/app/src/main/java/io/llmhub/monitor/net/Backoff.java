package io.llmhub.monitor.net;

import java.util.Random;

/**
 * Exponential backoff with jitter — the reconnect timing of the SSE client
 * and any retry loop (plan §17.12 step 5).
 *
 * <p>The nominal delay doubles per attempt: {@code BASE_DELAY_MS *
 * 2^attempt}, capped at {@link #MAX_DELAY_MS}. The returned delay applies
 * a ±25 % jitter factor to the nominal value so that concurrent clients
 * never reconnect in lockstep.</p>
 *
 * <p>The parameters are not fixed by the plan; the values below are the
 * conservative choice recorded as an interpretation in the batch 4A
 * report. The {@link Random} instance is injectable so the JVM tests can
 * assert the exact sequence (seeded) and the band bounds.</p>
 */
public final class Backoff {

    /** Nominal delay of the first attempt, in milliseconds. */
    public static final long BASE_DELAY_MS = 1000L;

    /** Upper bound of the nominal delay, in milliseconds. */
    public static final long MAX_DELAY_MS = 30000L;

    /** Lower bound of the jitter factor applied to the nominal delay. */
    public static final double JITTER_LOW = 0.75;

    /** Upper bound of the jitter factor applied to the nominal delay. */
    public static final double JITTER_HIGH = 1.25;

    private final Random random;
    private int attempt;

    public Backoff() {
        this(new Random());
    }

    public Backoff(Random random) {
        if (random == null) {
            throw new IllegalArgumentException("random must not be null");
        }
        this.random = random;
    }

    /**
     * The delay to wait before the next attempt, in milliseconds, and
     * advance the attempt counter. The value is always at least 1 ms.
     */
    public synchronized long nextDelayMs() {
        long nominal = BASE_DELAY_MS;
        for (int i = 0; i < attempt && nominal < MAX_DELAY_MS; i++) {
            nominal = Math.min(MAX_DELAY_MS, nominal * 2);
        }
        attempt++;
        double factor = JITTER_LOW + random.nextDouble() * (JITTER_HIGH - JITTER_LOW);
        long delay = Math.round(nominal * factor);
        return Math.max(1L, delay);
    }

    /** Reset the attempt counter — call after a successful connection. */
    public synchronized void reset() {
        attempt = 0;
    }

    /** How many delays have been handed out since the last reset. */
    public synchronized int attemptCount() {
        return attempt;
    }
}
