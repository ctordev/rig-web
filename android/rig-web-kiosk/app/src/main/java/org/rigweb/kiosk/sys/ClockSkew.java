package org.rigweb.kiosk.sys;

/**
 * Device-vs-rig clock offset estimator (kiosk-perf, 2026-12-24).
 *
 * Chart points carry rig-epoch timestamps (the server stamps ``ts`` at
 * collection) while the viewport edge crawls against device wall time.
 * A skewed device clock shifts the whole window by the offset — measured
 * on the SM-T210: the tablet ran 5 s behind the rig, so its dashboard
 * showed data ~6 s old (the newest points sat ahead of the edge and
 * stayed clipped until the edge crawled into them).
 *
 * The estimator tracks the minimum of the observed data age (device
 * epoch minus the rig stamp) over a rolling window, with ``age = skew +
 * phi`` where ``phi`` is the transport delay plus the smallest poll/hub
 * phase gap (~0.15 s in practice), ``skew = window_min - phi``. The
 * window minimum uses the classic two-counter scheme: a current and a
 * previous window bucket, rotating every W. The reported minimum is
 * min(cur, prev): a fresher sample lowers it immediately (a clock fix
 * or a poll-interval change shows up at once), while the previous
 * bucket expires naturally at the next rotation, so the minimum also
 * climbs again when the feed really gets older — data-driven in both
 * directions, without the blind upward steps a lifetime minimum needs
 * to relax (0.6.12: the blind reseed let skew_est creep up unbounded
 * on a stable feed and froze the edge ahead). Garbage ages (clock
 * resets, bad stamps) outside +/-1 h are skipped.
 *
 * Main-thread only: fed from the snapshot-application paths, read from
 * the tickers. No locking, no allocation after construction.
 */
public final class ClockSkew {

    /** Assumed smallest phase gap: transport + poll/hub alignment. */
    private static final double PHI_MIN_MS = 150.0;
    /** Age samples outside +/-1 h are garbage (clock reset, bad stamp). */
    private static final double SANE_AGE_MS = 3_600_000.0;
    /** Clamp on the reported offset (seconds). */
    private static final double SKEW_LIMIT_SEC = 120.0;
    /**
     * Rolling-window length W (ms of device time). The minimum age is
     * tracked over the current bucket plus the previous one, so the
     * effective span is W..2W. 10 min is the compromise: a short window
     * adapts up fast (clock fixes, poll/network changes) but a single
     * lucky fresh sample would pin the estimate; the minimum is noise-
     * robust, yet the window must not be shorter than a typical feed
     * stall — a gap longer than W would expire the window's own minimum
     * and let noise back in.
     */
    private static final long WINDOW_MS = 600_000L;

    /** Minimum age in the current bucket (MAX_VALUE = bucket empty). */
    private double curMinMs = Double.MAX_VALUE;
    /** Minimum age of the previous bucket; expires at the next rotation. */
    private double prevMinMs = Double.MAX_VALUE;
    /** Device time at which the current bucket ends (0 = not started). */
    private long windowEndMs;
    private double skewSec;

    /** Feeds one observation. {@code deviceNowMs} is the device wall
     *  clock (DebugClock), {@code rigTsSec} the rig-epoch stamp of the
     *  newest data. Repeated observations of the same stamp are fine
     *  (the minimum does not move). */
    public void observe(long deviceNowMs, double rigTsSec) {
        if (rigTsSec <= 0) {
            return;
        }
        double ageMs = (deviceNowMs / 1000.0 - rigTsSec) * 1000.0;
        if (Double.isNaN(ageMs) || ageMs < -SANE_AGE_MS
                || ageMs > SANE_AGE_MS) {
            return;
        }
        if (windowEndMs == 0) {
            windowEndMs = deviceNowMs + WINDOW_MS;
        }
        while (deviceNowMs >= windowEndMs) {
            // rotate: the previous bucket's minimum becomes the current
            // floor; the bucket that just expired leaves the estimate at
            // the NEXT rotation, so the minimum climbs with the data
            prevMinMs = curMinMs;
            curMinMs = Double.MAX_VALUE;
            windowEndMs += WINDOW_MS;
        }
        if (ageMs < curMinMs) {
            curMinMs = ageMs;
        }
        double windowMinMs = Math.min(curMinMs, prevMinMs);
        double est = (windowMinMs - PHI_MIN_MS) / 1000.0;
        skewSec = Math.max(-SKEW_LIMIT_SEC, Math.min(SKEW_LIMIT_SEC, est));
    }

    /** Estimated (device clock − rig clock) offset in seconds; rig epoch
     *  = device epoch − skewSec(). 0 until the first valid sample. */
    public double skewSec() {
        return skewSec;
    }
}
