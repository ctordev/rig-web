package io.llmhub.monitor.net;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

/**
 * The HTTPS client of the monitor API (docs/API.md; plan §17.12 step 3).
 *
 * <ul>
 *   <li>Base-URL profiles: DIRECT (the hub origin) and RELAY (the relay
 *       origin), both validated HTTPS origins (§13.5 URL validator).</li>
 *   <li>TLS 1.2+ on every connection (§13.5): the DIRECT profile pins the
 *       hub's own CA — imported once through settings, stored as PEM in
 *       private storage; the RELAY profile uses the Android system trust
 *       store (§11.4: the deployed relay presents a publicly trusted
 *       chain).</li>
 *   <li>The monitor token travels as {@code Authorization: Bearer} on
 *       every request, both profiles (§13.5); the client header from the
 *       QR is sent on relay-origin requests ONLY (§11.7) and carries the
 *       shared token value (§11.4).</li>
 *   <li>JSON parsing with org.json — the framework library (§13.2).</li>
 * </ul>
 *
 * <p>The credential-header policy and the origin validator are pure
 * static helpers so the JVM tests exercise them without a device.</p>
 */
public final class ApiClient {

    /** Which profile a request goes through. */
    public enum ProfileKind { DIRECT, RELAY }

    /** A non-2xx answer of the monitor API; carries the error envelope. */
    public static class ApiException extends Exception {
        public final int statusCode;
        /** The "error" code of the envelope, or null when unparseable. */
        public final String errorCode;
        /** The raw response body, truncated. */
        public final String body;

        ApiException(int statusCode, String errorCode, String body) {
            super("HTTP " + statusCode + (errorCode != null ? " " + errorCode : "")
                    + (body.isEmpty() ? "" : ": " + abbreviate(body)));
            this.statusCode = statusCode;
            this.errorCode = errorCode;
            this.body = body;
        }
    }

    /** A configuration problem: bad origin, missing CA, bad token. */
    public static class ApiClientException extends Exception {
        public ApiClientException(String message) {
            super(message);
        }
    }

    /** Connect timeout, milliseconds. */
    static final int CONNECT_TIMEOUT_MS = 10000;
    /** Read timeout, milliseconds (the SSE stream heartbeats every 2 s). */
    static final int READ_TIMEOUT_MS = 30000;
    /** Client identifier sent on every request. */
    static final String CLIENT_ID = "llm-hub-monitor";
    // Per-endpoint response body caps (the E-5 F2 pattern of the
    // rig-web kiosk's RigClient): the old single uncapped read let one
    // body occupy the whole heap. The caps are endpoint-tight and
    // enforced BEFORE each chunk is appended (refuse-before-accumulate:
    // a body above the cap fails with an IOException, never a silent
    // truncation — the only truncation left is the best-effort error
    // body of {@link #errorFor}, which asks for it explicitly). Small
    // endpoints (state/version replies) carry kilobytes in practice, so
    // 1M chars is 10-100x headroom; the history endpoint answers up to
    // the server ring size (4500 points, hub usage ring), a few MB at
    // the largest window, so its cap keeps a generous headroom while
    // still bounding the heap.
    /** Cap for the small endpoints (state, version manifest). */
    static final int MAX_BODY_CHARS_SMALL = 1024 * 1024;
    /** Cap for the history endpoint (the large JSON answer). */
    static final int MAX_BODY_CHARS_HISTORY = 8 * 1024 * 1024;

    private final String directBaseUrl;
    private final String relayBaseUrl;
    private final String relayHeaderName; // from the QR (§11.5); null until provisioned
    private final String directCaPem;     // PEM of the hub CA (§13.5); null until imported
    private volatile String token;        // re-provisionable at runtime (QR rescan)

    public ApiClient(String directBaseUrl, String relayBaseUrl, String relayHeaderName,
                     String token, String directCaPem) throws ApiClientException {
        // The two profiles are provisioned independently (a LAN QR and a
        // relay QR, or the manual-entry form), so either origin may still
        // be unprovisioned (null or empty) until the user adds it; the
        // request path rejects an unprovisioned profile with a clear
        // error instead of failing the whole client at construction.
        this.directBaseUrl = validateOptionalOrigin(directBaseUrl, "direct base URL");
        this.relayBaseUrl = validateOptionalOrigin(relayBaseUrl, "relay base URL");
        this.relayHeaderName = relayHeaderName;
        this.directCaPem = directCaPem;
        setToken(token);
    }

    private static String validateOptionalOrigin(String origin, String field)
            throws ApiClientException {
        if (origin == null || origin.isEmpty()) {
            return null;
        }
        try {
            validateHttpsOrigin(origin, field);
        } catch (IllegalArgumentException e) {
            throw new ApiClientException(e.getMessage());
        }
        return origin;
    }

    /**
     * Set the monitor token (provisioning or re-provisioning). The token
     * is never logged and never exposed by a getter (§13.5).
     */
    public void setToken(String newToken) throws ApiClientException {
        if (newToken == null || newToken.isEmpty()) {
            throw new ApiClientException("monitor token is empty");
        }
        for (int i = 0; i < newToken.length(); i++) {
            char ch = newToken.charAt(i);
            if (ch < 0x21 || ch > 0x7E) {
                throw new ApiClientException("monitor token contains a character that is not "
                        + "printable ASCII");
            }
        }
        this.token = newToken;
    }

    // ---- endpoints (docs/API.md) -------------------------------------------

    /** GET /api/monitor/state — the raw JSON body. */
    public String getState(ProfileKind profile) throws Exception {
        return getString("/api/monitor/state", profile, "application/json",
                MAX_BODY_CHARS_SMALL);
    }

    /** GET /api/monitor/history?window_s=N — the raw JSON body. */
    public String getHistory(ProfileKind profile, int windowS) throws Exception {
        return getString("/api/monitor/history?window_s=" + windowS, profile,
                "application/json", MAX_BODY_CHARS_HISTORY);
    }

    /** GET /api/monitor/version — the self-update manifest, raw JSON body. */
    public String getVersionManifest(ProfileKind profile) throws Exception {
        return getString("/api/monitor/version", profile, "application/json",
                MAX_BODY_CHARS_SMALL);
    }

    /**
     * GET /api/monitor/events — the SSE stream body. The caller owns the
     * stream and must close it (closing releases the connection).
     */
    public InputStream openEventStream(ProfileKind profile) throws Exception {
        return openBody("/api/monitor/events", profile, "text/event-stream");
    }

    /** GET /api/monitor/apk — the APK body stream; the caller closes it. */
    public InputStream openApkStream(ProfileKind profile) throws Exception {
        return openBody("/api/monitor/apk", profile, "application/octet-stream");
    }

    /** GET a monitor path and return the body as a string (the SMALL cap). */
    public String getString(String pathAndQuery, ProfileKind profile, String accept)
            throws Exception {
        return getString(pathAndQuery, profile, accept, MAX_BODY_CHARS_SMALL);
    }

    /**
     * GET a monitor path, return the body as a string, refusing anything
     * above {@code maxChars} BEFORE the overflowing chunk is appended: a
     * body above the cap fails with a loud IOException (the caller's
     * degradation path), never a silent truncation.
     */
    public String getString(String pathAndQuery, ProfileKind profile, String accept,
                            int maxChars) throws Exception {
        HttpURLConnection conn = openGet(pathAndQuery, profile, accept);
        try {
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                throw errorFor(conn, status);
            }
            return readCapped(conn.getInputStream(), conn.getContentLength(),
                    maxChars);
        } finally {
            conn.disconnect();
        }
    }

    /**
     * Open a GET request on the given profile with the credential headers
     * and the profile TLS; the caller reads the body and disconnects.
     */
    public HttpURLConnection openGet(String pathAndQuery, ProfileKind profile, String accept)
            throws Exception {
        if (profile == null) {
            throw new ApiClientException("profile is null");
        }
        String baseUrl = profile == ProfileKind.DIRECT ? directBaseUrl : relayBaseUrl;
        if (baseUrl == null) {
            throw new ApiClientException((profile == ProfileKind.DIRECT ? "direct" : "relay")
                    + " profile is not configured yet");
        }
        if (profile == ProfileKind.RELAY
                && (relayHeaderName == null || relayHeaderName.isEmpty())) {
            throw new ApiClientException(
                    "relay profile has no client header name from the provisioning QR");
        }
        URL url = new URL(joinUrl(baseUrl, pathAndQuery));
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        if (!(conn instanceof HttpsURLConnection)) {
            conn.disconnect();
            throw new ApiClientException("monitor API requires HTTPS");
        }
        HttpsURLConnection https = (HttpsURLConnection) conn;
        https.setConnectTimeout(CONNECT_TIMEOUT_MS);
        https.setReadTimeout(READ_TIMEOUT_MS);
        https.setRequestMethod("GET");
        https.setRequestProperty("Accept", accept);
        https.setRequestProperty("User-Agent", CLIENT_ID);
        for (java.util.Map.Entry<String, String> header
                : authHeaders(token, relayHeaderName, profile == ProfileKind.RELAY).entrySet()) {
            https.setRequestProperty(header.getKey(), header.getValue());
        }
        https.setSSLSocketFactory(sslFactoryFor(profile));
        return https;
    }

    private InputStream openBody(String pathAndQuery, ProfileKind profile, String accept)
            throws Exception {
        HttpURLConnection conn = openGet(pathAndQuery, profile, accept);
        try {
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                throw errorFor(conn, status);
            }
            return conn.getInputStream();
        } catch (Exception | Error e) {
            conn.disconnect();
            throw e;
        }
    }

    private ApiException errorFor(HttpURLConnection conn, int status) throws IOException {
        String body = "";
        try {
            InputStream err = conn.getErrorStream();
            if (err != null) {
                body = readAll(err, 4096);
            }
        } catch (IOException ignored) {
            // The error body is best-effort; the status code stands.
        }
        String code = null;
        try {
            code = SnapshotParser.parseError(body).code;
        } catch (Exception ignored) {
            // Not the envelope — keep the status only.
        }
        return new ApiException(status, code, body);
    }

    // ---- credential headers (§13.5, §11.7) ---------------------------------

    /**
     * The credential headers: the monitor token as Bearer on every
     * request, both profiles; the client header from the QR on
     * relay-origin requests ONLY, carrying the shared token value (§11.4,
     * §11.7). Pure — the JVM tests assert the policy directly.
     */
    static java.util.Map<String, String> authHeaders(String currentToken,
                                                     String relayHeaderName,
                                                     boolean relayOrigin) {
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<String, String>();
        headers.put("Authorization", "Bearer " + currentToken);
        if (relayOrigin) {
            if (relayHeaderName == null || relayHeaderName.isEmpty()) {
                throw new IllegalStateException(
                        "relay profile without a client header name from the QR");
            }
            headers.put(relayHeaderName, currentToken);
        }
        return headers;
    }

    /** Join a validated origin (no trailing slash) with a path. */
    static String joinUrl(String baseUrl, String pathAndQuery) {
        if (!pathAndQuery.startsWith("/")) {
            throw new IllegalArgumentException("monitor path must start with '/'");
        }
        return baseUrl + pathAndQuery;
    }

    // ---- TLS (§13.5) --------------------------------------------------------

    /**
     * The socket factory of a profile: TLS 1.2+ (TLS 1.2 and, where the
     * platform supports it, TLS 1.3 — never SSLv3/TLS 1.0/TLS 1.1), with
     * the trust material of the profile — the imported hub CA for DIRECT,
     * the system trust store for RELAY (§11.4, §13.5).
     */
    SSLSocketFactory sslFactoryFor(ProfileKind profile) throws ApiClientException {
        TrustManager[] trustManagers;
        if (profile == ProfileKind.DIRECT) {
            if (directCaPem == null || directCaPem.isEmpty()) {
                throw new ApiClientException("direct profile: no CA imported yet "
                        + "(settings «Import CA», §13.3)");
            }
            trustManagers = trustManagersFromCaPem(directCaPem);
        } else {
            trustManagers = systemTrustManagers();
        }
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trustManagers, null);
            return new Tls12SocketFactory(context.getSocketFactory());
        } catch (Exception e) {
            throw new ApiClientException("TLS setup failed: " + e.getMessage());
        }
    }

    /**
     * The trust managers pinned to the imported hub CA: every PEM block of
     * the file becomes a trusted certificate (§13.5).
     */
    static TrustManager[] trustManagersFromCaPem(String pem) throws ApiClientException {
        List<X509Certificate> certs = parsePemCertificates(pem);
        if (certs.isEmpty()) {
            throw new ApiClientException("no certificate found in the imported CA file");
        }
        try {
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, null);
            for (int i = 0; i < certs.size(); i++) {
                keyStore.setCertificateEntry("hub-ca-" + i, certs.get(i));
            }
            String algorithm = TrustManagerFactory.getDefaultAlgorithm();
            TrustManagerFactory factory = TrustManagerFactory.getInstance(algorithm);
            factory.init(keyStore);
            return factory.getTrustManagers();
        } catch (Exception e) {
            throw new ApiClientException("the imported CA could not be loaded: " + e.getMessage());
        }
    }

    /** The Android system trust store (§11.4: the relay is publicly trusted). */
    static TrustManager[] systemTrustManagers() throws ApiClientException {
        try {
            String algorithm = TrustManagerFactory.getDefaultAlgorithm();
            TrustManagerFactory factory = TrustManagerFactory.getInstance(algorithm);
            factory.init((KeyStore) null);
            return factory.getTrustManagers();
        } catch (Exception e) {
            throw new ApiClientException("system trust setup failed: " + e.getMessage());
        }
    }

    /** Parse every «-----BEGIN CERTIFICATE-----» block of a PEM file. */
    static List<X509Certificate> parsePemCertificates(String pem) throws ApiClientException {
        List<X509Certificate> certs = new ArrayList<X509Certificate>();
        CertificateFactory factory;
        try {
            factory = CertificateFactory.getInstance("X.509");
        } catch (Exception e) {
            throw new ApiClientException("X.509 factory unavailable: " + e.getMessage());
        }
        String[] lines = pem.split("\n");
        StringBuilder base64 = new StringBuilder();
        boolean inBlock = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("-----BEGIN CERTIFICATE-----")) {
                inBlock = true;
                base64.setLength(0);
            } else if (trimmed.startsWith("-----END CERTIFICATE-----")) {
                if (!inBlock) {
                    throw new ApiClientException("PEM END marker without BEGIN marker");
                }
                inBlock = false;
                byte[] der = base64Decode(base64.toString());
                try {
                    X509Certificate cert = (X509Certificate) factory.generateCertificate(
                            new java.io.ByteArrayInputStream(der));
                    certs.add(cert);
                } catch (Exception e) {
                    throw new ApiClientException("a PEM block is not a valid X.509 certificate: "
                            + e.getMessage());
                }
            } else if (inBlock) {
                base64.append(trimmed);
            }
        }
        if (inBlock) {
            throw new ApiClientException("PEM block without END marker");
        }
        return certs;
    }

    /** Minimal strict Base64 decoder (the runtime uses no android.util.Base64). */
    static byte[] base64Decode(String data) throws ApiClientException {
        final String ALPHABET =
                "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        int[] table = new int[128];
        for (int i = 0; i < table.length; i++) {
            table[i] = -1;
        }
        for (int i = 0; i < ALPHABET.length(); i++) {
            table[ALPHABET.charAt(i)] = i;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length() / 4 * 3 + 3);
        int buffer = 0;
        int bits = 0;
        for (int i = 0; i < data.length(); i++) {
            char ch = data.charAt(i);
            if (ch == '\n' || ch == '\r' || ch == ' ' || ch == '\t') {
                continue;
            }
            if (ch == '=') {
                // Padding ends the Base64 body; the remaining < 8 bits
                // are discarded (never counted as six more zero bits).
                break;
            }
            int value;
            if (ch < 128 && table[ch] >= 0) {
                value = table[ch];
            } else {
                throw new ApiClientException("invalid Base64 character in the CA file");
            }
            buffer = (buffer << 6) | value;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    /**
     * Wraps a socket factory so every socket speaks TLS 1.2+ only
     * (§13.5): TLSv1.2 is mandatory, TLSv1.3 is kept when the platform
     * supports it; SSLv3, TLSv1 and TLSv1.1 are never enabled.
     */
    static final class Tls12SocketFactory extends SSLSocketFactory {
        private static final String[] REQUIRED_PROTOCOLS = {"TLSv1.2"};
        private final SSLSocketFactory delegate;

        Tls12SocketFactory(SSLSocketFactory delegate) {
            this.delegate = delegate;
        }

        /**
         * The protocols to enable on a socket given the platform's
         * supported set: every supported TLSv1.2/TLSv1.3 protocol, never
         * anything older. Pure so the JVM tests assert the policy.
         */
        static String[] selectProtocols(String[] supported) {
            java.util.List<String> selected = new java.util.ArrayList<String>();
            if (supported != null) {
                for (String protocol : supported) {
                    if ("TLSv1.2".equals(protocol) || "TLSv1.3".equals(protocol)) {
                        selected.add(protocol);
                    }
                }
            }
            if (selected.isEmpty()) {
                return REQUIRED_PROTOCOLS.clone();
            }
            return selected.toArray(new String[0]);
        }

        private static SSLSocket enforce(SSLSocket socket) {
            socket.setEnabledProtocols(selectProtocols(socket.getSupportedProtocols()));
            return socket;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public java.net.Socket createSocket() throws IOException {
            return enforce((SSLSocket) delegate.createSocket());
        }

        @Override
        public java.net.Socket createSocket(String host, int port) throws IOException {
            return enforce((SSLSocket) delegate.createSocket(host, port));
        }

        @Override
        public java.net.Socket createSocket(String host, int port,
                                            java.net.InetAddress localHost, int localPort)
                throws IOException {
            return enforce((SSLSocket) delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public java.net.Socket createSocket(java.net.InetAddress host, int port)
                throws IOException {
            return enforce((SSLSocket) delegate.createSocket(host, port));
        }

        @Override
        public java.net.Socket createSocket(java.net.InetAddress address, int port,
                                            java.net.InetAddress localAddress, int localPort)
                throws IOException {
            return enforce((SSLSocket) delegate.createSocket(address, port,
                    localAddress, localPort));
        }

        @Override
        public java.net.Socket createSocket(java.net.Socket s, String host, int port,
                                            boolean autoClose) throws IOException {
            return enforce((SSLSocket) delegate.createSocket(s, host, port, autoClose));
        }
    }

    // ---- URL validator (§13.5) ----------------------------------------------

    /**
     * The shared HTTPS-origin rule: {@code https://host[:port]} — nothing
     * else. Used by the envelope validation (QrPayload) and by the
     * request-time configuration of this client, so both are one rule.
     *
     * @throws IllegalArgumentException with a clear message when the origin
     *         is not a bare HTTPS origin
     */
    static void validateHttpsOrigin(String origin, String field) {
        if (origin == null || origin.isEmpty()) {
            throw new IllegalArgumentException(field + " is empty");
        }
        if (!origin.startsWith("https://")) {
            throw new IllegalArgumentException(field
                    + " must be an https:// origin (TLS 1.2+ only, §13.5)");
        }
        String rest = origin.substring("https://".length());
        if (rest.isEmpty()) {
            throw new IllegalArgumentException(field + " has no host");
        }
        // host[:port] — host characters only, one optional port.
        int colon = rest.indexOf(':');
        String host = colon < 0 ? rest : rest.substring(0, colon);
        String port = colon < 0 ? null : rest.substring(colon + 1);
        if (host.isEmpty()) {
            throw new IllegalArgumentException(field + " has no host");
        }
        for (int i = 0; i < host.length(); i++) {
            char ch = host.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '.' || ch == '-' || ch == '_';
            if (!ok) {
                throw new IllegalArgumentException(field
                        + " contains an invalid host character at position " + i
                        + " (an origin carries host and port only, no path)");
            }
        }
        if (port != null) {
            if (port.isEmpty() || port.length() > 5) {
                throw new IllegalArgumentException(field + " has an invalid port");
            }
            for (int i = 0; i < port.length(); i++) {
                char ch = port.charAt(i);
                if (ch < '0' || ch > '9') {
                    throw new IllegalArgumentException(field + " has a non-numeric port");
                }
            }
            if (port.charAt(0) == '0') {
                throw new IllegalArgumentException(field + " has a port with a leading zero");
            }
        }
    }

    /**
     * Reads a UTF-8 response body, refusing anything above
     * {@code maxChars} BEFORE the overflowing chunk is appended
     * (refuse-before-accumulate, the rig-web kiosk RigClient pattern):
     * a body above the cap throws a loud IOException instead of being
     * truncated. When the Content-Length header is known and fits under
     * the cap, the buffer is pre-sized to it so the body transits in one
     * allocation; a lying or oversized Content-Length never triggers the
     * big allocation — the incremental counter refuses the body instead.
     */
    private static String readCapped(InputStream in, int contentLength,
                                     int maxChars) throws IOException {
        BufferedReader r =
                new BufferedReader(new InputStreamReader(in, "UTF-8"));
        try {
            int initial = 1024;
            if (contentLength > 0 && contentLength <= maxChars) {
                initial = Math.min(contentLength + 64, maxChars);
            }
            StringBuilder sb = new StringBuilder(initial);
            char[] buf = new char[4096];
            int n;
            int total = 0;
            while ((n = r.read(buf)) >= 0) {
                int next = total + n;
                if (next > maxChars) {
                    throw new IOException("response body exceeds "
                            + maxChars + " chars");
                }
                total = next;
                sb.append(buf, 0, n);
            }
            return sb.toString();
        } finally {
            r.close();
        }
    }

    /**
     * Reads a body with a hard BYTE truncation at {@code limit} — only
     * for callers that explicitly want a truncated read (the
     * best-effort error body of {@link #errorFor}). Success bodies go
     * through {@link #readCapped}, which refuses instead of truncating.
     */
    private static String readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (limit > 0 && out.size() + n > limit) {
                n = limit - out.size();
                if (n <= 0) {
                    break;
                }
            }
            out.write(buf, 0, n);
            if (limit > 0 && out.size() >= limit) {
                break;
            }
        }
        return out.toString("UTF-8");
    }

    private static String abbreviate(String body) {
        return body.length() <= 120 ? body : body.substring(0, 120) + "...";
    }
}
