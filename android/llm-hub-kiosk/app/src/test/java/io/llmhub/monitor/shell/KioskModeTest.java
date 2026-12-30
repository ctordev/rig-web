package io.llmhub.monitor.shell;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/**
 * The kiosk-mode gating (plan §17.14 step 8): the HOME alias component
 * state is a pure function of the kiosk preference — the off-by-default
 * contract (§13.7) and the manifest component name stay verifiable
 * without a device. The test classpath carries no Android framework
 * classes (the 4B/4A test rule), so the expected component states are
 * the PackageManager constants verified against the SDK jar
 * (android-34): COMPONENT_ENABLED_STATE_ENABLED == 1 and
 * COMPONENT_ENABLED_STATE_DISABLED == 2 — stable public values.
 */
public class KioskModeTest {

    /** PackageManager.COMPONENT_ENABLED_STATE_ENABLED (verified vs the
     *  SDK jar; the production code uses the named constant). */
    private static final int STATE_ENABLED = 1;
    /** PackageManager.COMPONENT_ENABLED_STATE_DISABLED. */
    private static final int STATE_DISABLED = 2;

    @Test
    public void componentStateFollowsThePreference() {
        assertEquals(STATE_ENABLED, KioskMode.componentStateFor(true));
        assertEquals(STATE_DISABLED, KioskMode.componentStateFor(false));
        // the two states are distinct (the mapping never collapses)
        assertNotEquals(KioskMode.componentStateFor(true),
                KioskMode.componentStateFor(false));
    }

    @Test
    public void homeAliasNameMatchesTheManifestComponent() {
        // the manifest declares the alias as android:name=".KioskHome"
        // under the namespace io.llmhub.monitor; the ComponentName the
        // app flips must resolve to that component
        assertEquals("io.llmhub.monitor.KioskHome", KioskMode.HOME_ALIAS_CLASS);
    }
}
