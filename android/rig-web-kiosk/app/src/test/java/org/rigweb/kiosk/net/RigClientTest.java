package org.rigweb.kiosk.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The pure static helpers of the net layer: the history request path
 * (E-5 phase 3 — the kiosk asks the server for its chart window
 * instead of the whole ring, API.md «GET /api/kiosk/history» →
 * «window_s»), the relay header of the hub leg (plan 2026-12-27
 * «риг-web — релей через публичный хаб» section 8.2) and the
 * provisioning-answer parse (same plan, section 8.2 — the optional
 * relay_token field). Pure string/JSON logic — the same off-device
 * pattern as PrefsTest: the JVM test classpath has no Android
 * runtime, so only the wire shape and the coverage invariant are
 * pinned here (org.json is on the test classpath).
 */
public class RigClientTest {

    @Test
    public void historyPathCarriesTheWindowParameter() {
        assertEquals("/api/kiosk/history?window_s=960",
                RigClient.historyPath());
    }

    @Test
    public void windowCoversTheWidestChartWindow() {
        // The widest dashboard window is 900 s (MonitorView.WINDOW_SEC
        // = {60, 300, 900}); the seed must span it plus what the
        // viewport draws around it: LEAD_SEC 6 s (left-edge lead),
        // VIEW_DELAY 1.2 s and the 5 s draw lead (Smooth) — strictly
        // ≈912 s. A smaller window would leave the left chart edge
        // short until the window scrolls past.
        String path = RigClient.historyPath();
        String marker = "window_s=";
        int at = path.indexOf(marker);
        assertTrue("path must carry the window parameter: " + path, at >= 0);
        int window = Integer.parseInt(path.substring(at + marker.length()));
        assertTrue("window must cover 900 s + lead/delay, got " + window,
                window >= 912);
    }

    // ------------------------------------------------------------ stats

    /** The stats wire shape (android/rig-web-kiosk/docs/API.md «GET /api/stats»): the preset
     *  name rides verbatim; a null/empty window degrades to the
     *  server's default (week), never to an empty parameter. */
    @Test
    public void statsPathCarriesTheWindowParameter() {
        assertEquals("/api/stats?window=day",
                RigClient.statsPath("day", 0, 0));
        assertEquals("/api/stats?window=month",
                RigClient.statsPath("month", 0, 0));
        assertEquals("/api/stats?window=all",
                RigClient.statsPath("all", 0, 0));
        assertEquals("/api/stats?window=week",
                RigClient.statsPath("week", 0, 0));
        assertEquals("/api/stats?window=week",
                RigClient.statsPath(null, 0, 0));
        assertEquals("/api/stats?window=week",
                RigClient.statsPath("", 0, 0));
    }

    /** The drill-down bounds ride only for custom with sane numbers:
     *  from > 0 and to > from (the server clamps anyway; garbage
     *  degrades to the bare window instead of a broken range). */
    @Test
    public void statsPathCustomBounds() {
        assertEquals("/api/stats?window=custom&from=1000&to=2000",
                RigClient.statsPath("custom", 1000, 2000));
        // bounds absent/inverted: the server's week fallback would
        // answer anyway, but the kiosk sends no garbage
        assertEquals("/api/stats?window=custom",
                RigClient.statsPath("custom", 0, 0));
        assertEquals("/api/stats?window=custom",
                RigClient.statsPath("custom", 2000, 1000));
        assertEquals("/api/stats?window=custom",
                RigClient.statsPath("custom", -5, 10));
        // epoch seconds truncate to whole seconds on the wire
        assertEquals("/api/stats?window=custom&from=99&to=200",
                RigClient.statsPath("custom", 99.7, 200.2));
        // the bounds never ride a preset window
        assertEquals("/api/stats?window=week",
                RigClient.statsPath("week", 1000, 2000));
    }

    // ------------------------------------------------------- relay header

    @Test
    public void relayHeaderWithEmptyTokenStaysOff() {
        // no token stored (or a blank one) -> no header, whatever the
        // origin pin says
        assertNull(RigClient.relayHeader("https://hub.example", null,
                "https://hub.example"));
        assertNull(RigClient.relayHeader("https://hub.example", "",
                "https://hub.example"));
        assertNull(RigClient.relayHeader("https://hub.example", "   ",
                "https://hub.example"));
    }

    @Test
    public void relayHeaderWithMissingOriginStaysOff() {
        // a token without its origin pin never rides a request (the pin
        // is what keeps it home)
        assertNull(RigClient.relayHeader("https://hub.example", "tok", null));
        assertNull(RigClient.relayHeader("https://hub.example", "tok", ""));
        assertNull(RigClient.relayHeader("https://hub.example", "tok", "  "));
    }

    @Test
    public void relayHeaderRidesTheOwnOrigin() {
        // the stored token's origin equals the request base -> header
        assertEquals("tok", RigClient.relayHeader("https://hub.example",
                "tok", "https://hub.example"));
        // the full URL (base + path) normalizes to the same origin
        assertEquals("tok", RigClient.relayHeader(
                "https://hub.example:8443/api/kiosk/state", "tok",
                "https://hub.example:8443"));
        // a trailing slash on the base changes nothing
        assertEquals("tok", RigClient.relayHeader("https://hub.example/",
                "tok", "https://hub.example"));
    }

    @Test
    public void relayHeaderNeverLeaksToAForeignHost() {
        // the main leak case: a manual URL switch to a different host
        // must drop the header
        assertNull(RigClient.relayHeader("https://evil.example", "tok",
                "https://hub.example"));
        assertNull(RigClient.relayHeader("http://192.168.1.6:8090", "tok",
                "https://hub.example:8443"));
    }

    @Test
    public void relayHeaderSchemeMismatchStaysOff() {
        // THE scheme case: same host, different scheme (the settings
        // URL field accepts http:// too) — a host-only comparison
        // would send the token in clear; the full normalized origin
        // (scheme + host + port) must decide
        assertNull(RigClient.relayHeader("http://hub.example", "tok",
                "https://hub.example"));
        assertNull(RigClient.relayHeader("https://hub.example", "tok",
                "http://hub.example"));
    }

    @Test
    public void relayHeaderOriginCaseDoesNotMatter() {
        // scheme and host compare case-insensitively
        assertEquals("tok", RigClient.relayHeader("HTTPS://HUB.Example",
                "tok", "https://hub.example"));
        assertEquals("tok", RigClient.relayHeader("https://hub.example",
                "tok", "HTTPS://HUB.Example"));
    }

    @Test
    public void relayHeaderPortRules() {
        // an explicit non-default port is part of the origin
        assertEquals("tok", RigClient.relayHeader("https://hub.example:8443",
                "tok", "https://hub.example:8443"));
        assertNull(RigClient.relayHeader("https://hub.example:8443", "tok",
                "https://hub.example"));
        assertNull(RigClient.relayHeader("https://hub.example", "tok",
                "https://hub.example:8443"));
        // the default ports are dropped: an explicit 443 on https (80 on
        // http) equals the bare origin
        assertEquals("tok", RigClient.relayHeader("https://hub.example:443",
                "tok", "https://hub.example"));
        assertEquals("tok", RigClient.relayHeader("http://hub.example:80",
                "tok", "http://hub.example"));
        // ... but an explicit 80 on https is a DIFFERENT origin (80 is
        // the default of http, not of https)
        assertNull(RigClient.relayHeader("https://hub.example:80", "tok",
                "https://hub.example"));
        assertNull(RigClient.relayHeader("http://hub.example:443", "tok",
                "http://hub.example"));
    }

    @Test
    public void normalizeOriginRejectsUnparsableUrls() {
        // an unparsable origin never matches -> the token stays home
        assertNull(RigClient.normalizeOrigin(null));
        assertNull(RigClient.normalizeOrigin(""));
        assertNull(RigClient.normalizeOrigin("hub.example"));
        assertNull(RigClient.normalizeOrigin("ftp://hub.example"));
        // ... while a well-formed URL keeps scheme://host[:port]
        assertEquals("https://hub.example",
                RigClient.normalizeOrigin("https://hub.example"));
        assertEquals("https://hub.example:8443",
                RigClient.normalizeOrigin("https://hub.example:8443/x?y=1"));
        assertEquals("http://192.168.1.6:8090",
                RigClient.normalizeOrigin("http://192.168.1.6:8090"));
    }

    // ------------------------------------------------- provisioning answer

    @Test
    public void provisionAnswerCarriesSecretAndName() {
        RigClient.ProvisionAnswer a = RigClient.parseProvisionAnswer(
                "{\"secret\":\"s3cret\",\"name\":\"kitchen\"}");
        assertEquals("s3cret", a.secret);
        assertEquals("kitchen", a.name);
        // an answer without the relay_token field (an older rig): keep
        // whatever is stored
        assertEquals(RigClient.RELAY_TOKEN_UNCHANGED, a.relayTokenState);
        assertNull(a.relayToken);
    }

    @Test
    public void provisionAnswerWithoutNameStaysEmpty() {
        RigClient.ProvisionAnswer a = RigClient.parseProvisionAnswer(
                "{\"secret\":\"s3cret\"}");
        assertEquals("s3cret", a.secret);
        assertEquals("", a.name);
        assertEquals(RigClient.RELAY_TOKEN_UNCHANGED, a.relayTokenState);
    }

    @Test
    public void provisionAnswerRelayTokenStringIsStored() {
        RigClient.ProvisionAnswer a = RigClient.parseProvisionAnswer(
                "{\"secret\":\"s3cret\",\"relay_token\":\"hub-tok\"}");
        assertEquals(RigClient.RELAY_TOKEN_SET, a.relayTokenState);
        assertEquals("hub-tok", a.relayToken);
    }

    @Test
    public void provisionAnswerRelayTokenNullClears() {
        // the explicit JSON null: the relay is off — the caller erases
        // the stored token AND its origin pin
        RigClient.ProvisionAnswer a = RigClient.parseProvisionAnswer(
                "{\"secret\":\"s3cret\",\"relay_token\":null}");
        assertEquals(RigClient.RELAY_TOKEN_CLEAR, a.relayTokenState);
        assertNull(a.relayToken);
    }

    @Test
    public void provisionAnswerBrokenBodyYieldsNoSecret() {
        // 2xx without a parseable JSON body: the exchange fails exactly
        // as before (no secret), the relay state untouched
        RigClient.ProvisionAnswer a = RigClient.parseProvisionAnswer("oops");
        assertEquals("", a.secret);
        assertEquals("", a.name);
        assertEquals(RigClient.RELAY_TOKEN_UNCHANGED, a.relayTokenState);
    }
}
