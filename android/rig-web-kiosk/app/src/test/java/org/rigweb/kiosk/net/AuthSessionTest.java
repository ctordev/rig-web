package org.rigweb.kiosk.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;
import org.rigweb.kiosk.Prefs;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The mutation auth session (Auth + TLS milestone, batch V1): the pure
 * logic of {@link AuthSession} — Set-Cookie parsing, the secret contract
 * the session applies and every retry decision — driven through the
 * injected {@link AuthSession.Transport}, so no device is needed (the
 * RigClientTest off-device pattern). The wire shapes are pinned against
 * the frozen server contract documented in android/rig-web-kiosk/docs/API.md «Мутации под
 * авторизацией»: login 200 carries Set-Cookie: rigweb_session=<secret>,
 * a wrong secret answers 401, the rate limit answers 429 and a disabled
 * authorization answers 404. The K31 passive ensure entry (the poll
 * worker logs the kiosk in without a mutation) is pinned at the end.
 */
public class AuthSessionTest {

    private static final String URL = "http://rig.local:8090/api/power";
    private static final String BODY = "{\"action\": \"reboot\"}";

    // ------------------------------------------------------------- fixtures

    /** Scripted transport: answers the login/mutation calls in order (the
     *  last scripted answer repeats when a test calls more times) and
     *  records every secret/cookie the session presented. */
    private static final class FakeTransport
            implements AuthSession.Transport {
        int logins;
        int mutations;
        final List<String> loginSecrets = new ArrayList<String>();
        final List<String> mutateCookies = new ArrayList<String>();
        final List<AuthSession.Answer> loginAnswers =
                new ArrayList<AuthSession.Answer>();
        final List<AuthSession.Answer> mutateAnswers =
                new ArrayList<AuthSession.Answer>();
        boolean loginIo;
        boolean mutateIo;

        void scriptLogins(AuthSession.Answer... answers) {
            loginAnswers.addAll(Arrays.asList(answers));
        }

        void scriptMutates(AuthSession.Answer... answers) {
            mutateAnswers.addAll(Arrays.asList(answers));
        }

        @Override
        public AuthSession.Answer login(String secret) throws IOException {
            logins++;
            loginSecrets.add(secret);
            if (loginIo) {
                throw new IOException("login down");
            }
            if (loginAnswers.isEmpty()) {
                throw new AssertionError("unexpected login call");
            }
            int idx = logins - 1 < loginAnswers.size()
                    ? logins - 1 : loginAnswers.size() - 1;
            return loginAnswers.get(idx);
        }

        @Override
        public AuthSession.Answer mutate(String url, String body,
                                         String cookie) throws IOException {
            mutations++;
            mutateCookies.add(cookie);
            if (mutateIo) {
                throw new IOException("rig down");
            }
            if (mutateAnswers.isEmpty()) {
                throw new AssertionError("unexpected mutation call");
            }
            int idx = mutations - 1 < mutateAnswers.size()
                    ? mutations - 1 : mutateAnswers.size() - 1;
            return mutateAnswers.get(idx);
        }
    }

    /** A login answer: the status plus the raw Set-Cookie header values
     *  (none when the list is empty). */
    private static AuthSession.Answer login(int code, String... setCookies) {
        return new AuthSession.Answer(code, "{\"ok\": true}", "OK",
                setCookies.length == 0 ? null
                        : Arrays.asList(setCookies));
    }

    /** A mutation answer with the given status. */
    private static AuthSession.Answer mutation(int code) {
        return new AuthSession.Answer(code, "{\"ok\": true}", "OK", null);
    }

    /** The secret source as a fixed value (the real one re-reads Prefs). */
    private static AuthSession.SecretSource secrets(final String secret) {
        return new AuthSession.SecretSource() {
            @Override
            public String secret() {
                return secret;
            }
        };
    }

    // --------------------------------------------------- Set-Cookie parsing

    @Test
    public void extractsTheSessionCookieValue() {
        List<String> headers = Arrays.asList(
                "rigweb_session=abc123; HttpOnly; SameSite=Strict; Path=/"
                        + "; Max-Age=2592000");
        assertEquals("abc123",
                AuthSession.extractSessionCookie(headers, "fallback"));
    }

    @Test
    public void scansMultipleSetCookieHeaders() {
        List<String> headers = Arrays.asList(
                "theme=dark; Path=/",
                "rigweb_session=xyz789; Path=/",
                "other=1");
        assertEquals("xyz789",
                AuthSession.extractSessionCookie(headers, "fallback"));
    }

    @Test
    public void fallsBackToTheSecretWhenNoHeaderCarriesIt() {
        // the frozen contract: the cookie value IS the account secret, so
        // a header-less answer (a proxy stripping it) still authenticates
        // with the secret itself
        assertEquals("s3cret", AuthSession.extractSessionCookie(
                Arrays.asList("theme=dark; Path=/"), "s3cret"));
        assertEquals("s3cret", AuthSession.extractSessionCookie(
                new ArrayList<String>(), "s3cret"));
        assertEquals("s3cret",
                AuthSession.extractSessionCookie(null, "s3cret"));
        // an empty value is not a session: keep scanning, then fall back
        assertEquals("s3cret", AuthSession.extractSessionCookie(
                Arrays.asList("rigweb_session=; Path=/"), "s3cret"));
    }

    // -------------------------------------------------- secret normalization

    @Test
    public void trimsTheSecretBeforeLogin() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"));
        t.scriptMutates(mutation(200));
        new AuthSession(secrets("  s3cret  ")).runMutation(URL, BODY, t);
        assertEquals(1, t.loginSecrets.size());
        assertEquals("s3cret", t.loginSecrets.get(0));
    }

    @Test
    public void emptySecretMeansNotConfigured() {
        // "" and whitespace-only both read as "not configured": no login,
        // anonymous mutation (Prefs.normalizeSecret contract: an empty
        // value clears the secret)
        FakeTransport t = new FakeTransport();
        t.scriptMutates(mutation(200));
        new AuthSession(secrets("   ")).runMutation(URL, BODY, t);
        assertEquals(0, t.logins);
        assertEquals(1, t.mutations);
        assertNull("the mutation must carry no cookie",
                t.mutateCookies.get(0));
    }

    @Test
    public void sharedValidatorRejectsInternalWhitespace() {
        // the settings save flow rejects a pasted multi-word secret before
        // it ever reaches the session: Prefs.normalizeSecret trims, rejects
        // internal whitespace (null) and maps empty to "" (clears)
        assertEquals("s3cret", Prefs.normalizeSecret("  s3cret  "));
        assertNull(Prefs.normalizeSecret("two words"));
        assertNull(Prefs.normalizeSecret("two\twords"));
        assertNull(Prefs.normalizeSecret("two\nwords"));
        assertEquals("", Prefs.normalizeSecret(""));
        assertEquals("", Prefs.normalizeSecret("   "));
        assertEquals("", Prefs.normalizeSecret(null));
    }

    // ------------------------------------------------------ retry decisions

    @Test
    public void noSecretProceedsAnonymously() {
        FakeTransport t = new FakeTransport();
        t.scriptMutates(mutation(200));
        AuthSession.Outcome o = new AuthSession(secrets("")).runMutation(
                URL, BODY, t);
        assertEquals(0, t.logins);
        assertEquals(1, t.mutations);
        assertNull(t.mutateCookies.get(0));
        assertSame(t.mutateAnswers.get(0), o.answer);
        assertNull(o.login);
        assertNull(o.network);
    }

    @Test
    public void login401FailsWithoutSendingTheMutation() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(401));
        t.scriptMutates(mutation(200));
        AuthSession.Outcome o = new AuthSession(secrets("bad")).runMutation(
                URL, BODY, t);
        assertEquals("a rejected login must never retry itself",
                1, t.logins);
        assertEquals("the mutation must never go out", 0, t.mutations);
        assertNull(o.answer);
        assertNotNull(o.login);
        assertEquals(401, o.login.code);
    }

    @Test
    public void login429Propagates() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(429));
        t.scriptMutates(mutation(200));
        AuthSession.Outcome o = new AuthSession(secrets("s3cret")).runMutation(
                URL, BODY, t);
        assertEquals(0, t.mutations);
        assertNotNull(o.login);
        assertEquals(429, o.login.code);
    }

    @Test
    public void login404ProceedsAnonymously() {
        // authorization disabled server-side: a stale secret must not
        // break mutations against an auth-off server
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(404));
        t.scriptMutates(mutation(200));
        AuthSession.Outcome o = new AuthSession(secrets("stale")).runMutation(
                URL, BODY, t);
        assertEquals(1, t.logins);
        assertEquals(1, t.mutations);
        assertNull(t.mutateCookies.get(0));
        assertNotNull(o.answer);
        assertNull(o.login);
    }

    @Test
    public void login200AttachesTheCookieHeader() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc123; Path=/"));
        t.scriptMutates(mutation(200));
        new AuthSession(secrets("s3cret")).runMutation(URL, BODY, t);
        assertEquals("abc123", t.mutateCookies.get(0));
    }

    @Test
    public void login200WithoutHeaderFallsBackToTheSecret() {
        // the frozen contract: the cookie value IS the account secret
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200));   // no Set-Cookie values
        t.scriptMutates(mutation(200));
        new AuthSession(secrets("s3cret")).runMutation(URL, BODY, t);
        assertEquals("s3cret", t.mutateCookies.get(0));
    }

    @Test
    public void mutation401ReLoginsAndRetriesExactlyOnce() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(
                login(200, "rigweb_session=first; Path=/"),
                login(200, "rigweb_session=second; Path=/"));
        t.scriptMutates(mutation(401), mutation(200));
        AuthSession.Outcome o = new AuthSession(secrets("s3cret")).runMutation(
                URL, BODY, t);
        assertEquals(2, t.logins);
        assertEquals(2, t.mutations);
        assertEquals("first", t.mutateCookies.get(0));
        assertEquals("second", t.mutateCookies.get(1));
        assertNotNull(o.answer);
        assertEquals(200, o.answer.code);
    }

    @Test
    public void persistent401GivesUpAfterOneRetry() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"));
        t.scriptMutates(mutation(401));   // the answer repeats: both 401
        AuthSession.Outcome o = new AuthSession(secrets("s3cret")).runMutation(
                URL, BODY, t);
        assertEquals("exactly one retry — no further loops",
                2, t.mutations);
        assertNotNull(o.answer);
        assertEquals(401, o.answer.code);
    }

    @Test
    public void revokedSecretFailsWhenReLoginIsRejected() {
        // mutation 401 (the cookie died) + re-login 401 (the secret was
        // revoked): the login failure is the terminal result
        FakeTransport t = new FakeTransport();
        t.scriptLogins(
                login(200, "rigweb_session=abc; Path=/"),
                login(401));
        t.scriptMutates(mutation(401));
        AuthSession.Outcome o = new AuthSession(secrets("s3cret")).runMutation(
                URL, BODY, t);
        assertEquals(1, t.mutations);
        assertNull(o.answer);
        assertNotNull(o.login);
        assertEquals(401, o.login.code);
    }

    @Test
    public void retryLogin429Propagates() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"), login(429));
        t.scriptMutates(mutation(401));
        AuthSession.Outcome o = new AuthSession(secrets("s3cret")).runMutation(
                URL, BODY, t);
        assertEquals(1, t.mutations);
        assertNotNull(o.login);
        assertEquals(429, o.login.code);
    }

    @Test
    public void reLogin404RetriesAnonymously() {
        // the first attempt got 401 and the re-login finds authorization
        // disabled (404): exactly one anonymous retry
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(404), login(404));
        t.scriptMutates(mutation(401), mutation(200));
        AuthSession.Outcome o = new AuthSession(secrets("stale")).runMutation(
                URL, BODY, t);
        assertEquals(2, t.logins);
        assertEquals(2, t.mutations);
        assertNull(t.mutateCookies.get(0));
        assertNull(t.mutateCookies.get(1));
        assertNotNull(o.answer);
        assertEquals(200, o.answer.code);
    }

    @Test
    public void anonymous401WithoutSecretDoesNotRetry() {
        // nothing to log in with: an anonymous retry would repeat the
        // identical 401 — the first answer is the result
        FakeTransport t = new FakeTransport();
        t.scriptMutates(mutation(401));
        AuthSession.Outcome o = new AuthSession(secrets("")).runMutation(
                URL, BODY, t);
        assertEquals(0, t.logins);
        assertEquals(1, t.mutations);
        assertNotNull(o.answer);
        assertEquals(401, o.answer.code);
    }

    @Test
    public void cookieIsReusedAcrossRuns() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"));
        t.scriptMutates(mutation(200));
        AuthSession s = new AuthSession(secrets("s3cret"));
        s.runMutation(URL, BODY, t);
        s.runMutation(URL, BODY, t);
        assertEquals("the session must not double-login", 1, t.logins);
        assertEquals(2, t.mutations);
        assertEquals("abc", t.mutateCookies.get(1));
    }

    @Test
    public void clearForcesANewLogin() {
        // the settings screen changed the secret: the in-memory cookie is
        // discarded and the next mutation logs in again
        FakeTransport t = new FakeTransport();
        t.scriptLogins(
                login(200, "rigweb_session=abc; Path=/"),
                login(200, "rigweb_session=def; Path=/"));
        t.scriptMutates(mutation(200));
        AuthSession s = new AuthSession(secrets("s3cret"));
        s.runMutation(URL, BODY, t);
        s.clear();
        s.runMutation(URL, BODY, t);
        assertEquals(2, t.logins);
        assertEquals("abc", t.mutateCookies.get(0));
        assertEquals("def", t.mutateCookies.get(1));
    }

    /**
     * K22: the auth-status probe reads the session through
     * sessionCookie() — the ONE GET carrying it. The accessor follows
     * the session monitor like every other cookie access: null before
     * the first login, the live value while the session runs, null
     * again after clear() (the probe then reports the anonymous truth,
     * which is exactly what the settings «Режим» row must show).
     */
    @Test
    public void sessionCookieFollowsTheSession() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"));
        t.scriptMutates(mutation(200));
        AuthSession s = new AuthSession(secrets("s3cret"));
        assertNull("no session before the first login", s.sessionCookie());
        s.runMutation(URL, BODY, t);
        assertEquals("abc", s.sessionCookie());
        s.clear();
        assertNull("clear() discards the probe's cookie too",
                s.sessionCookie());
    }

    @Test
    public void loginIoFailureFailsLikeANetworkError() {
        FakeTransport t = new FakeTransport();
        t.loginIo = true;
        t.scriptMutates(mutation(200));
        AuthSession.Outcome o = new AuthSession(secrets("s3cret")).runMutation(
                URL, BODY, t);
        assertEquals(0, t.mutations);
        assertNull(o.answer);
        assertNull(o.login);
        assertNotNull(o.network);
    }

    @Test
    public void mutationIoFailureFailsLikeANetworkError() {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"));
        t.mutateIo = true;
        AuthSession.Outcome o = new AuthSession(secrets("s3cret")).runMutation(
                URL, BODY, t);
        assertNull(o.answer);
        assertNull(o.login);
        assertNotNull(o.network);
    }

    @Test
    public void concurrentRunsDoNotDoubleLogin() throws Exception {
        // two simultaneous mutations: the session monitor serializes the
        // runs, so the second one reuses the cookie instead of logging in
        // again ("two simultaneous mutations must not double-login or
        // race the cookie")
        final FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"));
        t.scriptMutates(mutation(200));
        final AuthSession s = new AuthSession(secrets("s3cret"));
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(2);
        final List<AuthSession.Outcome> outcomes =
                new ArrayList<AuthSession.Outcome>();
        Runnable run = new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
                outcomes.add(s.runMutation(URL, BODY, t));
                done.countDown();
            }
        };
        Thread a = new Thread(run, "test-auth-a");
        Thread b = new Thread(run, "test-auth-b");
        a.start();
        b.start();
        start.countDown();
        assertTrue("both runs must finish", done.await(10, TimeUnit.SECONDS));
        a.join();
        b.join();
        assertEquals("exactly one login for two concurrent mutations",
                1, t.logins);
        assertEquals(2, t.mutations);
        assertEquals(2, outcomes.size());
        for (AuthSession.Outcome o : outcomes) {
            assertNotNull(o.answer);
            assertEquals(200, o.answer.code);
        }
    }

    // ------------------------------------------------- passive ensure (K31)

    /**
     * K31 (user requirement 2026-12-27: the session must be established
     * AT THE MOMENT the token is set AND at startup): the passive
     * ensure entry the RigClient poll worker drives between the state
     * GET and the auth-status probe — the same ensure semantics as the
     * mutation path, without sending a mutation.
     */
    @Test
    public void passiveEnsureEstablishesTheSession() throws Exception {
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"));
        AuthSession s = new AuthSession(secrets("s3cret"));
        assertNull("no session before the first login", s.sessionCookie());
        assertEquals(AuthSession.READY, s.ensure(t));
        assertEquals("the poll probe's cookie is the login's cookie",
                "abc", s.sessionCookie());
        assertEquals(1, t.logins);
        assertEquals("the passive entry sends no mutation", 0, t.mutations);
    }

    @Test
    public void passiveEnsureIsIdempotentWhenTheCookieHeld() throws Exception {
        // a successful session is not re-established: the armed
        // triggers (startup, secret-set moments) short-circuit on the
        // held cookie instead of logging in again
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"));
        AuthSession s = new AuthSession(secrets("s3cret"));
        assertEquals(AuthSession.READY, s.ensure(t));
        assertEquals(AuthSession.READY, s.ensure(t));
        assertEquals("the session must not double-login", 1, t.logins);
    }

    @Test
    public void passiveEnsureWithoutSecretIsInert() throws Exception {
        // the NO_SECRET short-circuit happens before ANY network work:
        // a non-auth rig keeps byte-identical poll behavior
        FakeTransport t = new FakeTransport();
        AuthSession s = new AuthSession(secrets("   "));
        assertEquals(AuthSession.NO_SECRET, s.ensure(t));
        assertEquals(0, t.logins);
        assertNull(s.sessionCookie());
    }

    @Test
    public void passiveEnsure401And429FailWithoutACookie() throws Exception {
        FakeTransport rejected = new FakeTransport();
        rejected.scriptLogins(login(401));
        AuthSession s = new AuthSession(secrets("bad"));
        assertEquals(AuthSession.FAILED, s.ensure(rejected));
        assertNull("a rejected login holds no cookie", s.sessionCookie());

        FakeTransport limited = new FakeTransport();
        limited.scriptLogins(login(429));
        AuthSession s2 = new AuthSession(secrets("s3cret"));
        assertEquals(AuthSession.FAILED, s2.ensure(limited));
        assertNull(s2.sessionCookie());
    }

    @Test
    public void passiveEnsure404ReportsDisabledWithoutACookie() throws Exception {
        // the auth-disabled gate: the server answers 404 (server/app.py
        // _auth_disabled) — DISABLED, no cookie. The session degrades
        // silently; the retry decision belongs to the caller (RigClient
        // treats DISABLED as terminal: re-arm on the next secret change
        // or poll startup only).
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(404));
        AuthSession s = new AuthSession(secrets("stale"));
        assertEquals(AuthSession.DISABLED, s.ensure(t));
        assertNull(s.sessionCookie());
    }

    @Test
    public void passiveEnsureIoFailurePropagates() throws Exception {
        // the rig down: the socket failure propagates like any network
        // error — the caller schedules the bounded backoff re-arm
        FakeTransport t = new FakeTransport();
        t.loginIo = true;
        AuthSession s = new AuthSession(secrets("s3cret"));
        try {
            s.ensure(t);
            fail("the socket failure must propagate");
        } catch (IOException expected) {
            // the caller owns the retry decision
        }
        assertNull(s.sessionCookie());
    }

    @Test
    public void passiveEnsureSerializesAgainstMutations() throws Exception {
        // the ensure runs under the session monitor like every other
        // entry: a mutation after a passive ensure reuses the cookie
        // instead of double-logging-in
        FakeTransport t = new FakeTransport();
        t.scriptLogins(login(200, "rigweb_session=abc; Path=/"));
        t.scriptMutates(mutation(200));
        AuthSession s = new AuthSession(secrets("s3cret"));
        assertEquals(AuthSession.READY, s.ensure(t));
        AuthSession.Outcome o = s.runMutation(URL, BODY, t);
        assertEquals("the mutation reuses the passive session",
                1, t.logins);
        assertEquals("abc", t.mutateCookies.get(0));
        assertNotNull(o.answer);
        assertEquals(200, o.answer.code);
    }
}
