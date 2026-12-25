package org.rigweb.kiosk.sys;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Deploys the system scripts shipped inside the APK (assets/kiosk/*) to
 * the device when the tablet enters kiosk mode (user requirement
 * 2026-12-21: the scripts ride with the APK instead of a manual adb
 * push). This is the only place the app runs "su" -- every other
 * privileged job still goes through the file requests that the installed
 * boot script's watcher daemon consumes.
 *
 * Deploy = copy each asset to /system/etc/init.d/&lt;name&gt; (remount
 * /system rw, copy, chmod 755, remount ro), stop a previously running
 * watcher loop of the boot script and start a fresh one
 * ({@code /system/bin/sh /system/etc/init.d/99rigweb-kiosk watchers}), so
 * entering kiosk mode takes effect without a reboot. The asset is first
 * extracted into the app's private files directory (root can read it);
 * the fixed package path carries no spaces, and the script names are
 * filtered to [A-Za-z0-9._-] before they reach the shell.
 *
 * Liveness: the watcher loop refreshes a heartbeat file every 3 s poll
 * (both shared-storage locations, mirroring the control-file protocol).
 * An "ensure" pass treats a stale or missing heartbeat as a dead watcher
 * and restarts it through su even when the installed bytes match, so a
 * watcher that died at runtime is healed on the next app launch
 * (acceptance finding C-3).
 *
 * Threading: the sync work blocks on the su process (SuperSU may show
 * its grant prompt on screen), so {@link #deployAsync} runs it on a
 * background thread and posts the result to the main thread. Deploy and
 * ensure passes are serialised through {@link #SYNC_LOCK}: two
 * overlapping su runs could interleave their kill+start steps and leave
 * duplicate watcher loops (acceptance finding C-2).
 */
public final class ScriptDeployer {

    private static final String TAG = "ScriptDeployer";

    /** Assets directory holding the device scripts. */
    static final String ASSET_DIR = "kiosk";
    /** Where the scripts live on the device (init.d). */
    static final String INITD_DIR = "/system/etc/init.d";
    /** Boot/daemon script whose watcher loop is restarted after deploy. */
    static final String DAEMON_SCRIPT = "99rigweb-kiosk";
    /** Staging directory under filesDir for the extracted copies. */
    private static final String STAGE_DIR = "kiosk-deploy";
    /** Heartbeat file the watcher loop refreshes on every 3 s poll. */
    static final String HEARTBEAT_FILE = "kiosk-daemon.beat";
    /**
     * A beat older than this counts as a dead watcher: the 3 s loop gets
     * ten missed beats before the app restarts it through su, so a slow
     * storage device does not trigger a false restart.
     */
    static final long HEARTBEAT_MAX_AGE_MS = 30_000L;

    /** Serialises deploy/ensure passes (see the class javadoc). */
    private static final Object SYNC_LOCK = new Object();

    /** Upper bound of a single su run: a hung SuperSU grant prompt must
     *  not hold the deploy thread — and with it SYNC_LOCK, which
     *  serialises every later deploy/ensure pass — forever. A watchdog
     *  thread destroys the process when it is still alive after this
     *  long; runSu then answers with the same failure shape as a
     *  non-zero exit (see runSu). */
    static final long SU_TIMEOUT_MS = 120_000L;

    /** Upper bound of the su output accumulation (finding 35): the
     *  refusal only ever shows the first 300 characters, so the read
     *  keeps at most this many bytes and drains the rest of the stream
     *  into nowhere — a full pipe would stall su and waitFor until the
     *  watchdog destroys the process. */
    static final int SU_OUTPUT_MAX_BYTES = 64 * 1024;

    public interface Callback {
        /**
         * Called on the main thread. {@code changed} is true when su ran
         * and did work (installed the scripts or restarted a dead
         * watcher); false for an up-to-date no-op.
         */
        void onDone(boolean ok, boolean changed, String detail);
    }

    private ScriptDeployer() {
    }

    /** Deploy unconditionally and restart the watcher (kiosk-mode enable). */
    public static void deployAsync(Context ctx, Callback cb) {
        runAsync(ctx.getApplicationContext(), false, cb);
    }

    /** Deploy only when an installed script differs from the APK asset. */
    public static void ensureAsync(Context ctx, Callback cb) {
        runAsync(ctx.getApplicationContext(), true, cb);
    }

    private static void runAsync(final Context app, final boolean onlyIfChanged,
                                 final Callback cb) {
        final Handler main = new Handler(Looper.getMainLooper());
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final Result r;
                synchronized (SYNC_LOCK) {
                    r = deploySync(app, onlyIfChanged);
                }
                Log.i(TAG, "deploy: ok=" + r.ok + " changed=" + r.changed
                        + " detail=" + r.detail);
                if (cb != null) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            cb.onDone(r.ok, r.changed, r.detail);
                        }
                    });
                }
            }
        }, "ScriptDeployer");
        t.setDaemon(true);
        t.start();
    }

    static final class Result {
        final boolean ok;
        final boolean changed;
        final String detail;

        Result(boolean ok, boolean changed, String detail) {
            this.ok = ok;
            this.changed = changed;
            this.detail = detail;
        }
    }

    /** Synchronous deploy; never throws. */
    static Result deploySync(Context app, boolean onlyIfChanged) {
        AssetManager am = app.getAssets();
        String[] raw;
        try {
            raw = am.list(ASSET_DIR);
        } catch (IOException e) {
            return new Result(false, false, "assets: " + e);
        }
        String[] names = filterScripts(raw);
        if (names.length == 0) {
            return new Result(false, false,
                    "no scripts in assets/" + ASSET_DIR);
        }
        boolean bytesMatch = false;
        if (onlyIfChanged) {
            bytesMatch = installedMatches(am, names);
            if (bytesMatch && heartbeatFresh(app)) {
                return new Result(true, false, "up to date");
            }
            // Bytes may still differ (a new APK updated the asset) or the
            // watcher may be dead (stale heartbeat); both paths below end
            // in the su run, which installs and restarts in one go.
        }
        File stage = new File(app.getFilesDir(), STAGE_DIR);
        if (!stage.isDirectory() && !stage.mkdirs()) {
            return new Result(false, false, "cannot create " + stage);
        }
        for (int i = 0; i < names.length; i++) {
            byte[] bytes;
            try {
                bytes = readAll(am.open(ASSET_DIR + "/" + names[i]));
            } catch (IOException e) {
                return new Result(false, false,
                        "asset " + names[i] + ": " + e);
            }
            File out = new File(stage, names[i]);
            try {
                writeFile(out, bytes);
            } catch (IOException e) {
                return new Result(false, false, "stage " + out + ": " + e);
            }
            // Root reads the staged copy through the su process; the
            // directory is the app's private one, root can traverse it.
            out.setReadable(true, false);
        }
        Result r = runSu(buildSuCommand(stage.getAbsolutePath(), INITD_DIR,
                names, DAEMON_SCRIPT));
        if (r.ok && onlyIfChanged && bytesMatch) {
            // The installed bytes already matched; su ran only to
            // restart a watcher whose heartbeat went stale (C-3).
            return new Result(true, true,
                    "watcher restarted (stale heartbeat)");
        }
        return r;
    }

    /**
     * True when every asset byte-matches the installed script. Unreadable
     * or missing files answer false so the deploy re-installs them.
     */
    static boolean installedMatches(AssetManager am, String[] names) {
        for (int i = 0; i < names.length; i++) {
            File installed = new File(INITD_DIR, names[i]);
            if (!installed.isFile()) {
                return false;
            }
            try {
                byte[] want = readAll(am.open(ASSET_DIR + "/" + names[i]));
                byte[] have = readAll(new FileInputStream(installed));
                if (!Arrays.equals(want, have)) {
                    return false;
                }
            } catch (IOException e) {
                return false;
            }
        }
        return names.length > 0;
    }

    /**
     * True when the watcher loop is alive: the heartbeat file exists in
     * one of the two shared-storage locations and was refreshed within
     * HEARTBEAT_MAX_AGE_MS. The watcher (root) writes the beat on every
     * 3 s poll; the app only stats it, so a root-only file mode does not
     * matter. A missing or stale beat answers false and makes the ensure
     * path restart the watcher through su even when the bytes match.
     */
    static boolean heartbeatFresh(Context app) {
        File[] beats = beatFiles(app);
        return heartbeatFresh(System.currentTimeMillis(), beats);
    }

    /** The two heartbeat locations the daemon refreshes, in protocol order. */
    static File[] beatFiles(Context app) {
        File[] out = new File[2];
        try {
            out[0] = new File(
                    Environment.getExternalStorageDirectory(), HEARTBEAT_FILE);
        } catch (Exception missing) {
            out[0] = null;
        }
        try {
            File dir = app.getExternalFilesDir(null);
            out[1] = dir == null ? null : new File(dir, HEARTBEAT_FILE);
        } catch (Exception missing) {
            out[1] = null;
        }
        return out;
    }

    /**
     * Pure freshness check over candidate beat files; null entries are
     * skipped, a beat counts only when its mtime is within the age
     * window (a future mtime from a clock jump does not count as fresh).
     */
    static boolean heartbeatFresh(long nowMs, File[] beats) {
        for (int i = 0; i < beats.length; i++) {
            File f = beats[i];
            if (f == null || !f.isFile()) {
                continue;
            }
            long age = nowMs - f.lastModified();
            if (age >= 0 && age <= HEARTBEAT_MAX_AGE_MS) {
                return true;
            }
        }
        return false;
    }

    /** Regular script names only: no hidden entries, no path separators. */
    static boolean isScriptName(String name) {
        if (name == null || name.length() == 0 || name.charAt(0) == '.') {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_'
                    || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    static String[] filterScripts(String[] raw) {
        if (raw == null) {
            return new String[0];
        }
        ArrayList<String> keep = new ArrayList<String>();
        for (int i = 0; i < raw.length; i++) {
            if (isScriptName(raw[i])) {
                keep.add(raw[i]);
            }
        }
        return keep.toArray(new String[keep.size()]);
    }

    /**
     * The root shell script: remount /system rw, install every script,
     * remount ro, stop the previous watcher loop (matched by its exact
     * argv: /system/bin/sh &lt;boot script&gt; [...]), start a fresh one
     * detached and exit. Distinct non-zero codes mark the failed step.
     * Package-private and pure so the JVM tests can assert the shape.
     */
    static String buildSuCommand(String stageDir, String initdDir,
                                 String[] names, String daemonName) {
        StringBuilder sb = new StringBuilder();
        sb.append("mount -o rw,remount /system || exit 11\n");
        for (int i = 0; i < names.length; i++) {
            String src = stageDir + "/" + names[i];
            String dst = initdDir + "/" + names[i];
            sb.append("cp '").append(src).append("' '").append(dst)
                    .append("' || exit 12\n");
            sb.append("chmod 755 '").append(dst).append("' || exit 13\n");
        }
        sb.append("mount -o ro,remount /system >/dev/null 2>&1\n");
        String boot = initdDir + "/" + daemonName;
        sb.append("for d in /proc/[0-9]*; do\n");
        sb.append("  pid=${d#/proc/}\n");
        sb.append("  [ -r \"$d/cmdline\" ] || continue\n");
        sb.append("  set -- $(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null)\n");
        sb.append("  if [ \"$1\" = \"/system/bin/sh\" ] && [ \"$2\" = '")
                .append(boot).append("' ]; then\n");
        sb.append("    kill \"$pid\" 2>/dev/null\n");
        sb.append("  fi\n");
        sb.append("done\n");
        sb.append("sleep 1\n");
        sb.append("( /system/bin/sh '").append(boot)
                .append("' watchers </dev/null >/dev/null 2>&1 & )\n");
        sb.append("exit 0\n");
        return sb.toString();
    }

    /** Runs su -c with the command; exit 0 is success. A run still
     *  alive after {@link #SU_TIMEOUT_MS} is destroyed and reported as
     *  a failure, so a hung SuperSU prompt cannot block the
     *  SYNC_LOCK-serialised deploy path forever; the success path and
     *  the Result shape are unchanged.
     *
     *  <p>Residual risk of the timeout path (finding 33, documented
     *  without a code change): destroy() on AOSP 4.4 SIGKILLs only the
     *  direct su child. An su that forked a grandchild holding the
     *  inherited stdout would keep the output read below blocked even
     *  after the destroy — theoretical and device-dependent; API 19
     *  has no portable way to kill the whole process group.</p> */
    static Result runSu(String command) {
        Process p = null;
        // Declared outside the try so the finally below can end the
        // watchdog's sleep even when the su sequence failed early.
        Thread watchdog = null;
        // Set by the watchdog right before it destroys a process that
        // outlived SU_TIMEOUT_MS; read after the output read and
        // waitFor return.
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        try {
            p = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true).start();
            p.getOutputStream().close();
            final Process proc = p;
            // Watchdog: Process.waitFor(long, TimeUnit) is API 26+ and
            // Process.isAlive() API 23+ (minSdk 19), so the timeout is
            // a sleeping thread that checks the exit once after
            // SU_TIMEOUT_MS — exitValue() throws while the process
            // still runs. destroy() kills it, which closes its pipes:
            // a readBounded() blocked on the hung process unblocks too.
            watchdog = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(SU_TIMEOUT_MS);
                    } catch (InterruptedException interrupted) {
                        return;
                    }
                    try {
                        proc.exitValue();   // finished in time: no-op
                    } catch (IllegalThreadStateException stillRunning) {
                        timedOut.set(true);
                        proc.destroy();
                    }
                }
            }, "su-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();
            // Bounded accumulation (finding 35): the refusal only ever
            // shows the first 300 characters, so the su output must not
            // grow the heap without limit; the stream keeps draining
            // past the cap (see readBounded).
            String out = new String(
                    readBounded(p.getInputStream(), SU_OUTPUT_MAX_BYTES),
                    Charset.forName("UTF-8")).trim();
            if (out.length() > 300) {
                out = out.substring(0, 300);
            }
            int code = p.waitFor();
            if (code == 0) {
                return new Result(true, true, "installed");
            }
            if (timedOut.get()) {
                return suTimedOut(out);
            }
            return new Result(false, false,
                    "su exit " + code + (out.length() > 0 ? ": " + out : ""));
        } catch (Exception e) {
            if (p != null) {
                p.destroy();
            }
            if (timedOut.get()) {
                // the watchdog's destroy() broke a blocked read: report
                // the timeout, not the stream side effect
                return suTimedOut("");
            }
            return new Result(false, false, "su: " + e);
        } finally {
            // End the watchdog's sleep as soon as the su sequence
            // returns (finding 32): the sleeping daemon thread would
            // otherwise hold the Process reference for the full
            // SU_TIMEOUT_MS. By now the process is either dead
            // (waitFor returned) or already destroyed (catch path), so
            // the interrupt only ever skips a redundant action.
            if (watchdog != null) {
                watchdog.interrupt();
            }
        }
    }

    /** The su timeout refusal: same shape as a non-zero exit, with the
     *  diagnostic message logged (a hung prompt is an operator-visible
     *  event, not a routine failure). */
    private static Result suTimedOut(String out) {
        String detail = "su timed out after " + (SU_TIMEOUT_MS / 1000L) + "s";
        Log.w(TAG, detail);
        return new Result(false, false,
                out.length() > 0 ? detail + ": " + out : detail);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
            }
            return buf.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // read already finished or failed: nothing to salvage
            }
        }
    }

    /** readAll with a bounded accumulation (finding 35): at most
     *  {@code maxBytes} are kept, everything past the cap is still read
     *  and discarded so the pipe never fills up — a blocked su writer
     *  would stall the process and waitFor until the watchdog destroys
     *  it. The stream is closed like readAll's. Used for the su output
     *  only; the asset reads keep the unbounded readAll (they need
     *  every byte). */
    private static byte[] readBounded(InputStream in, int maxBytes)
            throws IOException {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int kept = 0;
            int n;
            while ((n = in.read(chunk)) > 0) {
                int take = Math.min(n, maxBytes - kept);
                if (take > 0) {
                    buf.write(chunk, 0, take);
                    kept += take;
                }
            }
            return buf.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // read already finished or failed: nothing to salvage
            }
        }
    }

    private static void writeFile(File file, byte[] bytes) throws IOException {
        OutputStream out = new FileOutputStream(file);
        try {
            out.write(bytes);
            out.flush();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
                // close after a failed write: nothing to salvage
            }
        }
    }
}
