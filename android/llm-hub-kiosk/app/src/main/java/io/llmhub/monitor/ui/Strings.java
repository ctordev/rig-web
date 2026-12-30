package io.llmhub.monitor.ui;

import android.content.Context;

import org.rigweb.android.common.LocaleSupport;

/**
 * Localization of the monitor UI (plan §13.2: English default, Russian;
 * switching happens in settings). The Russian strings live ONLY in the
 * localization dictionary {@code res/values-ru/strings.xml} — this class
 * carries no user-facing text of its own.
 *
 * <p>Mechanism (owner decision Q35, R2 phase 1.3; minSdk 19 has no
 * per-app locales API): every activity overrides {@code attachBaseContext}
 * and wraps the base context with {@link #wrapLocale(Context)}, the
 * monitor's adapter over the shared engine {@link LocaleSupport} — the
 * canonical implementation lives in common (the rig-web kiosk's
 * Lang.apply and the monitor's wrapLocale were two copies of the same
 * mechanics before the consolidation). The wrap builds a
 * locale-overridden {@link android.content.Configuration} for the stored
 * language: on API 25+ a fresh context via
 * {@code createConfigurationContext}; on API 19–24 the classic
 * {@code Resources.updateConfiguration} recipe (deprecated since 25,
 * reached only below 25). A language change stores the preference and
 * recreates the activity.</p>
 */
public final class Strings {

    /** The two supported language codes. */
    public static final String LANG_EN = LocaleSupport.LANG_EN;
    public static final String LANG_RU = LocaleSupport.LANG_RU;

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
        return LocaleSupport.wrapLocale(base, language(base));
    }
}
