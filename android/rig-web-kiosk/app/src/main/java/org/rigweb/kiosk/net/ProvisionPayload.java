package org.rigweb.kiosk.net;

/**
 * Strict parser for the kiosk provisioning QR payload (K13b, user
 * requirement 2026-12-26). The rig-web «Доступ» card encodes
 * {@code <origin>/#prov=<one-time code>} (web provisionUrl); the kiosk
 * scans it and exchanges the code for its device-account secret via
 * {@code POST <base>/api/auth/provision} (RigClient.provision). The
 * secret itself never travels in the QR.
 *
 * <p>Strictness is the security boundary:
 * <ul>
 * <li>the scheme MUST be the lowercase {@code https} — an {@code http://}
 *     payload is REFUSED, because the exchange answer carries the secret
 *     and a clear connection would leak it on the wire (the same rule
 *     the rest of the app follows: TLS is mandatory for the rig);</li>
 * <li>the base URL is the bare origin {@code scheme://host[:port]} — the
 *     default port stays implied (java.net.URL fills it in), and any
 *     path/query a QR happens to carry is dropped;</li>
 * <li>the code must use the {@code secrets.token_urlsafe} alphabet
 *     (A-Z a-z 0-9 - _), non-empty — anything else is a foreign QR.</li>
 * </ul>
 *
 * <p>Pure Java (no android classes, no third-party imports) so the JVM
 * tests exercise every branch off-device; the scan screen maps each
 * {@link Error} onto a localized message. Immutable: one instance per
 * parse, either parsed (baseUrl + code) or refused (error).
 */
public final class ProvisionPayload {

    /** The only accepted scheme prefix — lowercase https, nothing else. */
    private static final String HTTPS = "https://";

    /** Why a payload was refused; the scan screen maps each value to a
     *  localized message. */
    public enum Error {
        /** Null or blank payload. */
        EMPTY,
        /** The scheme is not lowercase https. http would carry the
         *  secret in clear; foreign schemes are not rig addresses. */
        NOT_HTTPS,
        /** The authority is unusable: empty host, userinfo, embedded
         *  whitespace or a non-numeric port. */
        MALFORMED_URL,
        /** The payload carries no #fragment at all. */
        NO_FRAGMENT,
        /** The fragment carries no prov= entry. */
        NO_CODE,
        /** The prov= value is empty or outside the token_urlsafe
         *  alphabet (A-Za-z0-9-_). */
        BAD_CODE
    }

    /** scheme://host[:port] — the exchange target and the persisted base
     *  URL ("" when refused). */
    public final String baseUrl;
    /** The one-time provision code ("" when refused). */
    public final String code;
    /** The refusal reason; null when the payload parsed. */
    public final Error error;

    private ProvisionPayload(String baseUrl, String code, Error error) {
        this.baseUrl = baseUrl;
        this.code = code;
        this.error = error;
    }

    /** True when the payload parsed into a base URL + code. */
    public boolean isParsed() {
        return error == null;
    }

    /** Parses a scanned QR payload; never throws (the scan screen only
     *  has to handle the answer). */
    public static ProvisionPayload parse(String raw) {
        if (raw == null) {
            return refused(Error.EMPTY);
        }
        String s = raw.trim();
        if (s.length() == 0) {
            return refused(Error.EMPTY);
        }
        // https first: a refused scheme is the security-relevant answer
        // (http would leak the secret), whatever else is wrong too
        if (!s.startsWith(HTTPS)) {
            return refused(Error.NOT_HTTPS);
        }
        // authority: up to the first '/', '?' or '#'
        String rest = s.substring(HTTPS.length());
        int cut = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                cut = i;
                break;
            }
        }
        String authority = rest.substring(0, cut);
        if (authority.indexOf('@') >= 0) {
            // userinfo never appears in a browser origin; refuse rather
            // than let a crafted QR smuggle credentials into the base
            return refused(Error.MALFORMED_URL);
        }
        // host[:port]; IPv6 literals keep their brackets, the port sits
        // after the closing one (a bare IPv6 origin has no port)
        String host;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0 || !isHexColon(authority, 1, close)) {
                return refused(Error.MALFORMED_URL);
            }
            String tail = authority.substring(close + 1);
            if (tail.length() == 0) {
                host = authority;
            } else if (tail.charAt(0) == ':' && isDigits(tail, 1)) {
                host = authority.substring(0, close + 1);
            } else {
                return refused(Error.MALFORMED_URL);
            }
        } else {
            int colon = authority.indexOf(':');
            if (colon >= 0) {
                String port = authority.substring(colon + 1);
                if (!isDigits(port, 0)) {
                    return refused(Error.MALFORMED_URL);
                }
                host = authority.substring(0, colon);
            } else {
                host = authority;
            }
        }
        if (host.length() == 0 || containsWhitespace(host)) {
            return refused(Error.MALFORMED_URL);
        }
        // the code lives in the #fragment: <origin>/#prov=<code>
        int hash = s.indexOf('#');
        if (hash < 0) {
            return refused(Error.NO_FRAGMENT);
        }
        String code = provisionCode(s.substring(hash + 1));
        if (code == null) {
            // distinguish "no prov= entry at all" from "an unusable one"
            return refused(hasProvEntry(s.substring(hash + 1))
                    ? Error.BAD_CODE : Error.NO_CODE);
        }
        return new ProvisionPayload(HTTPS + authority, code, null);
    }

    /** The prov= value of a fragment, or null when the fragment carries
     *  no prov entry or the value fails the charset check. The entry
     *  must start the fragment or follow an '&', exactly as the QR was
     *  written (a «xprov=» look-alike never counts). */
    private static String provisionCode(String fragment) {
        String entry = provEntry(fragment);
        if (entry == null) {
            return null;
        }
        String code = entry.substring("prov=".length());
        if (code.length() == 0 || !isTokenUrlsafe(code)) {
            return null;
        }
        return code;
    }

    /** True when the fragment carries a prov= entry (whatever its
     *  value) — separates NO_CODE from BAD_CODE for the error text. */
    private static boolean hasProvEntry(String fragment) {
        return provEntry(fragment) != null;
    }

    /** The raw «prov=...» entry of a fragment, or null. */
    private static String provEntry(String fragment) {
        int i = 0;
        while (i <= fragment.length()) {
            int amp = fragment.indexOf('&', i);
            String entry = amp < 0
                    ? fragment.substring(i)
                    : fragment.substring(i, amp);
            if (entry.startsWith("prov=")) {
                return entry;
            }
            if (amp < 0) {
                return null;
            }
            i = amp + 1;
        }
        return null;
    }

    /** The secrets.token_urlsafe alphabet: A-Z a-z 0-9 - _ (no '+', no
     *  '/', no '=' padding). */
    private static boolean isTokenUrlsafe(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** Digits-only check over [from, end); an empty range is false (an
     *  empty port is malformed). */
    private static boolean isDigits(String s, int from) {
        if (from >= s.length()) {
            return false;
        }
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /** Hex-colon check over [from, end): the characters an IPv6 literal
     *  may carry between its brackets (a foreign character means the
     *  authority is not an origin a browser could have produced). */
    private static boolean isHexColon(String s, int from, int end) {
        for (int i = from; i < end; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F')
                    || c == ':';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static ProvisionPayload refused(Error error) {
        return new ProvisionPayload("", "", error);
    }
}
