package org.rigweb.kiosk.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The QR provisioning payload parser (K13b, user requirement
 * 2026-12-26): the rig-web «Доступ» QR carries
 * {@code <origin>/#prov=<one-time code>} (web provisionUrl); the kiosk
 * scans it and the parser is the security boundary between a scanned
 * code and the network exchange — https-only (an http payload would
 * carry the device secret in clear), the base URL is the bare origin
 * (the default port stays implied — java.net.URL fills it in at request
 * time), and the code must use the secrets.token_urlsafe alphabet
 * (A-Za-z0-9-_). Hosts below use documentation addresses (RFC 5737) and
 * the Android emulator host — the repository never carries personal rig
 * addresses (REQUIREMENTS 6.6).
 */
public class ProvisionPayloadTest {

    // ---------------------------------------------------------- accepted

    @Test
    public void acceptsTheQrFormat() {
        // the exact shape the web QR encodes: origin + / + #prov=code
        ProvisionPayload p = ProvisionPayload.parse(
                "https://192.0.2.10:8090/#prov=WzNXfQ1kLmNoPqRstUvWxYz"
                        + "0123456789AbCdEfG");
        assertTrue(p.isParsed());
        assertNull(p.error);
        assertEquals("https://192.0.2.10:8090", p.baseUrl);
        assertEquals("WzNXfQ1kLmNoPqRstUvWxYz0123456789AbCdEfG", p.code);
    }

    @Test
    public void acceptsDefaultPortImplied() {
        // no port in the origin: the base stays portless (the default
        // port is implied by the HTTP layer, never baked in)
        ProvisionPayload p = ProvisionPayload.parse(
                "https://rig.local/#prov=CODE42");
        assertTrue(p.isParsed());
        assertEquals("https://rig.local", p.baseUrl);
        assertEquals("CODE42", p.code);
    }

    @Test
    public void acceptsTokenUrlsafeAlphabet() {
        // every character class of secrets.token_urlsafe passes
        ProvisionPayload p = ProvisionPayload.parse(
                "https://host:8090/#prov=azAZ09-_");
        assertTrue(p.isParsed());
        assertEquals("azAZ09-_", p.code);
    }

    @Test
    public void stripsQueryAndPathFromTheBaseUrl() {
        // the origin never carries a path/query; a QR that does keeps
        // the bare authority as the base (the fragment still resolves)
        ProvisionPayload p = ProvisionPayload.parse(
                "https://host:8090/some/path?x=1#prov=AbC-_1");
        assertTrue(p.isParsed());
        assertEquals("https://host:8090", p.baseUrl);
        assertEquals("AbC-_1", p.code);
    }

    @Test
    public void acceptsIpv6Origins() {
        // a bracketed IPv6 literal with and without an explicit port
        ProvisionPayload withPort = ProvisionPayload.parse(
                "https://[fd00::1]:8090/#prov=CODE1");
        assertTrue(withPort.isParsed());
        assertEquals("https://[fd00::1]:8090", withPort.baseUrl);
        ProvisionPayload bare = ProvisionPayload.parse(
                "https://[fd00::1]/#prov=CODE2");
        assertTrue(bare.isParsed());
        assertEquals("https://[fd00::1]", bare.baseUrl);
    }

    @Test
    public void acceptsProvEntryAfterAnAmpersand() {
        // the entry must start a fragment position: the first entry or
        // one following '&' (the QR only ever writes prov= alone)
        ProvisionPayload p = ProvisionPayload.parse(
                "https://host:8090/#a=1&prov=CODE9");
        assertTrue(p.isParsed());
        assertEquals("CODE9", p.code);
    }

    // -------------------------------------------------- https is mandatory

    @Test
    public void rejectsHttpCleartext() {
        // the security boundary: the exchange answer carries the secret,
        // so an http payload is refused — never exchanged, never parsed
        // further (the error text says why)
        ProvisionPayload p = ProvisionPayload.parse(
                "http://192.168.1.6:8090/#prov=CODE");
        assertTrue(!p.isParsed());
        assertEquals(ProvisionPayload.Error.NOT_HTTPS, p.error);
        assertEquals("", p.baseUrl);
        assertEquals("", p.code);
    }

    @Test
    public void rejectsForeignSchemes() {
        assertNullExpected(ProvisionPayload.parse(
                "ftp://host/#prov=CODE"));
        assertNullExpected(ProvisionPayload.parse(
                "wss://host:8090/#prov=CODE"));
        assertNullExpected(ProvisionPayload.parse(
                "javascript:alert(1)#prov=CODE"));
        // no scheme at all: the parser never guesses
        assertNullExpected(ProvisionPayload.parse(
                "192.0.2.10:8090/#prov=CODE"));
        assertNullExpected(ProvisionPayload.parse("host:8090/#prov=CODE"));
    }

    @Test
    public void rejectsUppercaseScheme() {
        // strict by contract (the SettingsActivity.normalizeUrl twin):
        // only the lowercase https prefix counts
        assertEquals(ProvisionPayload.Error.NOT_HTTPS,
                ProvisionPayload.parse(
                        "HTTPS://host:8090/#prov=CODE").error);
        assertEquals(ProvisionPayload.Error.NOT_HTTPS,
                ProvisionPayload.parse(
                        "HtTp://host:8090/#prov=CODE").error);
    }

    // ------------------------------------------------------- malformed input

    @Test
    public void rejectsEmptyAndNull() {
        assertEquals(ProvisionPayload.Error.EMPTY,
                ProvisionPayload.parse(null).error);
        assertEquals(ProvisionPayload.Error.EMPTY,
                ProvisionPayload.parse("").error);
        assertEquals(ProvisionPayload.Error.EMPTY,
                ProvisionPayload.parse("   ").error);
    }

    @Test
    public void rejectsMissingFragment() {
        assertEquals(ProvisionPayload.Error.NO_FRAGMENT,
                ProvisionPayload.parse("https://host:8090").error);
        assertEquals(ProvisionPayload.Error.NO_FRAGMENT,
                ProvisionPayload.parse("https://host:8090/").error);
    }

    @Test
    public void rejectsFragmentWithoutProvisionCode() {
        assertEquals(ProvisionPayload.Error.NO_CODE,
                ProvisionPayload.parse("https://host:8090/#other=1")
                        .error);
        // a look-alike entry never counts: prov must start an entry
        assertEquals(ProvisionPayload.Error.NO_CODE,
                ProvisionPayload.parse("https://host:8090/#xprov=CODE")
                        .error);
    }

    @Test
    public void rejectsEmptyCode() {
        assertEquals(ProvisionPayload.Error.BAD_CODE,
                ProvisionPayload.parse("https://host:8090/#prov=")
                        .error);
    }

    @Test
    public void rejectsBadCodeCharset() {
        // outside the token_urlsafe alphabet: base64 signs, padding,
        // dots, whitespace — anything but A-Za-z0-9-_
        assertEquals(ProvisionPayload.Error.BAD_CODE,
                ProvisionPayload.parse("https://host:8090/#prov=AbC+def")
                        .error);
        assertEquals(ProvisionPayload.Error.BAD_CODE,
                ProvisionPayload.parse("https://host:8090/#prov=AbC/def")
                        .error);
        assertEquals(ProvisionPayload.Error.BAD_CODE,
                ProvisionPayload.parse("https://host:8090/#prov=AbC=def")
                        .error);
        assertEquals(ProvisionPayload.Error.BAD_CODE,
                ProvisionPayload.parse("https://host:8090/#prov=Ab.Cd")
                        .error);
        assertEquals(ProvisionPayload.Error.BAD_CODE,
                ProvisionPayload.parse("https://host:8090/#prov=Ab Cd")
                        .error);
    }

    @Test
    public void rejectsMalformedAuthority() {
        // empty host, userinfo smuggling, non-numeric port, embedded
        // whitespace: none of these is a rig origin
        assertEquals(ProvisionPayload.Error.MALFORMED_URL,
                ProvisionPayload.parse("https://#prov=CODE").error);
        assertEquals(ProvisionPayload.Error.MALFORMED_URL,
                ProvisionPayload.parse("https:///x#prov=CODE").error);
        assertEquals(ProvisionPayload.Error.MALFORMED_URL,
                ProvisionPayload.parse(
                        "https://user:pass@host:8090/#prov=CODE").error);
        assertEquals(ProvisionPayload.Error.MALFORMED_URL,
                ProvisionPayload.parse("https://host:abc/#prov=CODE")
                        .error);
        assertEquals(ProvisionPayload.Error.MALFORMED_URL,
                ProvisionPayload.parse("https://host :8090/#prov=CODE")
                        .error);
        assertEquals(ProvisionPayload.Error.MALFORMED_URL,
                ProvisionPayload.parse("https://[fd00::1x]:80/#prov=CODE")
                        .error);
    }

    @Test
    public void refusedPayloadsCarryNoExchangeData() {
        // a refusal never leaks a base or a code into the fields: the
        // scan screen only ever reads them after isParsed()
        ProvisionPayload p = ProvisionPayload.parse("http://h/#prov=X");
        assertEquals("", p.baseUrl);
        assertEquals("", p.code);
        assertTrue(!p.isParsed());
    }

    /** Shorthand for the rejected payloads: the error is set, the data
     *  fields stay empty and isParsed() stays false. */
    private static void assertNullExpected(ProvisionPayload p) {
        assertTrue(!p.isParsed());
        assertTrue(p.error != null);
        assertEquals("", p.baseUrl);
        assertEquals("", p.code);
    }
}
