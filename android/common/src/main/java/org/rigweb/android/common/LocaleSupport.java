package org.rigweb.android.common;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.os.LocaleList;

import java.util.Locale;

/**
 * The runtime locale switch shared by both kiosk apps (owner decision
 * Q35, R2 phase 1.3: the two apps carried two copies of the same
 * mechanics — the rig-web kiosk's {@code Lang.apply} and the llm-hub
 * monitor's {@code Strings.wrapLocale}; common hosts the canonical
 * implementation and both apps adapt to it).
 *
 * <p>Two entry points, one per app mechanism (both API-19-safe):</p>
 * <ul>
 *   <li>{@link #wrapLocale(Context, String)} — the attachBaseContext
 *       hook (the llm-hub monitor mechanism): builds a
 *       locale-overridden Configuration for the stored language; on
 *       API 25+ the wrap is a fresh context via
 *       {@code createConfigurationContext}, on API 19–24 it falls back
 *       to the classic {@code Resources.updateConfiguration} recipe
 *       (deprecated since 25, reached only below 25). Returns the base
 *       context unchanged when the stored language already matches the
 *       system locale.</li>
 *   <li>{@link #apply(Activity, String)} — the in-place resources
 *       update (the rig-web kiosk mechanism): copies the activity's
 *       configuration (the copy constructor keeps the screen size /
 *       density fields) and updates it — the only mechanism that is
 *       retroactive on the API 19 tablet. Idempotent and cheap; safe
 *       to call on every resume. Failure mode: if the update ever
 *       throws, the screens stay on the previous language until the
 *       next onCreate — the kiosk never crashes over a locale.</li>
 * </ul>
 *
 * <p>The stored language codes are the apps' own preference keys;
 * {@link #localeFor} maps "ru" to the Russian locale and anything else
 * to English — the two dictionaries both apps carry (values/ is the
 * English DEFAULT, values-ru/ the Russian translation of every key).
 * The locale is set EXPLICITLY for both choices, because a device
 * whose system locale is Russian would otherwise resolve values-ru/
 * even while English is picked.</p>
 */
// AppBundleLocaleChanges: the check wants Play Core locale downloads or
// disabled bundle splitting for runtime locale switches. Both kiosks are
// sideloaded APKs (no Play bundle, no language splitting) and the
// in-app language switcher is the product contract of both (pre-R2 the
// identical pattern lived in the kiosk's Lang and the monitor's Strings,
// each carrying its own warning). The suppression belongs to the shared
// engine now that the mechanics live here once (R2 finding #3: the
// annotation sits AFTER the class javadoc so the javadoc renders on the
// class, not on the annotation).
@SuppressLint("AppBundleLocaleChanges")
public final class LocaleSupport {

    /** The Russian language code of both apps' dictionaries. */
    public static final String LANG_RU = "ru";
    /** The English language code (the default dictionary). */
    public static final String LANG_EN = "en";

    private LocaleSupport() {
    }

    /** The locale for a stored language code: "ru" → ru_RU, anything else → English. */
    public static Locale localeFor(String langCode) {
        return LANG_RU.equals(langCode) ? new Locale(LANG_RU, "RU") : Locale.ENGLISH;
    }

    /**
     * The attachBaseContext hook: {@code base} with the stored language
     * applied (the llm-hub monitor mechanism). Returns the base context
     * unchanged when the stored language already matches the system
     * locale.
     */
    public static Context wrapLocale(Context base, String langCode) {
        Locale target = localeFor(langCode);
        Configuration system = base.getResources().getConfiguration();
        if (target.equals(systemLocale(system))) {
            return base;
        }
        Configuration override = new Configuration(system);
        setLocale(override, target);
        if (Build.VERSION.SDK_INT >= 25) {
            return base.createConfigurationContext(override);
        }
        return legacyApply(base, override);
    }

    /**
     * Applies the stored language to the activity's resources in place
     * (the rig-web kiosk mechanism).
     */
    @SuppressWarnings("deprecation")
    public static void apply(Activity activity, String langCode) {
        Resources res = activity.getResources();
        Configuration config = new Configuration(res.getConfiguration());
        config.setLocale(localeFor(langCode));
        res.updateConfiguration(config, res.getDisplayMetrics());
    }

    private static Locale systemLocale(Configuration config) {
        if (Build.VERSION.SDK_INT >= 24) {
            return config.getLocales().get(0);
        }
        return legacyLocale(config);
    }

    private static void setLocale(Configuration config, Locale locale) {
        if (Build.VERSION.SDK_INT >= 24) {
            config.setLocales(new LocaleList(locale));
        } else {
            legacySetLocale(config, locale);
        }
    }

    /**
     * The Configuration.locale field: deprecated at the API 24 compile
     * level, but this branch only runs below 24, where it is the only
     * mechanism (the same reasoning as the updateConfiguration fallback).
     */
    @SuppressWarnings("deprecation")
    private static Locale legacyLocale(Configuration config) {
        return config.locale;
    }

    @SuppressWarnings("deprecation")
    private static void legacySetLocale(Configuration config, Locale locale) {
        config.locale = locale;
    }

    /** The API 19–24 locale wrap: the classic updateConfiguration recipe. */
    @SuppressWarnings("deprecation")
    private static Context legacyApply(Context base, Configuration config) {
        Resources resources = base.getResources();
        resources.updateConfiguration(config, resources.getDisplayMetrics());
        return base;
    }
}
