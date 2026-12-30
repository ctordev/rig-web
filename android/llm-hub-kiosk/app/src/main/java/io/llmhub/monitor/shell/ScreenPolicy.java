package io.llmhub.monitor.shell;

import android.app.Activity;
import android.os.SystemClock;
import android.util.Log;
import android.view.WindowManager;

import org.rigweb.android.common.UiCompat;

import io.llmhub.monitor.ui.SettingsActivity;

/**
 * Connectivity-driven screen policy (§13.7; plan §17.14 step 3): while
 * the server answers the screen stays on at the user's brightness; once
 * the server is offline past the staleness window the window dims, and
 * in the sleep mode the keep-awake lock is released after the sleep
 * delay so the device's own screen timeout powers the panel down.
 *
 * <p>No-root honesty (the ScreenOffMechanism K27 finding of the
 * rig-web kiosk applies verbatim): no public API lets a non-root app
 * turn the display off AND wake it again. The sleep mode therefore
 * only releases {@code FLAG_KEEP_SCREEN_ON} — the system screen timeout
 * does the real off, the power button the only wake; on the next
 * successful poll or resume the policy re-holds the lock and restores
 * the user brightness. The dim stage (window brightness 0) is the
 * universal floor every mode above "off" shares.</p>
 *
 * <p>Debounce: a single failed poll never flips the state — the flip is
 * governed by the staleness windows, so one blip cannot dim the screen
 * (the dim threshold never drops below the poll period, the rig-web
 * ScreenPolicy rule).</p>
 *
 * <p>The policy state machine lives in the static package-private core
 * below ({@link #targetState}, {@link #dimThresholdMs},
 * {@link #keepAwakeHeld}, {@link #windowBrightness}) so it is
 * unit-testable off-device (plan §17.14 step 8; the rig-web
 * ScreenPolicyTest pattern); the Activity shell only applies the
 * decisions. Threading: every entry point runs on the main thread (the
 * dashboard posts its poll results there), so the state machine needs
 * no locking.</p>
 */
public final class ScreenPolicy {

    private static final String TAG = "ScreenPolicy";

    /** The server counts as offline after this long without a successful
     *  poll (the rig-web ScreenPolicy STALE_MS). */
    public static final long STALE_MS = 10_000L;

    /** Sleep-mode delay after the dim edge: the keep-awake lock is
     *  released this long after the last success, the system screen
     *  timeout then sleeps the panel after its own delay (the rig-web
     *  kiosk default: one minute). */
    public static final long SLEEP_DELAY_MS = 60_000L;

    // Policy modes (the stored values of ShellSettings.screenPolicy).
    /** The policy is disabled: the screen stays on, no windows run. */
    public static final int MODE_DISABLED = 0;
    /** Dim the window while the server is offline; the panel stays on. */
    public static final int MODE_DIM = 1;
    /** Dim, then release the keep-awake lock (no-root sleep). */
    public static final int MODE_SLEEP = 2;

    // Policy states; package-private ints so the pure timing core is
    // unit-testable off-device.
    static final int STATE_LIT = 0;
    static final int STATE_DIMMED = 1;
    static final int STATE_OFF = 2;

    private final Activity activity;

    private int state = STATE_LIT;
    /** elapsedRealtime of the last successful poll; 0 = none seen yet. */
    private long lastSuccessMs;
    /** elapsedRealtime of the last resume; 0 = none seen yet. A resume
     *  restarts the idle clock (a fresh process must not stay lit
     *  forever while the server is already down). */
    private long lastResumeMs;
    /** True while the hosting activity is resumed (dashboard visible);
     *  the policy never acts on a hidden window. */
    private boolean visible;

    public ScreenPolicy(Activity activity) {
        this.activity = activity;
    }

    // ------------------------------------------------------ pure timing core

    /** Map the stored policy value to the mode constant; unknown values
     *  disable the policy (the conservative reading). */
    public static int policyValueFor(String stored) {
        if (ShellSettings.POLICY_DIM.equals(stored)) {
            return MODE_DIM;
        }
        if (ShellSettings.POLICY_SLEEP.equals(stored)) {
            return MODE_SLEEP;
        }
        return MODE_DISABLED;
    }

    /** Stage-1 dim window: never below the poll period (a healthy poll
     *  is not "silent" at 11 s, so a single error callback must not dim
     *  the screen — the rig-web ScreenPolicy.dimThresholdMs rule). */
    static long dimThresholdMs(long pollMs) {
        return Math.max(STALE_MS, pollMs);
    }

    /**
     * Pure decision — the state the policy wants at nowMs. The idle
     * clock runs from the LATER of the last successful poll and the
     * last resume, so a fresh process with a dead server still dims.
     * Before anything was answered (or resumed) the state stays LIT:
     * without a successful poll there is no "last success" to go stale
     * from. The disabled mode never leaves LIT.
     */
    static int targetState(long nowMs, long lastSuccessMs, long lastResumeMs,
                           long dimThreshold, long sleepDelayMs, int policyMode) {
        if (policyMode == MODE_DISABLED) {
            return STATE_LIT;
        }
        long anchor = Math.max(lastSuccessMs, lastResumeMs);
        if (anchor == 0) {
            return STATE_LIT;
        }
        long elapsed = nowMs - anchor;
        if (policyMode == MODE_SLEEP && elapsed > sleepDelayMs) {
            return STATE_OFF;
        }
        if (elapsed > dimThreshold) {
            return STATE_DIMMED;
        }
        return STATE_LIT;
    }

    /**
     * Whether the app holds its own keep-awake lock
     * (FLAG_KEEP_SCREEN_ON) in the given state: every state holds it
     * EXCEPT the sleep mode's OFF edge — there releasing the lock lets
     * the device's built-in screen timeout power the panel down (no
     * public API does the off AND the wake for a non-root app; see the
     * class javadoc).
     */
    static boolean keepAwakeHeld(int state, int policyMode) {
        return !(policyMode == MODE_SLEEP && state == STATE_OFF);
    }

    /**
     * Pure mapping — the window brightness for a state: LIT restores
     * the user value (0..255 from the settings slider, §13.7 "manual
     * brightness"), every policy state below LIT dims to 0.
     */
    static float windowBrightness(int state, int userBrightness255) {
        return state == STATE_LIT ? userBrightness255 / 255f : 0f;
    }

    // ------------------------------------------------------------- lifecycle

    /**
     * Hook for the hosting activity's lifecycle. While invisible every
     * entry point holds back (the policy only acts on the visible
     * dashboard); on return it re-applies whatever the current state
     * demands — brightness and keep-awake lock — so a settings change
     * or a process restart cannot leave the window dimmed or the lock
     * released behind a stale belief.
     */
    public void setVisible(boolean visible) {
        this.visible = visible;
        if (!visible) {
            return;
        }
        lastResumeMs = SystemClock.elapsedRealtime();
        // Re-apply unconditionally on every resume: the activity's
        // onCreate added the flag and the brightness without looking at
        // the policy, and a resume during a policy state must re-sync
        // both (the transition check below would early-return exactly
        // in the desync case).
        applyBrightnessAndKeepAwake();
        applyState();
    }

    /** Call on every successful poll (the dashboard's success hook). */
    public void onSuccess() {
        if (!visible) {
            return;
        }
        lastSuccessMs = SystemClock.elapsedRealtime();
        applyState();
    }

    /**
     * Call on every failed poll (the dashboard's error hook). The
     * staleness windows are exactly the debounce: a single failed poll
     * cannot cross them, so the policy only re-evaluates the state.
     */
    public void onConnectionError() {
        if (!visible) {
            return;
        }
        applyState();
    }

    private int currentMode() {
        return policyValueFor(ShellSettings.screenPolicy(activity));
    }

    private int currentTarget() {
        return targetState(SystemClock.elapsedRealtime(), lastSuccessMs,
                lastResumeMs, dimThresholdMs(SettingsActivity.Store.pollMs(activity)),
                SLEEP_DELAY_MS, currentMode());
    }

    private void applyState() {
        if (!visible) {
            return;
        }
        int target = currentTarget();
        if (target == state) {
            return;
        }
        state = target;
        applyBrightnessAndKeepAwake();
        if (state == STATE_OFF) {
            // Diagnostics only: the lock release above is the whole
            // effect — the system screen timeout takes the panel down
            // after its own delay and the power button wakes it (the
            // rig-web ScreenPolicy.logStage2Capability pattern).
            Log.i(TAG, "offline past the sleep delay: keep-awake released, "
                    + "the system screen timeout powers the panel down");
        }
    }

    /** Apply the brightness and the keep-awake lock the current state
     *  demands. Idempotent and cheap; called on every resume and on
     *  every state transition. */
    private void applyBrightnessAndKeepAwake() {
        int mode = currentMode();
        UiCompat.applyBrightness(activity, windowBrightness(state,
                SettingsActivity.Store.brightness(activity)));
        if (keepAwakeHeld(state, mode)) {
            activity.getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            activity.getWindow().clearFlags(
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }
}
