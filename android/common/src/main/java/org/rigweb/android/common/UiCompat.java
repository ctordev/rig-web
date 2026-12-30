package org.rigweb.android.common;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.DisplayCutout;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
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

    /**
     * The orientation mode vocabulary and the safe-edge side bitmask.
     * They live here (owner decision Q35) so the shared helpers and
     * every app that feeds them agree on one set of values; the
     * rig-web kiosk re-exports them from its settings store (Prefs)
     * for the settings UI. The stored string values are the contract
     * with the settings dictionaries.
     */
    public static final String ORIENT_LANDSCAPE = "landscape";
    /** The other landscape direction (180° away from ORIENT_LANDSCAPE,
     *  so a mounted phone can choose the cable side). */
    public static final String ORIENT_LANDSCAPE_REV = "landscape_rev";
    public static final String ORIENT_PORTRAIT = "portrait";
    /** The other portrait direction (180° away from ORIENT_PORTRAIT). */
    public static final String ORIENT_PORTRAIT_REV = "portrait_rev";

    /** Safe-edge side bitmask values (applySafeEdges). */
    public static final int SIDE_TOP = 1;
    public static final int SIDE_BOTTOM = 2;
    public static final int SIDE_LEFT = 4;
    public static final int SIDE_RIGHT = 8;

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
     * Screen orientation from the settings row (user request 2026-12-23,
     * POCO C51): "auto" lets the device sensor decide (the pre-setting
     * behaviour), the other values force one orientation so a phone held
     * sideways never renders the dashboard in portrait. Applied by every
     * activity on create and resume.
     */
    public static void applyOrientation(Activity activity, String mode) {
        activity.setRequestedOrientation(orientationValue(mode));
    }

    /** Pure mapping: an orientation mode value (the ORIENT_* constants
     *  of this class) -> ActivityInfo constant. The two landscape
     *  values are the two rotation directions (180° apart) so a
     *  mounted phone can choose the cable side. */
    public static int orientationValue(String mode) {
        if (ORIENT_LANDSCAPE.equals(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        }
        if (ORIENT_LANDSCAPE_REV.equals(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE;
        }
        if (ORIENT_PORTRAIT.equals(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        }
        if (ORIENT_PORTRAIT_REV.equals(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT;
        }
        return ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    }

    /**
     * The official battery gauge handle for platforms where the sysfs
     * nodes are sealed away from untrusted apps (the POCO C51 SELinux
     * policy denies /sys/class/power_supply; user report 2026-12-23).
     * BATTERY_SERVICE / getIntProperty are API 21+, so the branch lives
     * here — the single API-branching point — and returns null below it
     * (the API 19 tablet reads sysfs instead).
     */
    public static BatteryManager batteryManager(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return null;
        }
        return (BatteryManager) context.getSystemService(
                Context.BATTERY_SERVICE);
    }

    /**
     * Pack current in milliamps from the official gauge
     * (BATTERY_PROPERTY_CURRENT_NOW, nanoamperes, gauge sign as-is).
     * 0 means "unavailable" (platform without the property, or a true
     * zero reading) so the caller falls through to the next source.
     */
    public static int batteryCurrentMa(BatteryManager manager) {
        if (manager == null
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return 0;
        }
        int nanoA = manager.getIntProperty(
                BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        return nanoA == 0 ? 0 : nanoA / 1000000;
    }

    /**
     * True when this app may start package installations. API 26+ gates
     * installs behind the per-app "install unknown apps" grant (the
     * user-mode self-update installer checks this before opening the
     * system installer); below 26 the grant does not exist, so the
     * answer is always yes.
     */
    public static boolean canRequestPackageInstalls(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return true;
        }
        return context.getPackageManager().canRequestPackageInstalls();
    }

    /**
     * Opens this app's "install unknown apps" settings screen so the
     * user can grant the one-time installation permission (API 26+;
     * a no-op below, where the grant does not exist). Started with
     * NEW_TASK because the caller holds the application context.
     */
    public static void openUnknownSourcesSettings(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        try {
            Intent i = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + context.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
        } catch (Exception failure) {
            Log.w("UiCompat", "unknown-sources settings unavailable: "
                    + failure);
        }
    }

    /**
     * Whether the screen is currently interactive (K34, user decision
     * 2026-12-28): the OFF edge on a no-daemon phone lets the system
     * timeout power the panel down (K33 released the keep-awake lock),
     * so the OFF -> LIT wake path must know whether the user already
     * woke it. API 23+ reads PowerManager.isInteractive; below it the
     * deprecated isScreenOn is the only gauge (minSdk 19).
     */
    public static boolean isScreenInteractive(Activity activity) {
        PowerManager pm = (PowerManager) activity.getSystemService(
                Context.POWER_SERVICE);
        if (Build.VERSION.SDK_INT >= 23) {
            return pm.isInteractive();
        }
        return pm.isScreenOn();
    }

    /**
     * Whether this app holds the «Display over other apps» exemption
     * (SYSTEM_ALERT_WINDOW; K34, user decision 2026-12-28). On Android
     * 10+ (API 29) a background activity start — the screen-wake
     * relaunch of the dashboard — is blocked without this grant, the
     * one exemption a non-root app can get. Below API 23 the setting
     * does not exist; the callers gate on the SDK level anyway
     * (below API 29 the background start is unrestricted).
     */
    public static boolean canDrawOverlays(Context ctx) {
        if (Build.VERSION.SDK_INT >= 23) {
            return Settings.canDrawOverlays(ctx);
        }
        return false;
    }

    /**
     * The K34 wake attempt (user decision 2026-12-28): relaunch the
     * given launcher activity (the app's dashboard screen) so its
     * onCreate re-adds FLAG_TURN_SCREEN_ON and the
     * fresh window lights the panel back up. CLEAR_TOP WITHOUT
     * SINGLE_TOP is deliberate — it destroys and recreates the
     * instance, so the wake flag reliably lands in a fresh window
     * (SINGLE_TOP would reuse the existing one); NO_ANIMATION keeps
     * the relaunch invisible. Never throws: a failed start is logged
     * and the screen stays as it is (the power button remains the
     * user's way). The target class is a parameter so the shared
     * library stays app-agnostic (Q35).
     */
    public static void tryWakeScreen(Activity activity,
                                     Class<?> wakeActivity) {
        try {
            Intent i = new Intent(activity, wakeActivity);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            activity.startActivity(i);
        } catch (Exception failure) {
            Log.w("UiCompat", "screen wake relaunch failed: "
                    + failure);
        }
    }

    /**
     * Opens this app's «Display over other apps» settings page (K34):
     * the one-time grant a no-root phone needs before the wake
     * relaunch can start an activity in the background on Android 10+.
     * A no-op below API 23, where the setting does not exist. Best
     * effort: a missing system page is logged, never thrown (the
     * openUnknownSourcesSettings pattern).
     */
    public static void openOverlaySettings(Activity activity) {
        if (Build.VERSION.SDK_INT < 23) {
            return;
        }
        try {
            Intent i = new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + activity.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
        } catch (Exception failure) {
            Log.w("UiCompat", "overlay-permission settings unavailable: "
                    + failure);
        }
    }

    /**
     * Safe edges (user request 2026-12-23, POCO C51): pad the root view
     * by the window insets — system bars while they show plus the display
     * cutout bounding rects — and by a margin in dp, but the dp margin
     * only on the sides enabled in {@code sidesMask} (the SIDE_* constants of this class; the
     * user rejected the uniform four-side version). Since K8 the mask is
     * the LOGICAL frame for the current display rotation — the app settings store
     * converts the physical storage on every read — so a screen must
     * re-apply after a rotation change to follow it (the settings screen
     * does; the monitor screens re-apply on resume). The insets stay on
     * every side regardless of the mask — the cutout and the bars are
     * physical chrome. The trimmed band is painted fully black, not the
     * theme background (user request 2026-12-23). {@code marginDp} 0
     * removes the listener and restores the old edge-to-edge look.
     * API 20+ gets the insets listener; the minSdk 19 tablet falls back
     * to a static margin-only padding (those screens predate cutouts
     * entirely). The cutout rects arrive in the window's coordinate
     * space (already rotated), so the edge test below reads them as they
     * are.
     *
     * <p>Contract (K5 fix 3): {@code root} receives BOTH the band paint
     * and the padding — its background is overwritten with black (margin
     * on) or transparent (margin off), and the listener re-pads it
     * whenever the insets change. A screen whose surface must keep a
     * themed background under the band therefore passes a plain wrapper
     * here and carries the palette on a child inside it (ModelsActivity
     * and StrataActivity wrap their scroll/canvas surface in a band
     * wrapper); passing the themed surface itself loses it whenever a
     * margin is enabled, and a padded ScrollView additionally mis-
     * renders its scroll range on the API 19 tablet.
     */
    public static void applySafeEdges(Activity activity, View root,
                                      int marginDp, int sidesMask) {
        // the trimmed band reads as a black frame (user request
        // 2026-12-23); off restores the window background through the
        // transparent root
        root.setBackgroundColor(marginDp > 0 ? Color.BLACK
                : Color.TRANSPARENT);
        final int marginPx = (int) (marginDp * activity.getResources()
                .getDisplayMetrics().density + 0.5f);
        final int padLeft = (sidesMask & SIDE_LEFT) != 0 ? marginPx : 0;
        final int padTop = (sidesMask & SIDE_TOP) != 0 ? marginPx : 0;
        final int padRight = (sidesMask & SIDE_RIGHT) != 0
                ? marginPx : 0;
        final int padBottom = (sidesMask & SIDE_BOTTOM) != 0
                ? marginPx : 0;
        if (Build.VERSION.SDK_INT >= 21) {
            if (marginDp <= 0) {
                root.setOnApplyWindowInsetsListener(null);
                root.setPadding(0, 0, 0, 0);
                return;
            }
            root.setOnApplyWindowInsetsListener(
                    new View.OnApplyWindowInsetsListener() {
                        @Override
                        public WindowInsets onApplyWindowInsets(View v,
                                                                WindowInsets insets) {
                            int left;
                            int top;
                            int right;
                            int bottom;
                            if (Build.VERSION.SDK_INT
                                    >= Build.VERSION_CODES.R) {
                                Insets bars = insets.getInsets(
                                        WindowInsets.Type.systemBars());
                                left = bars.left;
                                top = bars.top;
                                right = bars.right;
                                bottom = bars.bottom;
                            } else {
                                left = insets.getSystemWindowInsetLeft();
                                top = insets.getSystemWindowInsetTop();
                                right = insets.getSystemWindowInsetRight();
                                bottom = insets.getSystemWindowInsetBottom();
                            }
                            if (Build.VERSION.SDK_INT
                                    >= Build.VERSION_CODES.P) {
                                DisplayCutout cutout = insets.getDisplayCutout();
                                if (cutout != null) {
                                    int w = v.getWidth();
                                    int h = v.getHeight();
                                    if (w > 0 && h > 0) {
                                        for (Rect rect : cutout
                                                .getBoundingRects()) {
                                            // a rect touching one window
                                            // edge pushes that side out
                                            if (rect.left <= 0) {
                                                left = Math.max(left,
                                                        rect.right);
                                            }
                                            if (rect.top <= 0) {
                                                top = Math.max(top,
                                                        rect.bottom);
                                            }
                                            if (rect.right >= w) {
                                                right = Math.max(right,
                                                        w - rect.left);
                                            }
                                            if (rect.bottom >= h) {
                                                bottom = Math.max(bottom,
                                                        h - rect.top);
                                            }
                                        }
                                    }
                                }
                            }
                            v.setPadding(left + padLeft, top + padTop,
                                    right + padRight, bottom + padBottom);
                            return insets;
                        }
                    });
            root.requestApplyInsets();
        } else {
            // static fallback: only the enabled sides carry the margin
            root.setPadding(padLeft, padTop, padRight, padBottom);
        }
    }

    /**
     * Per-window brightness override in 0.0..1.0 (REQUIREMENTS 3.3). Used by
     * the settings slider and by ScreenPolicy's no-root fallback (0 to dim,
     * the stored value to restore). Values outside the range are clamped.
     */
    public static void applyBrightness(Activity activity, float value) {
        float clamped = value < 0f ? 0f : (value > 1f ? 1f : value);
        WindowManager.LayoutParams attributes = activity.getWindow().getAttributes();
        attributes.screenBrightness = clamped;
        activity.getWindow().setAttributes(attributes);
    }

    /**
     * Hands the window back to the SYSTEM auto-brightness (K18, user
     * report 2026-12-26, POCO: «автояркости нет» on the scan screen).
     * Any fixed screenBrightness override — including the clamped stored
     * value applyBrightness pins — disables the ambient-light sensor
     * for that window; BRIGHTNESS_OVERRIDE_NONE (-1, API 5+) restores
     * the system policy. The scan screen uses this instead of the
     * pinned value; every other screen keeps applyBrightness untouched.
     */
    public static void applyBrightnessAuto(Activity activity) {
        WindowManager.LayoutParams attributes = activity.getWindow().getAttributes();
        attributes.screenBrightness =
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        activity.getWindow().setAttributes(attributes);
    }
}
