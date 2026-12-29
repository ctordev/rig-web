package io.llmhub.monitor.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Profiles: the direct/relay/auto fallback state machine of §11.7 / §13.6
 * (plan §17.12 step 7/10).
 */
public class ProfilesTest {

    @Test
    public void autoStartsOnDirect() {
        Profiles p = new Profiles();
        assertEquals(Profiles.Mode.AUTO, p.mode());
        assertEquals(Profiles.Profile.DIRECT, p.activeProfile());
        assertFalse(p.probeDue(0));
        assertFalse(p.probeDue(Profiles.PROBE_INTERVAL_MS));
    }

    @Test
    public void twoConsecutiveServerErrorsSwitchToRelay() {
        Profiles p = new Profiles();
        p.setMode(Profiles.Mode.AUTO, 0);
        p.reportServerError(1000);
        assertEquals(Profiles.Profile.DIRECT, p.activeProfile()); // one 5xx is not enough
        p.reportServerError(2000);
        assertEquals(Profiles.Profile.RELAY, p.activeProfile());
    }

    @Test
    public void successBreaksTheConsecutiveServerErrorRun() {
        Profiles p = new Profiles();
        p.setMode(Profiles.Mode.AUTO, 0);
        p.reportServerError(1000);
        p.reportSuccess();
        p.reportServerError(2000);
        assertEquals(Profiles.Profile.DIRECT, p.activeProfile());
        p.reportServerError(3000);
        assertEquals(Profiles.Profile.RELAY, p.activeProfile());
    }

    @Test
    public void transportErrorSwitchesImmediately() {
        Profiles p = new Profiles();
        p.setMode(Profiles.Mode.AUTO, 0);
        p.reportTransportError(1000);
        assertEquals(Profiles.Profile.RELAY, p.activeProfile());
    }

    @Test
    public void manualDirectNeverFallsBack() {
        Profiles p = new Profiles();
        p.setMode(Profiles.Mode.DIRECT, 0);
        p.reportTransportError(1000);
        p.reportServerError(2000);
        p.reportServerError(3000);
        p.reportServerError(4000);
        assertEquals(Profiles.Profile.DIRECT, p.activeProfile());
        assertFalse(p.probeDue(1000000));
    }

    @Test
    public void manualRelayNeverSwitchesAndNeverProbes() {
        Profiles p = new Profiles();
        p.setMode(Profiles.Mode.RELAY, 0);
        assertEquals(Profiles.Profile.RELAY, p.activeProfile());
        p.reportTransportError(1000);
        p.reportServerError(2000);
        p.reportServerError(3000);
        assertEquals(Profiles.Profile.RELAY, p.activeProfile());
        assertFalse(p.probeDue(1000000));
    }

    @Test
    public void sixtySecondDirectProbeSwitchesBack() {
        Profiles p = new Profiles();
        p.setMode(Profiles.Mode.AUTO, 1000);
        p.reportTransportError(1000);
        assertEquals(Profiles.Profile.RELAY, p.activeProfile());
        assertFalse(p.probeDue(1000 + Profiles.PROBE_INTERVAL_MS - 1));
        assertTrue(p.probeDue(1000 + Profiles.PROBE_INTERVAL_MS));

        // Unreachable direct profile: stays on relay, timer restarts.
        long probeAt = 1000 + Profiles.PROBE_INTERVAL_MS;
        p.reportProbeResult(false, probeAt);
        assertEquals(Profiles.Profile.RELAY, p.activeProfile());
        assertFalse(p.probeDue(probeAt + Profiles.PROBE_INTERVAL_MS - 1));
        assertTrue(p.probeDue(probeAt + Profiles.PROBE_INTERVAL_MS));

        // Reachable direct profile: switches back.
        p.reportProbeResult(true, probeAt + Profiles.PROBE_INTERVAL_MS);
        assertEquals(Profiles.Profile.DIRECT, p.activeProfile());
    }

    @Test
    public void setModeResetsCounters() {
        Profiles p = new Profiles();
        p.setMode(Profiles.Mode.AUTO, 0);
        p.reportServerError(100);
        p.setMode(Profiles.Mode.AUTO, 200);
        assertEquals(Profiles.Profile.DIRECT, p.activeProfile());
        p.reportServerError(300);
        assertEquals(Profiles.Profile.DIRECT, p.activeProfile());
        p.reportServerError(400);
        assertEquals(Profiles.Profile.RELAY, p.activeProfile());
    }

    @Test
    public void probeResultIgnoredOutsideAutoRelay() {
        Profiles p = new Profiles();
        p.setMode(Profiles.Mode.DIRECT, 0);
        p.reportProbeResult(true, 100000);
        assertEquals(Profiles.Profile.DIRECT, p.activeProfile());
        p.setMode(Profiles.Mode.RELAY, 0);
        p.reportProbeResult(true, 100000);
        assertEquals(Profiles.Profile.RELAY, p.activeProfile());
    }
}
