package io.llmhub.monitor.shell;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import io.llmhub.monitor.ui.DashboardActivity;
import io.llmhub.monitor.ui.MainActivity;
import io.llmhub.monitor.ui.SettingsActivity;

/**
 * Autostart after reboot (§13.7; plan §17.14 step 2): on
 * BOOT_COMPLETED the monitor starts itself when autostart is enabled in
 * settings — the provisioned device lands on the dashboard, an
 * unprovisioned one on the provisioning entry (MainActivity routes).
 *
 * <p>Modern-Android degradation (the rig-web BootReceiver pattern):
 * Android 10+ blocks background activity starts, so on those releases
 * the launch is frequently refused — that is accepted degradation,
 * logged and silent from the user's point of view; the user opens the
 * app manually. The API-19 kiosk target is unaffected.</p>
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null
                || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        if (!ShellSettings.autostartEnabled(context)) {
            // Autostart off in settings (§13.7): the receiver stays
            // registered, the decision lives here.
            return;
        }
        try {
            Class<?> target = SettingsActivity.Store.isProvisioned(context)
                    ? (Class<?>) DashboardActivity.class
                    : (Class<?>) MainActivity.class;
            Intent launch = new Intent(context, target);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(launch);
        } catch (Exception blocked) {
            // Background activity start blocked on modern Android; the
            // degradation is silent from the user's point of view.
            Log.d(TAG, "background activity start blocked: " + blocked);
        }
    }
}
