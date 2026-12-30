package org.rigweb.kiosk.sys;

import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.os.Build;
import org.rigweb.android.common.UiCompat;

/**
 * Stage-2 capability model (K27, user bug 2026-12-27): which mechanism
 * can really turn the display off on this device — and why a non-root
 * phone keeps the stage-1 dim.
 *
 * The user's report: when the rig goes down the phones only dim to the
 * window minimum while the tablet goes truly dark; the phones must
 * behave like the tablet. The analysis behind the verdict encoded here:
 *
 * 1. The tablet (SM-T210, rooted) reaches true-off through the control-
 *    file protocol: the app writes "off", the root boot daemon (assets/
 *    kiosk/99rigweb-kiosk) writes 0 into the sysfs backlight. The system
 *    stays awake, touch still reaches the app, and the wake restores the
 *    backlight through the window-brightness rewrite. This path is kept
 *    untouched and always wins when the daemon is alive.
 *
 * 2. A NON-ROOT phone has no public API that turns the display off AND
 *    lets the app turn it back on when the rig answers (REQUIREMENTS
 *    3.2: the screen lights up again when the rig answers). Every
 *    candidate fails one side or the other:
 *
 *    - DevicePolicyManager.lockNow() sleeps the device like a power
 *      press (with no screen lock set it only sleeps — official docs:
 *      "If there's no lock type set, this method forces the device to
 *      go to sleep but doesn't lock the device"). It requires the app
 *      to be the device owner (or an active device admin carrying
 *      USES_POLICY_FORCE_LOCK). But afterwards NO public API wakes the
 *      display again:
 *        * PowerManager.wakeUp()/goToSleep() need the signature-level
 *          DEVICE_POWER permission (goToSleep is not in the public SDK
 *          at all since API 21);
 *        * screen wake locks (SCREEN_BRIGHT_WAKE_LOCK |
 *          ACQUIRE_CAUSES_WAKEUP) are deprecated (API 14/17; from API
 *          33 gated behind TURN_SCREEN_ON for apps targeting 35+) and
 *          field reports (e.g. the rustdesk Android wake research) say
 *          MIUI/EMUI silently ignore them — exactly the two phone ROMs
 *          in this fleet;
 *        * touch does not reach a sleeping device; the remaining wake
 *          paths (power key, double-tap-to-wake) are user or system
 *          actions, not app actions.
 *      lockNow would therefore trade "the rig answers -> the screen
 *      lights up" for a screen that only comes back when someone
 *      presses the power button. REJECTED — see DPM_WAKE_PATH_EXISTS.
 *
 *    - Provisioning the owner role is out as well: "dpm set-device-
 *      owner" is accepted only on a factory-reset device with no
 *      accounts and no secondary users (device-owner provisioning is a
 *      setup-time action per the Android Enterprise docs); the test
 *      phones are provisioned and in use.
 *
 *    - Everything else (a window brightness below 0, doze, ambient
 *      display, screen pinning, accessibility global actions) either
 *      cannot power the panel down or hits the same wake dead end.
 *
 * 3. The only mechanism that gives a phone the tablet's behaviour is
 *    the root daemon itself. The control-file protocol is device-
 *    agnostic (the daemon auto-discovers the backlight node under
 *    /sys/class/backlight on any Android), but the current installer
 *    (sys/ScriptDeployer) writes /system/etc/init.d — the tablet
 *    layout — so a rooted modern phone (system-as-root) would need a
 *    deploy adaptation first; until then this is a future option, not
 *    a shipped path.
 *
 * Until a true-off mechanism with a safe wake exists, the stage-1 dim
 * (window brightness 0) is the honest maximum a non-root app can do BY
 * ITSELF. K33 (user decision 2026-12-28) added the one honest step
 * beyond it: at the OFF edge the policy releases its own
 * FLAG_KEEP_SCREEN_ON, so the phone's built-in screen timeout powers
 * the panel down — the app never turns the display off itself (that is
 * the rejected lockNow path), it only stops keeping the screen awake;
 * the power button wakes it and the flag returns when the rig answers.
 * The probes below never throw: a missing capability answers false and
 * the policy degrades to the dim.
 */
public final class ScreenOffMechanism {

    /** No true-off mechanism: the stage-1 dim is the only effect. */
    static final int MECH_NONE = 0;

    /**
     * Root boot daemon: the control-file protocol drives the sysfs
     * backlight (the tablet path). Wake: touch reaches the app because
     * the system stays awake, and the brightness rewrite restores the
     * panel.
     */
    static final int MECH_ROOT_DAEMON = 1;

    /**
     * DevicePolicyManager.lockNow() — RESERVED, never returned by
     * mechanismFor: it sleeps the device with no app-reachable wake
     * path (the class javadoc carries the evidence). Kept as a named
     * constant so the rejection is explicit in code and pinned by
     * ScreenOffMechanismTest.
     */
    static final int MECH_DPM_LOCK_NOW = 2;

    /**
     * The crux of the K27 verdict: whether any public API lets the app
     * wake a display it turned off itself. False on every device class
     * this app runs on (API 19/27/33, non-root phones): wakeUp/goToSleep
     * need the signature DEVICE_POWER permission, screen wake locks are
     * deprecated and ignored by MIUI/EMUI, and touch does not reach a
     * sleeping device. Flipping this without a real app wake path would
     * break REQUIREMENTS 3.2 (the screen must light up again when the
     * rig answers) — ScreenOffMechanismTest pins it false.
     */
    static final boolean DPM_WAKE_PATH_EXISTS = false;

    /**
     * Pure stage-2 mechanism decision. The root daemon wins whenever it
     * is alive (it is the only mechanism with a safe wake path). The
     * device-owner argument is deliberately never sufficient on its
     * own: lockNow sleeps the phone with no way back for the app, so it
     * only becomes a mechanism if a wake path ever exists — encoded by
     * {@link #DPM_WAKE_PATH_EXISTS}, which no input can work around.
     */
    static int mechanismFor(boolean rootDaemonAlive, boolean dpmOwner) {
        if (rootDaemonAlive) {
            return MECH_ROOT_DAEMON;
        }
        if (dpmOwner && DPM_WAKE_PATH_EXISTS) {
            return MECH_DPM_LOCK_NOW;   // never taken today; see above
        }
        return MECH_NONE;
    }

    /** Log shape of a mechanism id (unknown ids read as "none"). */
    static String describe(int mech) {
        switch (mech) {
            case MECH_ROOT_DAEMON:
                return "root-daemon";
            case MECH_DPM_LOCK_NOW:
                return "dpm-lock-now";
            default:
                return "none";
        }
    }

    // ---------------------------------------------------------- device probes

    /**
     * True when the root watcher daemon looks alive: the heartbeat file
     * it refreshes every 3 s is fresh in the app-private files dir (the
     * daemon protocol location, sys/ScriptDeployer). Log input only —
     * the control file keeps being written regardless, because a stale
     * heartbeat must never hide a daemon that is merely slow to beat.
     */
    static boolean rootDaemonAlive(Context ctx) {
        try {
            return ScriptDeployer.heartbeatFresh(ctx);
        } catch (Exception failure) {
            return false;
        }
    }

    /**
     * True when this app is registered as the device owner — the only
     * privileged role this app could ever hold (it ships no
     * DeviceAdminReceiver: the lock-now mechanism is rejected above).
     * DevicePolicyManager is API 21+, so the API 19 tablet answers
     * false without ever loading the class; every failure path answers
     * false too — a broken probe must never take the screen policy
     * down. The Build.VERSION guard is the one API-level branch this
     * sys-layer class needs (UiCompat owns the UI-layer branches; the
     * NewApi lint gate watches this guard like any other).
     */
    static boolean dpmOwner(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return false;
        }
        try {
            Object sys = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (!(sys instanceof DevicePolicyManager)) {
                return false;
            }
            return ((DevicePolicyManager) sys)
                    .isDeviceOwnerApp(ctx.getPackageName());
        } catch (Exception failure) {
            return false;
        }
    }

    private ScreenOffMechanism() {
    }
}
