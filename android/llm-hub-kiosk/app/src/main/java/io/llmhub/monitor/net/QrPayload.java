package io.llmhub.monitor.net;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Provisioning QR payloads (§11.5, docs/API.md «Provisioning QR
 * payloads») and the manual-entry validation of §13.3.
 *
 * <p>Two envelope shapes, both version 1:</p>
 *
 * <pre>
 * LAN (direct): {"v":1,"server":"&lt;hub https origin&gt;","token":"&lt;monitor token&gt;"}
 * relay:        {"v":1,"relay":"&lt;relay https origin&gt;","token":"&lt;shared token&gt;",
 *                "header":"&lt;client header name&gt;"}
 * </pre>
 *
 * <p>The same envelope shape validates the manual-entry tuple (origin /
 * server, token, header name) of the settings form — the permanent
 * fallback for devices without a camera (§13.3, §13.10). One provisioning
 * QR serves both kiosk types, so unknown extra fields are accepted; an
 * envelope carrying BOTH {@code server} and {@code relay} is ambiguous
 * and rejected. An unknown {@code v} is a clear client-side error
 * (§11.5).</p>
 *
 * <p>The token is never logged and never shown in clear (§13.5):
 * {@link #toString()} masks it.</p>
 */
public final class QrPayload {

    /** The only payload version this app understands. */
    public static final int SUPPORTED_VERSION = 1;

    /** Which profile the payload provisions. */
    public enum Kind { DIRECT, RELAY }

    /** Raised for every invalid envelope; the message states the reason. */
    public static class QrPayloadException extends Exception {
        public QrPayloadException(String message) {
            super(message);
        }
    }

    /** Longest accepted token / origin, characters. */
    static final int MAX_TOKEN_LENGTH = 4096;
    static final int MAX_ORIGIN_LENGTH = 253;

    private final Kind kind;
    private final String origin;
    private final String token;
    private final String headerName; // null for DIRECT

    private QrPayload(Kind kind, String origin, String token, String headerName) {
        this.kind = kind;
        this.origin = origin;
        this.token = token;
        this.headerName = headerName;
    }

    /** Which profile this payload provisions. */
    public Kind kind() {
        return kind;
    }

    /** The HTTPS origin: the hub's (DIRECT) or the relay's (RELAY). */
    public String origin() {
        return origin;
    }

    /** The monitor token value — never log, never render in clear. */
    public String token() {
        return token;
    }

    /** The client header name (RELAY only; null for DIRECT). */
    public String headerName() {
        return headerName;
    }

    @Override
    public String toString() {
        // The token is masked here and everywhere else (§13.5).
        return "QrPayload{kind=" + kind + ", origin=" + origin
                + ", token=****, header=" + headerName + "}";
    }

    /**
     * Parse and validate a scanned payload string.
     *
     * @throws QrPayloadException with a clear reason for every invalid
     *         envelope, including an unknown {@code v}.
     */
    public static QrPayload parse(String json) throws QrPayloadException {
        if (json == null) {
            throw new QrPayloadException("payload is null");
        }
        JSONObject obj;
        try {
            obj = new JSONObject(json);
        } catch (JSONException e) {
            throw new QrPayloadException("payload is not a JSON object: " + e.getMessage());
        }

        // The version field: present, integer, known.
        if (!obj.has("v")) {
            throw new QrPayloadException("payload has no \"v\" version field");
        }
        int v;
        try {
            v = obj.getInt("v");
        } catch (JSONException e) {
            throw new QrPayloadException("payload \"v\" is not an integer");
        }
        if (v != SUPPORTED_VERSION) {
            throw new QrPayloadException("unsupported QR payload version: " + v
                    + " (this app supports v" + SUPPORTED_VERSION + ")");
        }

        boolean hasServer = obj.has("server");
        boolean hasRelay = obj.has("relay");
        if (hasServer && hasRelay) {
            throw new QrPayloadException("payload carries both \"server\" and \"relay\"; "
                    + "an envelope is either LAN or relay, never both");
        }

        if (hasServer) {
            // LAN envelope.
            String server = requireString(obj, "server");
            String token = requireToken(obj);
            validateOrigin(server, "server");
            return new QrPayload(Kind.DIRECT, server, token, null);
        }
        if (hasRelay) {
            // Relay envelope.
            String relay = requireString(obj, "relay");
            String token = requireToken(obj);
            String header = requireHeaderName(obj);
            validateOrigin(relay, "relay");
            return new QrPayload(Kind.RELAY, relay, token, header);
        }
        throw new QrPayloadException("payload has neither \"server\" (LAN) nor \"relay\" "
                + "(relay) origin field");
    }

    /**
     * Validate the manual-entry tuple of the settings form (§13.3) against
     * the same envelope shape as the QR payloads: builds the envelope and
     * runs it through {@link #parse}, so the form can never accept what a
     * scanned QR would be rejected for.
     *
     * @param kind       which profile the operator is entering
     * @param origin     the origin/server field of the form
     * @param token      the token field of the form
     * @param headerName the header-name field — required for RELAY,
     *                   ignored for DIRECT (the LAN envelope has none)
     */
    public static QrPayload manual(Kind kind, String origin, String token, String headerName)
            throws QrPayloadException {
        if (kind == null) {
            throw new QrPayloadException("profile kind is null");
        }
        JSONObject obj = new JSONObject();
        try {
            obj.put("v", SUPPORTED_VERSION);
            obj.put(kind == Kind.DIRECT ? "server" : "relay", origin == null ? "" : origin);
            obj.put("token", token == null ? "" : token);
            if (kind == Kind.RELAY) {
                obj.put("header", headerName == null ? "" : headerName);
            }
        } catch (JSONException e) {
            throw new QrPayloadException("manual entry could not be encoded: " + e.getMessage());
        }
        return parse(obj.toString());
    }

    // ---- field validators -------------------------------------------------

    private static String requireString(JSONObject obj, String field) throws QrPayloadException {
        Object raw;
        try {
            raw = obj.get(field);
        } catch (JSONException e) {
            throw new QrPayloadException("payload field \"" + field + "\" is missing");
        }
        if (!(raw instanceof String)) {
            throw new QrPayloadException("payload field \"" + field + "\" is not a string");
        }
        String value = (String) raw;
        if (value.isEmpty()) {
            throw new QrPayloadException("payload field \"" + field + "\" is empty");
        }
        return value;
    }

    /**
     * The token must be header-safe: non-empty, printable ASCII without
     * spaces (it travels as the Bearer value and as the relay client
     * header value, §11.4), within the length bound.
     */
    private static String requireToken(JSONObject obj) throws QrPayloadException {
        String token = requireString(obj, "token");
        if (token.length() > MAX_TOKEN_LENGTH) {
            throw new QrPayloadException("payload token is too long");
        }
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            if (ch < 0x21 || ch > 0x7E) {
                throw new QrPayloadException("payload token contains a character that is not "
                        + "printable ASCII (position " + i + ")");
            }
        }
        return token;
    }

    /**
     * The client header name must be a valid HTTP token (RFC 7230
     * tchar), non-empty.
     */
    private static String requireHeaderName(JSONObject obj) throws QrPayloadException {
        String header = requireString(obj, "header");
        if (header.length() > 128) {
            throw new QrPayloadException("payload header name is too long");
        }
        for (int i = 0; i < header.length(); i++) {
            if (!isTchar(header.charAt(i))) {
                throw new QrPayloadException("payload header name contains an invalid character "
                        + "(position " + i + ")");
            }
        }
        return header;
    }

    private static boolean isTchar(char ch) {
        if (ch >= 'A' && ch <= 'Z') return true;
        if (ch >= 'a' && ch <= 'z') return true;
        if (ch >= '0' && ch <= '9') return true;
        return "!#$%&'*+-.^_`|~".indexOf(ch) >= 0;
    }

    /**
     * The shared origin rule (§13.5 URL validator, §11.5 envelopes):
     * {@code https://host[:port]} — nothing else. Delegates to
     * {@link ApiClient#validateHttpsOrigin} so the envelope validation and
     * the request-time validation are one rule.
     */
    static void validateOrigin(String origin, String field) throws QrPayloadException {
        if (origin.length() > MAX_ORIGIN_LENGTH) {
            throw new QrPayloadException("payload " + field + " is too long");
        }
        try {
            ApiClient.validateHttpsOrigin(origin, field);
        } catch (IllegalArgumentException e) {
            throw new QrPayloadException(e.getMessage());
        }
    }
}
