package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * K22: the pure state→kind mapping of the auth surfaces — no Android
 * runtime needed (Theme is plain Java, the SettingsSectionsTest
 * pattern). The precedence is pinned for EVERY combination of the
 * four input bits: unknown first (nothing answered yet), then the
 * disabled server (the secret/session columns do not apply), then the
 * session split by the stored-secret presence. The chip visibility
 * mirrors the web authUiEnabled: drawn only while enabled answered
 * true — disabled or unknown both draw nothing.
 */
public class AuthModeModelTest {

    @Test
    public void unknownWinsOverEverything() {
        for (boolean enabled : new boolean[]{false, true}) {
            for (boolean authed : new boolean[]{false, true}) {
                for (boolean secret : new boolean[]{false, true}) {
                    assertEquals(AuthModeModel.Kind.UNKNOWN,
                            AuthModeModel.resolve(false, enabled, authed,
                                    secret));
                }
            }
        }
    }

    @Test
    public void disabledServerIsAuthOffRegardlessOfTheRest() {
        for (boolean authed : new boolean[]{false, true}) {
            for (boolean secret : new boolean[]{false, true}) {
                assertEquals(AuthModeModel.Kind.AUTH_OFF,
                        AuthModeModel.resolve(true, false, authed, secret));
            }
        }
    }

    @Test
    public void enabledSplitsByTheSessionAndTheSecret() {
        assertEquals(AuthModeModel.Kind.SIGNED_IN,
                AuthModeModel.resolve(true, true, true, false));
        assertEquals(AuthModeModel.Kind.SIGNED_IN,
                AuthModeModel.resolve(true, true, true, true));
        assertEquals(AuthModeModel.Kind.TOKEN_NO_SESSION,
                AuthModeModel.resolve(true, true, false, true));
        assertEquals(AuthModeModel.Kind.NO_SECRET,
                AuthModeModel.resolve(true, true, false, false));
    }

    @Test
    public void chipVisibleOnlyWhileEnabledAnswered() {
        assertFalse(AuthModeModel.chipVisible(false, true));
        assertFalse(AuthModeModel.chipVisible(false, false));
        assertFalse(AuthModeModel.chipVisible(true, false));
        assertTrue(AuthModeModel.chipVisible(true, true));
    }

    @Test
    public void colorsFollowTheSeverityOnBothPalettes() {
        for (String mode : new String[]{"dark", "light"}) {
            Theme theme = Theme.get(mode);
            assertEquals(theme.accent, AuthModeModel
                    .color(AuthModeModel.Kind.SIGNED_IN, theme));
            assertEquals(theme.warn, AuthModeModel
                    .color(AuthModeModel.Kind.TOKEN_NO_SESSION, theme));
            assertEquals(theme.err, AuthModeModel
                    .color(AuthModeModel.Kind.NO_SECRET, theme));
            assertEquals(theme.dim, AuthModeModel
                    .color(AuthModeModel.Kind.AUTH_OFF, theme));
            assertEquals(theme.textDim, AuthModeModel
                    .color(AuthModeModel.Kind.UNKNOWN, theme));
        }
    }
}
