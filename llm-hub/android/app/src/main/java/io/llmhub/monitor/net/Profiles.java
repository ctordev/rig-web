package io.llmhub.monitor.net;

/**
 * Connection-profile state machine (plan §11.7, §13.6, §17.12 step 7).
 *
 * <p>Two profiles: {@code DIRECT} (the hub's LAN origin) and
 * {@code RELAY} (the relay origin). Three modes: {@code DIRECT} and
 * {@code RELAY} are manual overrides — no automatic fallback, the user
 * chose the profile. {@code AUTO} applies the §11.7 rules:</p>
 *
 * <ul>
 *   <li>While on DIRECT: a transport error (connection or TLS failure) or
 *       two consecutive 5xx responses switch the app to RELAY.</li>
 *   <li>While on RELAY (AUTO only): a background probe of DIRECT runs
 *       every 60 s; a successful probe switches back to DIRECT.</li>
 * </ul>
 *
 * <p>All methods are pure state transitions and take the current time in
 * milliseconds from the caller (a monotonic source such as
 * {@code SystemClock.elapsedRealtime()}), which keeps the machine
 * JVM-testable without a framework.</p>
 */
public final class Profiles {

    /** How the app chooses its profile. */
    public enum Mode { DIRECT, RELAY, AUTO }

    /** The two connection profiles. */
    public enum Profile { DIRECT, RELAY }

    /** §11.7: interval of the background DIRECT probe while on RELAY. */
    public static final long PROBE_INTERVAL_MS = 60000L;

    /** §11.7: consecutive 5xx responses that trigger the fallback. */
    public static final int SERVER_ERROR_THRESHOLD = 2;

    private Mode mode = Mode.AUTO;
    private Profile active = Profile.DIRECT;
    private int consecutive5xx;
    private long lastProbeAtMs;

    /** The profile currently in use. */
    public synchronized Profile activeProfile() {
        return active;
    }

    /** The current mode. */
    public synchronized Mode mode() {
        return mode;
    }

    /**
     * Manual override from settings (§13.3). Switching modes resets the
     * failure counters; AUTO always starts from DIRECT (the preferred
     * profile).
     */
    public synchronized void setMode(Mode newMode, long nowMs) {
        if (newMode == null) {
            throw new IllegalArgumentException("mode must not be null");
        }
        mode = newMode;
        consecutive5xx = 0;
        if (newMode == Mode.RELAY) {
            active = Profile.RELAY;
        } else {
            // DIRECT override and AUTO both start from the preferred profile.
            active = Profile.DIRECT;
        }
        lastProbeAtMs = nowMs;
    }

    /**
     * A successful response on the active profile. Breaks the run of
     * consecutive 5xx responses (§11.7 counts consecutive ones).
     */
    public synchronized void reportSuccess() {
        consecutive5xx = 0;
    }

    /**
     * A 5xx response on the active profile. In AUTO mode on DIRECT,
     * {@link #SERVER_ERROR_THRESHOLD} consecutive 5xx responses switch to
     * RELAY (§11.7). Manual modes never fall back; RELAY has nothing to
     * fall back to.
     */
    public synchronized void reportServerError(long nowMs) {
        if (mode != Mode.AUTO || active != Profile.DIRECT) {
            return;
        }
        consecutive5xx++;
        if (consecutive5xx >= SERVER_ERROR_THRESHOLD) {
            switchToRelay(nowMs);
        }
    }

    /**
     * A transport-level failure (connection error, TLS error, timeout) on
     * the active profile. In AUTO mode on DIRECT this switches to RELAY
     * immediately (§11.7: transport errors carry no threshold).
     */
    public synchronized void reportTransportError(long nowMs) {
        if (mode != Mode.AUTO || active != Profile.DIRECT) {
            return;
        }
        switchToRelay(nowMs);
    }

    /**
     * True when the 60 s DIRECT probe is due (AUTO mode, currently on
     * RELAY). The caller runs the probe — a lightweight request to the
     * DIRECT profile, e.g. GET /api/monitor/state — and reports the
     * result via {@link #reportProbeResult}.
     */
    public synchronized boolean probeDue(long nowMs) {
        return mode == Mode.AUTO && active == Profile.RELAY
                && nowMs - lastProbeAtMs >= PROBE_INTERVAL_MS;
    }

    /**
     * Result of a DIRECT probe (§11.7): reachable switches back to
     * DIRECT; unreachable restarts the 60 s probe interval.
     */
    public synchronized void reportProbeResult(boolean directReachable, long nowMs) {
        if (mode != Mode.AUTO || active != Profile.RELAY) {
            return;
        }
        if (directReachable) {
            active = Profile.DIRECT;
            consecutive5xx = 0;
        }
        lastProbeAtMs = nowMs;
    }

    private void switchToRelay(long nowMs) {
        active = Profile.RELAY;
        consecutive5xx = 0;
        lastProbeAtMs = nowMs;
    }
}
