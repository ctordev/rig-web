package org.rigweb.kiosk.ui;

import android.app.Activity;
import android.content.res.Configuration;
import android.content.res.Resources;

import org.rigweb.kiosk.Prefs;

import java.util.Locale;

/**
 * Runtime language switch (E-2, user decision 2026-12-21): the kiosk
 * carries its own RU/EN dictionaries — values/ is the English DEFAULT,
 * values-ru/ the Russian translation of every key — and the Settings
 * screen picks the language, so the app must NOT follow the system
 * locale. {@link #apply(Activity)} points the activity's resources at
 * the persisted dictionary; call it as the FIRST line of every
 * activity's onCreate (before any getString) and again in onResume
 * (self-heal after a recreation or a system locale change).
 *
 * <p>Mechanics (all API ≤ 17, minSdk 19): the configuration is COPIED
 * first — {@code new Configuration(config)} is the copy constructor —
 * so the screen size / density fields survive; the locale is then set
 * EXPLICITLY for both choices, because a device whose system locale is
 * Russian would otherwise resolve values-ru/ even while English is
 * picked. {@link Resources#updateConfiguration} has been available
 * since API 1 and works through API 34; it is the only mechanism that
 * is retroactive on the API 19 tablet (createConfigurationContext is
 * not — see the research doc §5.1).
 *
 * <p>Failure mode: if the update ever throws, the screens stay on the
 * previous language until the next onCreate — the kiosk never crashes
 * over a locale.
 */
public final class Lang {

    private Lang() {
    }

    /**
     * Applies the persisted language (Prefs.language) to the activity's
     * resources. Idempotent and cheap; safe to call on every resume.
     */
    public static void apply(Activity activity) {
        Resources res = activity.getResources();
        Configuration config = new Configuration(res.getConfiguration());
        String lang = Prefs.language(activity);
        // both locales explicitly: never inherit the system locale
        Locale locale = Prefs.LANG_RU.equals(lang)
                ? new Locale(Prefs.LANG_RU)
                : Locale.ENGLISH;
        config.setLocale(locale);
        res.updateConfiguration(config, res.getDisplayMetrics());
    }
}
