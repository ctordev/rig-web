package org.rigweb.kiosk.ui;

import android.app.Activity;

import org.rigweb.android.common.LocaleSupport;
import org.rigweb.kiosk.Prefs;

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
 * <p>Mechanics (owner decision Q35, R2 phase 1.3): the canonical
 * implementation lives in common — {@link LocaleSupport#apply(Activity,
 * String)} is the in-place resources update (the configuration is
 * COPIED first, the locale is set EXPLICITLY for both choices, and
 * {@code Resources.updateConfiguration} — available since API 1 — is
 * the only mechanism that is retroactive on the API 19 tablet,
 * createConfigurationContext is not). This class stays as the kiosk's
 * adapter: it reads the persisted choice ({@link Prefs#language}) and
 * hands it to the shared engine. Failure mode: if the update ever
 * throws, the screens stay on the previous language until the next
 * onCreate — the kiosk never crashes over a locale.</p>
 */
public final class Lang {

    private Lang() {
    }

    /**
     * Applies the persisted language (Prefs.language) to the activity's
     * resources. Idempotent and cheap; safe to call on every resume.
     */
    public static void apply(Activity activity) {
        LocaleSupport.apply(activity, Prefs.language(activity));
    }
}
