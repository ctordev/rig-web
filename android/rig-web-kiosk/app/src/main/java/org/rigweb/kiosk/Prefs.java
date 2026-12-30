package org.rigweb.kiosk;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.Display;
import android.view.WindowManager;

import org.rigweb.android.common.UiCompat;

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
    /** Stats screen period (day|week|month|all — the period chip the
     *  user last picked; the web persists rigweb.statsWindow the same
     *  way). Drill-down bounds are transient screen state, never
     *  persisted: a stored custom range would outlive the journal. */
    public static final String KEY_STATS_PERIOD = "stats_period";
    /** «Накопительно» cumulative-charts toggle (default off — the web's
     *  rigweb.statsCum). */
    public static final String KEY_STATS_CUM = "stats_cum";
    /** «учитывать reused» toggle (default on — the web's
     *  rigweb.statsReused): with it off, reused tokens drop out of the
     *  charts, the cost and the table — display mode only, the journal
     *  stays untouched. */
    public static final String KEY_STATS_REUSED = "stats_reused";
    public static final String KEY_SCREEN_OFF_MS = "screen_off_ms";
    public static final String KEY_IDLE_DIM_ENABLED = "idle_dim_enabled";
    public static final String KEY_IDLE_DIM_LEVEL = "idle_dim_level";
    public static final String KEY_ORIENTATION = "orientation";
    public static final String KEY_DRAW_RATE = "draw_rate";
    public static final String KEY_SERIES_MODE = "series_mode";
    /** Device-account secret for rig mutations (Auth + TLS milestone);
     *  see the device auth secret section below. */
    public static final String KEY_AUTH_SECRET = "auth_secret";
    /** Relay token for the public hub (plan 2026-12-27, rig-web relay
     *  via the hub, section 8.1): delivered by the provisioning answer
     *  (net.RigClient.provision) or typed manually in settings; rides
     *  every request to its pinned origin as X-Rigweb-Relay.
     *  Empty/absent = no relay configured. */
    public static final String KEY_RELAY_TOKEN = "relay_token";
    /** The origin the relay token belongs to (the hub base URL recorded
     *  at provisioning, or the base_url at a manual token entry): the
     *  token rides a request only while the request's origin matches
     *  this pin (net.RigClient.relayHeader) — it can never leak to a
     *  different URL. Empty = no pin. */
    public static final String KEY_RELAY_ORIGIN = "relay_origin";
    public static final String KEY_SAFE_MARGIN_DP = "safe_margin_dp";
    public static final String KEY_SAFE_SIDES = "safe_sides";
    /** Migration marker (K8, user bug report 2026-12-26): present once
     *  KEY_SAFE_SIDES stores the PHYSICAL-side frame. Builds before K8
     *  wrote no marker and stored the logical (view-space) mask, which
     *  moved the reservation to a different physical edge on every
     *  orientation change; ensureSafeSidesFrame converts the legacy
     *  value once (see {@link #migratedPhysicalSides}) and sets this
     *  key. The value is the frame version, so a future storage change
     *  can migrate again. */
    public static final String KEY_SAFE_SIDES_FRAME = "safe_sides_frame";
    public static final int SAFE_SIDES_FRAME_PHYSICAL = 1;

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

    /** Stats period vocabulary + default (the server's _WINDOWS names):
     *  the period chips offer exactly these four, and a stored value
     *  outside the set falls back to the default instead of selecting
     *  nothing (the screenOffIndex pattern). */
    public static final String[] STATS_PERIODS = {"day", "week", "month", "all"};
    public static final String DEFAULT_STATS_PERIOD = "week";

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
    // The four forced-rotation values are owned by the shared UiCompat
    // (android/common, owner decision Q35) and re-exported here so the
    // settings code keeps one vocabulary (Prefs.ORIENT_*).
    public static final String ORIENT_LANDSCAPE = UiCompat.ORIENT_LANDSCAPE;
    /** The other landscape direction (180° away from ORIENT_LANDSCAPE,
     *  user request 2026-12-23): which way the dashboard is turned
     *  decides which side the charging cable comes out on a mounted
     *  phone, so both directions are offered. */
    public static final String ORIENT_LANDSCAPE_REV =
            UiCompat.ORIENT_LANDSCAPE_REV;
    public static final String ORIENT_PORTRAIT = UiCompat.ORIENT_PORTRAIT;
    /** The other portrait direction (180° away from ORIENT_PORTRAIT,
     *  user request 2026-12-23): together with the two landscape
     *  directions this completes the four forced rotations — the cable
     *  side on a mounted phone is a choice in both axes. */
    public static final String ORIENT_PORTRAIT_REV =
            UiCompat.ORIENT_PORTRAIT_REV;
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
     *  a bitmask over the four sides, toggled independently with check
     *  pills in settings. The cutout/system-bar insets stay independent
     *  of the mask — they are physical chrome.
     *
     *  K8 (user bug report 2026-12-26, Redmi): the mask stored under
     *  KEY_SAFE_SIDES is a PHYSICAL-side mask since the one-time
     *  migration — the device hardware frame, defined relative to the
     *  natural orientation (Surface rotation 0). Before K8 it stored the
     *  logical (view-space) mask, so the same bit padded a different
     *  physical edge after an orientation change: «резервирование
     *  переносится в зависимости от ориентации» — the reservation must
     *  stay on the same physical edge (the charging port does not move
     *  when software rotates). The bits below name the edges in both
     *  frames; consumers convert physical->logical for the current
     *  display rotation (safeSides / setSafeSides). The bit values are
     *  owned by the shared UiCompat (android/common, owner decision
     *  Q35) and re-exported here. */
    public static final int SIDE_TOP = UiCompat.SIDE_TOP;
    public static final int SIDE_BOTTOM = UiCompat.SIDE_BOTTOM;
    public static final int SIDE_LEFT = UiCompat.SIDE_LEFT;
    public static final int SIDE_RIGHT = UiCompat.SIDE_RIGHT;
    public static final int SAFE_SIDES_ALL = 15;
    /** Bottom by default: the complaint that motivated the setting was
     *  the rounded bottom corners eating the dashboard; the camera side
     *  is protected by the cutout insets on its own. Since K8 the
     *  default means the PHYSICAL bottom edge (the natural-portrait
     *  bottom edge, where the charging port sits). */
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

    // -------------------------------------------------- device auth secret

    /**
     * The device-account secret for rig mutations (Auth + TLS milestone):
     * the value the rig-web UI hands out ONCE at device-account creation.
     * The kiosk exchanges it for the rigweb_session cookie (net.AuthSession)
     * and attaches that cookie to every mutation; absent/empty = not
     * configured. A value carrying internal whitespace reads as not
     * configured instead of poisoning every login (the settings save flow
     * never stores one — {@link #normalizeSecret} rejects it).
     */
    public static String authSecret(Context ctx) {
        String normalized = normalizeSecret(
                get(ctx).getString(KEY_AUTH_SECRET, ""));
        return normalized == null ? "" : normalized;
    }

    /**
     * Persists the device-account secret; "" clears it. The settings save
     * flow validates through {@link #normalizeSecret} before calling this,
     * so a stored value is always a single trimmed token.
     */
    public static void setAuthSecret(Context ctx, String secret) {
        get(ctx).edit().putString(KEY_AUTH_SECRET,
                secret == null ? "" : secret.trim()).apply();
    }

    /**
     * Pure normalization of an entered secret (android-free, so the JVM
     * tests exercise it — the {@link #coercePollMs} pattern): trimmed at
     * both ends; {@code null} when the value carries INTERNAL whitespace
     * (a device secret is one token — the settings save flow rejects such
     * an input with a toast instead of saving it); "" when null/empty (an
     * empty value clears the secret).
     */
    public static String normalizeSecret(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.length() == 0) {
            return "";
        }
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return null;
            }
        }
        return s;
    }

    // ---------------------------------------------------------- relay token

    /**
     * The stored relay token ("" when none), trimmed on read: the value
     * a provisioning answer delivered or the user typed in settings.
     * The token rides a request only for its pinned origin — see
     * KEY_RELAY_ORIGIN and net.RigClient.relayHeader.
     */
    public static String relayToken(Context ctx) {
        String s = get(ctx).getString(KEY_RELAY_TOKEN, "");
        return s == null ? "" : s.trim();
    }

    /**
     * Persists the relay token (trimmed); an empty/null value ERASES
     * the key — the settings save flow and a provisioning answer
     * carrying an explicit JSON null both clear it.
     */
    public static void setRelayToken(Context ctx, String token) {
        String t = token == null ? "" : token.trim();
        SharedPreferences.Editor e = get(ctx).edit();
        if (t.length() == 0) {
            e.remove(KEY_RELAY_TOKEN);
        } else {
            e.putString(KEY_RELAY_TOKEN, t);
        }
        e.apply();
    }

    /**
     * The origin pin of the relay token ("" when none); see
     * KEY_RELAY_ORIGIN.
     */
    public static String relayOrigin(Context ctx) {
        String s = get(ctx).getString(KEY_RELAY_ORIGIN, "");
        return s == null ? "" : s.trim();
    }

    /**
     * Persists the relay origin pin; an empty/null value erases the key
     * (clearing the token clears its pin too — both writers do the two
     * writes together).
     */
    public static void setRelayOrigin(Context ctx, String origin) {
        String o = origin == null ? "" : origin.trim();
        SharedPreferences.Editor e = get(ctx).edit();
        if (o.length() == 0) {
            e.remove(KEY_RELAY_ORIGIN);
        } else {
            e.putString(KEY_RELAY_ORIGIN, o);
        }
        e.apply();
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

    // ---------------------------------------------------------- stats screen

    /** The persisted period of the Stats screen; a stored value outside
     *  {@link #STATS_PERIODS} falls back to the default (the validator
     *  is the pure part, pinned off-device). */
    public static String statsPeriod(Context ctx) {
        return statsPeriodOrNull(get(ctx).getString(KEY_STATS_PERIOD, null));
    }

    public static void setStatsPeriod(Context ctx, String window) {
        get(ctx).edit().putString(KEY_STATS_PERIOD, statsPeriod(window))
                .apply();
    }

    /** {@link #DEFAULT_STATS_PERIOD} for anything outside the chip set —
     *  a hand-edited XML or an older build must never select nothing. */
    public static String statsPeriod(String raw) {
        return statsPeriodOrNull(raw);
    }

    private static String statsPeriodOrNull(String raw) {
        if (raw != null) {
            for (String p : STATS_PERIODS) {
                if (p.equals(raw)) {
                    return raw;
                }
            }
        }
        return DEFAULT_STATS_PERIOD;
    }

    /** «Накопительно»: off by default (the web's statsCum). */
    public static boolean statsCum(Context ctx) {
        return get(ctx).getBoolean(KEY_STATS_CUM, false);
    }

    public static void setStatsCum(Context ctx, boolean on) {
        get(ctx).edit().putBoolean(KEY_STATS_CUM, on).apply();
    }

    /** «учитывать reused»: on by default (the web's statsReused). */
    public static boolean statsReused(Context ctx) {
        return get(ctx).getBoolean(KEY_STATS_REUSED, true);
    }

    public static void setStatsReused(Context ctx, boolean on) {
        get(ctx).edit().putBoolean(KEY_STATS_REUSED, on).apply();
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

    /**
     * Logical (view-space) bitmask of the safe-edge sides for the CURRENT
     * display rotation (see SIDE_*). Since K8 the stored mask is a
     * PHYSICAL-side mask (the device hardware frame), so every read
     * converts physical->logical for the current rotation: the returned
     * mask names the edges exactly as they appear on screen right now —
     * the frame UiCompat.applySafeEdges and the settings pills consume.
     * The first read of a pre-K8 install runs the one-time migration
     * ({@link #ensureSafeSidesFrame}) before the conversion. A stored
     * value outside 0..15 falls back to the default instead of selecting
     * nothing in the settings row.
     */
    public static int safeSides(Context ctx) {
        ensureSafeSidesFrame(ctx);
        int physical = safeSidesMask(get(ctx).getAll().get(KEY_SAFE_SIDES));
        return logicalMaskForPhysical(physical, displayRotation(ctx));
    }

    /**
     * Stores the logical mask the caller sees — the settings pills XOR one
     * SIDE_* bit of {@link #safeSides} — converted into the physical frame
     * of the current display rotation (the inverse of {@link #safeSides}).
     * The reservation therefore stays on the same physical edges across
     * any orientation change (K8, user bug report 2026-12-26: the
     * charging-port edge does not move when software rotates).
     */
    public static void setSafeSides(Context ctx, int mask) {
        ensureSafeSidesFrame(ctx);
        int physical = physicalMaskForLogical(mask & SAFE_SIDES_ALL,
                displayRotation(ctx));
        get(ctx).edit().putInt(KEY_SAFE_SIDES, physical).apply();
    }

    // ------------------------------------ physical/logical side mapping (K8)

    /** Surface rotation snapped to the four legal steps (degrees,
     *  0/90/180/270); anything unexpected reads as 0, so a broken
     *  rotation source can never scramble the stored frame. */
    static int normalizeRotation(int rotationDegrees) {
        int r = ((rotationDegrees % 360) + 360) % 360;
        if (r == 90 || r == 180 || r == 270) {
            return r;
        }
        return 0;
    }

    /**
     * Pure physical->logical placement (K8): where each enabled physical
     * edge appears on screen while the display shows
     * {@code rotationDegrees} — Surface rotation, the degrees the device
     * is rotated counter-clockwise from its natural orientation (the
     * Display.getRotation / CameraX definition). Natural-portrait
     * reference, verified against AOSP DisplayRotation.configure
     * (PORTRAIT -> 0, REVERSE_PORTRAIT -> 180, LANDSCAPE -> 90,
     * REVERSE_LANDSCAPE -> 270): at rotation 90 the device's physical
     * TOP edge sits on the screen's LEFT. Android-free and static, so
     * the JVM tests can exercise all 16 masks x 4 rotations.
     */
    static int logicalMaskForPhysical(int physical, int rotationDegrees) {
        int m = physical & SAFE_SIDES_ALL;
        switch (normalizeRotation(rotationDegrees)) {
            case 90:
                // TOP->LEFT, LEFT->BOTTOM, BOTTOM->RIGHT, RIGHT->TOP
                return ((m & SIDE_TOP) != 0 ? SIDE_LEFT : 0)
                        | ((m & SIDE_LEFT) != 0 ? SIDE_BOTTOM : 0)
                        | ((m & SIDE_BOTTOM) != 0 ? SIDE_RIGHT : 0)
                        | ((m & SIDE_RIGHT) != 0 ? SIDE_TOP : 0);
            case 180:
                // TOP<->BOTTOM, LEFT<->RIGHT
                return ((m & SIDE_TOP) != 0 ? SIDE_BOTTOM : 0)
                        | ((m & SIDE_BOTTOM) != 0 ? SIDE_TOP : 0)
                        | ((m & SIDE_LEFT) != 0 ? SIDE_RIGHT : 0)
                        | ((m & SIDE_RIGHT) != 0 ? SIDE_LEFT : 0);
            case 270:
                // TOP->RIGHT, RIGHT->BOTTOM, BOTTOM->LEFT, LEFT->TOP
                return ((m & SIDE_TOP) != 0 ? SIDE_RIGHT : 0)
                        | ((m & SIDE_RIGHT) != 0 ? SIDE_BOTTOM : 0)
                        | ((m & SIDE_BOTTOM) != 0 ? SIDE_LEFT : 0)
                        | ((m & SIDE_LEFT) != 0 ? SIDE_TOP : 0);
            default:
                return m;
        }
    }

    /**
     * Pure logical->physical inverse (K8): the physical mask whose
     * placement at {@code rotationDegrees} is exactly {@code logical}.
     * Reading the logical mask at the inverse rotation does the job —
     * the two permutations are inverses of each other — and the
     * round-trip identity (all 16 masks x 4 rotations) is a unit test.
     */
    static int physicalMaskForLogical(int logical, int rotationDegrees) {
        int r = normalizeRotation(rotationDegrees);
        return logicalMaskForPhysical(logical & SAFE_SIDES_ALL,
                (360 - r) % 360);
    }

    /**
     * The Surface rotation a forced orientation setting produces on a
     * natural-portrait device (AOSP DisplayRotation: PORTRAIT -> 0,
     * REVERSE_PORTRAIT -> 180, LANDSCAPE -> 90, REVERSE_LANDSCAPE ->
     * 270), or -1 when the setting forces none ("auto" or a foreign
     * value — the sensor decides). Devices whose natural orientation is
     * landscape (config_reverseDefaultRotation) swap these values; all
     * three kiosk test devices are natural-portrait.
     */
    static int rotationForOrientation(String mode) {
        if (ORIENT_PORTRAIT.equals(mode)) {
            return 0;
        }
        if (ORIENT_PORTRAIT_REV.equals(mode)) {
            return 180;
        }
        if (ORIENT_LANDSCAPE.equals(mode)) {
            return 90;
        }
        if (ORIENT_LANDSCAPE_REV.equals(mode)) {
            return 270;
        }
        return -1;
    }

    /**
     * Pure one-time migration decision (K8): the physical mask to store
     * for a pre-K8 install. A forced orientation setting is read in the
     * frame it forced — the legacy mask was logical in that setting's
     * rotation (deterministic setting->Surface rotation, see
     * {@link #rotationForOrientation}); "auto"/unknown falls back to the
     * current display rotation. No legacy key at all: the physical
     * default (bottom). Android-free, so the decision is unit-testable.
     */
    static int migratedPhysicalSides(boolean hasLegacyMask,
                                     int legacyLogicalMask,
                                     String orientationMode,
                                     int currentRotationDegrees) {
        int rotation = rotationForOrientation(orientationMode);
        if (rotation < 0) {
            rotation = normalizeRotation(currentRotationDegrees);
        }
        if (!hasLegacyMask) {
            return DEFAULT_SAFE_SIDES;
        }
        return physicalMaskForLogical(safeSidesMask(legacyLogicalMask),
                rotation);
    }

    /**
     * Current display surface rotation in degrees (0 when unknown): the
     * window manager's default display is the rotation source; a context
     * without a window (tests, odd callers) simply reads as rotation 0.
     * API 19-safe (Display.getRotation exists since API 8).
     */
    static int displayRotation(Context ctx) {
        try {
            if (ctx instanceof Activity) {
                WindowManager wm = ((Activity) ctx).getWindowManager();
                if (wm != null) {
                    Display display = wm.getDefaultDisplay();
                    if (display != null) {
                        return normalizeRotation(display.getRotation() * 90);
                    }
                }
            }
        } catch (Throwable unavailable) {
            // a missing window manager means "rotation unknown"; the
            // callers fall back to rotation 0 (natural orientation)
        }
        return 0;
    }

    /**
     * One-time conversion of a pre-K8 install (K8, user bug report
     * 2026-12-26, Redmi): KEY_SAFE_SIDES used to store the logical
     * (view-space) mask, so the reservation jumped to a different
     * physical edge on every orientation change («резервирование
     * переносится в зависимости от ориентации»). This rewrites the
     * value into the physical frame once and stamps
     * KEY_SAFE_SIDES_FRAME; the marker makes it idempotent — later
     * calls are a single contains() check. Every safeSides/setSafeSides
     * access calls it, so the migration runs inside the app on the
     * first read after the upgrade — no manual prefs edits, no separate
     * updater.
     */
    static void ensureSafeSidesFrame(Context ctx) {
        SharedPreferences sp = get(ctx);
        if (sp.contains(KEY_SAFE_SIDES_FRAME)) {
            return;
        }
        boolean hasLegacy = sp.contains(KEY_SAFE_SIDES);
        int physical = migratedPhysicalSides(hasLegacy,
                safeSidesMask(sp.getAll().get(KEY_SAFE_SIDES)),
                orientation(ctx), displayRotation(ctx));
        sp.edit()
                .putInt(KEY_SAFE_SIDES, physical)
                .putInt(KEY_SAFE_SIDES_FRAME, SAFE_SIDES_FRAME_PHYSICAL)
                .apply();
    }

    /** Pure coercion (the coercePollMs pattern): a value from a
     *  hand-edited XML or an older build becomes a valid mask or the
     *  default, testable off-device. Since K8 the mask it coerces is
     *  the PHYSICAL-side frame (see {@link #ensureSafeSidesFrame}). */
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

    // ------------------------------------------------ wake permission prompt

    /** K34 one-time startup prompt flag (user decision 2026-12-28):
      *  devices already in kiosk mode never see the enable-flow
      *  dialog, so the wake-permission offer runs once at startup —
      *  this key records that it happened (once per install). */
    public static final String KEY_WAKE_PROMPT_SHOWN =
            "wake_prompt_shown";

    /** True once the K34 wake-permission startup prompt has been
      *  offered (default false — a fresh install still owes it). */
    public static boolean wakePromptShown(Context ctx) {
        return get(ctx).getBoolean(KEY_WAKE_PROMPT_SHOWN, false);
    }

    public static void setWakePromptShown(Context ctx, boolean shown) {
        get(ctx).edit().putBoolean(KEY_WAKE_PROMPT_SHOWN, shown).apply();
    }
}