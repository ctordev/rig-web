package org.rigweb.kiosk.sys;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.SystemClock;
import android.util.Log;

import org.rigweb.kiosk.Prefs;
import org.rigweb.android.common.UiCompat;
import org.rigweb.kiosk.net.Snapshot;

/**
 * Engine-idle screen dimmer (user feature 2026-12-21): while the engine
 * shows no activity for {@link #IDLE_DIM_DELAY_MS} the hosted window
 * fades from the user's brightness down to the configured dim level
 * ({@link Prefs#idleDimLevel}, default 20 %) over
 * {@link #IDLE_DIM_FADE_MS}; any engine activity or any touch on the
 * screen snaps the brightness back to the user value instantly. The
 * behaviour can be switched off in Settings («Гасить яркость при простое
 * движка», default on) and is kiosk-only like {@link ScreenPolicy}
 * (REQUIREMENTS 4.2 analog): outside kiosk mode every entry point is a
 * no-op.
 *
 * Fade target: min(user brightness, the dim level). When the user
 * brightness is already at or below the level the fade is a no-op —
 * there is nothing to dim and the screen never brightens while the
 * policy runs (user request 2026-12-23 point 1); the state machine
 * still runs and the window simply never changes.
 *
 * Hold-back: when the rig is unreachable the connectivity policy owns
 * the screen ({@link ScreenPolicy} stale dim / stage-2 off). The idle
 * policy holds back there — it neither dims nor writes brightness while
 * the staleness windows are active — and re-checks the 60 s idle from
 * the moment the hold ends.
 *
 * Activity source: {@link #engineActive(Snapshot)} — the single
 * derivation shared by the dashboard and the Strata page (queue
 * active/waiting, non-idle slots, live request rows); neither view
 * duplicates the logic.
 *
 * Threading: every entry point runs on the main thread (the view
 * tickers and the touch events both arrive there), so the state machine
 * needs no locking. The clock is SystemClock.elapsedRealtime — the same
 * monotonic source ScreenPolicy uses.
 */
public final class IdleDimPolicy {

    private static final String TAG = "IdleDim";

    /** Engine inactivity that starts the fade. */
    public static final long IDLE_DIM_DELAY_MS = 60_000L;
    /** Fade duration (down only; the wake is instant). */
    public static final long IDLE_DIM_FADE_MS = 2_000L;

    // Policy states; package-private ints so the pure timing core below
    // is unit-testable off-device (the ScreenPolicy pattern).
    static final int STATE_BRIGHT = 0;
    static final int STATE_FADING = 1;
    static final int STATE_DIMMED = 2;

    private final Activity activity;

    private int state = STATE_BRIGHT;
    /** elapsedRealtime of the start of the current idle streak;
     *  0 = no snapshot observed yet (never dim before the first one,
     *  the ScreenPolicy anchor-0 rule). */
    private long idleSinceMs;
    /** elapsedRealtime of the last touch on the hosted screen;
     *  0 = none seen yet. A touch restarts the idle clock. */
    private long touchAtMs;
    /** elapsedRealtime of the last successful poll (hold-back input). */
    private long lastSuccessMs;
    /** Latest snapshot (the activity source); null before the first. */
    private Snapshot lastSnapshot;
    /** Fade bookkeeping: the level the fade started from and its start. */
    private float fadeFrom;
    private long fadeStartMs;
    /** True while the hosting screen is visible; the policy never acts
     *  on a hidden window (the hosting activity re-applies the user
     *  brightness on resume). */
    private boolean visible;

    public IdleDimPolicy(Context context) {
        this.activity = findActivity(context);
    }

    /** Resolves the hosting activity from a view context (walks the
     *  ContextWrapper chain). Null when the view was not created by an
     *  activity — every entry point then degrades to a no-op. */
    private static Activity findActivity(Context context) {
        Context c = context;
        while (c instanceof ContextWrapper && !(c instanceof Activity)) {
            c = ((ContextWrapper) c).getBaseContext();
        }
        return c instanceof Activity ? (Activity) c : null;
    }

    // ------------------------------------------------------ pure timing core

    /**
     * Pure decision — the state the policy wants at nowMs. Inputs: the
     * clock, the activity flag derived from the latest snapshot, the
     * idle-streak start the caller maintains, the last touch, the
     * hold-back flags (rig stale / stage-2 off) and the settings toggle.
     *
     * The streak anchor is the LATER of the idle-streak start and the
     * last touch (a touch restarts the idle clock — the ScreenPolicy
     * rule). Before any snapshot was observed (idleSince == 0), while
     * held back, while the engine is active or while the toggle is off
     * the state stays BRIGHT.
     */
    static int targetState(long nowMs, boolean engineActive,
                           long idleSinceMs, long touchAtMs,
                           boolean staleActive, boolean stage2Active,
                           boolean enabled) {
        if (!enabled) {
            return STATE_BRIGHT;
        }
        if (staleActive || stage2Active) {
            return STATE_BRIGHT;   // hold-back: ScreenPolicy owns the screen
        }
        if (engineActive || idleSinceMs <= 0) {
            return STATE_BRIGHT;
        }
        long anchor = Math.max(idleSinceMs, touchAtMs);
        return nowMs - anchor >= IDLE_DIM_DELAY_MS
                ? STATE_DIMMED : STATE_BRIGHT;
    }

    /**
     * Fade target: min(user brightness, the configured dim level). A
     * user value already at or below the level makes the fade a no-op
     * (target == the value itself; the wrapper detects it and never
     * touches the window) — the screen never brightens while the policy
     * runs (user request 2026-12-23 point 1).
     */
    static float dimTargetFor(float setBrightness, float dimLevel) {
        return Math.min(setBrightness, dimLevel);
    }

    /**
     * Pure fade step: the level elapsedMs into a linear fade from
     * `from` to `to` across {@link #IDLE_DIM_FADE_MS}. Before the
     * window `from`, after it `to` (clamped on both ends); the wrapper
     * feeds it the per-frame time delta, so the 2 s glide is
     * frame-rate independent.
     */
    static float fadeValue(float from, float to, long elapsedMs) {
        if (elapsedMs <= 0L) {
            return from;
        }
        if (elapsedMs >= IDLE_DIM_FADE_MS) {
            return to;
        }
        return from + (to - from)
                * ((float) elapsedMs / (float) IDLE_DIM_FADE_MS);
    }

    /**
     * The single engine-activity derivation shared by the dashboard and
     * the Strata page (no duplicated logic in the two views): a
     * snapshot counts as active when the queue carries an active or
     * waiting request, any slot is in a non-idle state, or the live
     * request table has a row. Everything else — including a null
     * snapshot — counts as no activity.
     */
    public static boolean engineActive(Snapshot s) {
        if (s == null) {
            return false;
        }
        if (s.queue.active > 0 || s.queue.waiting > 0) {
            return true;
        }
        for (int i = 0; i < s.slots.length; i++) {
            String st = s.slots[i].state;
            if (st != null && !"idle".equals(st)) {
                return true;
            }
        }
        return s.requests.length > 0;
    }

    // ------------------------------------------------------------- lifecycle

    /**
     * Window-visibility hook (the hosting view's onWindowVisibilityChanged).
     * On every show the policy re-anchors: the 60 s idle clock restarts
     * when the screen becomes visible again (the same re-check the
     * hold-back exit does), and the hosting activity re-applies the
     * user brightness on resume, so the window starts clean.
     */
    public void setVisible(boolean visible) {
        this.visible = visible;
        if (!visible || activity == null) {
            return;
        }
        state = STATE_BRIGHT;
        idleSinceMs = 0;
        touchAtMs = 0;
    }

    /**
     * Call on every successful poll (the activity's rig-callback path,
     * via the hosting view's setSnapshot): refreshes the hold-back
     * anchor (the stale/stage-2 timing mirrors ScreenPolicy's) and the
     * activity source. Data-only — the ticker evaluates.
     */
    public void onSnapshot(Snapshot s) {
        lastSuccessMs = SystemClock.elapsedRealtime();
        lastSnapshot = s;
    }

    /**
     * User touch on the hosted screen (ACTION_DOWN): wakes the screen
     * from a dim/fade instantly and restarts the idle clock. The same
     * activity the ScreenPolicy wake hook counts.
     */
    public void touch() {
        if (activity == null || !visible) {
            return;
        }
        touchAtMs = SystemClock.elapsedRealtime();
        evaluate();
    }

    /**
     * Call from the hosting view's ticker (10 Hz dashboard / 5 Hz
     * Strata): evaluates the policy and applies the fade / snap.
     */
    public void tick() {
        if (activity == null || !visible) {
            return;
        }
        evaluate();
    }

    // ------------------------------------------------------------ state apply

    private void evaluate() {
        if (!Prefs.kioskActive(activity)) {
            undoIfKioskOff();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long offMs = Prefs.screenOffMs(activity);
        // Hold-back inputs: the same staleness windows ScreenPolicy
        // runs on (dim threshold max(STALE_MS, pollMs), stage-2 delay).
        boolean stale = lastSuccessMs > 0
                && now - lastSuccessMs > ScreenPolicy.dimThresholdMs(
                        Prefs.pollMs(activity));
        boolean stage2 = offMs > 0 && lastSuccessMs > 0
                && now - lastSuccessMs > offMs;
        boolean held = stale || stage2;
        boolean active = engineActive(lastSnapshot);

        // Idle-streak bookkeeping: engine activity or the hold-back
        // restarts the clock; the first observed idle snapshot starts
        // it; a continued idle keeps it running.
        if (held || active) {
            idleSinceMs = now;
        } else if (idleSinceMs == 0 && lastSnapshot != null) {
            idleSinceMs = now;
        }

        int target = targetState(now, active, idleSinceMs, touchAtMs,
                stale, stage2, Prefs.idleDimEnabled(activity));
        if (target == STATE_DIMMED) {
            if (state == STATE_BRIGHT) {
                beginFade(now);
            }
            if (state == STATE_FADING) {
                stepFade(now);
            }
        } else if (state != STATE_BRIGHT) {
            // Wake: engine activity, touch, toggle off or hold-back —
            // the brightness returns to the user value instantly.
            wake(held);
        }
    }

    /** BRIGHT -> FADING (or straight to DIMMED for the no-op fade):
     *  the fade runs from the user's current brightness down to
     *  min(set, the configured dim level). */
    private void beginFade(long now) {
        float set = Prefs.brightness(activity);
        float dimTo = dimTargetFor(set, Prefs.idleDimLevel(activity));
        if (dimTo >= set) {
            // User brightness already at/below the dim level: the fade
            // is a no-op (nothing to dim); the state runs, the window
            // never changes.
            state = STATE_DIMMED;
            Log.i(TAG, "fade no-op: set=" + set
                    + " <= dim level " + dimTo + ", window untouched");
            return;
        }
        state = STATE_FADING;
        fadeFrom = set;
        fadeStartMs = now;
        Log.i(TAG, "fade down: " + set + " -> " + dimTo
                + " over " + IDLE_DIM_FADE_MS + " ms");
    }

    /** One fade frame: the level at the per-frame time delta, applied
     *  to the window; the state lands on DIMMED when the window passed. */
    private void stepFade(long now) {
        long elapsed = now - fadeStartMs;
        float set = Prefs.brightness(activity);
        float dimTo = dimTargetFor(set, Prefs.idleDimLevel(activity));
        UiCompat.applyBrightness(activity, fadeValue(fadeFrom, dimTo, elapsed));
        if (elapsed >= IDLE_DIM_FADE_MS) {
            state = STATE_DIMMED;
            Log.i(TAG, "faded down to " + dimTo);
        }
    }

    /** FADING/DIMMED -> BRIGHT: instant snap to the user value. While
     *  held back ScreenPolicy owns the window (its stale dim / stage-2
     *  off), so the reset is silent — no write, no fighting. */
    private void wake(boolean held) {
        int from = state;
        state = STATE_BRIGHT;
        if (!held) {
            UiCompat.applyBrightness(activity, Prefs.brightness(activity));
        }
        Log.i(TAG, "wake: " + from + " -> " + STATE_BRIGHT
                + (held ? " (hold-back, silent)" : ""));
    }

    /**
     * Undo a policy dim when kiosk mode was switched off externally
     * (adb) while the screen is still up — the ScreenPolicy pattern:
     * every entry point early-returns on !kioskActive, so the undo has
     * to live here or the window stays dimmed with no in-app recovery.
     */
    private void undoIfKioskOff() {
        if (state != STATE_BRIGHT) {
            state = STATE_BRIGHT;
            idleSinceMs = 0;
            touchAtMs = 0;
            UiCompat.applyBrightness(activity, Prefs.brightness(activity));
            Log.i(TAG, "undo: kiosk mode off, brightness restored");
        }
    }
}
