package io.llmhub.monitor.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.os.LocaleList;

import java.util.Locale;

/**
 * Localization of the monitor UI (plan §13.2: English default, Russian;
 * switching happens in settings). The Russian strings live ONLY in the
 * localization dictionary {@code res/values-ru/strings.xml} — this class
 * carries no user-facing text of its own.
 *
 * <p>Mechanism (minSdk 19 has no per-app locales API — interpretation in
 * the batch report): every activity overrides {@code attachBaseContext}
 * and wraps the base context with {@link #wrapLocale(Context)}, which
 * builds a locale-overridden {@link Configuration} for the stored
 * language. On API 25+ the wrap is a fresh context via
 * {@code createConfigurationContext}; on API 19–24 it falls back to the
 * classic {@code Resources.updateConfiguration} recipe (deprecated since
 * 25, reached only below 25). A language change stores the preference
 * and recreates the activity.</p>
 */
public final class Strings {

    /** The two supported language codes. */
    public static final String LANG_EN = "en";
    public static final String LANG_RU = "ru";

    private Strings() {
    }

    /** The stored language preference ("en" default). */
    public static String language(Context context) {
        String stored = SettingsActivity.Store.prefs(context)
                .getString(SettingsActivity.Store.KEY_LANG, LANG_EN);
        return LANG_RU.equals(stored) ? LANG_RU : LANG_EN;
    }

    public static void setLanguage(Context context, String lang) {
        SettingsActivity.Store.prefs(context).edit()
                .putString(SettingsActivity.Store.KEY_LANG,
                        LANG_RU.equals(lang) ? LANG_RU : LANG_EN)
                .apply();
    }

    /**
     * The attachBaseContext hook: the base context with the stored
     * language applied. Returns the base context unchanged when the
     * stored language already matches the system locale.
     */
    public static Context wrapLocale(Context base) {
        Locale target = LANG_RU.equals(language(base))
                ? new Locale("ru", "RU")
                : Locale.ENGLISH;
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
