package org.rigweb.kiosk;

import android.app.Activity;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/**
 * The single place where API-level differences live (ARCHITECTURE.md):
 * API 19 SystemUiVisibility flags, API 27+ setShowWhenLocked, API 30+
 * WindowInsetsController. Everything above minSdk 19 is guarded here, so the
 * rest of the app never branches on Build.VERSION and the NewApi lint gate
 * only has to watch this file.
 */
public final class UiCompat {

    private UiCompat() {
    }

    /**
     * Immersive sticky mode: status and navigation bars hidden, content drawn
     * edge-to-edge. API < 30 uses the SystemUiVisibility flags (all of them
     * available since API 19); API 30+ uses WindowInsetsController, where the
     * flag API is deprecated.
     */
    public static void enterImmersive(Activity activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Window window = activity.getWindow();
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(android.view.WindowInsets.Type.systemBars());
                // Sticky behaviour: a swipe shows the bars transiently and
                // they hide again on their own.
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            activity.getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    /**
     * Show the activity over the keyguard. API 27+ has first-class Activity
     * methods; older releases use the window flags (both predate minSdk 19,
     * so the legacy path is safe on the 4.4 tablet).
     */
    public static void setShowWhenLocked(Activity activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(true);
            activity.setTurnScreenOn(true);
        } else {
            activity.getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        }
    }

    /**
     * Per-window brightness override in 0.0..1.0 (REQUIREMENTS 3.3). Used by
     * the settings slider and by ScreenPolicy's no-root fallback (0 to dim,
     * the Prefs value to restore). Values outside the range are clamped.
     */
    public static void applyBrightness(Activity activity, float value) {
        float clamped = value < 0f ? 0f : (value > 1f ? 1f : value);
        WindowManager.LayoutParams attributes = activity.getWindow().getAttributes();
        attributes.screenBrightness = clamped;
        activity.getWindow().setAttributes(attributes);
    }
}
