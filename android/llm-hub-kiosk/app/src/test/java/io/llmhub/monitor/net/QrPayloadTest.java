package io.llmhub.monitor.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * QrPayload: the §11.5 envelope schemas and the manual-entry tuple of
 * §13.3 (plan §17.12 step 8/10).
 */
public class QrPayloadTest {

    static final String LAN_JSON =
            "{\"v\": 1, \"server\": \"https://192.0.2.10:8095\", "
                    + "\"token\": \"example-monitor-token\"}";

    static final String RELAY_JSON =
            "{\"v\": 1, \"relay\": \"https://relay.example.invalid\", "
                    + "\"token\": \"example-monitor-token\", \"header\": \"X-Hub-Relay\"}";

    @Test
    public void parseLanEnvelope() throws Exception {
        QrPayload p = QrPayload.parse(LAN_JSON);
        assertEquals(QrPayload.Kind.DIRECT, p.kind());
        assertEquals("https://192.0.2.10:8095", p.origin());
        assertEquals("example-monitor-token", p.token());
        assertNull(p.headerName());
    }

    @Test
    public void parseRelayEnvelope() throws Exception {
        QrPayload p = QrPayload.parse(RELAY_JSON);
        assertEquals(QrPayload.Kind.RELAY, p.kind());
        assertEquals("https://relay.example.invalid", p.origin());
        assertEquals("example-monitor-token", p.token());
        assertEquals("X-Hub-Relay", p.headerName());
    }

    @Test
    public void unknownVersionIsClearError() {
        try {
            QrPayload.parse("{\"v\": 2, \"server\": \"https://192.0.2.10:8095\", "
                    + "\"token\": \"example-monitor-token\"}");
            fail("unknown version must be rejected");
        } catch (QrPayload.QrPayloadException e) {
            assertTrue(e.getMessage().contains("version"));
            assertTrue(e.getMessage().contains("2"));
        }
    }

    @Test
    public void missingVersionIsRejected() {
        try {
            QrPayload.parse("{\"server\": \"https://192.0.2.10:8095\", "
                    + "\"token\": \"example-monitor-token\"}");
            fail("missing version must be rejected");
        } catch (QrPayload.QrPayloadException e) {
            assertTrue(e.getMessage().contains("\"v\""));
        }
    }

    @Test
    public void bothServerAndRelayIsRejected() {
        try {
            QrPayload.parse("{\"v\":1,\"server\":\"https://192.0.2.10:8095\", "
                    + "\"relay\":\"https://relay.example.invalid\", "
                    + "\"token\":\"example-monitor-token\", \"header\":\"X-Hub-Relay\"}");
            fail("ambiguous envelope must be rejected");
        } catch (QrPayload.QrPayloadException e) {
            assertTrue(e.getMessage().contains("both"));
        }
    }

    @Test
    public void neitherOriginIsRejected() {
        try {
            QrPayload.parse("{\"v\":1,\"token\":\"example-monitor-token\"}");
            fail("envelope without an origin field must be rejected");
        } catch (QrPayload.QrPayloadException e) {
            assertTrue(e.getMessage().contains("neither"));
        }
    }

    @Test
    public void nonHttpsAndMalformedOriginsAreRejected() {
        String[] badOrigins = {
            "http://192.0.2.10:8095",
            "https://192.0.2.10:8095/path",
            "https://192.0.2.10:8095?x=1",
            "https://",
            "https://bad host",
            "wss://relay.example.invalid",
            "https://host:abc",
            "https://host:",
            "https://host:0",
        };
        for (String origin : badOrigins) {
            try {
                QrPayload.parse("{\"v\":1,\"server\":\"" + origin
                        + "\",\"token\":\"example-monitor-token\"}");
                fail("origin must be rejected: " + origin);
            } catch (QrPayload.QrPayloadException expected) {
                // expected
            }
        }
    }

    @Test
    public void invalidTokensAreRejected() {
        String[] badTokens = {
            "",
            "has space",
            "line\nbreak",
            "non\u00a0ascii",
        };
        for (String token : badTokens) {
            try {
                QrPayload.parse("{\"v\":1,\"server\":\"https://192.0.2.10\","
                        + "\"token\":\"" + token + "\"}");
                fail("token must be rejected: " + token);
            } catch (QrPayload.QrPayloadException expected) {
                // expected
            }
        }
    }

    @Test
    public void invalidHeaderNamesAreRejected() {
        String[] badHeaders = {
            "",
            "X-Hub Relay",
            "X-Hub:Relay",
            "X-Hub-Relay/1",
            "X-Hub-Relay\r\nX-Inject: 1",
        };
        for (String header : badHeaders) {
            try {
                QrPayload.parse("{\"v\":1,\"relay\":\"https://relay.example.invalid\","
                        + "\"token\":\"example-monitor-token\","
                        + "\"header\":\"" + header + "\"}");
                fail("header name must be rejected: " + header);
            } catch (QrPayload.QrPayloadException expected) {
                // expected
            }
        }
    }

    @Test
    public void relayRequiresHeader() {
        try {
            QrPayload.parse("{\"v\":1,\"relay\":\"https://relay.example.invalid\","
                    + "\"token\":\"example-monitor-token\"}");
            fail("relay envelope without header must be rejected");
        } catch (QrPayload.QrPayloadException e) {
            assertTrue(e.getMessage().contains("header"));
        }
    }

    @Test
    public void manualEntryDirectTupleUsesSameEnvelopeShape() throws Exception {
        QrPayload p = QrPayload.manual(QrPayload.Kind.DIRECT,
                "https://192.0.2.10:8095", "example-monitor-token", null);
        assertEquals(QrPayload.Kind.DIRECT, p.kind());
        assertEquals("https://192.0.2.10:8095", p.origin());
        assertEquals("example-monitor-token", p.token());
        assertNull(p.headerName());

        // The header field is ignored for the LAN shape (no header in it).
        QrPayload p2 = QrPayload.manual(QrPayload.Kind.DIRECT,
                "https://192.0.2.10", "example-monitor-token", "X-Ignored");
        assertEquals(QrPayload.Kind.DIRECT, p2.kind());
        assertNull(p2.headerName());
    }

    @Test
    public void manualEntryRelayTupleRequiresHeader() throws Exception {
        QrPayload p = QrPayload.manual(QrPayload.Kind.RELAY,
                "https://relay.example.invalid", "example-monitor-token", "X-Hub-Relay");
        assertEquals(QrPayload.Kind.RELAY, p.kind());
        assertEquals("https://relay.example.invalid", p.origin());
        assertEquals("example-monitor-token", p.token());
        assertEquals("X-Hub-Relay", p.headerName());

        try {
            QrPayload.manual(QrPayload.Kind.RELAY,
                    "https://relay.example.invalid", "example-monitor-token", "");
            fail("manual relay entry without header must fail");
        } catch (QrPayload.QrPayloadException expected) {
            // expected
        }
    }

    @Test
    public void manualEntryRejectsBadFieldsLikeTheQr() {
        try {
            QrPayload.manual(QrPayload.Kind.DIRECT, "http://192.0.2.10", "tok", null);
            fail("manual entry must apply the same origin rule");
        } catch (QrPayload.QrPayloadException expected) {
            // expected
        }
        try {
            QrPayload.manual(QrPayload.Kind.DIRECT, "https://192.0.2.10", "bad token", null);
            fail("manual entry must apply the same token rule");
        } catch (QrPayload.QrPayloadException expected) {
            // expected
        }
        try {
            QrPayload.manual(null, "https://192.0.2.10", "tok", null);
            fail("null kind must fail");
        } catch (QrPayload.QrPayloadException expected) {
            // expected
        }
    }

    @Test
    public void toStringMasksTheToken() throws Exception {
        QrPayload p = QrPayload.parse(LAN_JSON);
        String text = p.toString();
        assertFalse(text.contains("example-monitor-token"));
        assertTrue(text.contains("****"));
        assertTrue(text.contains("https://192.0.2.10:8095"));
    }
}
