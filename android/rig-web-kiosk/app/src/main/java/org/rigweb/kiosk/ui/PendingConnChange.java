package org.rigweb.kiosk.ui;

/**
 * The transient «connection changed» marker (batch K22, feature A):
 * a successful QR provisioning (ScanActivity.persistProvisioned)
 * stores the new URL + secret through the very setters the manual
 * save uses, and the settings screen — which stays behind the scan
 * screen in the back stack — must point at its Save pill afterwards.
 *
 * <p>Deliberately in-memory ONLY, never persisted to Prefs: the
 * stored connection is already updated by the time the flag is set,
 * a killed process simply loses the hint (the next visit shows the
 * current state), and no secret-adjacent data rides it. The flag is
 * marked on the success path exclusively — a failed scan leaves the
 * previous configuration untouched and the marker absent.
 *
 * <p>Read contract: {@link #isPending()} is a PEEK, not a consume —
 * a destructive read would lose the marker when the user leaves and
 * re-enters settings (the activity is destroyed on Back). Only
 * SettingsActivity.saveUrl (the first Save press) spends it.
 */
public final class PendingConnChange {

    /** Volatile like the other process-wide scalars (RigClient.
     *  ecoPollFloor): written by the scan worker callback path, read
     *  by the settings main thread. */
    private static volatile boolean pending;

    private PendingConnChange() {
    }

    /** ScanActivity: the provisioned connection was stored fully
     *  (URL + secret persisted, reconnect triggered). */
    public static void mark() {
        pending = true;
    }

    /** Settings onResume: whether the hint owes the user anything.
     *  Read-only — repeated resumes keep showing the marker until
     *  Save clears it. */
    public static boolean isPending() {
        return pending;
    }

    /** SettingsActivity.saveUrl: the user pressed Save — the marker
     *  is spent, the screen matches the stored connection. */
    public static void clear() {
        pending = false;
    }
}
