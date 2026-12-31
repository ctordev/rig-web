package org.rigweb.kiosk.net;

import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;
import org.rigweb.kiosk.Prefs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/**
 * The single HTTP client of the kiosk app: polls GET /api/kiosk/state on a
 * background thread with exponential backoff, fetches the model list and the
 * chart history on demand, fires the power/model start/stop actions, and
 * exchanges a scanned provisioning QR code for the device secret (K13b).
 *
 * Mutations run under the in-memory auth session ({@link AuthSession}):
 * the device secret from {@link Prefs} is exchanged once for the
 * rigweb_session cookie and rides every mutation POST (a 401 answer
 * triggers exactly one re-login + retry); GET requests stay cookie-free
 * except the K22 auth-status probe, which carries it on purpose.
 *
 * K31 (user requirement 2026-12-27: the session must be established AT
 * THE MOMENT the token is set AND at startup): the kiosk also logs
 * itself in PASSIVELY — poll startup with a stored secret and the
 * secret-set moments (the QR provisioning success, the settings
 * secret-save) arm ONE ensure-login attempt that the poll worker runs
 * within a tick, right before the tick's auth-status probe, so the
 * probe answers authed=true without waiting for the first mutation
 * (AuthEnsurePolicy: single-flight triggers, bounded backoff).
 *
 * Threading contract:
 * - every callback ({@link Callback}, {@link ActionListener},
 *   {@link ModelsListener}, {@link HistoryListener}) is posted to the main
 *   thread via {@link Handler}(main looper);
 * - the poll loop is one worker thread; start()/stop() are synchronized,
 *   stop() interrupts and joins the worker with a timeout;
 * - the C1 ring refresh (charts unification 2026-12-30) runs on its OWN
 *   worker at its OWN 1 s cadence, independent of the poll loop: start()/
 *   stop() manage both threads the same way (generation guard, interrupt +
 *   bounded join);
 * - pollNow() wakes the loop immediately (after a Wi-Fi change);
 * - setBaseUrl()/setIntervalMs() persist through {@link Prefs} and take
 *   effect immediately (the loop re-reads both on every tick and is woken).
 *
 * Pure SDK classes only (HttpURLConnection + org.json + SharedPreferences):
 * no third-party runtime dependencies.
 *
 * Memory resilience (E-5, research 2026-12-21): every background worker
 * catches {@code Throwable} and degrades instead of letting an Error (OOM
 * et al.) kill the process; the poll worker restarts with a bounded
 * backoff if its loop machinery ever dies; response bodies are capped per
 * endpoint with the cap enforced BEFORE accumulation and the buffer
 * pre-sized from Content-Length; and the history seed is deferred while
 * the framework reports memory pressure (onTrimMemory delivered through
 * the Application context, so no screen code is involved).
 */
public final class RigClient {

    private static final String TAG = "RigClient";

    private static final String STATE_PATH = "/api/kiosk/state";
    /** K22 (user requirement 2026-12-26): the authorization state the
     *  dashboard chip and the settings «Режим» row mirror from the web
     *  (web/src/authStatus.ts). The poll loop piggybacks ONE GET per
     *  tick; the session cookie rides it (the server answers
     *  {@code authed} from the cookie — AuthSession.sessionCookie). */
    private static final String AUTH_STATUS_PATH = "/api/auth/status";
    /** Kiosk projection of the history ring (offload wave 2026-12-20,
     *  API.md «GET /api/kiosk/history»): no cores_pct, per-point
     *  strata.monitor.rates carries answer_mean_30s / pcie_mean_30s. */
    private static final String HISTORY_PATH = "/api/kiosk/history";
    /** E-5 phase 3 (API.md «window_s»): the seed asks for the trailing
     *  window the charts actually draw instead of the whole ring —
     *  widest dashboard window 900 s (MonitorView.WINDOW_SEC = {60,
     *  300, 900}) plus a 60 s margin: LEAD_SEC 6 s (the left-edge
     *  lead), VIEW_DELAY 1.2 s, the 5 s draw lead (Smooth), seed
     *  freshness and one poll interval (strictly ≈15 s), rounded up.
     *  An old server ignores the unknown parameter and answers the
     *  full ring — the parser accepts any point count, so the seed
     *  degrades gracefully against a not-yet-updated rig. */
    private static final int HISTORY_WINDOW_S = 960;
    /** C1 (charts unification 2026-12-30): the ring refresh runs on its
     *  OWN cadence, independent of the state poll interval — the Strata
     *  charts read the server ring (one slice for every device), so the
     *  poll worker refreshes it every second even while the eco floor
     *  stretches the state polls to 2 s. The refresh asks for the DRAWN
     *  window (60 s); the seed keeps its wide one (HISTORY_WINDOW_S). */
    private static final long HISTORY_REFRESH_MS = 1000L;
    private static final int HISTORY_REFRESH_WINDOW_S = 60;
    private static final String MODELS_PATH = "/api/models";
    /** The usage journal aggregates (android/rig-web-kiosk/docs/API.md «Статистика»): the
     *  Stats screen asks for one period at a time (window=day|week|
     *  month|all, or window=custom with the drill-down from/to bounds). */
    private static final String STATS_PATH = "/api/stats";
    private static final String POWER_PATH = "/api/power";
    /** The credential exchange of the mutation auth session (Auth + TLS
     *  milestone, API.md «Мутации под авторизацией»): the request body
     *  carries the device secret and is never logged. */
    private static final String LOGIN_PATH = "/api/auth/login";
    /** The QR provisioning exchange (K13b, user requirement 2026-12-26):
     *  the scanned «Доступ» QR carries the rig origin + a one-time code,
     *  exchanged HERE for the new device account's secret. Both bodies
     *  carry credentials and are NEVER logged (the login contract). */
    private static final String PROVISION_PATH = "/api/auth/provision";

    private static final String USER_AGENT = "rigweb-kiosk/0.1";
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_TIMEOUT_MS = 5000;

    /** Backoff after consecutive poll failures: 2 -> 4 -> 8 -> ... -> 15 s. */
    private static final long BACKOFF_MIN_MS = 2000;
    private static final long BACKOFF_MAX_MS = 15000;
    /** Floor for the configured poll interval (guards against a 0 busy-loop). */
    private static final long MIN_INTERVAL_MS = 250;
    /** Gentle poll floor while the battery is low (user A4: eco keeps a
     *  2 s floor even though the default is 1 s). */
    private static final long ECO_POLL_FLOOR_MS = 2000;
    /** Eco poll floor, set from the glide tickers of the two canvas
     *  screens (MonitorView dashboard and StrataMonitorView): each owns
     *  its BatteryMonitor instance and its ticker only runs while its
     *  window is visible, so the screens cannot race over the flag.
     *  RigClient is a battery-less singleton, so a static volatile flag
     *  is the cheapest single source of truth. */
    private static volatile boolean ecoPollFloor;

    /** Toggle the eco poll floor (called per glide tick by the visible
     *  screen's view: MonitorView / StrataMonitorView). */
    public static void setEcoPollFloor(boolean low) {
        ecoPollFloor = low;
    }

    /** Memory-pressure flag (E-5 F4): while the framework reports low
     *  memory, {@link #fetchHistory} defers the history seed instead of
     *  running its ~6 MB body into a tight heap — the largest transient
     *  allocation of the app (research E-5 §2). Set from the trim levels
     *  below, cleared on TRIM_MEMORY_UI_HIDDEN and on every successful
     *  poll. Static volatile like {@link #ecoPollFloor}: the singleton
     *  outlives every screen, and the flag is advisory (worst case one
     *  extra fetch, caught by the worker guards). */
    private static volatile boolean memoryPressure;

    /** Maps the framework memory levels onto {@link #memoryPressure}
     *  (E-5 F4). Registered on the Application context: on API 19 the
     *  platform delivers trim memory to every Application instance
     *  (ActivityThread.handleTrimMemory -> collectComponentCallbacks ->
     *  Application.onTrimMemory -> registered ComponentCallbacks2,
     *  verified against the android-4.4_r1 sources), so the net layer
     *  hears pressure signals without any screen code. BACKGROUND and
     *  MODERATE are deliberately ignored: they describe the background
     *  LRU position, not memory pressure, and the kiosk spends long
     *  stretches backgrounded behind other screens. */
    private final ComponentCallbacks2 trimCallback = new ComponentCallbacks2() {
        @Override
        public void onTrimMemory(int level) {
            if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                memoryPressure = false; // UI gone: a fresh visit re-decides
            } else if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                    || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                    || level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
                memoryPressure = true;
            }
        }

        @Override
        public void onLowMemory() {
            memoryPressure = true; // legacy pressure signal: same handling
        }

        @Override
        public void onConfigurationChanged(Configuration newConfig) {
            // not interested
        }
    };

    /** Upper bound of the worker join in stop(): read timeout + slack. */
    private static final long STOP_JOIN_MS = 6000;

    private static volatile RigClient instance;

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Callback> callbacks =
            new CopyOnWriteArrayList<Callback>();

    /** Guards the sleep/wake state of the poll loop (wait/notifyAll). */
    private final Object lock = new Object();
    private volatile boolean running;
    private volatile boolean wakeNow;
    /**
     * Bumped on every start(): a worker whose join timed out in stop() (a
     * socket read stuck past the bound) must not resume polling when the
     * client is started again — its generation no longer matches.
     */
    private volatile int generation;
    private Thread worker;
    /** The C1 ring-refresh worker (charts unification 2026-12-30): the
     *  1 s history cadence runs here, independent of the poll worker's
     *  interval and backoff. Managed by start()/stop() like the poll
     *  worker (generation guard, interrupt + bounded join). */
    private Thread historyWorker;

    /** Perf (user 2026-12-20): when the rig returns a byte-identical state
     *  body (idle feed), skip the JSON parse and reuse the last Snapshot;
     *  equals() on the raw string is a memcmp, far cheaper than parsing on
     *  the weak poll thread. The contract is unchanged — the callbacks still
     *  fire on every successful poll (MonitorView dedupes on ts anyway).
     *  Written by the poll worker and read by the next one — a worker
     *  that survived stop() can still write here until its generation
     *  check drops it: the race is harmless (reference writes are
     *  atomic, the callbacks stay suppressed), volatile makes the
     *  cross-worker hand-off explicit (finding 34). */
    private volatile String lastRawBody;
    private volatile Snapshot lastSnapshot;

    // ------------------------------------------------------------- lifecycle

    /** Singleton accessor; the context is narrowed to the application one. */
    public static RigClient get(Context ctx) {
        if (instance == null) {
            synchronized (RigClient.class) {
                if (instance == null) {
                    instance = new RigClient(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private RigClient(Context appCtx) {
        this.ctx = appCtx;
        // The mutation auth session reads the device secret from Prefs on
        // every ensure, so a settings change applies to the next mutation
        // without a restart (AuthSession.SecretSource contract).
        this.auth = new AuthSession(new AuthSession.SecretSource() {
            @Override
            public String secret() {
                return Prefs.authSecret(appCtx);
            }
        });
        // E-5 F4: hear the framework trim signals on the net layer itself
        // (the application context IS the Application instance; see
        // trimCallback for the delivery chain on API 19).
        if (appCtx instanceof Application) {
            ((Application) appCtx).registerComponentCallbacks(trimCallback);
        }
    }

    /** Start the polling loop (no-op when already running). */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        generation++;
        final int gen = generation;
        // K31: poll startup with a stored secret arms the passive
        // ensure-login — the worker's FIRST tick logs the kiosk in (no
        // wake needed: the thread runs immediately). Inert when no
        // secret is stored: a non-auth rig keeps byte-identical poll
        // behavior (AuthEnsurePolicy short-circuits before any network
        // work).
        armAuthEnsure();
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                // E-5 F3: a kiosk device must degrade, never die. The loop
                // body already counts every Throwable as a poll failure;
                // this guard covers failures of the loop machinery itself
                // (an Error escaping pollLoop, e.g. inside the sleep or the
                // settings path). Restart while this generation is current,
                // with an exponential backoff so a hard failure cannot spin
                // the CPU or flood logcat.
                long restartBackoffMs = BACKOFF_MIN_MS;
                int restarts = 0;
                while (running && gen == generation) {
                    try {
                        pollLoop(gen);
                        return; // clean exit: stop() or a newer start()
                    } catch (Throwable t) {
                        restarts++;
                        Log.e(TAG, "poll worker died (restart #" + restarts
                                + "), retrying in " + restartBackoffMs
                                + " ms", t);
                        try {
                            Thread.sleep(restartBackoffMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return; // stop() interrupted the backoff
                        }
                        restartBackoffMs =
                                Math.min(restartBackoffMs * 2, BACKOFF_MAX_MS);
                    }
                }
            }
        }, "rigclient-poll");
        worker.start();

        // C1 (charts unification 2026-12-30): the ring refresh runs on
        // its OWN worker at its OWN 1 s cadence — independent of the poll
        // interval and of the poll worker's backoff, so a slow history
        // fetch never delays a state poll and a poll outage never
        // stretches the ring cadence. It fetches only while a ring
        // listener is registered (the Strata screen visible) and never
        // while the framework reports memory pressure (the E-5 F4
        // deferral — the one-shot seed's rule).
        historyWorker = new Thread(new Runnable() {
            @Override
            public void run() {
                // E-5 F3 discipline: degrade, never die — an Error inside
                // one iteration is logged and the loop continues while
                // this generation is current.
                while (running && gen == generation) {
                    try {
                        if (!ringListeners.isEmpty() && !memoryPressure) {
                            refreshHistoryRing();
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "ring refresh iteration failed", t);
                    }
                    if (!running || gen != generation) {
                        break;
                    }
                    // plain interruptible sleep, NOT sleepUntil: the wake
                    // flag belongs to the poll loop (pollNow after a Wi-Fi
                    // change) and the ring cadence is independent by
                    // design — stealing a wake would delay a state poll.
                    // stop() interrupts this thread; the loop head then
                    // re-checks running/generation.
                    try {
                        Thread.sleep(HISTORY_REFRESH_MS);
                    } catch (InterruptedException e) {
                        // stop() interrupt: the loop head re-checks
                    }
                }
            }
        }, "rigclient-ring-refresh");
        historyWorker.start();
    }

    /** Stop the loops: interrupt both workers and join them with a bound. */
    public synchronized void stop() {
        running = false;
        synchronized (lock) {
            lock.notifyAll();
        }
        Thread t = worker;
        worker = null;
        if (t != null) {
            t.interrupt();
            try {
                if (t != Thread.currentThread()) {
                    t.join(STOP_JOIN_MS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // C1: the ring-refresh worker shares the lifecycle (the same
        // bound: a fetch stuck past it exits at its loop head on the
        // generation check instead of outliving the client).
        Thread h = historyWorker;
        historyWorker = null;
        if (h != null) {
            h.interrupt();
            try {
                if (h != Thread.currentThread()) {
                    h.join(STOP_JOIN_MS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Wake the loop for an immediate poll (after a Wi-Fi change). */
    public void pollNow() {
        synchronized (lock) {
            wakeNow = true;
            lock.notifyAll();
        }
    }

    // -------------------------------------------------------------- settings

    /** Bumped on every {@link #setBaseUrl} (audit S7): screens that cache
     *  rig-derived state across snapshots (the dashboard's GPU fallback
     *  set) compare this generation to invalidate their caches when the
     *  rig identity changes. Static and volatile: the counter outlives
     *  any one screen and is read from the main thread only. */
    private static volatile int baseUrlGeneration;

    /** The setBaseUrl generation (see the field). */
    public static int baseUrlGeneration() {
        return baseUrlGeneration;
    }

    /** Persist the rig base URL; the next poll (woken now) uses it. */
    public void setBaseUrl(String url) {
        Prefs.setBaseUrl(ctx, url);
        baseUrlGeneration++;
        pollNow();
    }

    /** Persist the poll interval; the loop re-reads it on every tick. */
    public void setIntervalMs(long ms) {
        Prefs.setPollMs(ctx, ms);
        pollNow();
    }

    // ------------------------------------------------------------- callbacks

    public interface Callback {
        /** A fresh snapshot was parsed (main thread). */
        void onSnapshot(Snapshot s);

        /** Every poll failure, with the consecutive failure count (main). */
        void onConnectionError(int consecutiveErrors, String detail);
    }

    public void addCallback(Callback cb) {
        if (cb != null) {
            callbacks.addIfAbsent(cb);
        }
    }

    public void removeCallback(Callback cb) {
        callbacks.remove(cb);
    }

    // --------------------------------------------------------------- actions

    public interface ActionListener {
        /**
         * Result of a mutating call (main thread). ok=true means HTTP 2xx and
         * no {@code ok:false} in the body; otherwise serverError carries the
         * body "error" text or a status fallback (httpCode=0 on network
         * errors). Under server authorization a login that stopped the run
         * answers httpCode 401 with "secret rejected" or 429 with "login
         * rate limited" — the UI maps those codes itself (API.md «Мутации
         * под авторизацией»).
         */
        void onResult(boolean ok, int httpCode, String serverError);
    }

    /**
     * Result of the QR provisioning exchange (K13b). Unlike every other
     * mutation this one runs WITHOUT the auth session: the kiosk has no
     * secret yet — receiving it IS the point of the exchange — so the
     * request carries only the one-time code and no cookie.
     */
    public interface ProvisionListener {
        /**
         * The code was exchanged (main thread): the new device-account
         * secret plus the account name ("" when the answer carries
         * none). The secret is the value the store keeps only its hash
         * of — persist it through the same setters as the manual save
         * and discard nothing else yet.
         */
        void onProvisioned(String secret, String name);

        /**
         * The exchange failed (main thread): httpCode (0 on network
         * errors) plus a detail text safe to show — the server "error"
         * field or an HTTP status fallback, NEVER the response body
         * (a 2xx body carries the secret; an error body carries the
         * failure text only). 404 = invalid/expired/used code, 429 =
         * the per-IP rate limit.
         */
        void onProvisionFailed(int httpCode, String detail);
    }

    // ------------------------------------------------------ mutation auth

    /** The mutation auth session (Auth + TLS milestone): the in-memory
     *  rigweb_session cookie plus the synchronized ensure/re-login path —
     *  memory only, never persisted, never logged; see {@link AuthSession}.
     *  GET requests stay cookie-free and unchanged. */
    private final AuthSession auth;

    /** The session's I/O: the same HttpURLConnection helpers as the rest
     *  of the client. The login request body carries the secret and is
     *  NEVER logged; neither is the cookie value the answer sets. */
    private final AuthSession.Transport transport =
            new AuthSession.Transport() {
        @Override
        public AuthSession.Answer login(String secret) throws IOException {
            String loginUrl = baseUrl() + LOGIN_PATH;
            return httpLogin(loginUrl, secret, relayHeaderValue(loginUrl));
        }

        @Override
        public AuthSession.Answer mutate(String url, String body,
                                         String cookie) throws IOException {
            HttpResult r = httpPost(url, body, MAX_BODY_CHARS_SMALL,
                    cookie == null ? null
                            : AuthSession.COOKIE_NAME + "=" + cookie,
                    relayHeaderValue(url));
            return new AuthSession.Answer(r.code, r.body, r.message, null);
        }
    };

    /** Discards the in-memory mutation session (the settings screen calls
     *  it when the device secret changes): the next mutation logs in
     *  again. */
    public void clearAuthSession() {
        auth.clear();
    }

    // ------------------------------------------------- passive ensure (K31)

    /** K31 (user requirement 2026-12-27): the passive ensure-login
     *  policy — single-flight trigger collapsing and the bounded backoff
     *  re-arm the poll worker drives (AuthEnsurePolicy). The trigger
     *  side ({@link #ensureAuthSession}, {@link #start}) runs on the
     *  caller's thread, the attempt side on the single poll worker; the
     *  policy serializes the two. */
    private final AuthEnsurePolicy authEnsure = new AuthEnsurePolicy();

    /**
     * K31 (user requirement 2026-12-27: «должно сразу подключиться как
     * задается токен» — the session must be established AT THE MOMENT
     * the token is set AND at startup): arms ONE passive ensure-login
     * attempt — the kiosk logs itself in without waiting for the first
     * mutation. The poll worker runs the attempt within one tick (never
     * on the calling thread, never blocking the main thread), right
     * before the tick's auth-status probe, so the probe answers
     * authed=true. Triggers: poll startup with a stored secret
     * ({@link #start}) and the secret-set moments — the QR provisioning
     * success path and the settings secret-save, called AFTER the Prefs
     * writes and {@link #clearAuthSession()} so the NEW secret is the
     * one the login uses. Concurrent triggers collapse into the one
     * pending attempt (AuthEnsurePolicy). INERT without a stored
     * secret: a non-auth rig keeps byte-identical poll behavior — the
     * short-circuit happens before any network work.
     */
    public void ensureAuthSession() {
        if (armAuthEnsure()) {
            // the worker may sleep up to a poll interval: wake it so
            // the attempt runs within one tick of the trigger
            pollNow();
        }
    }

    /**
     * Arms the pending attempt when a secret is stored (the inert
     * check of {@link #ensureAuthSession}, split out so start() can arm
     * without a redundant wake — its worker runs the first tick
     * immediately). True when armed.
     */
    private boolean armAuthEnsure() {
        String secret = Prefs.authSecret(ctx);
        if (secret == null || secret.trim().length() == 0) {
            return false;   // nothing to log in with: no arm, no wake
        }
        authEnsure.arm();
        return true;
    }

    /**
     * POST {base}/api/auth/provision {"code": ...} — the QR provisioning
     * exchange (K13b, user requirement 2026-12-26). The base comes from
     * the scanned QR and was validated by the caller: https origin only
     * (net.ProvisionPayload — the secret must never travel in clear).
     * The request goes through the SAME {@link #open} helper as every
     * other rig connection, so the K12 {@link TlsSocketFactory} applies
     * on the API 19 tablet; it carries NO session cookie (the kiosk has
     * no session yet — this exchange is how it gets its first secret).
     * Async on its own worker thread; the listener fires on the main
     * thread; the worker catches Throwable like every other one (E-5
     * F3) and neither body is ever logged.
     */
    public void provision(final String base, final String code,
                          final ProvisionListener l) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                HttpResult r;
                try {
                    String body = "{}";
                    try {
                        JSONObject json = new JSONObject();
                        json.put("code", code);
                        body = json.toString();
                    } catch (JSONException e) {
                        // put(String, String) cannot fail on org.json;
                        // the server answers 400 for the empty code
                    }
                    // No relay header on this request (plan 2026-12-27
                    // section 5.4): the one-time code IS the credential,
                    // the hub checks provisioning without the token, and
                    // the base comes from the scanned QR — not from the
                    // stored configuration.
                    r = httpPost(base + PROVISION_PATH, body,
                            MAX_BODY_CHARS_SMALL, null, null);
                } catch (Throwable err) {
                    Log.e(TAG, "provision worker failed", err);
                    postProvisionFailed(l, 0, describe(err));
                    return;
                }
                if (!r.isOk()) {
                    postProvisionFailed(l, r.code, failureText(r));
                    return;
                }
                ProvisionAnswer answer = parseProvisionAnswer(r.body);
                String secret = answer.secret;
                String name = answer.name;
                if (secret == null || secret.length() == 0) {
                    // the answer lied: 2xx without the secret is a
                    // failed exchange, never a partial persist
                    postProvisionFailed(l, r.code,
                            "provision answer carried no secret");
                    return;
                }
                // The exchange succeeded: the optional relay_token field
                // persists now (a failed exchange above never reaches
                // here — nothing partial is ever stored).
                persistRelayToken(answer, base);
                postProvisioned(l, secret, name);
            }
        }, "rigclient-provision");
        t.start();
    }

    private void postProvisioned(final ProvisionListener l,
                                 final String secret, final String name) {
        if (l == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    l.onProvisioned(secret, name);
                } catch (RuntimeException e) {
                    Log.w(TAG, "ProvisionListener callback failed", e);
                }
            }
        });
    }

    private void postProvisionFailed(final ProvisionListener l,
                                     final int httpCode,
                                     final String detail) {
        if (l == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    l.onProvisionFailed(httpCode, detail);
                } catch (RuntimeException e) {
                    Log.w(TAG, "ProvisionListener callback failed", e);
                }
            }
        });
    }

    // ------------------------------------------------- provisioning answer

    /** The relay-token state of a provisioning answer (plan 2026-12-27,
     *  rig-web relay via the hub section 8.2): the optional
     *  relay_token field carries the hub's shared token — or an
     *  explicit JSON null (the relay is OFF: erase the stored token and
     *  its origin pin) — or is absent altogether (an older rig: keep
     *  whatever is stored). */
    static final int RELAY_TOKEN_UNCHANGED = 0;
    static final int RELAY_TOKEN_SET = 1;
    static final int RELAY_TOKEN_CLEAR = 2;

    /** The parsed provisioning answer: pure data (the parse function
     *  below is static and side-effect free, the historyPath pattern)
     *  so the JVM tests pin the relay_token handling off-device;
     *  org.json is on the test classpath. */
    static final class ProvisionAnswer {
        /** The device secret ("" when absent or the body did not parse
         *  — the exchange fails as it always did). */
        final String secret;
        /** The account name ("" when the answer carried none). */
        final String name;
        /** RELAY_TOKEN_UNCHANGED / _SET / _CLEAR. */
        final int relayTokenState;
        /** The token string (non-null only when relayTokenState ==
         *  RELAY_TOKEN_SET). */
        final String relayToken;

        ProvisionAnswer(String secret, String name, int relayTokenState,
                        String relayToken) {
            this.secret = secret;
            this.name = name;
            this.relayTokenState = relayTokenState;
            this.relayToken = relayToken;
        }
    }

    /** Parses a provisioning answer body (the exchange already answered
     *  2xx): the secret, the account name and the optional relay_token
     *  field. Never throws — an unparsable body yields an empty secret,
     *  so the caller fails the exchange exactly as before. */
    static ProvisionAnswer parseProvisionAnswer(String body) {
        // "" from the start: an unparsable body must read exactly like
        // a body without the secret key (the caller fails the exchange
        // on an empty secret either way)
        String secret = "";
        String name = "";
        int relayState = RELAY_TOKEN_UNCHANGED;
        String relayToken = null;
        try {
            JSONObject o = new JSONObject(body);
            secret = o.optString("secret", "");
            if (o.has("name") && !o.isNull("name")) {
                name = String.valueOf(o.opt("name"));
            }
            if (o.has("relay_token")) {
                if (o.isNull("relay_token")) {
                    relayState = RELAY_TOKEN_CLEAR;
                } else {
                    Object v = o.opt("relay_token");
                    relayToken = v == null ? "" : String.valueOf(v).trim();
                    // The rig sends a token or null; an empty string is
                    // a defensive reading of the same "relay off"
                    // intent — erase the stored pair instead of
                    // persisting a token that can never ride a request.
                    relayState = relayToken.length() == 0
                            ? RELAY_TOKEN_CLEAR : RELAY_TOKEN_SET;
                }
            }
        } catch (JSONException e) {
            // 2xx without a JSON body: no secret to hand over
        }
        return new ProvisionAnswer(secret, name, relayState, relayToken);
    }

    /** Persists the answer's relay token (plan 2026-12-27 section 8.2):
     *  SET stores the token pinned to the base the exchange went to
     *  (the QR's origin IS the hub origin), CLEAR erases both keys.
     *  RigClient holds the application context, so the persistence
     *  happens here — ScanActivity keeps persisting only the base URL
     *  and the account secret. */
    private void persistRelayToken(ProvisionAnswer answer, String base) {
        if (answer.relayTokenState == RELAY_TOKEN_SET) {
            Prefs.setRelayToken(ctx, answer.relayToken);
            Prefs.setRelayOrigin(ctx, base);
        } else if (answer.relayTokenState == RELAY_TOKEN_CLEAR) {
            Prefs.setRelayToken(ctx, "");
            Prefs.setRelayOrigin(ctx, "");
        }
    }

    /** POST /api/power {"action": "reboot"|"shutdown"}. */
    public void power(final String action, final ActionListener l) {
        String body = "{}";
        try {
            JSONObject json = new JSONObject();
            json.put("action", action);
            body = json.toString();
        } catch (JSONException e) {
            // put(String, String) cannot fail on org.json; defensive only
        }
        postAction(POWER_PATH, body, l);
    }

    /** POST /api/models/{id}/start (the handler takes no body; {} keeps it
     *  a valid JSON document). */
    public void startModel(String id, ActionListener l) {
        postAction(modelActionPath(id, "start"), "{}", l);
    }

    /** POST /api/models/{id}/stop. */
    public void stopModel(String id, ActionListener l) {
        postAction(modelActionPath(id, "stop"), "{}", l);
    }

    // ---------------------------------------------------------------- models

    public interface ModelsListener {
        void onModels(ModelsSnapshot m);

        void onError(String detail);
    }

    /** GET /api/models (async; safe to call repeatedly). */
    public void fetchModels(final ModelsListener l) {
        fetchAsync(MODELS_PATH, MAX_BODY_CHARS_SMALL, new FetchCallback() {
            @Override
            public void onBody(String body) {
                try {
                    final ModelsSnapshot m = SnapshotParser.parseModels(body);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            l.onModels(m);
                        }
                    });
                } catch (JSONException e) {
                    postError(l, "bad models payload: " + e.getMessage());
                }
            }

            @Override
            public void onFailure(String detail) {
                postError(l, detail);
            }
        });
    }

    // ---------------------------------------------------------------- stats

    public interface StatsListener {
        void onStats(StatsSnapshot s);

        void onStatsError(String detail);
    }

    /**
     * GET /api/stats (async; safe to call repeatedly). The window is a
     * preset name (day|week|month|all) or {@code "custom"} with the
     * drill-down bounds: {@code from}/{@code to} are epoch seconds and
     * ride only for custom (the server clamps them to now and caps the
     * span; garbage falls back to its week default — the parser accepts
     * whatever comes back). Not part of the poll loop: the Stats screen
     * decides when to fetch (open, period change, drill-down).
     */
    public void fetchStats(final String window, final double from,
                           final double to, final StatsListener l) {
        fetchAsync(statsPath(window, from, to), MAX_BODY_CHARS_SMALL,
                new FetchCallback() {
                    @Override
                    public void onBody(String body) {
                        try {
                            final StatsSnapshot s =
                                    SnapshotParser.parseStats(body);
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    l.onStats(s);
                                }
                            });
                        } catch (JSONException e) {
                            postStatsError(l, "bad stats payload: "
                                    + e.getMessage());
                        }
                    }

                    @Override
                    public void onFailure(String detail) {
                        postStatsError(l, detail);
                    }
                });
    }

    /**
     * The stats request path (android/rig-web-kiosk/docs/API.md «Статистика»): the window
     * parameter for the presets, window=custom plus from/to for the
     * drill-down bounds. Package-private and side-effect free so the
     * JVM tests pin the exact wire shape (the historyPath pattern).
     */
    static String statsPath(String window, double from, double to) {
        String w = window == null || window.length() == 0 ? "week" : window;
        if ("custom".equals(w) && from > 0 && to > from) {
            return STATS_PATH + "?window=custom&from=" + (long) from
                    + "&to=" + (long) to;
        }
        return STATS_PATH + "?window=" + w;
    }

    // --------------------------------------------------------------- history

    public interface HistoryListener {
        void onHistory(HistoryPoint[] points);

        void onHistoryError(String detail);
    }

    /** The ring refresh listeners (C1, charts unification 2026-12-30):
     *  the Strata screen registers while visible (onResume/onPause); the
     *  ring-refresh worker delivers every due ring refresh to all of them
     *  on the main thread. CopyOnWrite like the snapshot callbacks:
     *  add/remove from the main thread, iteration on the worker. No
     *  listener = no refresh requests at all. */
    private final CopyOnWriteArrayList<HistoryListener> ringListeners =
            new CopyOnWriteArrayList<HistoryListener>();

    /** The fetch window each registered listener declares (batch-K2,
     *  charts unification remainder): the dashboard declares its chart
     *  window + viewport lead (the refresh must fill the widest visible
     *  window), plain registrations keep the default 60 s. The worker
     *  fetches the MAX over the registered listeners. */
    private final ConcurrentHashMap<HistoryListener, Integer> ringWindows =
            new ConcurrentHashMap<HistoryListener, Integer>();

    /** Register a ring refresh listener (main thread): every due refresh
     *  delivers onHistory/onHistoryError to it on the main thread while
     *  it stays registered. */
    public void addHistoryListener(HistoryListener l) {
        addHistoryListener(l, HISTORY_REFRESH_WINDOW_S);
    }

    /** Register a ring refresh listener with an explicit fetch window
     *  (batch-K2): the window is clamped to [1, HISTORY_WINDOW_S] and
     *  re-registration updates it in place (a screen whose chart window
     *  changed simply registers again). */
    public void addHistoryListener(HistoryListener l, int windowS) {
        if (l != null) {
            ringListeners.addIfAbsent(l);
            ringWindows.put(l, Math.max(1,
                    Math.min(windowS, HISTORY_WINDOW_S)));
        }
    }

    /** Unregister a ring refresh listener (a screen's onPause):
     *  no further refresh deliveries until it registers again. */
    public void removeHistoryListener(HistoryListener l) {
        ringListeners.remove(l);
        ringWindows.remove(l);
    }

    /** The window the next ring refresh fetches: the max over the
     *  registered listeners (the default for a listener without an
     *  explicit declaration). Package-private: the worker reads it. */
    int ringWindowS() {
        int w = HISTORY_REFRESH_WINDOW_S;
        for (HistoryListener l : ringListeners) {
            Integer lw = ringWindows.get(l);
            if (lw != null && lw > w) {
                w = lw;
            }
        }
        return w;
    }

    /** The fan-out delivery target the ring-refresh worker feeds with
     *  every due ring refresh (created once — the cadence must not
     *  allocate): each registered listener is invoked on the main thread;
     *  one broken listener never blocks the others. */
    private final HistoryListener ringFan = new HistoryListener() {
        @Override
        public void onHistory(HistoryPoint[] points) {
            for (HistoryListener l : ringListeners) {
                try {
                    l.onHistory(points);
                } catch (RuntimeException e) {
                    Log.w(TAG, "ring listener onHistory failed", e);
                }
            }
        }

        @Override
        public void onHistoryError(String detail) {
            for (HistoryListener l : ringListeners) {
                try {
                    l.onHistoryError(detail);
                } catch (RuntimeException e) {
                    Log.w(TAG, "ring listener onHistoryError failed", e);
                }
            }
        }
    };

    /**
     * GET /api/kiosk/history (async; safe to call repeatedly — every call
     * gets its own thread). Not part of the poll loop: the caller decides
     * when to seed the charts (startup, connectivity recovery). The
     * recurring C1 ring refresh (charts unification 2026-12-30) does NOT
     * go through this entry point — it runs on the dedicated ring-refresh
     * worker ({@link #refreshHistoryRing()}) at its own 1 s cadence while
     * a ring listener is registered.
     *
     * E-5 phase 2: the body is consumed as a STREAM ({@link
     * HistoryStreamParser}) straight into the {@link HistoryPoint} ring —
     * the ~6 MB body is never materialized as a String and no full-body
     * org.json DOM is built (the largest transient drops from ~50 MB to
     * the ring plus one point's DOM and the 64 KiB read window). The
     * defences around the largest transient allocation of the app: the
     * seed is deferred while the framework reports memory pressure (F4),
     * the stream is capped at its own endpoint limit with the check
     * strictly before each char is consumed (F2), and the selection is
     * logged with the Dalvik heap level at both ends for the acceptance
     * measurements (F5).
     *
     * E-5 phase 3: the request is limited to the chart window
     * ({@link #historyPath()} sends window_s=960), so the seed carries
     * what the charts actually draw instead of the whole ring; an old
     * server ignores the unknown parameter and answers the full ring —
     * the parser accepts any point count, the seed degrades gracefully.
     */
    public void fetchHistory(final HistoryListener l) {
        if (memoryPressure) {
            // E-5 F4: the seed would run into a tight heap right at the
            // moment of shortage; the charts fill from live polls
            // anyway, so skipping the seed is the harmless degradation
            // (both callers already ignore the history error by design).
            Log.i(TAG, "history seed deferred: memory pressure, "
                    + heapText());
            postHistoryError(l, "history seed deferred: memory pressure");
            return;
        }
        // E-5 F5: heap level at the selection moment; the worker's
        // "history parsed" line reports the level after the parse peak.
        Log.i(TAG, "history fetch: " + heapText());
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                fetchHistoryStream(l);
            }
        }, "rigclient-history");
        t.start();
    }

    /**
     * The streaming history worker (E-5 phase 2): consumes the response
     * body chunk-by-chunk into the ring — no full-body String, no
     * full-body DOM. Exactly one terminal callback per selection:
     * onHistory on success, onHistoryError on a bad payload, a stream
     * failure or the cap abort. Unlike the pooled poll GETs (K23), this
     * one-shot seed still disconnects: it runs rarely outside the poll
     * hot path, and a body aborted at the cap could not be reused
     * anyway — the disconnect frees the socket right away.
     *
     * <p>The C1 ring refresh reuses this worker on the poll worker
     * thread (its own 1 s cadence — see {@link #refreshHistoryRing()})
     * with the drawn-window path and the diagnostic logging off; the
     * streaming parse keeps the bounded-memory contract even when an old
     * server ignores window_s and answers the full ring.</p>
     */
    private void fetchHistoryStream(final HistoryListener l) {
        fetchHistoryStream(historyPath(), l, true);
    }

    /** The streaming worker for an explicit request path; {@code log}
     *  keeps the E-5 F5 selection lines on the rare one-shot seed and
     *  silences them on the 1 s ring refresh (a log line per second
     *  would flood logcat). */
    private void fetchHistoryStream(final String path,
                                    final HistoryListener l,
                                    final boolean log) {
        HttpURLConnection c = null;
        try {
            String url = baseUrl();
            if (url.length() == 0) {
                postHistoryError(l, "rig URL not configured");
                return;
            }
            String full = url + path;
            c = open(full, relayHeaderValue(full));
            c.setRequestMethod("GET");
            c.setUseCaches(false);
            int code = c.getResponseCode();
            String message = c.getResponseMessage();
            if (code >= 200 && code < 300) {
                // E-5 F2: the cap is enforced per char inside the parser,
                // strictly before anything accumulates.
                HistoryStreamParser.Result r = HistoryStreamParser.parse(
                        c.getInputStream(), MAX_BODY_CHARS_HISTORY);
                // E-5 F5: one line per selection — consumed chars, point
                // count and the heap right after the parse peak (on
                // Dalvik maxMemory() is the growth limit).
                if (log) {
                    Log.i(TAG, "history parsed: chars=" + r.chars
                            + " consumed, points=" + r.points.length + ", "
                            + heapText());
                }
                final HistoryPoint[] points = r.points;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        l.onHistory(points);
                    }
                });
            } else {
                // Error bodies stay small: the SMALL cap applies, and the
                // existing failureText mapping produces the detail.
                HttpResult r = new HttpResult(code, readStream(
                        c.getErrorStream(), c.getContentLength(),
                        MAX_BODY_CHARS_SMALL), message);
                postHistoryError(l, failureText(r));
            }
        } catch (JSONException e) {
            postHistoryError(l, "bad history payload: " + e.getMessage());
        } catch (IOException e) {
            // Covers the stream failure and the cap abort alike.
            postHistoryError(l, describe(e));
        } catch (Throwable err) {
            // E-5 F3: an Error (OOM et al.) anywhere in the selection is
            // reported as a history failure instead of killing the
            // process.
            Log.e(TAG, "history worker failed", err);
            postHistoryError(l, describe(err));
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /**
     * ONE ring refresh on the poll worker (C1, charts unification
     * 2026-12-30): GET the drawn window and fan the parsed ring out to
     * every registered ring listener (main thread). The fetch window is
     * the max over the registered listeners ({@link #ringWindowS()},
     * batch-K2): the dashboard declares its chart window + viewport lead
     * so the replace never under-fills the widest visible window, the
     * Strata screen keeps the default 60 s. The fetch reuses the proven
     * streaming worker with the refresh path and the diagnostic logging
     * off — the 1 s cadence would flood logcat otherwise. A failure
     * delivers onHistoryError; the listeners keep the last good ring (the
     * charts freeze behind the stale banner — there is NO local
     * accumulation fallback for these series anymore).
     */
    private void refreshHistoryRing() {
        fetchHistoryStream(historyPath(ringWindowS()), ringFan, false);
    }

    // ----------------------------------------------------------- poll loop

    private void pollLoop(int gen) {
        long backoffMs = BACKOFF_MIN_MS;
        int consecutive = 0;
        while (running && gen == generation) {
            long interval = Math.max(MIN_INTERVAL_MS, Prefs.pollMs(ctx));
            // eco floor (user A4): discharging below 30 % keeps the gentle
            // 2 s poll even though the default interval is 1 s
            if (ecoPollFloor && interval < ECO_POLL_FLOOR_MS) {
                interval = ECO_POLL_FLOOR_MS;
            }

            Snapshot snapshot = null;
            String error = null;
            try {
                String url = baseUrl();
                if (url.length() == 0) {
                    error = "rig URL not configured";
                } else {
                    try {
                        String stateUrl = url + STATE_PATH;
                        HttpResult r = httpGet(stateUrl,
                                MAX_BODY_CHARS_SMALL, null,
                                relayHeaderValue(stateUrl));
                        if (r.isOk()) {
                            try {
                                if (lastSnapshot != null
                                        && r.body.equals(lastRawBody)) {
                                    snapshot = lastSnapshot;   // idle feed: no parse
                                } else {
                                    snapshot = SnapshotParser.parse(r.body);
                                    lastRawBody = r.body;
                                    lastSnapshot = snapshot;
                                }
                            } catch (JSONException e) {
                                error = "bad state payload: " + e.getMessage();
                            }
                        } else {
                            error = failureText(r);
                        }
                    } catch (IOException e) {
                        error = describe(e);
                    }
                    // K31: the passive ensure-login attempt (armed by
                    // poll startup with a stored secret and by the
                    // secret-set moments; single-flight via
                    // AuthEnsurePolicy). Runs on THIS worker between
                    // the state GET and the auth-status probe, so the
                    // same tick's probe already carries the fresh
                    // cookie. Inert when nothing is pending (one
                    // policy read per tick); never touches the
                    // snapshot result.
                    runPendingAuthEnsure();
                    // K22: the auth status piggybacks the same tick — one
                    // extra GET on the same worker thread, no new loop.
                    // The session cookie rides it (the server answers
                    // {@code authed} from the cookie). A failure keeps the
                    // last known state (web authStatus.ts degrades
                    // silently) and never touches the snapshot result:
                    // the auth surfaces are auxiliary, the poll contract
                    // stays intact.
                    // C3-SEC2: the probe deliberately carries no relay
                    // header (the fourth httpGet argument is null):
                    // /api/auth/status is outside the hub whitelist (both
                    // tables: vps-hub/src/whitelist.rs and server/relay.py),
                    // so in hub mode the answer is 404 and the «Режим»
                    // chip keeps its last known state — a deliberate
                    // degradation; the contract is the hub whitelist
                    // (android/rig-web-kiosk/docs/API.md), which stays unchanged.
                    try {
                        HttpResult ar = httpGet(url + AUTH_STATUS_PATH,
                                MAX_BODY_CHARS_SMALL, auth.sessionCookie(),
                                null);
                        if (ar.isOk()) {
                            AuthStatus.update(ar.body);
                        }
                    } catch (Exception authIgnored) {
                        // silent by design: the last known state stays
                    }
                }
            } catch (Throwable t) {
                // E-5 F3: any Error (OOM et al.) inside the request or the
                // parse counts as a poll failure — back off and retry
                // instead of letting it kill the process. The kiosk
                // degrades (connection banner), never dies.
                Log.e(TAG, "poll iteration failed", t);
                error = describe(t);
                snapshot = null;
            }

            if (!running) {
                break; // stopped during the request: exit silently
            }
            if (gen != generation) {
                break; // superseded by a newer start(): drop the stale result
            }

            if (snapshot != null) {
                consecutive = 0;
                backoffMs = BACKOFF_MIN_MS;
                // E-5 F4: a successful poll means the heap copes again —
                // lift the history-seed deferral (research E-5 §5.1 F4).
                memoryPressure = false;
                postSnapshot(snapshot);
                sleepUntil(System.currentTimeMillis() + interval);
            } else {
                consecutive++;
                postConnectionError(consecutive, error);
                long wait = Math.max(interval, Math.min(backoffMs, BACKOFF_MAX_MS));
                backoffMs = Math.min(backoffMs * 2, BACKOFF_MAX_MS);
                sleepUntil(System.currentTimeMillis() + wait);
            }
        }
    }

    /**
     * Runs ONE due passive ensure-login attempt (K31) on the poll
     * worker. Single-flight: the policy collapses concurrent triggers
     * into the one pending attempt, and a held session is never
     * re-established (AuthSession.ensure short-circuits on the
     * cookie). The attempt runs between the tick's state GET and the
     * auth-status probe, so the probe already carries the fresh cookie
     * — the login POST carries the secret in its body, the probe stays
     * the ONE cookie-carrying GET (the K22 invariant). Outcomes:
     * READY / NO_SECRET / DISABLED are terminal — DISABLED is the
     * server answering 404, authorization is off there: degrade
     * silently, no retry loop; the policy re-arms on the next secret
     * change or poll startup. FAILED — a rejected (401), rate-limited
     * (429), unexpected or socket-level failure — re-arms with the
     * bounded backoff (first retry after the 60 s server error window,
     * then doubling to the 5-minute cap; attempts only ever run on
     * poll ticks, never faster than the poll period — AuthEnsurePolicy).
     * Only status lines are logged — never the secret, never the cookie.
     */
    private void runPendingAuthEnsure() {
        long epoch = authEnsure.takeAttempt(System.currentTimeMillis());
        if (epoch < 0) {
            return;   // nothing pending: the inert path, one policy read
        }
        boolean failed;
        try {
            failed = auth.ensure(transport) == AuthSession.FAILED;
        } catch (Throwable t) {
            // The rig is down (or anything else): the bounded retry
            // path treats it like a failed answer. The exception text
            // never carries the secret — the login body stays out of
            // every socket-level message (the E-5 F3 degradation
            // discipline).
            Log.i(TAG, "passive ensure login failed: " + describe(t));
            failed = true;
        }
        if (failed) {
            authEnsure.onFailure(System.currentTimeMillis(), epoch);
        } else {
            authEnsure.onTerminal(epoch);
        }
    }

    /**
     * Sleep until the deadline; wakes early on pollNow()/stop() or on
     * interrupt. The wakeNow flag also covers a wake that arrives while the
     * worker is away on the HTTP request.
     */
    private void sleepUntil(long deadlineMs) {
        synchronized (lock) {
            while (running) {
                if (wakeNow) {
                    wakeNow = false;
                    return;
                }
                long remaining = deadlineMs - System.currentTimeMillis();
                if (remaining <= 0) {
                    return;
                }
                try {
                    lock.wait(remaining);
                } catch (InterruptedException e) {
                    // stop() interrupt: the loop head re-checks running
                }
            }
        }
    }

    // ------------------------------------------------------------- async GET

    private interface FetchCallback {
        /** Success: the response body (called on the worker thread). */
        void onBody(String body);

        /** Failure: a null-safe detail text (called on the worker thread). */
        void onFailure(String detail);
    }

    /** One-shot async GET {base}{path} on its own thread (fire-and-forget).
     *  {@code maxChars} is the endpoint body cap (E-5 F2). */
    private void fetchAsync(final String path, final int maxChars,
                            final FetchCallback cb) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String url = baseUrl();
                    if (url.length() == 0) {
                        cb.onFailure("rig URL not configured");
                        return;
                    }
                    try {
                        String full = url + path;
                        HttpResult r = httpGet(full, maxChars, null,
                                relayHeaderValue(full));
                        if (r.isOk()) {
                            cb.onBody(r.body);
                        } else {
                            cb.onFailure(failureText(r));
                        }
                    } catch (IOException e) {
                        cb.onFailure(describe(e));
                    }
                } catch (Throwable err) {
                    // E-5 F3: an Error (OOM et al.) anywhere in the fetch —
                    // including inside the callback's parse path — is
                    // reported as a normal failure instead of killing the
                    // process.
                    Log.e(TAG, "fetch worker failed", err);
                    cb.onFailure(describe(err));
                }
            }
        }, "rigclient-fetch");
        t.start();
    }

    // ---------------------------------------------------------- async POST

    private void postAction(final String path, final String body,
                            final ActionListener l) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                AuthSession.Outcome o;
                try {
                    String url = baseUrl();
                    if (url.length() == 0) {
                        postResult(l, false, 0, "rig URL not configured");
                        return;
                    }
                    // The mutation runs under the auth session: the device
                    // secret is exchanged for the rigweb_session cookie
                    // once, the cookie rides every mutation POST, and a
                    // 401 answer triggers exactly one re-login + retry
                    // (AuthSession; GET paths stay cookie-free).
                    o = auth.runMutation(url + path, body, transport);
                } catch (Throwable err) {
                    // E-5 F3: an Error anywhere in the action path is
                    // reported as a failed action, never a dead process.
                    Log.e(TAG, "action worker failed", err);
                    postResult(l, false, 0, describe(err));
                    return;
                }
                postOutcome(l, o);
            }
        }, "rigclient-action");
        t.start();
    }

    /** Maps the auth-session outcome onto the ActionListener triple: a
     *  mutation answer maps exactly as a plain POST always did; a login
     *  answer that stopped the run carries the fixed kiosk texts (401
     *  "secret rejected", 429 "login rate limited") or the answer's own
     *  failure text; a socket failure reports httpCode 0 like any network
     *  error. The UI maps the 401/429 codes itself (API.md «Мутации под
     *  авторизацией»). */
    private void postOutcome(final ActionListener l, AuthSession.Outcome o) {
        if (o.network != null) {
            postResult(l, false, 0, describe(o.network));
            return;
        }
        if (o.login != null) {
            HttpResult lr = new HttpResult(o.login.code, o.login.body,
                    o.login.message);
            String error;
            if (o.login.code == 401) {
                error = "secret rejected";
            } else if (o.login.code == 429) {
                error = "login rate limited";
            } else {
                error = failureText(lr);
            }
            postResult(l, false, lr.code, error);
            return;
        }
        HttpResult r = new HttpResult(o.answer.code, o.answer.body,
                o.answer.message);
        postResult(l, r.isOk() && bodyOk(r.body), r.code,
                r.isOk() ? null : failureText(r));
    }

    private static String modelActionPath(String id, String action) {
        return MODELS_PATH + "/" + encodePath(id) + "/" + action;
    }

    /** Path-segment encoding mirroring the web client's encodeURIComponent. */
    private static String encodePath(String s) {
        if (s == null) {
            return "";
        }
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return s; // UTF-8 is guaranteed on Android
        }
    }

    // -------------------------------------------------------------- HTTP core

    /** One HTTP answer: status, body and reason phrase. Package-private
     *  together with the {@link #httpGet(String, int)} seam so the K23
     *  keep-alive pins can read the fields off-device. */
    static final class HttpResult {
        final int code;
        final String body;
        final String message;

        HttpResult(int code, String body, String message) {
            this.code = code;
            this.body = body;
            this.message = message;
        }

        boolean isOk() {
            return code >= 200 && code < 300;
        }
    }

    private static HttpURLConnection open(String url, String relayHeader)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (c instanceof HttpsURLConnection) {
            // K12 (2026-12-26): the rig serves https through OpenSSL 3.5
            // (TLS 1.2+ only); the API 19 platform defaults to the old
            // protocols and the rig closes the handshake. The factory
            // enables the intersection of the platform-supported
            // protocols with {TLSv1.3, TLSv1.2} on every socket it
            // creates: forced TLS 1.2 on API 19, byte-identical default
            // on modern devices (TlsSocketFactory — trust untouched).
            // A null result (broken platform stack) keeps the previous
            // platform-default behaviour.
            SSLSocketFactory tls = TlsSocketFactory.get();
            if (tls != null) {
                ((HttpsURLConnection) c).setSSLSocketFactory(tls);
            }
        }
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setRequestProperty("User-Agent", USER_AGENT);
        if (relayHeader != null) {
            // The hub leg (plan 2026-12-27, rig-web relay via the hub
            // section 8.2): the relay token rides the request; null =
            // no header (LAN base URL, a foreign origin, or an endpoint
            // that carries no token — provisioning).
            c.setRequestProperty("X-Rigweb-Relay", relayHeader);
        }
        return c;
    }

    /**
     * History request path with the window parameter (E-5 phase 3,
     * API.md «GET /api/kiosk/history» → «window_s»): the seed asks for
     * its chart window instead of the whole ring. Package-private and
     * side-effect free so the JVM tests pin the exact wire shape (the
     * Prefs.coercePollMs pattern).
     */
    static String historyPath() {
        return historyPath(HISTORY_WINDOW_S);
    }

    /** The same path for an explicit window: the C1 ring refresh asks
     *  for the drawn 60 s window, the seed keeps its wide one. */
    static String historyPath(int windowS) {
        return HISTORY_PATH + "?window_s=" + windowS;
    }

    /**
     * The X-Rigweb-Relay header value for a request to {@code baseUrl},
     * or null when the header must stay OFF (plan 2026-12-27, rig-web
     * relay via the hub section 8.2). The stored token rides a request
     * only while the request's origin equals the origin the token is
     * pinned to (Prefs.KEY_RELAY_ORIGIN): after a manual URL switch —
     * the settings field accepts http:// too — or a token whose pin was
     * cleared, nothing leaks to a different server. The FULL normalized
     * origin decides (scheme + host + explicit non-default port), never
     * the host alone: a host-only comparison would send the token in
     * clear across schemes (http vs https). Scheme and host compare
     * case-insensitively; 80/443 count only as explicit ports of a
     * DIFFERENT scheme. Pure and static (the historyPath pattern) so
     * the JVM tests exercise it off-device — the callers read Prefs and
     * pass the values in; Prefs is never touched inside here.
     */
    static String relayHeader(String baseUrl, String token, String origin) {
        if (token == null || token.trim().length() == 0) {
            return null;
        }
        if (origin == null || origin.trim().length() == 0) {
            return null;
        }
        String mine = normalizeOrigin(baseUrl);
        String pinned = normalizeOrigin(origin);
        if (mine == null || pinned == null || !mine.equals(pinned)) {
            return null;
        }
        return token.trim();
    }

    /**
     * The normalized origin of a URL: {@code scheme://host[:port]} with
     * scheme and host lowercase, the port kept only when explicit and
     * non-default for the scheme (80 for http, 443 for https), any
     * path/query/fragment dropped. null when the URL does not parse OR
     * carries a scheme other than http/https — an unparsable or foreign
     * origin never matches, so the token stays home.
     */
    static String normalizeOrigin(String url) {
        if (url == null) {
            return null;
        }
        try {
            URL u = new URL(url.trim());
            String scheme = u.getProtocol().toLowerCase(Locale.ROOT);
            // http/https only: the kiosk speaks these two schemes and
            // nothing else, so any other scheme (ftp, file, ...) is a
            // foreign origin by definition
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return null;
            }
            String host = u.getHost();
            if (host == null || host.length() == 0) {
                return null;
            }
            StringBuilder sb = new StringBuilder(scheme)
                    .append("://")
                    .append(host.toLowerCase(Locale.ROOT));
            int port = u.getPort();
            if (port > 0
                    && !("http".equals(scheme) && port == 80)
                    && !("https".equals(scheme) && port == 443)) {
                sb.append(':').append(port);
            }
            return sb.toString();
        } catch (MalformedURLException e) {
            return null;
        }
    }

    /** Package-private seam for the JVM keep-alive pins (K23,
     *  RigClientKeepAliveTest — the {@link #historyPath()} pattern):
     *  drives the real HttpURLConnection pooling/retry path against a
     *  local socket server. */
    static HttpResult httpGet(String url, int maxChars)
            throws IOException {
        return httpGet(url, maxChars, null, null);
    }

    /** The GET with an optional session cookie (K22: the auth-status
     *  probe reads the session's server-side truth — the ONE GET that
     *  carries it; every other GET passes null and stays cookie-free)
     *  and an optional X-Rigweb-Relay header (plan 2026-12-27, rig-web
     *  relay via the hub section 8.2: the poll GETs carry it whenever the
     *  origin is pinned to the stored token's; null = direct LAN request).
     *
     *  K23 (user requests 2026-12-26: keep-alive + reconnect on drop)
     *  gives every GET two contracts:
     *  KEEP-ALIVE — the connection is never disconnected: the body is
     *  read fully and the stream closed, which hands the TLS connection
     *  back to the platform pool and lets the next poll tick reuse it
     *  instead of paying a fresh TCP+TLS handshake every interval. A
     *  body aborted at the cap leaves the stream unconsumed, so the
     *  platform discards that connection — correctness preserved, only
     *  the reuse lost.
     *  RECONNECT — the first attempt failing with IOException triggers
     *  EXACTLY ONE retry inside this request on a fresh connection
     *  (GET is idempotent, the replay is safe; the failed attempt's
     *  dead socket is already discarded by the platform). A second
     *  failure propagates like today: the poll loop shows the
     *  connection-error state and the next tick tries again.
     *  Mutations get no such retry — see {@link #httpPost}. */
    private static HttpResult httpGet(String url, int maxChars,
                                      String cookie, String relayHeader)
            throws IOException {
        try {
            return httpGetOnce(url, maxChars, cookie, relayHeader);
        } catch (IOException first) {
            Log.w(TAG, "GET failed, reconnecting once: " + describe(first),
                    first);
            return httpGetOnce(url, maxChars, cookie, relayHeader);
        }
    }

    /** ONE GET attempt on its own connection — the unit the K23
     *  keep-alive/retry pair in {@link #httpGet(String, int, String, String)}
     *  drives. The response is read fully and the stream closed, but
     *  the connection is NOT disconnected: a fully consumed response
     *  lets the platform pool it for the next request to the same
     *  host. A failure anywhere leaves the half-open connection to the
     *  platform's discard path — nothing to clean up here. */
    private static HttpResult httpGetOnce(String url, int maxChars,
                                          String cookie, String relayHeader)
            throws IOException {
        HttpURLConnection c = open(url, relayHeader);
        c.setRequestMethod("GET");
        c.setUseCaches(false);
        if (cookie != null) {
            c.setRequestProperty("Cookie",
                    AuthSession.COOKIE_NAME + "=" + cookie);
        }
        int code = c.getResponseCode();
        String message = c.getResponseMessage();
        String body = readStream(
                code >= 200 && code < 300
                        ? c.getInputStream() : c.getErrorStream(),
                c.getContentLength(), maxChars);
        return new HttpResult(code, body, message);
    }

    /** The POST with an optional Cookie header (the mutation session
     *  cookie, {@code rigweb_session=<value>}; null = no cookie — the
     *  pre-authorization behaviour) and the optional X-Rigweb-Relay
     *  header (null = no relay header).
     *
     *  K23: unlike the GETs, a POST is NEVER replayed automatically and
     *  keeps its disconnect(): when the answer is lost after the request
     *  reached the rig, the outcome is ambiguous — replaying could apply
     *  the mutation twice (a reboot sent twice, a model started and
     *  stopped...). The caller (the auth session, the UI) owns every
     *  retry decision; the disconnect also keeps mutations off the
     *  connections the pooled GETs reuse. */
    private static HttpResult httpPost(String url, String body, int maxChars,
                                       String cookie, String relayHeader)
            throws IOException {
        HttpURLConnection c = open(url, relayHeader);
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type",
                    "application/json; charset=utf-8");
            if (cookie != null) {
                c.setRequestProperty("Cookie", cookie);
            }
            OutputStream os = c.getOutputStream();
            try {
                os.write(body.getBytes("UTF-8"));
                os.flush();
            } finally {
                os.close();
            }
            int code = c.getResponseCode();
            String resp = readStream(code >= 200 && code < 300
                    ? c.getInputStream() : c.getErrorStream(),
                    c.getContentLength(), maxChars);
            return new HttpResult(code, resp, c.getResponseMessage());
        } finally {
            c.disconnect();
        }
    }

    /**
     * POST /api/auth/login {"token": secret} — the credential exchange of
     * the mutation auth session. The request body carries the secret and
     * is NEVER logged; neither is the cookie value the answer sets. The
     * returned answer carries the raw Set-Cookie header values for
     * {@link AuthSession#extractSessionCookie}; the body stays capped like
     * every other endpoint (the login reply is tiny). API 19-safe:
     * HttpURLConnection + getHeaderFields only.
     *
     *  K23: like every mutation POST this keeps disconnect() and gets no
     *  automatic retry — an ambiguous login outcome must never be
     *  replayed silently; every retry decision belongs to
     *  {@link AuthSession}.
     */
    private static AuthSession.Answer httpLogin(String url, String secret,
                                                String relayHeader)
            throws IOException {
        HttpURLConnection c = open(url, relayHeader);
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type",
                    "application/json; charset=utf-8");
            String payload = "{}";
            try {
                JSONObject json = new JSONObject();
                json.put("token", secret);
                payload = json.toString();
            } catch (JSONException e) {
                // put(String, String) cannot fail on org.json; defensive
                // only (the server then answers 400 for the empty token)
            }
            OutputStream os = c.getOutputStream();
            try {
                os.write(payload.getBytes("UTF-8"));
                os.flush();
            } finally {
                os.close();
            }
            int code = c.getResponseCode();
            String body = readStream(code >= 200 && code < 300
                    ? c.getInputStream() : c.getErrorStream(),
                    c.getContentLength(), MAX_BODY_CHARS_SMALL);
            // The header NAME is matched case-insensitively (the platform
            // hands the raw name back); the cookie-name parsing itself
            // lives in AuthSession.extractSessionCookie.
            List<String> cookies = new ArrayList<String>();
            Map<String, List<String>> headers = c.getHeaderFields();
            if (headers != null) {
                for (Map.Entry<String, List<String>> e
                        : headers.entrySet()) {
                    if (e.getKey() != null
                            && "Set-Cookie".equalsIgnoreCase(e.getKey())
                            && e.getValue() != null) {
                        cookies.addAll(e.getValue());
                    }
                }
            }
            return new AuthSession.Answer(code, body,
                    c.getResponseMessage(), cookies);
        } finally {
            c.disconnect();
        }
    }

    /** Per-endpoint response body caps (E-5 F2). The old single 16M cap
     *  let one body occupy a 32 MB char[] — a quarter of the tablet's
     *  ~128 MiB heap growth limit — and refused the body only after the
     *  full accumulation. The caps are now endpoint-tight and enforced
     *  before each chunk is appended; a body above the cap fails with an
     *  IOException (the existing degradation path: the charts seed from
     *  live polls). Small endpoints (state/models/action replies) carry
     *  tens of kilobytes in practice, so 1M chars is a 10-100x headroom;
     *  the history ring measured ~6M chars (API.md), so its cap keeps a
     *  +33% headroom for a bigger HISTORY_SEC or more GPUs
     *  (research E-5 §2, §5.1 F2). */
    private static final int MAX_BODY_CHARS_SMALL = 1024 * 1024;
    private static final int MAX_BODY_CHARS_HISTORY = 8 * 1024 * 1024;

    /**
     * Reads a UTF-8 response body, refusing anything above
     * {@code maxChars} BEFORE the overflowing chunk is appended (the old
     * code accumulated first, then refused). When the Content-Length
     * header is known and fits under the cap, the buffer is pre-sized to
     * it so the body transits in ONE allocation instead of ~20 doubling
     * steps (E-5 F1: the history fetch's last doubling step alone was a
     * 24 MB transient — old char[2^22] + new char[2^23] — on a ~128 MiB
     *  heap). A lying or oversized Content-Length never triggers the big
     *  allocation: the pre-size is skipped and the incremental char
     *  counter refuses the body instead. A refused body also leaves the
     *  stream unconsumed: the platform discards that connection instead
     *  of pooling it (the K23 keep-alive reuses only fully consumed
     *  responses) — correctness preserved, reuse lost.
     */
    private static String readStream(InputStream in, int contentLength,
                                     int maxChars) throws IOException {
        if (in == null) {
            return "";
        }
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

    // -------------------------------------------------------- result mapping

    /** 2xx with a body that does not say ok:false counts as success. */
    private static boolean bodyOk(String body) {
        if (body == null || body.length() == 0) {
            return true;
        }
        try {
            JSONObject o = new JSONObject(body);
            return o.isNull("ok") || o.optBoolean("ok", true);
        } catch (JSONException e) {
            // 2xx with a non-JSON body: trust the status code
            return true;
        }
    }

    /** Body "error" text, else an HTTP status fallback (never null). */
    private static String failureText(HttpResult r) {
        String err = errorFromJson(r.body);
        if (err != null) {
            return err;
        }
        StringBuilder sb = new StringBuilder("HTTP ").append(r.code);
        if (r.message != null && r.message.length() > 0) {
            sb.append(' ').append(r.message);
        }
        return sb.toString();
    }

    private static String errorFromJson(String body) {
        if (body == null || body.length() == 0) {
            return null;
        }
        try {
            JSONObject o = new JSONObject(body);
            if (!o.isNull("error")) {
                Object v = o.opt("error");
                String s = v == null ? null : String.valueOf(v);
                if (s != null && s.length() > 0) {
                    return s;
                }
            }
        } catch (JSONException ignored) {
            // non-JSON body: the caller falls back to the status text
        }
        return null;
    }

    private static String describe(Throwable e) {
        if (e == null) {
            return "unknown error";
        }
        String m = e.getMessage();
        return m == null || m.length() == 0
                ? e.getClass().getSimpleName()
                : e.getClass().getSimpleName() + ": " + m;
    }

    /** Dalvik heap level for the E-5 F5 diagnostics logs: on Dalvik
     *  totalMemory() tracks the current heap size and maxMemory() the
     *  growth limit, so one line tells whether a selection ran into a
     *  tight heap (research E-5 §5.1 F5). */
    private static String heapText() {
        Runtime rt = Runtime.getRuntime();
        long mib = 1024 * 1024;
        return "heap total=" + (rt.totalMemory() / mib)
                + "MiB free=" + (rt.freeMemory() / mib)
                + "MiB max=" + (rt.maxMemory() / mib) + "MiB";
    }

    // ------------------------------------------------------- base url + posts

    /** Trimmed, trailing-slash-free base URL ("" when not configured);
     *  the normalization lives in Prefs.baseUrl (single source). */
    private String baseUrl() {
        return Prefs.baseUrl(ctx);
    }

    /** The X-Rigweb-Relay value for a request to {@code url} (null = no
     *  header): reads the stored relay token and its origin pin from
     *  Prefs and delegates to the pure {@link #relayHeader(String,
     *  String, String)} helper — the instance request paths compute the
     *  header once and pass it into the static helpers/open(). */
    private String relayHeaderValue(String url) {
        return relayHeader(url, Prefs.relayToken(ctx),
                Prefs.relayOrigin(ctx));
    }

    private void postSnapshot(final Snapshot s) {
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Callback cb : callbacks) {
                    try {
                        cb.onSnapshot(s);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "onSnapshot callback failed", e);
                    }
                }
            }
        });
    }

    private void postConnectionError(final int consecutiveErrors,
                                     final String detail) {
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Callback cb : callbacks) {
                    try {
                        cb.onConnectionError(consecutiveErrors, detail);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "onConnectionError callback failed", e);
                    }
                }
            }
        });
    }

    private void postResult(final ActionListener l, final boolean ok,
                            final int httpCode, final String serverError) {
        if (l == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    l.onResult(ok, httpCode, serverError);
                } catch (RuntimeException e) {
                    Log.w(TAG, "ActionListener callback failed", e);
                }
            }
        });
    }

    private void postError(final ModelsListener l, final String detail) {
        if (l == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    l.onError(detail);
                } catch (RuntimeException e) {
                    Log.w(TAG, "ModelsListener callback failed", e);
                }
            }
        });
    }

    private void postHistoryError(final HistoryListener l,
                                  final String detail) {
        if (l == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    l.onHistoryError(detail);
                } catch (RuntimeException e) {
                    Log.w(TAG, "HistoryListener callback failed", e);
                }
            }
        });
    }

    private void postStatsError(final StatsListener l,
                                final String detail) {
        if (l == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    l.onStatsError(detail);
                } catch (RuntimeException e) {
                    Log.w(TAG, "StatsListener callback failed", e);
                }
            }
        });
    }
}
