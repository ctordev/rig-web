package org.rigweb.kiosk.ui;

/**
 * The pure state→kind mapping of the K22 auth surfaces: the settings
 * «Режим» row and the dashboard chip both read the polled answer
 * ({@link org.rigweb.kiosk.net.AuthStatus}) through this helper, so
 * the mapping is unit-testable without an Android runtime (the
 * SettingsSectionsTest pattern — Theme is plain Java too).
 *
 * <p>Web semantics mirrored (web/src/authStatus.ts + AuthChip.tsx):
 * the chip draws ONLY while the server answered {@code enabled=true}
 * (hidden when authorization is off or the status is still unknown);
 * errors keep the last known state, which this mapping never sees —
 * the tracker simply does not update. The settings row is always
 * visible, so it carries one more honest state than the chip: the
 * unknown placeholder before the first answer.
 */
public final class AuthModeModel {

    /** The resolved states of the «Режим» row (the settings surface
     *  needs all five; the chip draws only the enabled ones). */
    public enum Kind {
        /** No successful /api/auth/status answer yet. */
        UNKNOWN,
        /** Server runs without authorization (enabled=false). */
        AUTH_OFF,
        /** Authorized and this device holds a live session. */
        SIGNED_IN,
        /** A device secret is stored but the session is not active. */
        TOKEN_NO_SESSION,
        /** No secret stored — mutations would be refused. */
        NO_SECRET
    }

    private AuthModeModel() {
    }

    /** Maps one polled state combination onto the row kind. The
     *  precedence follows the web: unknown first (nothing to say),
     *  then disabled (the secret/session columns do not apply), then
     *  the session split by the stored-secret presence. */
    public static Kind resolve(boolean known, boolean enabled,
                               boolean authed, boolean secretStored) {
        if (!known) {
            return Kind.UNKNOWN;
        }
        if (!enabled) {
            return Kind.AUTH_OFF;
        }
        if (authed) {
            return Kind.SIGNED_IN;
        }
        return secretStored ? Kind.TOKEN_NO_SESSION : Kind.NO_SECRET;
    }

    /** Dashboard chip visibility (web authUiEnabled): the chip draws
     *  only while the server answered enabled=true — disabled or
     *  unknown both draw nothing, the strip stays as it was. */
    public static boolean chipVisible(boolean known, boolean enabled) {
        return known && enabled;
    }

    /** The state color of a kind on the active palette: the signed-in
     *  state carries the accent (the chip mirrors the web AuthChip),
     *  the two problem states their severity colors, the two neutral
     *  states the muted inks. */
    public static int color(Kind kind, Theme theme) {
        switch (kind) {
            case SIGNED_IN:
                return theme.accent;
            case TOKEN_NO_SESSION:
                return theme.warn;
            case NO_SECRET:
                return theme.err;
            case AUTH_OFF:
                return theme.dim;
            default:
                return theme.textDim;
        }
    }
}
