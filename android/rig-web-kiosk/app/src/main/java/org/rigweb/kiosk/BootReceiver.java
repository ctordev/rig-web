package org.rigweb.kiosk;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Auto-start after reboot (REQUIREMENTS 6.3, PLAN phase 5). On the API 19
 * kiosk tablet this launches the dashboard directly; modern Android (10+)
 * blocks background activity starts, which is accepted degradation -- there
 * the user opens the app manually.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        try {
            Intent launch = new Intent(context, KioskActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(launch);
        } catch (Exception blocked) {
            // Background activity start blocked on modern Android; the kiosk
            // path (API 19) is unaffected. Silent from the user's point of view.
            Log.d(TAG, "background activity start blocked: " + blocked);
        }
    }
}
