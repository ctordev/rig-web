package org.rigweb.kiosk.net;

import android.util.Log;

import java.io.IOException;
import java.util.List;

/**
 * The in-memory auth session of the kiosk's MUTATIONS (Auth + TLS
 * milestone, user decision 2026-12-26; the server contract is frozen in
 * android/rig-web-kiosk/docs/API.md «Мутации под авторизацией»): the device-account secret
 * (Prefs.KEY_AUTH_SECRET, handed out once by the rig-web UI) is exchanged
 * for the {@code rigweb_session} cookie via POST /api/auth/login, the
 * cookie is attached to every mutation POST, and a 401 answer triggers
 * exactly one silent re-login + retry.
 *
 * <p>Rules (frozen contract):
 * <ul>
 * <li>The cookie value IS the account secret (stateless model): a login
 *     answer without a usable Set-Cookie header falls back to the secret
 *     itself.</li>
 * <li>The secret and the cookie are memory-only — never persisted by this
 *     class, never logged. The cookie is attached to the mutation POSTs
 *     and to exactly ONE GET — the K22 auth-status probe, whose whole
 *     purpose is reading this session's server-side truth
 *     (GET /api/auth/status answers {@code authed} from the cookie);
 *     every other GET stays cookie-free.</li>
 * <li>Login outcomes: 2xx ready; 401 rejected (fail, never retried inside
 *     the login); 429 rate limited (fail); 404 authorization disabled
 *     server-side (proceed WITHOUT a cookie — a stale secret must not
 *     break mutations against an auth-off server); any other code fails
 *     with the login answer's own text; an IOException fails like any
 *     network error.</li>
 * <li>A mutation answered 401 discards the cookie, re-logs in once and
 *     retries the mutation EXACTLY ONCE; a second 401 gives up (the
 *     server rate limit protects itself). With no secret configured an
 *     anonymous retry would repeat the identical 401, so the first answer
 *     is reported as-is.</li>
 * </ul>
 *
 * <p>Threading: the whole mutation run is synchronized on the session —
 * each action runs on its own "rigclient-action" worker thread, and two
 * simultaneous mutations must not double-login or race the cookie (every
 * cookie transition happens under the same monitor as the run that owns
 * it, so no identity re-check is needed on the discard path). The
 * passive ensure entry (K31, {@link #ensure}) runs under the same
 * monitor, driven by the poll worker — it serializes against the
 * mutations exactly like they serialize against each other.
 *
 * <p>Android-free by construction: every I/O is injected ({@link
 * Transport}), the secret arrives through a supplier ({@link
 * SecretSource}), so the JVM tests drive every branch (AuthSessionTest).
 * The only framework call is {@link Log} — status lines only: never the
 * secret, never the cookie value, never the login body.
 */
final class AuthSession {

    /** The kiosk net log stream (one tag for the whole client). */
    private static final String TAG = "RigClient";

    /** The session cookie the server sets on a successful login
     *  (server/auth.py COOKIE_NAME). */
    static final String COOKIE_NAME = "rigweb_session";

    /** Supplies the device-account secret ("" or null = not configured).
     *  Re-read on every ensure, so a settings change applies to the next
     *  mutation without a restart. */
    interface SecretSource {
        String secret();
    }

    /** The I/O the session drives; RigClient supplies the HTTP shape. */
    interface Transport {
        /** POST /api/auth/login {"token": secret} — the request body
         *  carries the secret and is NEVER logged by either side. */
        Answer login(String secret) throws IOException;

        /** The mutation POST itself with the given cookie value attached
         *  (null = no Cookie header). */
        Answer mutate(String url, String body, String cookie)
                throws IOException;
    }

    /** One HTTP answer as the session sees it. A login answer carries the
     *  raw Set-Cookie header values ({@code setCookies}); a mutation
     *  answer carries the body and the status message. */
    static final class Answer {
        final int code;
        final String body;
        final String message;
        final List<String> setCookies;

        Answer(int code, String body, String message,
               List<String> setCookies) {
            this.code = code;
            this.body = body;
            this.message = message;
            this.setCookies = setCookies;
        }
    }

    /** Ensure statuses (see {@link #ensureLocked}). */
    static final int READY = 0;       // cookie set (fresh or reused)
    static final int NO_SECRET = 1;   // nothing configured: no cookie
    static final int DISABLED = 2;    // the server answered 404: auth off
    static final int FAILED = 3;      // the login answer stopped the run

    /** The ensure result: a status plus, when the login itself failed,
     *  the login answer that stopped the run. */
    private static final class Ensure {
        final int status;
        final Answer login;

        Ensure(int status, Answer login) {
            this.status = status;
            this.login = login;
        }
    }

    /**
     * The terminal result of one mutation run: EXACTLY ONE non-null
     * field. {@code answer} — the mutation ran to completion (the caller
     * maps ok/bodyOk/failureText as a plain POST always did); {@code
     * login} — a login answer stopped the run before/instead of a
     * mutation answer; {@code network} — the run died at the socket level
     * (the caller reports httpCode 0 like any network error).
     */
    static final class Outcome {
        final Answer answer;
        final Answer login;
        final Throwable network;

        Outcome(Answer answer, Answer login, Throwable network) {
            this.answer = answer;
            this.login = login;
            this.network = network;
        }
    }

    /** The cookie VALUE (memory only: never persisted, never logged).
     *  Guarded by the session monitor — every access happens inside a
     *  synchronized {@link #runMutation} or {@link #clear}. */
    private String cookie;

    private final SecretSource secrets;

    AuthSession(SecretSource secrets) {
        this.secrets = secrets;
    }

    /** Discards the session cookie (the settings screen calls it when the
     *  device secret changes): the next mutation logs in again. */
    synchronized void clear() {
        cookie = null;
    }

    /**
     * The current session cookie value, or null when no session is held.
     * K22: the auth-status probe (RigClient.pollLoop) attaches it — the
     * probe exists precisely to read this session's server-side truth
     * (GET /api/auth/status answers {@code authed} from the cookie), so
     * it is the ONE GET carrying it. Memory-only like every other access:
     * never logged, never persisted.
     */
    synchronized String sessionCookie() {
        return cookie;
    }

    /**
     * The passive ensure entry (K31, user requirement 2026-12-27: the
     * session must be established AT THE MOMENT the token is set AND at
     * startup): the RigClient poll worker drives it between the tick's
     * state GET and the auth-status probe, so the same tick's probe
     * already carries the fresh cookie and answers authed=true. The
     * semantics are exactly the ensure inside {@link #runMutation} — at
     * most one login attempt, the same statuses (READY / NO_SECRET /
     * DISABLED / FAILED) — but no mutation is sent and no outcome is
     * produced. Under the same monitor as every other entry, so it
     * serializes against concurrent mutations and a {@link #clear} can
     * never interleave inside a login (the secret-set call sites order
     * their writes Prefs → clear → arm, and the armed attempt then
     * reads the NEW secret). The caller owns the retry policy (RigClient
     * + AuthEnsurePolicy bounded backoff); an IOException propagates
     * like any network error. The login body is never logged; only
     * status lines are.
     */
    synchronized int ensure(Transport transport) throws IOException {
        return ensureLocked(transport).status;
    }

    /**
     * Runs one mutation under the session rules: ensure auth, POST with
     * the session cookie, and on a 401 answer discard the cookie, re-log
     * in once and retry EXACTLY once (a second 401 gives up — the server
     * rate limit protects itself). The whole run holds the session
     * monitor, so two simultaneous mutations serialize: neither
     * double-logs-in nor races the cookie.
     */
    synchronized Outcome runMutation(String url, String body,
                                     Transport transport) {
        Ensure ensure;
        try {
            ensure = ensureLocked(transport);
        } catch (IOException e) {
            return network(e);
        }
        if (ensure.status == FAILED) {
            return loginFailed(ensure.login);
        }
        Answer answer;
        try {
            answer = transport.mutate(url, body, cookie);
        } catch (IOException e) {
            return network(e);
        }
        if (answer.code != 401) {
            return mutation(answer);
        }
        // The cookie (if any) was rejected: discard it and re-authenticate
        // ONCE, then retry EXACTLY once. The monitor is held for the whole
        // run, so no other worker can have replaced the cookie in between.
        Log.i(TAG, "action 401, re-authenticating");
        cookie = null;
        Ensure again;
        try {
            again = ensureLocked(transport);
        } catch (IOException e) {
            return network(e);
        }
        if (again.status == FAILED) {
            return loginFailed(again.login);
        }
        if (again.status == NO_SECRET) {
            // Nothing to log in with: an anonymous retry would repeat the
            // identical 401 — report the first answer instead.
            return mutation(answer);
        }
        // READY (fresh cookie) or DISABLED (the server turned authorization
        // off between the two attempts): exactly one retry.
        try {
            return mutation(transport.mutate(url, body, cookie));
        } catch (IOException e) {
            return network(e);
        }
    }

    /**
     * Ensures the session cookie; the caller holds the monitor. READY: the
     * cookie is set (fresh or reused). NO_SECRET: nothing configured —
     * proceed WITHOUT a cookie (the server may have authorization
     * disabled). DISABLED: the server answered 404 — authorization is off
     * there; a stale secret must not break mutations against an auth-off
     * server. FAILED: the login answer stopped the run (401 rejected, 429
     * rate limited, or any other non-2xx code — the answer carries its own
     * text for the caller to map). An IOException from the login call is
     * thrown: it fails like any network error. The login body is never
     * logged; only status lines are.
     */
    private Ensure ensureLocked(Transport transport) throws IOException {
        if (cookie != null) {
            return new Ensure(READY, null);
        }
        String secret = secrets.secret();
        if (secret == null) {
            secret = "";
        }
        secret = secret.trim();
        if (secret.length() == 0) {
            return new Ensure(NO_SECRET, null);
        }
        Answer a = transport.login(secret);
        if (a.code >= 200 && a.code < 300) {
            cookie = extractSessionCookie(a.setCookies, secret);
            Log.i(TAG, "auth login ok");
            return new Ensure(READY, null);
        }
        if (a.code == 401) {
            Log.i(TAG, "auth login rejected 401");
            return new Ensure(FAILED, a);
        }
        if (a.code == 429) {
            Log.i(TAG, "auth login rate limited 429");
            return new Ensure(FAILED, a);
        }
        if (a.code == 404) {
            Log.i(TAG, "auth login 404, authorization disabled server-side");
            return new Ensure(DISABLED, null);
        }
        Log.i(TAG, "auth login unexpected " + a.code);
        return new Ensure(FAILED, a);
    }

    /**
     * The {@code rigweb_session} value from a login answer's Set-Cookie
     * headers (several headers allowed; the cookie attributes after ';'
     * are dropped), or {@code fallback} when no header carries a non-empty
     * value — the frozen contract: the cookie value IS the account secret,
     * so a header-less answer (a proxy stripping it) still authenticates
     * with the secret itself. The header NAME filtering happens on the
     * HTTP side (RigClient collects the Set-Cookie values); package-private
     * static so the JVM tests pin the parsing without a device.
     */
    static String extractSessionCookie(List<String> setCookies,
                                       String fallback) {
        if (setCookies != null) {
            String prefix = COOKIE_NAME + "=";
            for (int i = 0; i < setCookies.size(); i++) {
                String header = setCookies.get(i);
                if (header == null) {
                    continue;
                }
                String[] parts = header.split(";");
                for (int p = 0; p < parts.length; p++) {
                    String part = parts[p].trim();
                    if (part.startsWith(prefix)
                            && part.length() > prefix.length()) {
                        return part.substring(prefix.length());
                    }
                }
            }
        }
        return fallback;
    }

    private static Outcome mutation(Answer answer) {
        return new Outcome(answer, null, null);
    }

    private static Outcome loginFailed(Answer login) {
        return new Outcome(null, login, null);
    }

    private static Outcome network(Throwable network) {
        return new Outcome(null, null, network);
    }
}
