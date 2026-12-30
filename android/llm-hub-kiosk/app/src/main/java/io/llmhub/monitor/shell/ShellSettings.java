package io.llmhub.monitor.shell;

import android.content.Context;
import android.content.SharedPreferences;

import io.llmhub.monitor.ui.SettingsActivity;

/**
 * The shell-layer settings (plan §13.7; batch 4C): autostart on boot,
 * kiosk mode and the connectivity screen policy. The keys live in the
 * SAME preferences file as the ui settings ({@link
 * SettingsActivity.Store#PREFS_FILE}) so one file backs the whole app,
 * but the key names are namespaced {@code shell_} and owned here — the
 * Store keeps owning the ui keys (its javadoc contract stays true: no
 * component outside ui/ reads the Store's keys; the shell reads its own
 * through the Store's public {@code prefs} handle and the Store's public
 * accessors for the values it owns, e.g. brightness and poll period).
 *
 * <p>All values have conservative defaults: autostart OFF, kiosk mode
 * OFF (§13.7: off by default, clearly reversible from settings) and the
 * screen policy DIM (the screen never sleeps unexpectedly unless the
 * user opts into the sleep mode).</p>
 */
public final class ShellSettings {

    /** Autostart on boot (§13.7): true launches the monitor after BOOT_COMPLETED. */
    public static final String KEY_AUTOSTART = "shell_autostart";
    /** Kiosk mode (§13.7): the home-launcher replacement flag; the HOME
     *  alias component state follows it (see {@link KioskMode}). */
    public static final String KEY_KIOSK = "shell_kiosk";
    /** The connectivity screen policy (§13.7): one of the
     *  {@link ScreenPolicy#policyValueFor} strings; default "dim". */
    public static final String KEY_SCREEN_POLICY = "shell_screen_policy";

    /** The policy value "keep the screen on" (policy disabled). */
    public static final String POLICY_OFF = "off";
    /** The policy value "dim the window while the server is offline". */
    public static final String POLICY_DIM = "dim";
    /** The policy value "dim, then release the keep-awake lock so the
     *  system screen timeout sleeps the panel" (no-root sleep, §13.7). */
    public static final String POLICY_SLEEP = "sleep";

    private ShellSettings() {
    }

    private static SharedPreferences prefs(Context context) {
        return SettingsActivity.Store.prefs(context);
    }

    // ---- autostart ---------------------------------------------------------

    /** True when the dashboard should start on boot (§13.7; default off). */
    public static boolean autostartEnabled(Context context) {
        return prefs(context).getBoolean(KEY_AUTOSTART, false);
    }

    public static void setAutostartEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_AUTOSTART, enabled).apply();
    }

    // ---- kiosk mode ----------------------------------------------------------

    /** True when kiosk mode is on (§13.7; default off). */
    public static boolean kioskEnabled(Context context) {
        return prefs(context).getBoolean(KEY_KIOSK, false);
    }

    public static void setKioskEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_KIOSK, enabled).apply();
    }

    // ---- screen policy ---------------------------------------------------------

    /**
     * The stored screen-policy value; unknown or missing values fall
     * back to {@link #POLICY_DIM} (the conservative default).
     */
    public static String screenPolicy(Context context) {
        String stored = prefs(context).getString(KEY_SCREEN_POLICY, POLICY_DIM);
        if (POLICY_OFF.equals(stored) || POLICY_SLEEP.equals(stored)) {
            return stored;
        }
        return POLICY_DIM;
    }

    public static void setScreenPolicy(Context context, String value) {
        String safe = POLICY_OFF.equals(value) || POLICY_SLEEP.equals(value)
                ? value : POLICY_DIM;
        prefs(context).edit().putString(KEY_SCREEN_POLICY, safe).apply();
    }
}
