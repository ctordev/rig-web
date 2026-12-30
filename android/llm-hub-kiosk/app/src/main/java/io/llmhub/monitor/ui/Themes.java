package io.llmhub.monitor.ui;

import io.llmhub.monitor.R;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.TypedArray;
import android.os.Build;
import android.util.TypedValue;

/**
 * The two themes of the monitor (plan §13.2: dark default, light;
 * switching happens in settings) and the forced orientation (§13.2).
 *
 * <p>Platform themes only — no external dependencies (§13.2): the styles
 * live in {@code values/themes.xml} with a Holo parent for API 19–20 and
 * in {@code values-v21/themes.xml} with the Material parent for API 21+
 * (resource qualifiers pick the right one; interpretation in the batch
 * report). The theme is applied programmatically from the stored
 * preference before {@code setContentView}, so both themes are available
 * on every API level the app supports.</p>
 *
 * <p>{@link #apply(Activity)} is the single shell-configuration hook:
 * theme + bundled typefaces + forced orientation + status bar color
 * (API 21+). Safe insets come from {@code fitsSystemWindows} on the
 * root layouts.</p>
 */
public final class Themes {

    /** The dark theme (the default). */
    public static final int DARK = 0;
    /** The light theme. */
    public static final int LIGHT = 1;

    public static final String THEME_DARK = "dark";
    public static final String THEME_LIGHT = "light";

    public static final String ORIENT_SYSTEM = "system";
    public static final String ORIENT_LANDSCAPE = "landscape";
    public static final String ORIENT_PORTRAIT = "portrait";

    private Themes() {
    }

    /** The stored theme preference index (dark unless "light" is stored). */
    public static int themeIndex(Context context) {
        return THEME_LIGHT.equals(SettingsActivity.Store.prefs(context)
                .getString(SettingsActivity.Store.KEY_THEME, THEME_DARK))
                ? LIGHT : DARK;
    }

    public static void setThemeIndex(Context context, int index) {
        SettingsActivity.Store.prefs(context).edit()
                .putString(SettingsActivity.Store.KEY_THEME,
                        index == LIGHT ? THEME_LIGHT : THEME_DARK)
                .apply();
    }

    /** The style resource for the stored theme preference. */
    public static int styleRes(Context context) {
        return themeIndex(context) == LIGHT
                ? R.style.Theme_LlmHub_Light
                : R.style.Theme_LlmHub;
    }

    /** Apply the stored theme + orientation; call before setContentView. */
    public static void apply(Activity activity) {
        activity.setTheme(styleRes(activity));
        // The bundled faces must be ready before setContentView: the
        // ChartView paints bind them at inflation time.
        Fonts.ensure(activity);
        applyOrientation(activity);
        if (Build.VERSION.SDK_INT >= 21) {
            int bar = themeIndex(activity) == LIGHT
                    ? color(activity, R.color.llmhub_status_bar_light)
                    : color(activity, R.color.llmhub_status_bar_dark);
            activity.getWindow().setStatusBarColor(bar);
        }
    }

    /** True when the light theme is the active one. */
    public static boolean isLight(Context context) {
        return themeIndex(context) == LIGHT;
    }

    /**
     * The card background drawable for the active theme: the panel
     * surface + the themed 1px border (the kiosk card language — no
     * shadow; the two drawables differ only in their color tokens).
     */
    public static int cardBg(Context context) {
        return isLight(context)
                ? R.drawable.card_bg_light : R.drawable.card_bg_dark;
    }

    /**
     * The eight chart series colors of the active theme (the standard
     * series set; the light theme uses the deeper variants of the same
     * hues). Allocated once per screen configuration — never per frame.
     */
    public static int[] seriesPalette(Context context) {
        boolean light = isLight(context);
        return new int[]{
                color(context, light ? R.color.llmhub_chart_1_light : R.color.llmhub_chart_1),
                color(context, light ? R.color.llmhub_chart_2_light : R.color.llmhub_chart_2),
                color(context, light ? R.color.llmhub_chart_3_light : R.color.llmhub_chart_3),
                color(context, light ? R.color.llmhub_chart_4_light : R.color.llmhub_chart_4),
                color(context, light ? R.color.llmhub_chart_5_light : R.color.llmhub_chart_5),
                color(context, light ? R.color.llmhub_chart_6_light : R.color.llmhub_chart_6),
                color(context, light ? R.color.llmhub_chart_7_light : R.color.llmhub_chart_7),
                color(context, light ? R.color.llmhub_chart_8_light : R.color.llmhub_chart_8),
        };
    }

    /**
     * The color resource of a gateway badge's text ink for the active
     * theme: the badge hue on its tint chip (paid = amber, external =
     * violet; the light theme deepens both for contrast on white).
     */
    public static int badgeInk(Context context, boolean paid) {
        if (isLight(context)) {
            return paid ? R.color.llmhub_badge_paid_light : R.color.llmhub_badge_external_light;
        }
        return paid ? R.color.llmhub_badge_paid : R.color.llmhub_badge_external;
    }

    /** The forced orientation from the settings preference (§13.2). */
    public static void applyOrientation(Activity activity) {
        activity.setRequestedOrientation(orientationFlag(activity));
    }

    public static int orientationFlag(Context context) {
        String stored = SettingsActivity.Store.prefs(context)
                .getString(SettingsActivity.Store.KEY_ORIENTATION, ORIENT_LANDSCAPE);
        if (ORIENT_SYSTEM.equals(stored)) {
            return ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        }
        if (ORIENT_PORTRAIT.equals(stored)) {
            return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        }
        return ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
    }

    /** A color resource value (no deprecated Resources.getColor path). */
    public static int color(Context context, int colorRes) {
        TypedValue value = new TypedValue();
        context.getResources().getValue(colorRes, value, true);
        return value.data;
    }

    /** A theme attribute color (?android:attr/...) resolved for the theme. */
    public static int themeAttr(Context context, int attrRes) {
        TypedArray typed = context.getTheme().obtainStyledAttributes(
                new int[]{attrRes});
        try {
            return typed.getColor(0, 0);
        } finally {
            typed.recycle();
        }
    }

    /**
     * The status color of a health status string (§8.3 vocabulary used by
     * the monitor contract: up, degraded, down, misconfigured).
     */
    public static int statusColor(Context context, String status) {
        if ("up".equals(status)) {
            return color(context, R.color.llmhub_status_up);
        }
        if ("degraded".equals(status)) {
            return color(context, R.color.llmhub_status_degraded);
        }
        if ("down".equals(status)) {
            return color(context, R.color.llmhub_status_down);
        }
        return color(context, R.color.llmhub_status_misconfigured);
    }

    /** The color with the given alpha byte applied. */
    public static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }
}
