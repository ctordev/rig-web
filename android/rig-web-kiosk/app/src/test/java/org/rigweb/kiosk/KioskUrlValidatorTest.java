package org.rigweb.kiosk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * The first-launch dialog's URL validator (batch A3): KioskActivity
 * shows the address dialog on the very first run, before the settings
 * row exists — its https acceptance is part of the same acceptance
 * criterion as SettingsActivity.normalizeUrl (pinned in
 * org.rigweb.kiosk.ui.UrlValidatorTest). The two are twins by contract;
 * a drift between them would make the dialog and the settings row
 * disagree about what a valid rig address is.
 */
public class KioskUrlValidatorTest {

    @Test
    public void acceptsHttpAndHttps() {
        assertEquals("http://host:8090",
                KioskActivity.normalizeBaseUrl("http://host:8090"));
        assertEquals("https://host:8090",
                KioskActivity.normalizeBaseUrl("https://host:8090"));
        assertEquals("https://rig.local:8090",
                KioskActivity.normalizeBaseUrl("https://rig.local:8090"));
        // documentation address (RFC 5737): no personal addresses here
        assertEquals("https://192.0.2.10:8090",
                KioskActivity.normalizeBaseUrl("https://192.0.2.10:8090"));
    }

    @Test
    public void trimsAndStripsTrailingSlashes() {
        assertEquals("https://host:8090",
                KioskActivity.normalizeBaseUrl("  https://host:8090/  "));
        assertEquals("https://host",
                KioskActivity.normalizeBaseUrl("https://host///"));
    }

    @Test
    public void rejectsGarbage() {
        assertNull(KioskActivity.normalizeBaseUrl(null));
        assertNull(KioskActivity.normalizeBaseUrl(""));
        assertNull(KioskActivity.normalizeBaseUrl("ftp://host"));
        assertNull(KioskActivity.normalizeBaseUrl("192.0.2.10:8090"));
        assertNull(KioskActivity.normalizeBaseUrl("myrig"));
        assertNull(KioskActivity.normalizeBaseUrl("http://"));
        assertNull(KioskActivity.normalizeBaseUrl("https:///path"));
    }
}
