package org.rigweb.kiosk.sys;

import android.app.Activity;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.UiCompat;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Connectivity-driven screen state machine (REQUIREMENTS 3.2): while the
 * rig stays unreachable beyond the stale threshold the screen dims, and
 * it lights up again when the rig answers.
 *
 * Two stages (stage 1 confirmed on the tablet, user decision 2026-12-20):
 * stage 1 — STALE_MS (10 s) without a successful poll — dims the hosting
 * window (brightness 0); stage 2 — Prefs.screenOffMs (default 1 min,
 * settings row «Экран без связи») — turns the screen off for real: the
 * app writes "off" into the control file that the root boot daemon
 * (assets/kiosk/99rigweb-kiosk, installed by sys/ScriptDeployer on kiosk
 * mode entry) polls and applies to the sysfs backlight (0). On wake the
 * app restores its own window brightness and writes "on"; the daemon
 * leaves the hardware level to that framework write. On devices without
 * the daemon the control file is invisible and stage 1 dim remains the
 * only effect (graceful fallback). K27 (user bug 2026-12-27) verified
 * this fallback is the honest maximum on non-root phones: no public API
 * turns their display off AND lets the app wake it again when the rig
 * answers — see {@link ScreenOffMechanism} for the evidence and the
 * rejected DevicePolicyManager.lockNow() path. The stage-2 edge logs
 * which mechanism the device actually has.
 *
 * Wake paths: a successful poll, or user activity on the dashboard
 * (touch / key event -> {@link #userWake()}); both restore the window
 * and write "on". A wake also restarts the idle clock, so while the rig
 * stays silent an untouched screen dims and turns off again after the
 * configured delay — the same behaviour as any idle timeout.
 *
 * Fresh start: the first visible resume in active kiosk mode with a
 * configured rig anchors the idle clock (see {@link #anchorIdleClockIfFresh}),
 * so a device that starts while the rig is already down still dims and
 * turns off after the windows instead of staying lit forever.
 *
 * Active only in kiosk mode (REQUIREMENTS 4.2): outside kiosk mode every
 * entry point is a no-op and no timers or allocations happen. While the
 * dashboard is not the visible screen the policy also holds back, because
 * keep-screen-on on the other screens takes precedence over it
 * (REQUIREMENTS 4.3).
 *
 * Debounce: a single failed poll never flips the state — the flip is
 * governed by the staleness windows, so one blip cannot dim the screen.
 *
 * Threading: every entry point runs on the main thread (RigClient posts
 * its callbacks there; touch/key events arrive there), so the state
 * machine and the control-file writes need no locking.
 */
public final class ScreenPolicy {

    private static final String TAG = "ScreenPolicy";

    /** The rig counts as offline after this long without a successful poll. */
    public static final long STALE_MS = 10_000L;

    /** Control file polled by the root boot daemon (assets/kiosk/
     * 99rigweb-kiosk); its content is "off" or "on". */
    static final String CONTROL_FILE = "kiosk-screen-ctl";

    // Policy states; package-private ints so the pure timing core below
    // is unit-testable off-device.
    static final int STATE_LIT = 0;
    static final int STATE_DIMMED = 1;
    static final int STATE_OFF = 2;

    private final Activity activity;

    private int state = STATE_LIT;
    /** elapsedRealtime of the last successful poll; 0 = none seen yet. */
    private long lastSuccessMs;
    /** elapsedRealtime of the last user activity on the dashboard;
     *  0 = none seen yet. A wake restarts the idle clock. */
    private long lastWakeMs;
    /** True while the hosting activity is resumed (dashboard visible). */
    private boolean visible;

    public ScreenPolicy(Activity activity) {
        this.activity = activity;
    }

    // ------------------------------------------------------ pure timing core

    /** Stage-1 dim window: never below the poll period (a healthy 60 s
     *  poll is not "silent" at 11 s, so a single error callback must not
     *  dim it). */
    static long dimThresholdMs(long pollMs) {
        return Math.max(STALE_MS, pollMs);
    }

    /**
     * Pure decision — the state the policy wants at nowMs. The idle clock
     * runs from the LATER of the last successful poll and the last user
     * activity, so touching the screen keeps it lit while the rig stays
     * silent. Before anything was ever answered (or touched) the state
     * stays LIT: without a successful poll there is no "last success" to
     * go stale from (and the first-launch URL dialog must stay readable).
     */
    static int targetState(long nowMs, long lastSuccessMs, long lastWakeMs,
                           long dimThreshold, long offMs) {
        long anchor = Math.max(lastSuccessMs, lastWakeMs);
        if (anchor == 0) {
            return STATE_LIT;
        }
        long elapsed = nowMs - anchor;
        if (offMs > 0 && elapsed > offMs) {
            return STATE_OFF;
        }
        if (elapsed > dimThreshold) {
            return STATE_DIMMED;
        }
        return STATE_LIT;
    }

    /** Control-file action a transition requires; null when it needs
     *  none. Only the stage-2 edges touch the file — DIMMED is the
     *  no-daemon fallback and must stay invisible to devices without
     *  the daemon. */
    static String controlActionFor(int from, int to) {
        if (to == STATE_OFF && from != STATE_OFF) {
            return "off";
        }
        if (from == STATE_OFF && to != STATE_OFF) {
            return "on";
        }
        return null;
    }

    // ------------------------------------------------------------- lifecycle

    /**
     * Hook for the hosting activity's lifecycle. The policy only acts
     * while the dashboard is visible; on return it re-applies whatever
     * the current state demands and re-asserts the control file, so a
     * process restart cannot leave the daemon holding the backlight at
     * 0 while the app believes the screen is lit.
     */
    public void setVisible(boolean visible) {
        this.visible = visible;
        if (!visible) {
            return;
        }
        undoIfKioskOff();
        if (!Prefs.kioskActive(activity)) {
            // K14 #58: kiosk mode off still re-syncs the daemon control
            // file — once per resume, idempotent. undoIfKioskOff only
            // writes "on" when the policy state is not LIT, and after a
            // process restart the state IS LIT, so a stale "off" file
            // would otherwise keep the root daemon holding the
            // backlight at 0 while the app runs.
            writeControl("on");
            return;
        }
        anchorIdleClockIfFresh();
        // K14 #57: boot/restart desync repair — when the resolved
        // state is LIT, re-apply the window brightness unconditionally:
        // the 0 -> user-value attribute rewrite is what reliably
        // refreshes the WMS backlight, and applyState's transition
        // check would early-return exactly in the desync case (daemon
        // holds the backlight at 0 while the app believes LIT, so
        // neither userWake nor onSuccess ever repaints).
        if (currentTarget() == STATE_LIT) {
            UiCompat.applyBrightness(activity, Prefs.brightness(activity));
        }
        applyState();
        // Re-sync the daemon file on every resume (idempotent: "off"
        // turns the backlight off, "on" leaves it to the window
        // brightness the activity just applied).
        writeControl(currentTarget() == STATE_OFF ? "off" : "on");
    }

    /**
     * A fresh process in kiosk mode with a configured rig starts the idle
     * clock at the first resume. Without this anchor a device that boots
     * (or a dashboard that starts) while the rig is already down would
     * stay LIT forever: the anchor-0 rule exists for the first-launch URL
     * dialog (no URL configured yet), not for an armed kiosk.
     */
    private void anchorIdleClockIfFresh() {
        if (lastSuccessMs == 0 && lastWakeMs == 0
                && Prefs.baseUrl(activity).length() > 0) {
            lastWakeMs = SystemClock.elapsedRealtime();
        }
    }

    /** Call on every successful poll (RigClient callback). */
    public void onSuccess() {
        if (!Prefs.kioskActive(activity)) {
            undoIfKioskOff();
            return;
        }
        lastSuccessMs = SystemClock.elapsedRealtime();
        applyState();
    }

    /**
     * Call on every failed poll (RigClient callback). The staleness
     * windows are exactly the debounce: a single failed poll cannot
     * cross them, so the policy only re-evaluates the state.
     */
    public void onConnectionError() {
        if (!Prefs.kioskActive(activity)) {
            undoIfKioskOff();
            return;
        }
        applyState();
    }

    /**
     * Re-evaluate after a connectivity change (WifiMonitor). The dim and
     * off directions are applied here; waking requires a successful poll,
     * because "network is back" does not yet mean "rig is reachable".
     */
    public void reevaluate() {
        if (!Prefs.kioskActive(activity)) {
            undoIfKioskOff();
            return;
        }
        applyState();
    }

    /**
     * User activity on the dashboard (touch / key event): wakes the
     * screen from a policy dim/off, writes "on" for the daemon and
     * restarts the idle clock. Cheap on every ACTION_DOWN — the state is
     * only touched when it differs from the target.
     */
    public void userWake() {
        if (!Prefs.kioskActive(activity)) {
            undoIfKioskOff();
            return;
        }
        lastWakeMs = SystemClock.elapsedRealtime();
        applyState();
    }

    /**
     * Undo a policy dim/off when kiosk mode was switched off externally
     * (adb) while the dashboard is still up: every entry point
     * early-returns on !kioskActive, so the undo has to live here or the
     * window stays at brightness 0 — and the daemon at backlight 0 —
     * with no in-app recovery.
     */
    private void undoIfKioskOff() {
        if (state != STATE_LIT && !Prefs.kioskActive(activity)) {
            state = STATE_LIT;
            UiCompat.applyBrightness(activity, Prefs.brightness(activity));
            // The daemon may hold the backlight at 0: "on" restores it.
            writeControl("on");
        }
    }

    // ----------------------------------------------------------- state apply

    private int currentTarget() {
        return targetState(SystemClock.elapsedRealtime(), lastSuccessMs,
                lastWakeMs, dimThresholdMs(Prefs.pollMs(activity)),
                Prefs.screenOffMs(activity));
    }

    private void applyState() {
        if (!visible) {
            return;
        }
        int target = currentTarget();
        if (target == state) {
            return;
        }
        int from = state;
        state = target;
        // Window brightness: the dim (and every state below LIT) keeps the
        // window dark; LIT restores the user value from Prefs.
        UiCompat.applyBrightness(activity,
                state == STATE_LIT ? Prefs.brightness(activity) : 0f);
        String action = controlActionFor(from, state);
        if (action != null) {
            writeControl(action);
        }
        if (state == STATE_OFF) {
            // K27: the OFF edge is where the "dark like on the tablet"
            // expectation lands — log which mechanism the device really
            // has. Pure diagnostics: the control write above is unchanged
            // (level protocol, idempotent) and the stage-1 dim stays the
            // universal floor; see ScreenOffMechanism for the verdict.
            logStage2Capability();
        }
    }

    /**
     * K27 diagnostics for the stage-2 edge: true-off needs the root
     * daemon (the only mechanism with a safe wake path); without it the
     * log says plainly that the dim is the only effect, so a field
     * report of a phone that did not go dark is answerable from
     * logcat. Never blocks anything and never throws (the probes answer
     * false on a missing capability).
     */
    private void logStage2Capability() {
        boolean daemon = ScreenOffMechanism.rootDaemonAlive(activity);
        boolean owner = ScreenOffMechanism.dpmOwner(activity);
        int mech = ScreenOffMechanism.mechanismFor(daemon, owner);
        if (mech == ScreenOffMechanism.MECH_ROOT_DAEMON) {
            Log.i(TAG, "stage 2: true-off via root daemon");
        } else {
            Log.w(TAG, "stage 2: no true-off mechanism (root daemon="
                    + daemon + ", device owner=" + owner
                    + "), stage-1 dim remains the only effect"
                    + " (K27 verdict, see ScreenOffMechanism)");
        }
    }

    // ---------------------------------------------------------- control file

    /**
     * Writes the action into the daemon's control file. Two locations
     * are tried, first success wins: the top-level /sdcard path (the
     * documented protocol, visible to adb) and the app-specific external
     * directory (the only shared path a targetSdk 29+ app may write on
     * scoped storage; the daemon watches both). Total failure is logged
     * and stage 1 dim remains the only effect — the graceful fallback
     * for devices without the root daemon.
     */
    private void writeControl(String action) {
        File ext = null;
        try {
            ext = Environment.getExternalStorageDirectory();
        } catch (Exception missing) {
            // no external storage reference at all; fall through
        }
        File appDir = null;
        try {
            appDir = activity.getExternalFilesDir(null);
        } catch (Exception missing) {
            // same
        }
        File[] dirs = {ext, appDir};
        for (int i = 0; i < dirs.length; i++) {
            if (dirs[i] == null) {
                continue;
            }
            File f = new File(dirs[i], CONTROL_FILE);
            FileOutputStream out = null;
            try {
                out = new FileOutputStream(f);
                out.write(action.getBytes("UTF-8"));
                out.flush();
                Log.i(TAG, "control file: \"" + action + "\" -> " + f);
                return;
            } catch (Exception failure) {
                Log.w(TAG, "control file: " + f + " failed: " + failure);
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (Exception ignored) {
                        // close after a failed write: nothing to salvage
                    }
                }
            }
        }
    }
}
