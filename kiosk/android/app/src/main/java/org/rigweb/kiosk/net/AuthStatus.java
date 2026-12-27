package org.rigweb.kiosk.net;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The polled authorization state (batch K22): the rig-web dashboard
 * shows its AuthChip from GET /api/auth/status
 * ({@code {"enabled": bool, "authed": bool, "name": string|null}});
 * the kiosk mirrors the same state on two surfaces — the dashboard
 * chip (MonitorView) and the settings «Режим» row (SettingsActivity) —
 * instead of growing a second request path.
 *
 * <p>Feed: {@link RigClient}'s poll loop piggybacks one GET per tick
 * on its existing worker thread (no new thread, no new loop). The
 * state is process-wide and read from the main thread every frame, so
 * it rides a single volatile reference to an immutable snapshot — a
 * reader never sees a half-updated combination of the four fields
 * (the volatile-scalar precedent: RigClient.ecoPollFloor).
 *
 * <p>Web semantics (web/src/authStatus.ts): a failed or missing answer
 * keeps the LAST KNOWN state — {@link #update} publishes only a
 * successfully parsed body and returns false otherwise; until the
 * first answer lands the state stays {@code known=false}, which the
 * chip renders as "draw nothing" and the settings row as the honest
 * «режим авторизации неизвестен». The pure state→(color, text) mapping
 * lives in {@link org.rigweb.kiosk.ui.AuthModeModel}, unit-testable
 * without Android.
 */
public final class AuthStatus {

    /** One immutable answer of GET /api/auth/status. {@code name} is
     *  the device-account name, present only while {@code authed}
     *  (the server sends null otherwise); kept null then. */
    public static final class State {
        /** True once a successful answer landed (web: the chip stays
         *  hidden while the status is unknown). */
        public final boolean known;
        /** Server runs under authorization (enabled=true). */
        public final boolean enabled;
        /** This device holds a live session. */
        public final boolean authed;
        /** Device name, null unless authed. */
        public final String name;

        State(boolean known, boolean enabled, boolean authed,
              String name) {
            this.known = known;
            this.enabled = enabled;
            this.authed = authed;
            this.name = name;
        }
    }

    /** The initial state: nothing answered yet. */
    private static final State UNKNOWN =
            new State(false, false, false, null);

    private static volatile State state = UNKNOWN;

    private AuthStatus() {
    }

    /** The current snapshot (single volatile read — a consistent
     *  combination of all four fields). */
    public static State get() {
        return state;
    }

    /** Parses one GET /api/auth/status body and publishes it. A bad
     *  body (JSONException) keeps the last known state and returns
     *  false — the web client degrades silently the same way. An
     *  unchanged answer does not republish (the readers compare by
     *  value, but the snapshot stays reference-stable). */
    public static boolean update(String body) {
        boolean enabled;
        boolean authed;
        String name;
        try {
            JSONObject o = new JSONObject(body);
            enabled = o.optBoolean("enabled", false);
            authed = o.optBoolean("authed", false);
            Object n = o.opt("name");
            name = n instanceof String ? (String) n : null;
        } catch (JSONException e) {
            return false;
        }
        if (!authed) {
            name = null;   // the server contract: name rides authed only
        }
        State cur = state;
        if (cur.known && cur.enabled == enabled && cur.authed == authed
                && eq(cur.name, name)) {
            return true;   // same answer: keep the snapshot stable
        }
        state = new State(true, enabled, authed, name);
        return true;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** Test hook: back to the unknown state (the JVM tests run in one
     *  class loader, the static survives between cases). */
    static void resetForTest() {
        state = UNKNOWN;
    }
}
