package org.rigweb.kiosk.net;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;
import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.UiCompat;
import org.rigweb.kiosk.sys.ScriptDeployer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/**
 * Self-update over the web rig (user decision 2026-12-20): the rig serves
 * GET /api/kiosk/version and GET /api/kiosk/apk from its release directory;
 * when the rig's versionCode is newer than ours, the APK is downloaded and
 * staged in the app-private files dir as {@link #STAGED_APK_NAME} — the
 * daemon control protocol lives in private storage (C3-SEC1: only the app
 * writes it, the root daemon reads it; shared storage is not trusted),
 * where the root boot script (init.d updater daemon) installs it silently
 * and brings the app back. The install privilege lives in the boot script,
 * not here.
 *
 * User mode (user request 2026-12-23, POCO C51; gate fixed by C3-K4
 * 2026-12-28): the root hand-off is taken only when the root daemon
 * is actually installed — a boot script in place (the legacy init.d
 * script is app-statable; the Magisk launcher under root-only
 * /data/adb is mirrored by the local install record). A writable
 * private dir alone says nothing about a daemon existing to read
 * what lands there, and a files-dir copy on a phone would wait
 * forever with no installer ever opening. Without the daemon the
 * downloaded APK stays in the app-private cache and is handed to the
 * system package installer through {@link UpdateApkProvider} — one
 * user tap on the installer screen instead of a silent install. API
 * 26+ gates that behind the one-time "install unknown apps" grant,
 * which the app requests via the settings screen when missing.
 *
 * The check runs only while the tablet is a kiosk (dev/emulator instances
 * stay silent so they never pull APK traffic against a production rig),
 * once at process start and then every {@link #CHECK_INTERVAL_MS}: one
 * interval on every device, aligned to the last check so a resume never
 * pulls an early one (user decision 2026-12-23). The staged file is
 * written under a temporary name and renamed into place, so the daemon
 * only ever sees a complete APK. While the staged file waits for the
 * daemon, the check skips the re-download: a sidecar beside it carries
 * the versionCode and rig URL it was staged for (audit S8).
 *
 * Installer policy (user decision 2026-12-23): the root hand-off stays
 * fully automatic — the boot daemon installs without asking. The
 * user-mode installer opens by itself only on the first check of a
 * process; later discoveries just light up the settings row, and the
 * settings button («проверить и установить») re-checks on the spot and
 * opens the installer, so a cancelled install never pops on its own.
 */
public final class UpdateClient {

    private static final String TAG = "UpdateClient";

    /** The single check interval: startup, the aligned periodic tick and
     *  the manual settings check all honour it on every device. */
    public static final long CHECK_INTERVAL_MS = 10 * 60 * 1000L;

    /** Settings-row states (the activity localizes them). */
    public static final int STATE_CHECKING = 0;
    public static final int STATE_AVAILABLE = 1;
    public static final int STATE_UP_TO_DATE = 2;
    public static final int STATE_FAIL = 3;

    /** One settings-row update, delivered on the main thread. */
    public interface Listener {
        void onUpdateState(int state, String versionName);
    }

    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 60000;
    private static final int COPY_BUFFER = 8192;
    /** Upper bound of the version-manifest body: the manifest is one small
     *  object, so a broken or hostile stream must not accumulate memory in
     *  the update worker without limit (E-5 F2, same rationale as the
     *  RigClient per-endpoint caps). */
    private static final int MAX_MANIFEST_CHARS = 1024 * 1024;

    /** File name the boot script's updater daemon picks up in the
     *  app-private files dir (the daemon protocol location). */
    public static final String STAGED_APK_NAME = "kiosk-update.apk";
    /** Sidecar beside the staged APK carrying the versionCode and the rig
     *  base URL it was downloaded for (audit S8): while the root daemon
     *  has not consumed the staged file yet, every check tick would
     *  otherwise re-download the same APK. The daemon matches the exact
     *  APK name, so the sidecar is invisible to it. It is written only
     *  after the APK rename succeeds (APK first, sidecar last: a failure
     *  in between only costs one re-download on the next tick). The same
     *  pair (APK + sidecar) lives in the cache dir for the user-mode
     *  hand-off; package-private so the matching logic stays testable. */
    static final String STAGED_VERSION_NAME = "kiosk-update.ver";

    private final Context ctx;
    private final Handler main;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            checkNow();
            main.postDelayed(this, CHECK_INTERVAL_MS);
        }
    };
    /** One download at a time. checkNow() runs on the MAIN thread (the
     *  tick handler) and sets the flag; the worker clears it in its
     *  finally block — hence volatile, two writers. */
    private volatile boolean checking;
    /** Settings-row listener (SettingsActivity while the screen is up;
     *  notifications are posted on the main thread). */
    private volatile Listener listener;
    /** Latest release the rig offered (null when none) — the settings
     *  row keeps it between checks so the row survives a screen re-open. */
    private volatile String availName;
    /** elapsedRealtime of the last completed check; 0 = none yet. The
     *  interval is aligned to it so every device checks on the same
     *  cadence and a resume never pulls an early one. Written by the
     *  check worker, read from the main thread in start(): volatile. */
    private volatile long lastCheckElapsed;
    /** True until the first check of the process ran: the startup check
     *  is the only one that may open the user-mode installer by itself. */
    private boolean firstCheck = true;

    /** Process-wide client: the dashboard owns the periodic check, the
     *  settings screen triggers the manual one and listens for the row. */
    private static UpdateClient instance;

    public static synchronized UpdateClient get(Context context) {
        if (instance == null) {
            instance = new UpdateClient(context);
        }
        return instance;
    }

    private UpdateClient(Context context) {
        ctx = context.getApplicationContext();
        main = new Handler(Looper.getMainLooper());
    }

    /** Start the periodic check (call from onResume). The first resume
     *  of a process checks at once (the startup check); a later one
     *  waits out the remainder of the interval, so the cadence stays the
     *  same on every device and a resume never pulls an early check. */
    public void start() {
        main.removeCallbacks(tick);
        long wait = nextCheckDelay(lastCheckElapsed,
                SystemClock.elapsedRealtime());
        if (wait > 0L) {
            main.postDelayed(tick, wait);
        } else {
            main.post(tick);
        }
    }

    /** Package-private for the unit test: the wait until the next check
     *  given the last completed one; 0 means due now. */
    static long nextCheckDelay(long lastCheckElapsed, long now) {
        if (lastCheckElapsed <= 0L) {
            return 0L;
        }
        return Math.max(0L, CHECK_INTERVAL_MS - (now - lastCheckElapsed));
    }

    /** Stop the periodic check (call from onPause). */
    public void stop() {
        main.removeCallbacks(tick);
    }

    private void checkNow() {
        runCheck(false);
    }

    /** The settings button (user decision 2026-12-23): check on the
     *  spot, ignoring the interval, and open the installer when the
     *  user-mode path has an update. The tick path never opens it
     *  outside the startup check. */
    public void manualCheck() {
        runCheck(true);
    }

    private void runCheck(final boolean manual) {
        if (checking) {
            if (manual) {
                notifyState(STATE_CHECKING, availName);
            }
            return;
        }
        // Kiosk tablets only (see the class docstring).
        if (!Prefs.kioskActive(ctx)) {
            if (manual) {
                notifyState(STATE_FAIL, null);
            }
            return;
        }
        if (manual) {
            notifyState(STATE_CHECKING, null);
        }
        checking = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    checkAndStage(manual);
                } catch (Throwable failure) {
                    // A broken rig must never take the dashboard down; the
                    // next interval simply tries again. Throwable, not
                    // Exception (E-5 F3): an Error (OOM et al.) in the
                    // update path must degrade the same way instead of
                    // killing the process.
                    Log.w(TAG, "update check failed: " + failure);
                    if (manual) {
                        notifyState(STATE_FAIL, availName);
                    }
                } finally {
                    checking = false;
                    lastCheckElapsed = SystemClock.elapsedRealtime();
                }
            }
        }, "kiosk-update-check");
        t.setDaemon(true);
        t.start();
    }

    private void checkAndStage(boolean manual) throws Exception {
        String base = Prefs.baseUrl(ctx);
        if (base == null || base.isEmpty()) {
            notifyState(STATE_FAIL, null);
            return;
        }
        Release release = fetchVersion(base + "/api/kiosk/version");
        // The first check of the process is the startup one: only it may
        // open the user-mode installer by itself (user decision
        // 2026-12-23 — later discoveries go to the settings row).
        boolean startup = firstCheck;
        firstCheck = false;
        if (release.code <= localVersionCode()) {
            // The rig answered (0 = broken/absent endpoint: keep any
            // pending staging). Installed caught up or the rig no longer
            // offers the update: the user-mode cache copy is stale.
            availName = null;
            if (release.code > 0) {
                clearUserModeStaging();
            }
            notifyState(release.code > 0 ? STATE_UP_TO_DATE : STATE_FAIL,
                    release.name);
            return;
        }
        availName = release.name;
        // The daemon may be slow or absent: never re-download an APK
        // that is already waiting for it (audit S8).
        boolean already = alreadyStaged(release.code, base);
        File staged = already ? null
                : stageApk(base + "/api/kiosk/apk", release.code, base);
        if (!already && staged == null) {
            notifyState(STATE_FAIL, release.name);
            return;
        }
        Log.i(TAG, "update v" + release.code
                + (already ? " already staged" : " staged"));
        notifyState(STATE_AVAILABLE, release.name);
        // The installer decision follows WHERE the staged copy lives,
        // not whether a storage location happens to be writable right
        // now (finding 31, restated for the app-private protocol): an
        // already-staged APK is never re-staged, so a cache copy must
        // reach the user-mode installer and a files-dir copy must never
        // open it. Fresh staging decides by the path stageApk returned;
        // its sidecar is written last, so stagedIn(...) agrees on the
        // next tick. The already-staged branch additionally requires
        // the daemon to be installed (C3-K4): a files-dir copy left
        // by a pre-fix build on a phone is not a root hand-off.
        boolean rootPath = already
                ? ScriptDeployer.rootDaemonInstalled(ctx)
                        && stagedIn(ctx.getFilesDir(), release.code, base)
                : staged.getAbsolutePath().startsWith(
                        ctx.getFilesDir().getAbsolutePath());
        if (!rootPath && (startup || manual)) {
            offerUserModeInstaller();
        }
    }

    /** App-private cache directory the download lands in before hand-off. */
    private File cacheDir() {
        return ctx.getCacheDir();
    }

    /** The release manifest: versionCode plus the human versionName the
     *  settings row shows. */
    private static final class Release {
        final int code;
        final String name;

        Release(int code, String name) {
            this.code = code;
            this.name = name;
        }
    }

    /** Reads {"versionCode": N, "versionName": "x.y"} from the release
     *  manifest; code 0 when absent. */
    private Release fetchVersion(String url) throws Exception {
        HttpURLConnection c = open(url, relayHeaderValue(url));
        try {
            c.setRequestMethod("GET");
            if (c.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return new Release(0, "");
            }
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder body = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                // E-5 F2: bound the accumulation BEFORE the line is
                // appended (the manifest is one small object; anything
                // larger is a broken or hostile stream). Checking after
                // the append let one oversized line through first.
                if (body.length() + line.length() > MAX_MANIFEST_CHARS) {
                    throw new IOException("version manifest exceeds "
                            + MAX_MANIFEST_CHARS + " chars");
                }
                body.append(line);
            }
            r.close();
            JSONObject manifest = new JSONObject(body.toString());
            return new Release(manifest.optInt("versionCode", 0),
                    manifest.optString("versionName", ""));
        } finally {
            c.disconnect();
        }
    }

    /** Delivers one settings-row state on the main thread, if the
     *  settings screen is listening. */
    private void notifyState(final int state, final String versionName) {
        final Listener l = listener;
        if (l == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                l.onUpdateState(state, versionName);
            }
        });
    }

    /** The settings screen registers while it is up and clears on
     *  destroy; the dashboard never listens. */
    public void setListener(Listener l) {
        listener = l;
    }

    /**
     * Streams the release APK into cache and hands it off. Returns the
     * staged file, or null when the download failed. Two hand-offs:
     * the root daemon path (the app-private files dir, the boot script
     * installs silently) when the dir is usable, else the user-mode
     * path (cache + system installer, user request 2026-12-23). On
     * success the version sidecar is written last (audit S8).
     */
    private File stageApk(String url, int versionCode, String baseUrl)
            throws Exception {
        HttpURLConnection c = open(url, relayHeaderValue(url));
        File tmp = null;
        try {
            c.setRequestMethod("GET");
            if (c.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }
            tmp = new File(cacheDir(), STAGED_APK_NAME + ".part");
            copy(c.getInputStream(), new FileOutputStream(tmp));

            // Root hand-off: stage into the app-private files dir —
            // only the app writes it and the root daemon reads it, so
            // the hand-off no longer depends on shared storage (any
            // app could forge a request there on API 19, and scoped
            // storage blocks it on modern platforms). The gate is the
            // daemon's presence, not the dir's writability (C3-K4):
            // the private dir is writable on every device, so a
            // writability test alone staged the phones' APKs where no
            // daemon would ever read them. Temporary name first,
            // rename into place, sidecar last — the daemon only ever
            // sees a complete APK.
            File dir = ctx.getFilesDir();
            if (dir != null && dir.canWrite()
                    && ScriptDeployer.rootDaemonInstalled(ctx)) {
                File tmpInDir = new File(dir, STAGED_APK_NAME + ".tmp");
                if (!tmp.renameTo(tmpInDir)) {
                    // cross-device rename: copy then delete the cache copy
                    copy(new java.io.FileInputStream(tmp),
                            new FileOutputStream(tmpInDir));
                }
                tmp.delete();
                File finalApk = new File(dir, STAGED_APK_NAME);
                if (finalApk.exists()) {
                    finalApk.delete();
                }
                if (!tmpInDir.renameTo(finalApk)) {
                    tmpInDir.delete();
                    return null;
                }
                // Root reads the staged APK through the su process;
                // other apps cannot traverse the private dir anyway
                // (0700), so world-readable does not leak it.
                finalApk.setReadable(true, false);
                writeStagedVersion(dir, versionCode, baseUrl);
                return finalApk;
            }
            // User mode: the private-dir hand-off is unavailable. Keep
            // the APK in the app-private cache — the system installer
            // reads it through UpdateApkProvider. Opening the installer
            // screen is not done here: checkAndStage decides (startup
            // or manual only), so a cancelled install never pops on a
            // periodic tick.
            File cached = new File(cacheDir(), STAGED_APK_NAME);
            if (cached.exists()) {
                cached.delete();
            }
            if (!tmp.renameTo(cached)) {
                copy(new java.io.FileInputStream(tmp),
                        new FileOutputStream(cached));
                tmp.delete();
            }
            writeStagedVersion(cacheDir(), versionCode, baseUrl);
            return cached;
        } finally {
            c.disconnect();
            if (tmp != null) {
                tmp.delete();
            }
        }
    }

    /**
     * True when the hand-off APK for exactly this versionCode and rig
     * (audit S8) is already staged — in the app-private files dir (the
     * root hand-off) or in the user-mode cache copy — as the staged
     * file plus its version sidecar. The daemon deletes the APK on a
     * successful install (or moves it to .bad on failure), and the
     * sidecar records the rig URL too — so a missing APK, a version
     * change or a rig switch always falls through to a fresh download.
     */
    private boolean alreadyStaged(int versionCode, String baseUrl) {
        File dir = ctx.getFilesDir();
        // C3-K4: a files-dir copy only counts while a daemon could
        // still consume it — on a device without one the stale copy
        // (staged by a pre-fix build) must not block the user-mode
        // re-stage and its installer.
        if (dir != null && ScriptDeployer.rootDaemonInstalled(ctx)
                && stagedIn(dir, versionCode, baseUrl)) {
            return true;
        }
        return stagedIn(cacheDir(), versionCode, baseUrl);
    }

    /**
     * True when {@code dir} holds a non-empty staged APK plus a sidecar
     * matching the exact versionCode and rig URL (audit S8). Package-
     * private static: the matching rule is unit-tested without a device.
     */
    static boolean stagedIn(File dir, int versionCode, String baseUrl) {
        try {
            File apk = new File(dir, STAGED_APK_NAME);
            File ver = new File(dir, STAGED_VERSION_NAME);
            if (!apk.isFile() || apk.length() == 0 || !ver.isFile()) {
                return false;
            }
            BufferedReader r = new BufferedReader(new FileReader(ver));
            try {
                String versionLine = r.readLine();
                String urlLine = r.readLine();
                return versionLine != null
                        && Integer.parseInt(versionLine.trim()) == versionCode
                        && baseUrl.equals(urlLine == null ? "" : urlLine.trim());
            } finally {
                r.close();
            }
        } catch (Exception failure) {
            // Unreadable sidecar: treat as not staged, download again.
            return false;
        }
    }

    /**
     * Records the staged APK's versionCode and rig URL beside it (audit
     * S8). Best effort: a missing sidecar only costs one re-download on
     * the next tick, never blocks the hand-off.
     */
    private void writeStagedVersion(File dir, int versionCode, String baseUrl) {
        try {
            File ver = new File(dir, STAGED_VERSION_NAME);
            OutputStream out = new FileOutputStream(ver);
            try {
                out.write(Integer.toString(versionCode).getBytes("UTF-8"));
                out.write('\n');
                out.write(baseUrl.getBytes("UTF-8"));
                out.write('\n');
                out.flush();
            } finally {
                out.close();
            }
        } catch (Exception failure) {
            Log.w(TAG, "could not write the staged-version sidecar: "
                    + failure);
        }
    }

    /**
     * Drops the user-mode cache copy once the installed version caught
     * up (the update was applied) or the rig no longer offers it. The
     * root hand-off keeps its own lifecycle (the daemon consumes it).
     */
    private void clearUserModeStaging() {
        try {
            File apk = new File(cacheDir(), STAGED_APK_NAME);
            File ver = new File(cacheDir(), STAGED_VERSION_NAME);
            if (apk.isFile() && !apk.delete()) {
                Log.w(TAG, "could not delete the stale staged APK");
            }
            ver.delete();
        } catch (Exception ignored) {
            // Best effort: a stale cache file costs nothing but space.
        }
    }

    /**
     * User-mode hand-off: open the system package installer on the
     * cached APK. Called only from the startup check and from an
     * explicit settings-button press (user decision 2026-12-23) — the
     * periodic tick never opens it, so a cancelled install stays down
     * until the user asks again. API 26+ gates installations behind the
     * one-time "install unknown apps" grant; when it is missing the
     * settings screen opens instead.
     */
    private void offerUserModeInstaller() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!UiCompat.canRequestPackageInstalls(ctx)) {
                    UiCompat.openUnknownSourcesSettings(ctx);
                    return;
                }
                File apk = new File(cacheDir(), STAGED_APK_NAME);
                if (!apk.isFile()) {
                    return;
                }
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(Uri.parse("content://"
                                + UpdateApkProvider.AUTHORITY + "/"
                                + STAGED_APK_NAME),
                        "application/vnd.android.package-archive");
                // Application context: the installer is a separate task;
                // the read grant is per-intent, the provider stays private.
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    ctx.startActivity(i);
                } catch (Exception failure) {
                    Log.w(TAG, "could not open the package installer: "
                            + failure);
                }
            }
        });
    }

    private HttpURLConnection open(String url, String relayHeader)
            throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (c instanceof HttpsURLConnection) {
            // K12 follow-up (2026-12-26): the same explicit TLS protocol
            // selection as RigClient.open(). The rig serves https through
            // OpenSSL 3.5 (TLS 1.2+ only); the API 19 platform defaults to
            // the old protocols and the rig closes the handshake — this
            // very path logged "Connection closed by peer" on the tablet.
            // The factory enables the intersection of the platform-
            // supported protocols with {TLSv1.3, TLSv1.2} on every socket
            // it creates: forced TLS 1.2 on API 19, byte-identical default
            // on modern devices (TlsSocketFactory — trust untouched). A
            // null result (broken platform stack) keeps the previous
            // platform-default behaviour.
            SSLSocketFactory tls = TlsSocketFactory.get();
            if (tls != null) {
                ((HttpsURLConnection) c).setSSLSocketFactory(tls);
            }
        }
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setRequestProperty("User-Agent", "rigweb-kiosk/"
                + localVersionName());
        c.setUseCaches(false);
        if (relayHeader != null) {
            // The hub leg carries the same relay header as RigClient
            // (plan 2026-12-27, rig-web relay via the hub section 8.2).
            // Self-update stays a LAN operation though: the hub whitelist
            // deliberately excludes /api/kiosk/version and
            // /api/kiosk/apk, so through the hub these requests answer
            // 404 — fetchVersion returns Release(0, "") and the settings
            // update row shows STATE_FAIL. Cosmetic by design: the check
            // runs every CHECK_INTERVAL_MS (10 min), the request never
            // reaches the rig and there is no log noise.
            c.setRequestProperty("X-Rigweb-Relay", relayHeader);
        }
        return c;
    }

    /** The X-Rigweb-Relay value for a request to {@code url} (null = no
     *  header): the same pure helper RigClient uses — the instance
     *  request paths compute the header and pass it into open(). */
    private String relayHeaderValue(String url) {
        return RigClient.relayHeader(url, Prefs.relayToken(ctx),
                Prefs.relayOrigin(ctx));
    }

    /** Installed versionCode via PackageManager (BuildConfig is not
     *  generated in this project; one pm call on a cold path is fine). */
    private int localVersionCode() {
        try {
            return ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionCode;
        } catch (Exception missing) {
            return 0;
        }
    }

    private String localVersionName() {
        try {
            return ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception missing) {
            return "?";
        }
    }

    private static void copy(InputStream in, OutputStream out)
            throws Exception {
        byte[] buffer = new byte[COPY_BUFFER];
        try {
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            out.flush();
        } finally {
            out.close();
            in.close();
        }
    }
}