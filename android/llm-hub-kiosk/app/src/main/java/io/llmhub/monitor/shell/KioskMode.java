package io.llmhub.monitor.shell;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

/**
 * Kiosk mode (§13.7; plan §17.14 step 6): the app becomes the home
 * launcher — OFF by default, clearly reversible from settings, no root
 * (the standard home-app selection).
 *
 * <p>Mechanism: the manifest carries a DISABLED {@code <activity-alias>}
 * (".KioskHome") targeting the launcher activity with the HOME intent
 * filter. The alias stays disabled while kiosk mode is off; enabling
 * kiosk mode flips the component state to ENABLED, which makes the app
 * appear in the system home-app chooser (the standard selection — the
 * user picks it, the system makes it home); disabling flips it back to
 * DISABLED, and the device falls back to its previous home the same way
 * any home-app removal does. No root, no privileged API: the alias is
 * the app's own component and setComponentEnabledSetting manages the
 * app's own components.</p>
 *
 * <p>The preference ({@link ShellSettings#KEY_KIOSK}) and the component
 * state move together in {@link #setEnabled}; a process restart re-syncs
 * nothing by itself (the component state persists across restarts — it
 * is PackageManager state), and {@link #syncComponentState} exists for
 * the settings screen to re-assert the pairing after an external change
 * (e.g. an adb component toggle).</p>
 */
public final class KioskMode {

    private static final String TAG = "KioskMode";

    /** The HOME alias component name (the manifest android:name of the
     *  activity-alias, resolved against the application id). */
    public static final String HOME_ALIAS_CLASS = "io.llmhub.monitor.KioskHome";

    private KioskMode() {
    }

    /** True when kiosk mode is on (§13.7; the preference, default off). */
    public static boolean isEnabled(Context context) {
        return ShellSettings.kioskEnabled(context);
    }

    /**
     * Turn kiosk mode on or off: the preference and the HOME alias
     * component state move together. Off is always reversible from the
     * settings screen (§13.7).
     */
    public static void setEnabled(Context context, boolean enabled) {
        ShellSettings.setKioskEnabled(context, enabled);
        applyComponentState(context, enabled);
    }

    /**
     * Re-assert the component state from the preference (the settings
     * screen calls it on resume, so an external component toggle cannot
     * desync the pairing). Best effort: a failed component flip is
     * logged, the preference stays the source of truth.
     */
    public static void syncComponentState(Context context) {
        applyComponentState(context, ShellSettings.kioskEnabled(context));
    }

    /**
     * Pure mapping — the PackageManager component state for the kiosk
     * preference (the unit-test seam; plan §17.14 step 8).
     */
    static int componentStateFor(boolean kioskEnabled) {
        return kioskEnabled
                ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
    }

    private static void applyComponentState(Context context, boolean enabled) {
        ComponentName alias = new ComponentName(
                context.getPackageName(), HOME_ALIAS_CLASS);
        try {
            context.getPackageManager().setComponentEnabledSetting(
                    alias, componentStateFor(enabled),
                    PackageManager.DONT_KILL_APP);
        } catch (Exception failure) {
            // A ROM refusing the component flip must not crash the
            // settings screen; the preference stays authoritative and
            // the next sync retries.
            Log.w(TAG, "the HOME alias component state could not be set: "
                    + failure);
        }
    }
}
