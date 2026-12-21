package org.rigweb.kiosk.net;

import android.content.Context;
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
import java.net.URL;
import java.net.URLEncoder;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The single HTTP client of the kiosk app: polls GET /api/kiosk/state on a
 * background thread with exponential backoff, fetches the model list and the
 * chart history on demand, and fires the power/model start/stop actions.
 *
 * Threading contract:
 * - every callback ({@link Callback}, {@link ActionListener},
 *   {@link ModelsListener}, {@link HistoryListener}) is posted to the main
 *   thread via {@link Handler}(main looper);
 * - the poll loop is one worker thread; start()/stop() are synchronized,
 *   stop() interrupts and joins the worker with a timeout;
 * - pollNow() wakes the loop immediately (after a Wi-Fi change);
 * - setBaseUrl()/setIntervalMs() persist through {@link Prefs} and take
 *   effect immediately (the loop re-reads both on every tick and is woken).
 *
 * Pure SDK classes only (HttpURLConnection + org.json + SharedPreferences):
 * no third-party runtime dependencies.
 */
public final class RigClient {

    private static final String TAG = "RigClient";

    private static final String STATE_PATH = "/api/kiosk/state";
    /** Kiosk projection of the history ring (offload wave 2026-12-20,
     *  API.md «GET /api/kiosk/history»): no cores_pct, per-point
     *  strata.monitor.rates carries answer_mean_30s / pcie_mean_30s. */
    private static final String HISTORY_PATH = "/api/kiosk/history";
    private static final String MODELS_PATH = "/api/models";
    private static final String POWER_PATH = "/api/power";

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

    /** Perf (user 2026-12-20): when the rig returns a byte-identical state
     *  body (idle feed), skip the JSON parse and reuse the last Snapshot;
     *  equals() on the raw string is a memcmp, far cheaper than parsing on
     *  the weak poll thread. The contract is unchanged — the callbacks still
     *  fire on every successful poll (MonitorView dedupes on ts anyway).
     *  Only the single poll worker reads/writes these. */
    private String lastRawBody;
    private Snapshot lastSnapshot;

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
    }

    /** Start the polling loop (no-op when already running). */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        generation++;
        final int gen = generation;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                pollLoop(gen);
            }
        }, "rigclient-poll");
        worker.start();
    }

    /** Stop the polling loop: interrupt the worker and join it with a bound. */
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
         * errors).
         */
        void onResult(boolean ok, int httpCode, String serverError);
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
        fetchAsync(MODELS_PATH, new FetchCallback() {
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

    // --------------------------------------------------------------- history

    public interface HistoryListener {
        void onHistory(HistoryPoint[] points);

        void onHistoryError(String detail);
    }

    /**
     * GET /api/kiosk/history (async; safe to call repeatedly — every call
     * gets its own thread). Not part of the poll loop: the caller decides
     * when to seed the charts (startup, connectivity recovery).
     */
    public void fetchHistory(final HistoryListener l) {
        fetchAsync(HISTORY_PATH, new FetchCallback() {
            @Override
            public void onBody(String body) {
                try {
                    final HistoryPoint[] points = SnapshotParser.parseHistory(body);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            l.onHistory(points);
                        }
                    });
                } catch (JSONException e) {
                    postHistoryError(l, "bad history payload: " + e.getMessage());
                }
            }

            @Override
            public void onFailure(String detail) {
                postHistoryError(l, detail);
            }
        });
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
            String url = baseUrl();
            if (url.length() == 0) {
                error = "rig URL not configured";
            } else {
                try {
                    HttpResult r = httpGet(url + STATE_PATH);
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

    /** One-shot async GET {base}{path} on its own thread (fire-and-forget). */
    private void fetchAsync(final String path, final FetchCallback cb) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String url = baseUrl();
                if (url.length() == 0) {
                    cb.onFailure("rig URL not configured");
                    return;
                }
                try {
                    HttpResult r = httpGet(url + path);
                    if (r.isOk()) {
                        cb.onBody(r.body);
                    } else {
                        cb.onFailure(failureText(r));
                    }
                } catch (IOException e) {
                    cb.onFailure(describe(e));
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
                boolean ok = false;
                int code = 0;
                String serverError = null;
                String url = baseUrl();
                if (url.length() == 0) {
                    serverError = "rig URL not configured";
                } else {
                    try {
                        HttpResult r = httpPost(url + path, body);
                        code = r.code;
                        if (r.isOk() && bodyOk(r.body)) {
                            ok = true;
                        } else {
                            serverError = failureText(r);
                        }
                    } catch (IOException e) {
                        serverError = describe(e);
                    }
                }
                postResult(l, ok, code, serverError);
            }
        }, "rigclient-action");
        t.start();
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

    private static final class HttpResult {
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

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setRequestProperty("User-Agent", USER_AGENT);
        return c;
    }

    private static HttpResult httpGet(String url) throws IOException {
        HttpURLConnection c = open(url);
        try {
            c.setRequestMethod("GET");
            c.setUseCaches(false);
            int code = c.getResponseCode();
            String message = c.getResponseMessage();
            String body = readStream(
                    code >= 200 && code < 300
                            ? c.getInputStream() : c.getErrorStream());
            return new HttpResult(code, body, message);
        } finally {
            c.disconnect();
        }
    }

    private static HttpResult httpPost(String url, String body)
            throws IOException {
        HttpURLConnection c = open(url);
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type",
                    "application/json; charset=utf-8");
            OutputStream os = c.getOutputStream();
            try {
                os.write(body.getBytes("UTF-8"));
                os.flush();
            } finally {
                os.close();
            }
            int code = c.getResponseCode();
            String resp = readStream(code >= 200 && code < 300
                    ? c.getInputStream() : c.getErrorStream());
            return new HttpResult(code, resp, c.getResponseMessage());
        } finally {
            c.disconnect();
        }
    }

    /** Response bodies above this are refused: a broken or hostile rig
     *  streaming an endless body must not OOM the 1 GB kiosk tablet. The
     *  bound sits above the largest legitimate payload (/api/history with
     *  a full server ring measured ~6 MB) with 2.5x headroom. */
    private static final int MAX_BODY_CHARS = 16 * 1024 * 1024;

    private static String readStream(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        BufferedReader r =
                new BufferedReader(new InputStreamReader(in, "UTF-8"));
        try {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[4096];
            int n;
            int total = 0;
            while ((n = r.read(buf)) >= 0) {
                total += n;
                if (total > MAX_BODY_CHARS) {
                    throw new IOException("response body exceeds "
                            + MAX_BODY_CHARS + " chars");
                }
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

    // ------------------------------------------------------- base url + posts

    /** Trimmed, trailing-slash-free base URL ("" when not configured). */
    private String baseUrl() {
        String u = Prefs.baseUrl(ctx);
        if (u == null) {
            return "";
        }
        u = u.trim();
        while (u.length() > 0 && u.charAt(u.length() - 1) == '/') {
            u = u.substring(0, u.length() - 1);
        }
        return u;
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
}
