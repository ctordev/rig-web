package io.llmhub.monitor.shell;

import io.llmhub.monitor.net.Profiles;

/**
 * The pure decision core of the self-update flow (§13.8; plan §17.14
 * step 5): the profile pick, the version comparison and the API-26+
 * install gate, all without an Android framework class on the path
 * (plan §17.14 step 8 — unit-testable on the JVM). The download and the
 * verification itself live in {@link io.llmhub.monitor.net.SelfUpdate}
 * (batch 4A: manifest parse, size + sha256, signing-certificate
 * equality); the install intent runs in {@link UpdateInstallService}.
 */
public final class UpdateInstallHelper {

    /** The single file name the staged APK carries in the app-private
     *  cache dir; {@link UpdateApkProvider} serves exactly this name. */
    public static final String STAGED_APK_NAME = "monitor-update.apk";

    // Listener states (the settings row localizes them).
    /** A check is in flight. */
    public static final int STATE_CHECKING = 0;
    /** The installed version is the one the hub serves. */
    public static final int STATE_UP_TO_DATE = 1;
    /** A verified update was staged and the installer is opening. */
    public static final int STATE_AVAILABLE = 2;
    /** The check or the install hand-off failed (the exact cause goes
     *  to logcat; the settings row shows a localized generic string —
     *  no secret ever leaves the service, §13.5). */
    public static final int STATE_FAIL = 3;
    /** API 26+ only: the "install unknown apps" grant for this app is
     *  missing, so the install intent cannot open yet (the settings
     *  row tells the user to grant it). */
    public static final int STATE_NEEDS_PERMISSION = 4;

    /** One settings-row update, delivered on the main thread. */
    public interface Listener {
        void onUpdateState(int state, String versionName);
    }

    private UpdateInstallHelper() {
    }

    /**
     * Pure decision — the profile the update check runs on (§13.6
     * profiles, §13.8 endpoints). A manual mode is respected even when
     * its origin is missing (the request then fails with the clear
     * "profile is not configured" error of ApiClient instead of
     * silently switching legs); AUTO prefers DIRECT and falls back to
     * RELAY. Null when nothing is configured at all.
     */
    public static Profiles.Profile pickProfile(Profiles.Mode mode,
                                               boolean hasDirect,
                                               boolean hasRelay) {
        if (mode == Profiles.Mode.RELAY) {
            return hasRelay ? Profiles.Profile.RELAY : null;
        }
        if (mode == Profiles.Mode.DIRECT) {
            return hasDirect ? Profiles.Profile.DIRECT : null;
        }
        // AUTO: DIRECT is the preferred profile (§11.7).
        if (hasDirect) {
            return Profiles.Profile.DIRECT;
        }
        return hasRelay ? Profiles.Profile.RELAY : null;
    }

    /**
     * Pure decision — whether the hub's manifest is newer than the
     * installed build (§13.8: the manifest carries version_code; an
     * equal or older manifest offers nothing — the system installer
     * would refuse the downgrade anyway).
     */
    public static boolean updateAvailable(int manifestVersionCode,
                                          int installedVersionCode) {
        return manifestVersionCode > installedVersionCode;
    }

    /**
     * Pure decision — whether the install intent may open. API 26+ gates
     * installations behind the per-app "install unknown apps" grant
     * (UiCompat.canRequestPackageInstalls reads it); below 26 the grant
     * does not exist, so the gate is always open.
     */
    public static boolean installGateOpen(int sdkInt,
                                          boolean canRequestPackageInstalls) {
        return sdkInt < 26 || canRequestPackageInstalls;
    }

    /**
     * Pure mapping — the content:// URI of the staged APK for the
     * install intent (the provider hand-off of §13.8; file:// URIs are
     * forbidden across apps on modern Android).
     */
    public static String installUri(String authority, String fileName) {
        return "content://" + authority + "/" + fileName;
    }
}
