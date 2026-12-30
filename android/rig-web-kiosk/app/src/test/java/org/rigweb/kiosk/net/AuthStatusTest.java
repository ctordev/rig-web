package org.rigweb.kiosk.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

/**
 * K22: the polled auth state tracker — pure JVM (org.json rides the
 * test classpath as a real artifact, the SnapshotParser pattern). The
 * contract mirrors the web client (web/src/authStatus.ts): a
 * successful answer publishes {enabled, authed, name}; a failed one
 * keeps the last known state; until the first answer the state stays
 * unknown (the dashboard chip hides, the settings row says so).
 */
public class AuthStatusTest {

    @Before
    public void resetState() {
        AuthStatus.resetForTest();
    }

    @Test
    public void unknownUntilTheFirstAnswer() {
        AuthStatus.State st = AuthStatus.get();
        assertFalse(st.known);
        assertFalse(st.enabled);
        assertFalse(st.authed);
        assertNull(st.name);
    }

    @Test
    public void signedInAnswerPublishesAllFourFields() {
        assertTrue(AuthStatus.update(
                "{\"enabled\": true, \"authed\": true, "
                        + "\"name\": \"kiosk-1\"}"));
        AuthStatus.State st = AuthStatus.get();
        assertTrue(st.known);
        assertTrue(st.enabled);
        assertTrue(st.authed);
        assertEquals("kiosk-1", st.name);
    }

    @Test
    public void enabledWithoutSessionHasNoName() {
        assertTrue(AuthStatus.update(
                "{\"enabled\": true, \"authed\": false, \"name\": null}"));
        AuthStatus.State st = AuthStatus.get();
        assertTrue(st.known);
        assertTrue(st.enabled);
        assertFalse(st.authed);
        assertNull(st.name);
    }

    @Test
    public void disabledAnswerDropsTheSession() {
        AuthStatus.update("{\"enabled\": true, \"authed\": true, "
                + "\"name\": \"x\"}");
        assertTrue(AuthStatus.update("{\"enabled\": false}"));
        AuthStatus.State st = AuthStatus.get();
        assertTrue(st.known);
        assertFalse(st.enabled);
        assertFalse(st.authed);
        assertNull(st.name);
    }

    @Test
    public void missingFieldsDefaultToDisabledAnonymous() {
        assertTrue(AuthStatus.update("{}"));
        AuthStatus.State st = AuthStatus.get();
        assertTrue(st.known);
        assertFalse(st.enabled);
        assertFalse(st.authed);
        assertNull(st.name);
    }

    @Test
    public void badBodyKeepsTheLastKnownState() {
        AuthStatus.update("{\"enabled\": true, \"authed\": true, "
                + "\"name\": \"x\"}");
        assertFalse("a non-JSON body must not publish",
                AuthStatus.update("not json"));
        assertFalse("a truncated body must not publish",
                AuthStatus.update("{\"enabled\": true"));
        AuthStatus.State st = AuthStatus.get();
        assertTrue(st.known);
        assertTrue(st.enabled);
        assertTrue(st.authed);
        assertEquals("x", st.name);
    }

    @Test
    public void unchangedAnswerKeepsTheSnapshotStable() {
        assertTrue(AuthStatus.update(
                "{\"enabled\": true, \"authed\": false}"));
        AuthStatus.State first = AuthStatus.get();
        assertTrue(AuthStatus.update(
                "{\"enabled\": true, \"authed\": false}"));
        assertTrue("a repeated answer must not republish",
                first == AuthStatus.get());
    }
}
