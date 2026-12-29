package io.llmhub.monitor.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.Test;

/**
 * ApiClient: URL validator, credential-header policy (§11.7), TLS 1.2+
 * protocol policy and PEM/private-CA trust (§13.5; plan §17.12 step 3/10).
 */
public class ApiClientTest {

    /** A test-only self-signed certificate (CN=llm-hub test CA; fake). */
    static final String TEST_CA_PEM = ""
            + "-----BEGIN CERTIFICATE-----\n"
            + "MIIDFTCCAf2gAwIBAgIUSoHZPtqcW3tjqo9ARxaj44fhencwDQYJKoZIhvcNAQEL\n"
            + "BQAwGjEYMBYGA1UEAwwPbGxtLWh1YiB0ZXN0IENBMB4XDTI2MTIyOTE5MDcwOVoX\n"
            + "DTM2MTIyNjE5MDcwOVowGjEYMBYGA1UEAwwPbGxtLWh1YiB0ZXN0IENBMIIBIjAN\n"
            + "BgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAmiAdACE+oybbDsWmVvqxnuWYuXmH\n"
            + "5fitrGQFau4dcXpkikTSRskNxje1Nb4GoMTKJDPJSi0Uu9mSWUppWV2yGBNuklXZ\n"
            + "3jUe+XQ5qWDKADMVb7dHu1pOT6Cb9lGTCVo+YG0UqMJspPNgf7eecti2GnEJGRIa\n"
            + "Qq2iV6ujfvjfGXJCFYBdjqSN1KpGF4FiAUrfseG/poJ0bJ7bFKBGh+YxYCWgmHjX\n"
            + "GMCQZ/fxIq89zu3uuXAmoKcxAkqx72d9OhjimyqCrYgzbPiW/JFIcGHqXkQ9Sbuo\n"
            + "LGT2cmWtV+ED3+SDISw0GvPXxRtrziFlgwetQHNPV1XQLSHL3Ng52PvzIQIDAQAB\n"
            + "o1MwUTAdBgNVHQ4EFgQU9vR/SSD33FEIT0ud1aJ97QE54sMwHwYDVR0jBBgwFoAU\n"
            + "9vR/SSD33FEIT0ud1aJ97QE54sMwDwYDVR0TAQH/BAUwAwEB/zANBgkqhkiG9w0B\n"
            + "AQsFAAOCAQEAmc0J5XfaI7YS8mY9EJJDygE00v5nKafk4HIgCrMcnjDbuSsG3hN1\n"
            + "1a0bSxzltMMq8Wpq/SfvCWXFvl4OaFUhgYf7fyVECtOLUcqUoELmQQKnfF9nDZdZ\n"
            + "0Iq9DOES1kObghxjHLoHviClVnTwmtJsrJ2rr0b4tKdGAcRrB83hDnJTxTZ30fRu\n"
            + "hjshumH7/yPrpyjDiX7kalALvNwtpBo6WhubaF0kQbgFgHhv7V2O8+LVrd3VxueU\n"
            + "LDA7cLd72m8qye9OwlzyKRRH/zLbO0IrQzk8AboTAQk6gpXsiVoxhwSxI0+RbcPE\n"
            + "TBCp3gvtfeBY74/2mzzRorSMPkRCWLjfxw==\n"
            + "-----END CERTIFICATE-----\n";

    @Test
    public void httpsOriginValidatorAcceptsBareOrigins() {
        ApiClient.validateHttpsOrigin("https://192.0.2.10:8095", "server");
        ApiClient.validateHttpsOrigin("https://relay.example.invalid", "relay");
        ApiClient.validateHttpsOrigin("https://hub.example.invalid:443", "server");
        ApiClient.validateHttpsOrigin("https://localhost:8095", "server");
    }

    @Test
    public void httpsOriginValidatorRejectsEverythingElse() {
        String[] bad = {
            "",
            "http://192.0.2.10:8095",
            "wss://relay.example.invalid",
            "https://",
            "https://host/path",
            "https://host?q=1",
            "https://host#frag",
            "https://bad host",
            "https://host:abc",
            "https://host:",
            "https://host:0123",
            "https://host:123456",
            "https://user:pass@host",
        };
        for (String origin : bad) {
            try {
                ApiClient.validateHttpsOrigin(origin, "test origin");
                fail("origin must be rejected: " + origin);
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }
    }

    @Test
    public void constructorValidatesOriginAndToken() throws Exception {
        // Either profile may still be unprovisioned (null or empty).
        ApiClient unprovisioned = new ApiClient(null, "", null, "example-token", null);
        assertNotNull(unprovisioned);

        try {
            new ApiClient("http://192.0.2.10", null, null, "example-token", null);
            fail("a non-HTTPS direct origin must fail at construction");
        } catch (ApiClient.ApiClientException expected) {
            assertTrue(expected.getMessage().contains("https://"));
        }
        try {
            new ApiClient(null, "wss://relay.example.invalid", null, "example-token", null);
            fail("a non-HTTPS relay origin must fail at construction");
        } catch (ApiClient.ApiClientException expected) {
            // expected
        }
        try {
            new ApiClient(null, null, null, "", null);
            fail("empty token must fail");
        } catch (ApiClient.ApiClientException expected) {
            // expected
        }
        try {
            new ApiClient(null, null, null, "token with space", null);
            fail("non-header-safe token must fail");
        } catch (ApiClient.ApiClientException expected) {
            // expected
        }
    }

    @Test
    public void authHeadersDirectCarriesBearerOnly() {
        Map<String, String> direct = ApiClient.authHeaders("secret-token", "X-Hub-Relay", false);
        assertEquals(1, direct.size());
        assertEquals("Bearer secret-token", direct.get("Authorization"));
        assertFalse(direct.containsKey("X-Hub-Relay"));
    }

    @Test
    public void authHeadersRelayCarriesBearerAndClientHeader() {
        Map<String, String> relay = ApiClient.authHeaders("secret-token", "X-Hub-Relay", true);
        assertEquals(2, relay.size());
        assertEquals("Bearer secret-token", relay.get("Authorization"));
        assertEquals("secret-token", relay.get("X-Hub-Relay"));
    }

    @Test
    public void authHeadersRelayWithoutHeaderNameFails() {
        try {
            ApiClient.authHeaders("secret-token", null, true);
            fail("relay request without a client header name must fail");
        } catch (IllegalStateException expected) {
            // expected
        }
        try {
            ApiClient.authHeaders("secret-token", "", true);
            fail("relay request with an empty client header name must fail");
        } catch (IllegalStateException expected) {
            // expected
        }
    }

    @Test
    public void joinUrlRequiresAbsoluteMonitorPath() {
        assertEquals("https://host:8095/api/monitor/state",
                ApiClient.joinUrl("https://host:8095", "/api/monitor/state"));
        try {
            ApiClient.joinUrl("https://host:8095", "api/monitor/state");
            fail("a path without a leading slash must fail");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void selectProtocolsKeepsOnlyTls12And13() {
        String[] selected = ApiClient.Tls12SocketFactory.selectProtocols(
                new String[]{"SSLv3", "TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3"});
        assertArrayEquals(new String[]{"TLSv1.2", "TLSv1.3"}, selected);

        // A platform with only TLSv1.2 selectable still gets TLSv1.2.
        assertArrayEquals(new String[]{"TLSv1.2"},
                ApiClient.Tls12SocketFactory.selectProtocols(new String[]{"TLSv1.2"}));

        // A platform advertising only old protocols falls back to mandatory 1.2.
        assertArrayEquals(new String[]{"TLSv1.2"},
                ApiClient.Tls12SocketFactory.selectProtocols(new String[]{"SSLv3", "TLSv1"}));
    }

    @Test
    public void parsePemCertificatesReadsTheTestCa() throws Exception {
        List<X509Certificate> certs = ApiClient.parsePemCertificates(TEST_CA_PEM);
        assertEquals(1, certs.size());
        X509Certificate cert = certs.get(0);
        assertTrue(cert.getSubjectX500Principal().getName().contains("llm-hub test CA"));
        assertNotNull(cert.getPublicKey());
    }

    @Test
    public void parsePemCertificatesRejectsBrokenPem() throws Exception {
        assertTrue(ApiClient.parsePemCertificates("not a pem file at all").isEmpty());
        try {
            ApiClient.trustManagersFromCaPem("no certificate here");
            fail("trust managers without any certificate must fail");
        } catch (ApiClient.ApiClientException expected) {
            assertTrue(expected.getMessage().contains("certificate"));
        }
        try {
            ApiClient.parsePemCertificates("-----BEGIN CERTIFICATE-----\nAAAA\n");
            fail("unterminated PEM block must fail");
        } catch (ApiClient.ApiClientException expected) {
            assertTrue(expected.getMessage().contains("END"));
        }
        try {
            ApiClient.parsePemCertificates("-----BEGIN CERTIFICATE-----\nAAAA\n"
                    + "-----END CERTIFICATE-----\n");
            fail("a PEM block that is not a certificate must fail");
        } catch (ApiClient.ApiClientException expected) {
            // expected
        }
    }

    @Test
    public void base64DecodeHandlesPaddingWithoutExtraBytes() throws Exception {
        // "TQ==" must decode to the single byte 0x4D.
        assertArrayEquals(new byte[]{0x4D}, ApiClient.base64Decode("TQ=="));
        // "TWE=" -> "Ma"
        assertArrayEquals(new byte[]{'M', 'a'}, ApiClient.base64Decode("TWE="));
        // "TWFu" -> "Man"
        assertArrayEquals(new byte[]{'M', 'a', 'n'}, ApiClient.base64Decode("TWFu"));
    }

    @Test
    public void trustManagersFromCaPemPinsTheCa() throws Exception {
        TrustManager[] tms = ApiClient.trustManagersFromCaPem(TEST_CA_PEM);
        assertTrue(tms.length > 0);
        boolean foundX509 = false;
        for (TrustManager tm : tms) {
            if (tm instanceof X509TrustManager) {
                foundX509 = true;
                X509Certificate[] issuers = ((X509TrustManager) tm).getAcceptedIssuers();
                assertEquals(1, issuers.length);
                assertTrue(issuers[0].getSubjectX500Principal().getName()
                        .contains("llm-hub test CA"));
            }
        }
        assertTrue(foundX509);
    }

    @Test
    public void sslFactoryRequiresCaForDirectAndSystemTrustForRelay() throws Exception {
        ApiClient noCa = new ApiClient("https://192.0.2.10:8095",
                "https://relay.example.invalid", "X-Hub-Relay", "example-token", null);
        try {
            noCa.sslFactoryFor(ApiClient.ProfileKind.DIRECT);
            fail("DIRECT without an imported CA must fail");
        } catch (ApiClient.ApiClientException expected) {
            assertTrue(expected.getMessage().contains("CA"));
        }
        assertNotNull(noCa.sslFactoryFor(ApiClient.ProfileKind.RELAY));

        ApiClient withCa = new ApiClient("https://192.0.2.10:8095",
                "https://relay.example.invalid", "X-Hub-Relay", "example-token", TEST_CA_PEM);
        assertNotNull(withCa.sslFactoryFor(ApiClient.ProfileKind.DIRECT));
        assertNotNull(withCa.sslFactoryFor(ApiClient.ProfileKind.RELAY));
    }
}
