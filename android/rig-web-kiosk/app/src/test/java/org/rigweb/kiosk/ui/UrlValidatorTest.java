package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * The rig URL validator (batch A3, plan 2026-12-25 §6/§7): the settings
 * row's {@code SettingsActivity.normalizeUrl} accepts http:// AND
 * https:// with host[:port] — the acceptance criterion «валидатор URL
 * принимает https» — and rejects garbage. The stored URL goes verbatim
 * into java.net.URL (RigClient/UpdateClient never parse the port), so
 * whatever passes here reaches the HTTP layer unchanged; the platform
 * trust for https comes from res/xml/network_security_config.xml (the
 * NetworkSecurityConfigTest gate pins that file).
 *
 * <p>KioskActivity.normalizeBaseUrl is the first-launch dialog's twin —
 * its own test (KioskUrlValidatorTest) pins it too. Hosts below use
 * documentation addresses (RFC 5737) and the Android emulator host:
 * the repository never carries personal rig addresses (REQUIREMENTS
 * 6.6).</p>
 */
public class UrlValidatorTest {

    // ---------------------------------------------------------- accepted

    @Test
    public void acceptsHttpWithHostAndPort() {
        assertEquals("http://host:8090",
                SettingsActivity.normalizeUrl("http://host:8090"));
        assertEquals("http://10.0.2.2:8090",
                SettingsActivity.normalizeUrl("http://10.0.2.2:8090"));
    }

    @Test
    public void acceptsHttpsWithHostAndPort() {
        // the acceptance criterion: https is a first-class scheme
        assertEquals("https://host:8090",
                SettingsActivity.normalizeUrl("https://host:8090"));
        assertEquals("https://192.0.2.10:8090",
                SettingsActivity.normalizeUrl("https://192.0.2.10:8090"));
        assertEquals("https://rig.local:8090",
                SettingsActivity.normalizeUrl("https://rig.local:8090"));
    }

    @Test
    public void acceptsHttpsWithoutPort() {
        // the port is optional: java.net.URL defaults it (443 for https)
        assertEquals("https://rig.local",
                SettingsActivity.normalizeUrl("https://rig.local"));
        assertEquals("http://host", SettingsActivity.normalizeUrl("http://host"));
    }

    @Test
    public void trimsAndStripsTrailingSlashes() {
        assertEquals("https://host:8090",
                SettingsActivity.normalizeUrl("  https://host:8090  "));
        assertEquals("https://host:8090",
                SettingsActivity.normalizeUrl("https://host:8090/"));
        assertEquals("https://host:8090",
                SettingsActivity.normalizeUrl("https://host:8090///"));
        assertEquals("http://10.0.2.2:8090",
                SettingsActivity.normalizeUrl(" http://10.0.2.2:8090/ "));
    }

    // ---------------------------------------------------------- rejected

    @Test
    public void rejectsNullEmptyAndBlank() {
        assertNull(SettingsActivity.normalizeUrl(null));
        assertNull(SettingsActivity.normalizeUrl(""));
        assertNull(SettingsActivity.normalizeUrl("   "));
    }

    @Test
    public void rejectsForeignSchemes() {
        assertNull(SettingsActivity.normalizeUrl("ftp://host"));
        assertNull(SettingsActivity.normalizeUrl("wss://host:8090"));
        assertNull(SettingsActivity.normalizeUrl("javascript:alert(1)"));
    }

    @Test
    public void rejectsBareHostPortWithoutScheme() {
        // no scheme: the validator never guesses (the old «ожидает
        // формат http://host:port» contract stays for the scheme part)
        assertNull(SettingsActivity.normalizeUrl("192.0.2.10:8090"));
        assertNull(SettingsActivity.normalizeUrl("host:8090"));
        assertNull(SettingsActivity.normalizeUrl("myrig"));
    }

    @Test
    public void rejectsSchemeWithoutHost() {
        assertNull(SettingsActivity.normalizeUrl("http://"));
        assertNull(SettingsActivity.normalizeUrl("https://"));
        assertNull(SettingsActivity.normalizeUrl("http:///path"));
        assertNull(SettingsActivity.normalizeUrl("https:///"));
    }

    @Test
    public void rejectsUppercaseScheme() {
        // strict by contract: only the lowercase scheme prefixes are
        // accepted (java.net.URL would take HTTP:// too, but the stored
        // value stays exactly what the validator recognised)
        assertNull(SettingsActivity.normalizeUrl("HTTP://host:8090"));
        assertNull(SettingsActivity.normalizeUrl("HTTPS://host:8090"));
    }
}
