package io.llmhub.monitor.shell;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import io.llmhub.monitor.net.Profiles;

/**
 * Pure decision core of the self-update flow (plan §17.14 step 8): the
 * profile pick, the version comparison, the API-26+ install gate and
 * the install URI, all without an Android framework class on the path.
 * The download verification itself (manifest, sha256, certificate) is
 * covered by the batch-4A net/SelfUpdateTest.
 */
public class UpdateInstallHelperTest {

    // ------------------------------------------------------------- pickProfile

    @Test
    public void autoPrefersDirectAndFallsBackToRelay() {
        assertEquals(Profiles.Profile.DIRECT,
                UpdateInstallHelper.pickProfile(Profiles.Mode.AUTO,
                        true, true));
        assertEquals(Profiles.Profile.DIRECT,
                UpdateInstallHelper.pickProfile(Profiles.Mode.AUTO,
                        true, false));
        assertEquals(Profiles.Profile.RELAY,
                UpdateInstallHelper.pickProfile(Profiles.Mode.AUTO,
                        false, true));
    }

    @Test
    public void autoWithoutAnyOriginIsNull() {
        assertNull(UpdateInstallHelper.pickProfile(Profiles.Mode.AUTO,
                false, false));
    }

    @Test
    public void manualModesRespectTheChoice() {
        // a manual mode never silently switches legs (§13.6): the
        // missing origin surfaces as the clear "not configured" error
        // of the request path
        assertEquals(Profiles.Profile.RELAY,
                UpdateInstallHelper.pickProfile(Profiles.Mode.RELAY,
                        true, true));
        assertNull(UpdateInstallHelper.pickProfile(Profiles.Mode.RELAY,
                true, false));
        assertEquals(Profiles.Profile.DIRECT,
                UpdateInstallHelper.pickProfile(Profiles.Mode.DIRECT,
                        true, true));
        assertNull(UpdateInstallHelper.pickProfile(Profiles.Mode.DIRECT,
                false, true));
    }

    // --------------------------------------------------------- updateAvailable

    @Test
    public void onlyANewerManifestIsAnUpdate() {
        assertTrue(UpdateInstallHelper.updateAvailable(2, 1));
        // equal or older: nothing to offer (the installer would refuse
        // the downgrade anyway)
        assertFalse(UpdateInstallHelper.updateAvailable(1, 1));
        assertFalse(UpdateInstallHelper.updateAvailable(0, 1));
    }

    // ----------------------------------------------------------- installGateOpen

    @Test
    public void installGateIsOpenBelowApi26() {
        // the "install unknown apps" grant does not exist below 26
        assertTrue(UpdateInstallHelper.installGateOpen(19, false));
        assertTrue(UpdateInstallHelper.installGateOpen(25, false));
    }

    @Test
    public void installGateFollowsTheGrantOnApi26Plus() {
        assertTrue(UpdateInstallHelper.installGateOpen(26, true));
        assertTrue(UpdateInstallHelper.installGateOpen(34, true));
        assertFalse(UpdateInstallHelper.installGateOpen(26, false));
        assertFalse(UpdateInstallHelper.installGateOpen(34, false));
    }

    // --------------------------------------------------------------- installUri

    @Test
    public void installUriIsTheProviderContentUri() {
        assertEquals("content://io.llmhub.monitor.update/monitor-update.apk",
                UpdateInstallHelper.installUri(
                        UpdateApkProvider.AUTHORITY,
                        UpdateInstallHelper.STAGED_APK_NAME));
    }

    @Test
    public void stagedNameIsABareFileName() {
        // the provider contract: exactly one readable file, matched by
        // its last path segment — no separators, no dot-prefix games
        String name = UpdateInstallHelper.STAGED_APK_NAME;
        assertFalse(name.contains("/"));
        assertFalse(name.contains("\\"));
        assertTrue(name.endsWith(".apk"));
    }
}
