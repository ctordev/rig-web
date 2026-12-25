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
    public static final String KEY_ORIENTATION = "orientation";
    public static final String KEY_DRAW_RATE = "draw_rate";
    public static final String KEY_SERIES_MODE = "series_mode";
    public static final String KEY_SAFE_MARGIN_DP = "safe_margin_dp";
    public static final String KEY_SAFE_SIDES = "safe_sides";

    /** Full-mode poll default (user A4 lag fix: 2 s made the chart edge
     *  freeze for a whole poll interval between snapshots). Existing
     *  installs keep their saved poll_ms; this drives fresh installs and
     *  the settings row default. kiosk-perf 2026-12-24 (user decision):
     *  default 500 ms — after the ClockSkew fix the dominant residual
     *  chart-latency term is the poll phase (0..poll); measured cost is
     *  low on both test devices (bake ~4-12 ms per poll, frames avg
     *  13-19 ms). Per-device overrides stay possible in the settings UI. */
    public static final long DEFAULT_POLL_MS = 500L;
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

    /** Screen orientation setting (user request 2026-12-23, POCO C51):
     *  without it the device sensor decides, which left the dashboard in
     *  portrait or auto-rotate on a phone; the setting forces one. */
    public static final String ORIENT_AUTO = "auto";
    public static final String ORIENT_LANDSCAPE = "landscape";
    /** The other landscape direction (180° away from ORIENT_LANDSCAPE,
     *  user request 2026-12-23): which way the dashboard is turned
     *  decides which side the charging cable comes out on a mounted
     *  phone, so both directions are offered. */
    public static final String ORIENT_LANDSCAPE_REV = "landscape_rev";
    public static final String ORIENT_PORTRAIT = "portrait";
    /** The other portrait direction (180° away from ORIENT_PORTRAIT,
     *  user request 2026-12-23): together with the two landscape
     *  directions this completes the four forced rotations — the cable
     *  side on a mounted phone is a choice in both axes. */
    public static final String ORIENT_PORTRAIT_REV = "portrait_rev";
    /** "auto" keeps the pre-setting behaviour (sensor decides). */
    public static final String DEFAULT_ORIENTATION = ORIENT_AUTO;

    /** Safe-edge margin choices in dp (user request 2026-12-23): 0 = off
     *  (edge-to-edge as before), otherwise the root view is inset by the
     *  window insets (system bars while shown + display cutout) plus this
     *  margin — but only on the sides enabled in the sides bitmask (the
     *  user rejected the uniform four-side version: «нужно было только с
     *  одной»). Kept here so the settings view, UiCompat and the tests
     *  share one vocabulary (the IDLE_DIM_CHOICES pattern). */
    public static final int[] SAFE_MARGIN_CHOICES_DP = {0, 12, 24, 36, 48};
    public static final int DEFAULT_SAFE_MARGIN_DP = 0;

    /** Which edges carry the margin (user request 2026-12-23, POCO C51):
     *  a bitmask over the four screen sides, toggled independently with
     *  check pills in settings. The cutout/system-bar insets stay
     *  independent of the mask — they are physical chrome. */
    public static final int SIDE_TOP = 1;
    public static final int SIDE_BOTTOM = 2;
    public static final int SIDE_LEFT = 4;
    public static final int SIDE_RIGHT = 8;
    public static final int SAFE_SIDES_ALL = 15;
    /** Bottom by default: the complaint that motivated the setting was
     *  the rounded bottom corners eating the dashboard; the camera side
     *  is protected by the cutout insets on its own. */
    public static final int DEFAULT_SAFE_SIDES = SIDE_BOTTOM;

    private Prefs() {
    }

    public static SharedPreferences get(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------- choice-index helpers

    /** Index of a value inside a settings choice table, or -1 when the
     *  table does not contain it — the shared first step of the
     *  screenOffIndex / idleDimIndex / safeMarginIndex lookups. */
    private static int choiceIndex(long[] choices, long value) {
        for (int i = 0; i < choices.length; i++) {
            if (choices[i] == value) {
                return i;
            }
        }
        return -1;
    }

    private static int choiceIndex(float[] choices, float value) {
        for (int i = 0; i < choices.length; i++) {
            if (choices[i] == value) {
                return i;
            }
        }
        return -1;
    }

    private static int choiceIndex(int[] choices, int value) {
        for (int i = 0; i < choices.length; i++) {
            if (choices[i] == value) {
                return i;
            }
        }
        return -1;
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
        int idx = choiceIndex(SCREEN_OFF_CHOICES_MS, ms);
        if (idx >= 0) {
            return idx;
        }
        idx = choiceIndex(SCREEN_OFF_CHOICES_MS, DEFAULT_SCREEN_OFF_MS);
        return idx >= 0 ? idx : 0;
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
        int idx = choiceIndex(IDLE_DIM_CHOICES, level);
        if (idx >= 0) {
            return idx;
        }
        idx = choiceIndex(IDLE_DIM_CHOICES, DEFAULT_IDLE_DIM_LEVEL);
        return idx >= 0 ? idx : 0;
    }

    // ------------------------------------------------------------ orientation

    /**
     * "auto", "landscape" or "portrait" (see ORIENT_*); a foreign stored
     * value falls back to the default instead of selecting nothing in the
     * settings row.
     */
    public static String orientation(Context ctx) {
        String v = get(ctx).getString(KEY_ORIENTATION, DEFAULT_ORIENTATION);
        return ORIENT_LANDSCAPE.equals(v)
                || ORIENT_LANDSCAPE_REV.equals(v)
                || ORIENT_PORTRAIT.equals(v)
                || ORIENT_PORTRAIT_REV.equals(v)
                ? v : DEFAULT_ORIENTATION;
    }

    public static void setOrientation(Context ctx, String mode) {
        String safe = ORIENT_LANDSCAPE.equals(mode)
                || ORIENT_LANDSCAPE_REV.equals(mode)
                || ORIENT_PORTRAIT.equals(mode)
                || ORIENT_PORTRAIT_REV.equals(mode)
                ? mode : DEFAULT_ORIENTATION;
        get(ctx).edit().putString(KEY_ORIENTATION, safe).apply();
    }

    // ------------------------------------------------- draw rate / series

    /** Glide draw-rate override (kiosk-perf 0.7.1). «авто» keeps the
     *  measured behaviour: the SDK gate (30 Hz pre-Lollipop, 60 Hz
     *  Lollipop+) plus the battery eco hand-off (5 Hz below the eco
     *  threshold). The two pills force the glide rate on every device
     *  and suppress the eco hand-off — a user who picks a rate owns it.
     *  Resolved into the glide divider by resolveDrawDivider. */
    public static final String DRAW_RATE_AUTO = "auto";
    public static final String DRAW_RATE_10 = "10";
    public static final String DRAW_RATE_30 = "30";
    public static final String DEFAULT_DRAW_RATE = DRAW_RATE_AUTO;

    /** Series draw channel override (kiosk-perf 0.7.1 over the 0.7.0
     *  SDK gate). «авто» is the measured gate: vector paths on
     *  pre-Lollipop (the 2013 Vivante replay snaps the blit channel to
     *  whole pixels — marker probe 2026-12-25), bitmap blit on the
     *  GLES3 phones (they filter float origins smoothly and the blit is
     *  the cheaper draw). The two pills force the channel for an A/B on
     *  one device; the draw rate stays on its own setting either way. */
    public static final String SERIES_MODE_AUTO = "auto";
    public static final String SERIES_MODE_VECTOR = "vector";
    public static final String SERIES_MODE_BLIT = "bitmap";
    public static final String DEFAULT_SERIES_MODE = SERIES_MODE_AUTO;

    /** "auto" or one of DRAW_RATE_10/30; a foreign stored value falls
     *  back to the default (the orientation getter's contract). */
    public static String drawRate(Context ctx) {
        String v = get(ctx).getString(KEY_DRAW_RATE, DEFAULT_DRAW_RATE);
        return DRAW_RATE_10.equals(v) || DRAW_RATE_30.equals(v)
                ? v : DEFAULT_DRAW_RATE;
    }

    public static void setDrawRate(Context ctx, String mode) {
        String safe = DRAW_RATE_10.equals(mode) || DRAW_RATE_30.equals(mode)
                ? mode : DEFAULT_DRAW_RATE;
        get(ctx).edit().putString(KEY_DRAW_RATE, safe).apply();
    }

    /** "auto", "vector" or "bitmap"; a foreign stored value falls back
     *  to the default. */
    public static String seriesMode(Context ctx) {
        String v = get(ctx).getString(KEY_SERIES_MODE, DEFAULT_SERIES_MODE);
        return SERIES_MODE_VECTOR.equals(v) || SERIES_MODE_BLIT.equals(v)
                ? v : DEFAULT_SERIES_MODE;
    }

    public static void setSeriesMode(Context ctx, String mode) {
        String safe = SERIES_MODE_VECTOR.equals(mode)
                || SERIES_MODE_BLIT.equals(mode)
                ? mode : DEFAULT_SERIES_MODE;
        get(ctx).edit().putString(KEY_SERIES_MODE, safe).apply();
    }

    /** The glide divider for a settings choice against the 60 Hz vsync
     *  grid: авто = the measured SDK gate (kiosk-perf 0.6.26), 10/30 =
     *  fixed dividers on every device. Pure function: the settings row,
     *  the monitor and the tests share one vocabulary. */
    public static int resolveDrawDivider(String mode, int sdk) {
        if (DRAW_RATE_10.equals(mode)) {
            return 6;
        }
        if (DRAW_RATE_30.equals(mode)) {
            return 2;
        }
        return sdk < 21 ? 2 : 1;
    }

    /** The series channel for a settings choice: авто = the 0.7.0 SDK
     *  gate, vector/bitmap force the channel. */
    public static boolean resolveSeriesMode(String mode, int sdk) {
        if (SERIES_MODE_VECTOR.equals(mode)) {
            return true;
        }
        if (SERIES_MODE_BLIT.equals(mode)) {
            return false;
        }
        return sdk < 21;
    }

    // ------------------------------------------------------------ safe edges

    /**
     * Uniform safe-edge margin in dp (one of SAFE_MARGIN_CHOICES_DP, or 0
     * for off). UiCompat turns it into view padding on top of the window
     * insets; read on every apply (settings change and resume), so the
     * row applies live.
     */
    public static int safeMarginDp(Context ctx) {
        int v = get(ctx).getInt(KEY_SAFE_MARGIN_DP, DEFAULT_SAFE_MARGIN_DP);
        return choiceIndex(SAFE_MARGIN_CHOICES_DP, v) >= 0
                ? v : DEFAULT_SAFE_MARGIN_DP;
    }

    public static void setSafeMarginDp(Context ctx, int dp) {
        get(ctx).edit().putInt(KEY_SAFE_MARGIN_DP, dp).apply();
    }

    /** Bitmask of enabled safe-edge sides (see SIDE_*); a stored value
     *  outside 0..15 falls back to the default instead of selecting
     *  nothing in the settings row. */
    public static int safeSides(Context ctx) {
        return safeSidesMask(get(ctx).getInt(KEY_SAFE_SIDES,
                DEFAULT_SAFE_SIDES));
    }

    public static void setSafeSides(Context ctx, int mask) {
        get(ctx).edit().putInt(KEY_SAFE_SIDES, mask & SAFE_SIDES_ALL).apply();
    }

    /** Pure coercion (the coercePollMs pattern): a value from a
     *  hand-edited XML or an older build becomes a valid mask or the
     *  default, testable off-device. */
    public static int safeSidesMask(Object stored) {
        if (stored instanceof Integer) {
            return safeSidesMask(((Integer) stored).intValue());
        }
        return DEFAULT_SAFE_SIDES;
    }

    /** The integer coercion behind {@link #safeSidesMask(Object)}: the
     *  mask must stay inside 0..SAFE_SIDES_ALL, anything else falls back
     *  to the default (kiosk-perf cycle 2 dedup: safeSides used to box
     *  its stored int through Integer.valueOf). */
    private static int safeSidesMask(int stored) {
        if (stored >= 0 && stored <= SAFE_SIDES_ALL) {
            return stored;
        }
        return DEFAULT_SAFE_SIDES;
    }

    /** Index of a stored margin inside {@link #SAFE_MARGIN_CHOICES_DP};
     *  unknown or foreign values fall back to the default choice (off)
     *  instead of selecting nothing in the settings row (the
     *  screenOffIndex pattern). */
    public static int safeMarginIndex(int dp) {
        int idx = choiceIndex(SAFE_MARGIN_CHOICES_DP, dp);
        if (idx >= 0) {
            return idx;
        }
        idx = choiceIndex(SAFE_MARGIN_CHOICES_DP, DEFAULT_SAFE_MARGIN_DP);
        return idx >= 0 ? idx : 0;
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