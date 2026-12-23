package org.rigweb.kiosk;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Single storage point for every kiosk setting (SharedPreferences).
 *
 * Personal values (rig URL, tablet-specific state) live here only — never in
 * tracked files (repository rule). All keys and defaults are defined here so
 * UI, core and sys layers share one vocabulary.
 */
public final class Prefs {

    public static final String FILE = "kiosk";

    public static final String KEY_BASE_URL = "base_url";
    public static final String KEY_POLL_MS = "poll_ms";
    public static final String KEY_BRIGHTNESS = "brightness";
    public static final String KEY_THEME = "theme";
    public static final String KEY_LANGUAGE = "language";
    public static final String KEY_KIOSK_ACTIVE = "kiosk_active";
    public static final String KEY_CHART_WINDOW = "chart_window";
    public static final String KEY_SCREEN_OFF_MS = "screen_off_ms";
    public static final String KEY_IDLE_DIM_ENABLED = "idle_dim_enabled";
    public static final String KEY_IDLE_DIM_LEVEL = "idle_dim_level";

    /** Full-mode poll default (user A4 lag fix: 2 s made the chart edge
     *  freeze for a whole poll interval between snapshots). Existing
     *  installs keep their saved poll_ms; this drives fresh installs and
     *  the settings row default. */
    public static final long DEFAULT_POLL_MS = 1000L;
    public static final float DEFAULT_BRIGHTNESS = 0.8f;
    public static final String THEME_DARK = "dark";
    public static final String THEME_LIGHT = "light";

    /** UI language codes (E-2, user decision 2026-12-21): "en" selects the
     *  values/ dictionary, "ru" the values-ru/ one; see ui.Lang. */
    public static final String LANG_EN = "en";
    public static final String LANG_RU = "ru";
    /** English is the default: a fresh install never follows the system
     *  locale (the kiosk carries its own language choice). */
    public static final String DEFAULT_LANGUAGE = LANG_EN;

    /** How long the rig may stay silent before the screen is truly turned
     *  off (backlight 0 via the root boot daemon, REQUIREMENTS 3.2 stage 2).
     *  0 disables stage 2 entirely (window dim only, the pre-stage-2
     *  behaviour). The stage-1 dim stays governed by ScreenPolicy.STALE_MS
     *  and always fires first (it is never longer than this value). */
    public static final long DEFAULT_SCREEN_OFF_MS = 60_000L;

    /** The settings row offers exactly these delays, in order; index 0 is
     *  «Выкл» (stage 2 disabled). Kept here so the settings view, the
     *  policy and the tests share one vocabulary. */
    public static final long[] SCREEN_OFF_CHOICES_MS = {
            0L, 30_000L, 60_000L, 120_000L, 300_000L,
    };

    /** Engine-idle dim default: ON (user feature 2026-12-21 — the
     *  behaviour ships enabled; the settings row switches it off). */
    public static final boolean DEFAULT_IDLE_DIM_ENABLED = true;

    /** Engine-idle dim level default: 20 % — the value the policy used as
     *  its fixed fade target before the level became configurable (user
     *  request 2026-12-23), so existing installs keep the old behaviour
     *  and fresh installs start there too. */
    public static final float DEFAULT_IDLE_DIM_LEVEL = 0.20f;

    /** The settings row offers exactly these dim levels, in order; kept
     *  here so the settings view, the policy and the tests share one
     *  vocabulary (the SCREEN_OFF_CHOICES_MS pattern). The policy always
     *  applies min(level, user brightness) — a level above the brightness
     *  never raises the screen (user request 2026-12-23 point 1). */
    public static final float[] IDLE_DIM_CHOICES = {
            0.05f, 0.10f, 0.15f, 0.20f, 0.30f,
    };

    private Prefs() {
    }

    public static SharedPreferences get(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------- base url

    /**
     * Trimmed, trailing-slash-free base URL ("" when not configured).
     * Normalized on BOTH read and write: a trailing slash made
     * UpdateClient's base + "/api/kiosk/version" a double-slash 404 that
     * silently disabled self-update while state polling kept working.
     */
    public static String baseUrl(Context ctx) {
        String u = get(ctx).getString(KEY_BASE_URL, "");
        return normalizeBaseUrl(u);
    }

    public static void setBaseUrl(Context ctx, String url) {
        get(ctx).edit().putString(KEY_BASE_URL, normalizeBaseUrl(url)).apply();
    }

    private static String normalizeBaseUrl(String u) {
        if (u == null) {
            return "";
        }
        String s = u.trim();
        while (s.length() > 0 && s.charAt(s.length() - 1) == '/') {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    // ---------------------------------------------------------- poll period

    /**
     * Poll period in ms. Tolerant of a foreign stored type: an older build
     * wrote poll_ms as an Integer (and a hand-edited XML can carry a
     * string), which makes getLong throw ClassCastException straight into
     * the poll loop. The value is coerced instead, and the storage
     * self-heals to a long on the spot.
     */
    public static long pollMs(Context ctx) {
        SharedPreferences sp = get(ctx);
        try {
            return sp.getLong(KEY_POLL_MS, DEFAULT_POLL_MS);
        } catch (ClassCastException e) {
            Object raw = sp.getAll().get(KEY_POLL_MS);
            long v = coercePollMs(raw);
            sp.edit().putLong(KEY_POLL_MS, v).apply();
            return v;
        }
    }

    /**
     * Pure coercion for a stored poll_ms value (Number/String to long),
     * kept static and android-free so the JVM tests can exercise it. The
     * default answers null, garbage and non-positive values (a zero or
     * negative period would spin the poll loop).
     */
    static long coercePollMs(Object raw) {
        if (raw instanceof Number) {
            long v = ((Number) raw).longValue();
            return v > 0 ? v : DEFAULT_POLL_MS;
        }
        if (raw instanceof String) {
            try {
                long v = Long.parseLong(((String) raw).trim());
                return v > 0 ? v : DEFAULT_POLL_MS;
            } catch (NumberFormatException e) {
                return DEFAULT_POLL_MS;
            }
        }
        return DEFAULT_POLL_MS;
    }

    public static void setPollMs(Context ctx, long ms) {
        get(ctx).edit().putLong(KEY_POLL_MS, ms).apply();
    }

    // ----------------------------------------------------------- brightness

    public static float brightness(Context ctx) {
        return get(ctx).getFloat(KEY_BRIGHTNESS, DEFAULT_BRIGHTNESS);
    }

    public static void setBrightness(Context ctx, float value) {
        get(ctx).edit().putFloat(KEY_BRIGHTNESS, value).apply();
    }

    // ---------------------------------------------------------------- theme

    /** "dark" or "light"; see THEME_DARK / THEME_LIGHT. */
    public static String theme(Context ctx) {
        return get(ctx).getString(KEY_THEME, THEME_DARK);
    }

    public static void setTheme(Context ctx, String mode) {
        get(ctx).edit().putString(KEY_THEME, mode).apply();
    }

    // ------------------------------------------------------------- language

    /** "en" or "ru"; see LANG_EN / LANG_RU and ui.Lang. */
    public static String language(Context ctx) {
        return get(ctx).getString(KEY_LANGUAGE, DEFAULT_LANGUAGE);
    }

    public static void setLanguage(Context ctx, String lang) {
        get(ctx).edit().putString(KEY_LANGUAGE, lang).apply();
    }

    // -------------------------------------------------------- chart window

    /** Index into the chart-window table (0=1 min, 1=5 min, 2=15 min). */
    public static int chartWindow(Context ctx) {
        return get(ctx).getInt(KEY_CHART_WINDOW, 0);
    }

    public static void setChartWindow(Context ctx, int idx) {
        get(ctx).edit().putInt(KEY_CHART_WINDOW, idx).apply();
    }

    // ------------------------------------------------------ screen without rig

    /**
     * Screen-off delay in ms (REQUIREMENTS 3.2 stage 2): while the rig
     * stays unreachable this long, the root boot daemon turns the
     * backlight off. 0 = stage 2 disabled (window dim only). The value
     * is read by ScreenPolicy on every poll tick, so a settings change
     * applies live.
     */
    public static long screenOffMs(Context ctx) {
        return get(ctx).getLong(KEY_SCREEN_OFF_MS, DEFAULT_SCREEN_OFF_MS);
    }

    public static void setScreenOffMs(Context ctx, long ms) {
        get(ctx).edit().putLong(KEY_SCREEN_OFF_MS, ms).apply();
    }

    /** Index of a stored delay inside {@link #SCREEN_OFF_CHOICES_MS};
     *  unknown or foreign values fall back to the default choice
     *  (1 minute) instead of selecting nothing in the settings row. */
    public static int screenOffIndex(long ms) {
        for (int i = 0; i < SCREEN_OFF_CHOICES_MS.length; i++) {
            if (SCREEN_OFF_CHOICES_MS[i] == ms) {
                return i;
            }
        }
        for (int i = 0; i < SCREEN_OFF_CHOICES_MS.length; i++) {
            if (SCREEN_OFF_CHOICES_MS[i] == DEFAULT_SCREEN_OFF_MS) {
                return i;
            }
        }
        return 0;
    }

    // ------------------------------------------------------ engine-idle dim

    /**
     * True while the engine-idle screen dim is enabled (user feature
     * 2026-12-21): the dashboard/Strata windows fade from the user's
     * brightness down to 20 % after a minute without engine activity,
     * and any engine activity or touch restores them instantly. Read by
     * IdleDimPolicy on every ticker tick, so a settings change applies
     * live (no restart).
     */
    public static boolean idleDimEnabled(Context ctx) {
        return get(ctx).getBoolean(KEY_IDLE_DIM_ENABLED,
                DEFAULT_IDLE_DIM_ENABLED);
    }

    public static void setIdleDimEnabled(Context ctx, boolean enabled) {
        get(ctx).edit().putBoolean(KEY_IDLE_DIM_ENABLED, enabled).apply();
    }

    /**
     * The engine-idle dim level (fraction of the window maximum; the
     * settings row writes one of {@link #IDLE_DIM_CHOICES}, user request
     * 2026-12-23). Read by IdleDimPolicy on every ticker tick, so a
     * settings change applies live; the policy still applies
     * min(level, user brightness), so a level above the brightness never
     * raises the screen.
     */
    public static float idleDimLevel(Context ctx) {
        return get(ctx).getFloat(KEY_IDLE_DIM_LEVEL, DEFAULT_IDLE_DIM_LEVEL);
    }

    public static void setIdleDimLevel(Context ctx, float level) {
        get(ctx).edit().putFloat(KEY_IDLE_DIM_LEVEL, level).apply();
    }

    /** Index of a stored level inside {@link #IDLE_DIM_CHOICES}; unknown
     *  or foreign values fall back to the default choice (20 %) instead
     *  of selecting nothing in the settings row (the screenOffIndex
     *  pattern). */
    public static int idleDimIndex(float level) {
        for (int i = 0; i < IDLE_DIM_CHOICES.length; i++) {
            if (IDLE_DIM_CHOICES[i] == level) {
                return i;
            }
        }
        for (int i = 0; i < IDLE_DIM_CHOICES.length; i++) {
            if (IDLE_DIM_CHOICES[i] == DEFAULT_IDLE_DIM_LEVEL) {
                return i;
            }
        }
        return 0;
    }

    // ---------------------------------------------------------- kiosk state

    /**
     * True while the tablet is configured as a kiosk. The settings screen
     * toggle writes this flag; it drives the app-level kiosk behaviour
     * (screen dimming, self-update). The system-level changes (stock
     * launcher, autostart) belong to the root boot-script daemon; the app
     * runs "su" only to deploy the bundled scripts on kiosk-mode entry
     * (sys/ScriptDeployer).
     */
    public static boolean kioskActive(Context ctx) {
        return get(ctx).getBoolean(KEY_KIOSK_ACTIVE, false);
    }

    public static void setKioskActive(Context ctx, boolean active) {
        get(ctx).edit().putBoolean(KEY_KIOSK_ACTIVE, active).apply();
    }
}