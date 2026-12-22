package org.rigweb.kiosk.net;

import android.content.Context;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;
import org.rigweb.kiosk.Prefs;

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

/**
 * Self-update over the web rig (user decision 2026-12-20): the rig serves
 * GET /api/kiosk/version and GET /api/kiosk/apk from its release directory;
 * when the rig's versionCode is newer than ours, the APK is downloaded and
 * staged on external storage as {@link #STAGED_APK_NAME}, where the root
 * boot script (init.d updater daemon) installs it silently and brings the
 * app back. The install privilege lives in the boot script, not here.
 *
 * The check runs only while the tablet is a kiosk (dev/emulator instances
 * stay silent so they never pull APK traffic against a production rig) and
 * never more often than once per {@link #CHECK_INTERVAL_MS}. The staged
 * file is written under a temporary name and renamed into place, so the
 * daemon only ever sees a complete APK. While the staged file waits for
 * the daemon, the check skips the re-download: a sidecar beside it
 * carries the versionCode and rig URL it was staged for (audit S8).
 */
public final class UpdateClient {

    private static final String TAG = "UpdateClient";

    /** How often the version manifest is re-checked while resumed. */
    public static final long CHECK_INTERVAL_MS = 10 * 60 * 1000L;

    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 60000;
    private static final int COPY_BUFFER = 8192;
    /** Upper bound of the version-manifest body: the manifest is one small
     *  object, so a broken or hostile stream must not accumulate memory in
     *  the update worker without limit (E-5 F2, same rationale as the
     *  RigClient per-endpoint caps). */
    private static final int MAX_MANIFEST_CHARS = 1024 * 1024;

    /** File name the boot script's updater daemon picks up on external storage. */
    public static final String STAGED_APK_NAME = "kiosk-update.apk";
    /** Sidecar beside the staged APK carrying the versionCode and the rig
     *  base URL it was downloaded for (audit S8): while the root daemon
     *  has not consumed the staged file yet, every check tick would
     *  otherwise re-download the same APK. The daemon matches the exact
     *  APK name, so the sidecar is invisible to it. It is written only
     *  after the APK rename succeeds (APK first, sidecar last: a failure
     *  in between only costs one re-download on the next tick). */
    private static final String STAGED_VERSION_NAME = "kiosk-update.ver";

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

    public UpdateClient(Context context) {
        ctx = context.getApplicationContext();
        main = new Handler(Looper.getMainLooper());
    }

    /** Start the periodic check (call from onResume). */
    public void start() {
        main.removeCallbacks(tick);
        main.post(tick);
    }

    /** Stop the periodic check (call from onPause). */
    public void stop() {
        main.removeCallbacks(tick);
    }

    private void checkNow() {
        if (checking) {
            return;
        }
        // Kiosk tablets only (see the class docstring).
        if (!Prefs.kioskActive(ctx)) {
            return;
        }
        checking = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    checkAndStage();
                } catch (Throwable failure) {
                    // A broken rig must never take the dashboard down; the
                    // next interval simply tries again. Throwable, not
                    // Exception (E-5 F3): an Error (OOM et al.) in the
                    // update path must degrade the same way instead of
                    // killing the process.
                    Log.w(TAG, "update check failed: " + failure);
                } finally {
                    checking = false;
                }
            }
        }, "kiosk-update-check");
        t.setDaemon(true);
        t.start();
    }

    private void checkAndStage() throws Exception {
        String base = Prefs.baseUrl(ctx);
        if (base == null || base.isEmpty()) {
            return;
        }
        int serverVersion = fetchVersion(base + "/api/kiosk/version");
        if (serverVersion <= localVersionCode()) {
            return;
        }
        // The daemon may be slow or absent: never re-download an APK
        // that is already waiting for it (audit S8).
        if (alreadyStaged(serverVersion, base)) {
            Log.i(TAG, "update v" + serverVersion
                    + " already staged, skipping re-download");
            return;
        }
        File staged = stageApk(base + "/api/kiosk/apk", serverVersion, base);
        if (staged != null) {
            Log.i(TAG, "update v" + serverVersion + " staged at "
                    + staged.getAbsolutePath());
        }
    }

    /** App-private cache directory the download lands in before hand-off. */
    private File cacheDir() {
        return ctx.getCacheDir();
    }

    /** Reads {"versionCode": N} from the release manifest; 0 when absent. */
    private int fetchVersion(String url) throws Exception {
        HttpURLConnection c = open(url);
        try {
            c.setRequestMethod("GET");
            if (c.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return 0;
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
            return new JSONObject(body.toString()).optInt("versionCode", 0);
        } finally {
            c.disconnect();
        }
    }

    /**
     * Streams the release APK into cache and renames it into the external
     * storage hand-off name. Returns the staged file, or null when the
     * download failed or the rename is not possible (no external storage).
     * On success the version sidecar is written last (audit S8).
     */
    private File stageApk(String url, int versionCode, String baseUrl)
            throws Exception {
        HttpURLConnection c = open(url);
        File tmp = null;
        try {
            c.setRequestMethod("GET");
            if (c.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }
            tmp = new File(cacheDir(), STAGED_APK_NAME + ".part");
            copy(c.getInputStream(), new FileOutputStream(tmp));

            File ext = Environment.getExternalStorageDirectory();
            if (ext == null || !ext.canWrite()) {
                tmp.delete();
                return null;
            }
            File tmpOnSd = new File(ext, STAGED_APK_NAME + ".tmp");
            if (!tmp.renameTo(tmpOnSd)) {
                // cross-device rename: copy then delete the cache copy
                copy(new java.io.FileInputStream(tmp),
                        new FileOutputStream(tmpOnSd));
            }
            tmp.delete();
            File finalOnSd = new File(ext, STAGED_APK_NAME);
            if (finalOnSd.exists()) {
                finalOnSd.delete();
            }
            if (!tmpOnSd.renameTo(finalOnSd)) {
                tmpOnSd.delete();
                return null;
            }
            // Sidecar last: it is the "this version is fully staged"
            // commit marker the skip check reads (audit S8).
            writeStagedVersion(versionCode, baseUrl);
            return finalOnSd;
        } finally {
            c.disconnect();
            if (tmp != null) {
                tmp.delete();
            }
        }
    }

    /**
     * True when external storage already holds the hand-off APK for
     * exactly this versionCode and rig (audit S8): the staged file plus
     * its version sidecar. The daemon deletes the APK on a successful
     * install (or moves it to .bad on failure), and the sidecar records
     * the rig URL too — so a missing APK, a version change or a rig
     * switch always falls through to a fresh download.
     */
    private boolean alreadyStaged(int versionCode, String baseUrl) {
        try {
            File ext = Environment.getExternalStorageDirectory();
            if (ext == null || !ext.canRead()) {
                return false;
            }
            File apk = new File(ext, STAGED_APK_NAME);
            File ver = new File(ext, STAGED_VERSION_NAME);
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
    private void writeStagedVersion(int versionCode, String baseUrl) {
        try {
            File ext = Environment.getExternalStorageDirectory();
            if (ext == null || !ext.canWrite()) {
                return;
            }
            File ver = new File(ext, STAGED_VERSION_NAME);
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

    private HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setRequestProperty("User-Agent", "rigweb-kiosk/"
                + localVersionName());
        c.setUseCaches(false);
        return c;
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