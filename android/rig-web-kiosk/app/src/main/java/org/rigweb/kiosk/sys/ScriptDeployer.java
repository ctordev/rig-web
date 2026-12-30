package org.rigweb.kiosk.sys;

import android.content.Context;
import android.content.res.AssetManager;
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
 * Deploy (legacy layout) = copy each asset to /system/etc/init.d/&lt;name&gt;
 * (remount /system rw, copy, chmod 755, remount ro), stop a previously
 * running watcher loop of the boot script and start a fresh one
 * ({@code /system/bin/sh /system/etc/init.d/99rigweb-kiosk watchers}), so
 * entering kiosk mode takes effect without a reboot. The asset is first
 * extracted into the app's private files directory (root can read it);
 * the fixed package path carries no spaces, and the script names are
 * filtered to [A-Za-z0-9._-] before they reach the shell.
 *
 * Liveness: the watcher loop refreshes a heartbeat file every 3 s poll
 * (in the app-private files dir — the daemon protocol location, not in
 * shared storage). An "ensure" pass treats a stale or missing heartbeat
 * as a dead watcher and restarts it through su even when the installed
 * bytes match, so a watcher that died at runtime is healed on the next
 * app launch (acceptance finding C-3).
 *
 * Install targets (K30, the rooted-phone follow-up to K27): the same
 * daemon script reaches the same true-off behaviour through two
 * layouts. Legacy rooted devices (SM-T210) keep the /system/etc/init.d
 * install byte-identically; a modern system-as-root phone with Magisk
 * gets the daemon under /data/adb/rigweb-kiosk plus a fixed launcher in
 * /data/adb/service.d that Magisk runs as root at late_start. The
 * target is classified before anything is touched ({@link
 * #probeInstallTarget}, decision table in {@link #classify}); without
 * either layout the verdict is logged and the stage-1 dim stays the
 * only effect (K27 rule). The heartbeat contract is the same on both
 * layouts, so the liveness check above keeps working unchanged.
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
    /**
     * Magisk's root data directory — the only persistent location a
     * root shell owns on system-as-root devices, where /system stays
     * read-only and nothing executes init.d (K30).
     */
    static final String MAGISK_ADB_DIR = "/data/adb";
    /**
     * Magisk late_start hook directory: the launcher script lives here
     * and Magisk executes it as root after boot completion.
     */
    static final String SERVICE_D_DIR = MAGISK_ADB_DIR + "/service.d";
    /**
     * Fixed launcher name under {@link #SERVICE_D_DIR}. One fixed file
     * per device: every deploy rewrites the same launcher (a stale
     * launcher from a previous install is replaced) and Magisk runs
     * exactly one copy — re-ensuring kiosk mode can never duplicate
     * launchers (K30 idempotence requirement).
     */
    static final String SERVICE_D_LAUNCHER = "99rigweb-kiosk.sh";
    /**
     * Where the daemon script itself is deployed on the modern target;
     * the service.d launcher execs it from here (K30).
     */
    static final String DAEMON_HOME_DIR = MAGISK_ADB_DIR + "/rigweb-kiosk";
    /**
     * Local byte record of the last successful modern install (under
     * filesDir, next to the staging directory). The installed copies
     * under /data/adb are root-only and unreadable for the app, so the
     * ensure pass compares the assets against this record instead —
     * the modern mirror of {@link #installedMatches}.
     */
    private static final String INSTALL_RECORD_DIR = "kiosk-installed";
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

    /**
     * Install-target classification (K30, the rooted-phone follow-up to
     * K27): where the daemon script can be installed so that it runs at
     * boot. The decision table is pure ({@link #classify}); the probes
     * feeding it never throw.
     */
    enum InstallTarget {
        /**
         * Legacy rooted device (SM-T210): the /system/etc/init.d layout
         * exists and the ROM hands a root shell to the script at boot.
         * The install path here is byte-identical to the pre-K30
         * behaviour.
         */
        LEGACY_INITD,
        /**
         * Modern system-as-root device with Magisk (POCO/MIUI, Huawei/
         * EMUI after rooting): /system stays read-only and nothing
         * executes init.d, but Magisk runs the scripts under
         * /data/adb/service.d as root at late_start. The installer puts
         * the daemon under {@link #DAEMON_HOME_DIR} and one fixed
         * launcher under {@link #SERVICE_D_DIR}.
         */
        MAGISK_SERVICE_D,
        /**
         * No installable location (no init.d layout, no Magisk hooks,
         * or an su that cannot run): nothing is installed, the stage-1
         * dim stays the only effect and the verdict is logged (K27
         * rule).
         */
        UNROOTED;

        /** Log shape of a target id (the ScreenOffMechanism describe pattern). */
        String describe() {
            switch (this) {
                case LEGACY_INITD:
                    return "legacy init.d";
                case MAGISK_SERVICE_D:
                    return "magisk service.d";
                default:
                    return "unrooted";
            }
        }
    }

    /**
     * The K30 decision table, pure: the legacy layout wins whenever it
     * exists (a working tablet must never be rerouted underneath), then
     * the Magisk hooks, then nothing installable. Pinned by
     * ScriptDeployerTest.
     */
    static InstallTarget classify(boolean legacyInitd, boolean magiskHooks) {
        if (legacyInitd) {
            return InstallTarget.LEGACY_INITD;
        }
        if (magiskHooks) {
            return InstallTarget.MAGISK_SERVICE_D;
        }
        return InstallTarget.UNROOTED;
    }

    /**
     * Maps the probe command's stdout onto the decision table:
     * LEGACY_INITD only when the root shell itself sees the legacy
     * layout (the plain File probe missed it — an SELinux edge),
     * MAGISK_SERVICE_D only with the hooks, and anything else (empty
     * output, garbage) reads UNROOTED — a probe that ran cleanly but
     * found nothing is a clean "no target", never a guess.
     */
    static InstallTarget parseProbeVerdict(String suOut) {
        boolean legacy = suOut != null && suOut.contains("LEGACY_INITD");
        boolean magisk = suOut != null && suOut.contains("MAGISK_SERVICE_D");
        return classify(legacy, magisk);
    }

    /**
     * Outcome of the install-target classification: either a target, or
     * the su failure detail that prevented one (never both, never
     * neither).
     */
    static final class TargetProbe {
        /** The classified target; null when the probe could not run. */
        final InstallTarget target;
        /** Non-null exactly when target == null: what to report. */
        final String failure;

        TargetProbe(InstallTarget target, String failure) {
            this.target = target;
            this.failure = failure;
        }
    }

    /**
     * Classifies the install target (K30). The legacy probe is a pure
     * File check — /system is world-readable — so a legacy tablet keeps
     * exactly one su run (the install itself), byte-identical to before.
     * The Magisk probe needs root (the app cannot read /data/adb), so
     * it runs one su command; on an unrooted device that su simply
     * fails and the failure shape is the one the deploy already
     * reports. Never throws: the classification must not take the
     * deploy thread down (the K27 probe rule).
     */
    static TargetProbe probeInstallTarget() {
        try {
            if (new File(INITD_DIR).isDirectory()) {
                return new TargetProbe(InstallTarget.LEGACY_INITD, null);
            }
            SuRun r = suRun(buildTargetProbeCommand());
            if (r.code == 0 && r.error == null && !r.timedOut) {
                return new TargetProbe(parseProbeVerdict(r.out), null);
            }
            return new TargetProbe(null, suFailureResult(r).detail);
        } catch (Exception failure) {
            // belt and braces: a probe must never throw (K27 rule)
            return new TargetProbe(null, "target probe: " + failure);
        }
    }

    /**
     * The classification probe (K30): one root shell answering which
     * install layout the device offers. Mirrors {@link #classify} in
     * shell — legacy layout first, then /data/adb plus any of the hook
     * directories Magisk itself creates (magisk/, service.d/,
     * post-fs-data.d/), so their presence is the Magisk marker. Always
     * exits 0: a clean "no target" answer is a verdict, not a failure.
     * Package-private and pure so the JVM tests can pin it.
     */
    static String buildTargetProbeCommand() {
        return "if [ -d " + INITD_DIR + " ]; then\n"
                + "  echo LEGACY_INITD\n"
                + "elif [ -d " + MAGISK_ADB_DIR + " ] && { [ -d "
                + MAGISK_ADB_DIR + "/magisk ] || [ -d " + SERVICE_D_DIR
                + " ] || [ -d " + MAGISK_ADB_DIR + "/post-fs-data.d ]; }; then\n"
                + "  echo MAGISK_SERVICE_D\n"
                + "else\n"
                + "  echo UNROOTED\n"
                + "fi\n";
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

        // K30: classify the install target before touching anything.
        // The legacy tablet path below is byte-identical to before; a
        // modern system-as-root phone goes through the Magisk service.d
        // branch; an unrooted device answers with the verdict and the
        // stage-1 dim stays the only effect (K27 rule).
        TargetProbe probe = probeInstallTarget();
        if (probe.target == null) {
            Log.w(TAG, "install target: probe failed: " + probe.failure);
            return new Result(false, false, probe.failure);
        }
        if (probe.target == InstallTarget.UNROOTED) {
            Log.w(TAG, "install target: unrooted (no " + INITD_DIR
                    + " layout, no Magisk hooks in " + MAGISK_ADB_DIR
                    + "); stage-1 dim remains");
            return new Result(false, false,
                    "unrooted: no init.d layout and no Magisk hooks; "
                            + "stage-1 dim remains");
        }
        Log.i(TAG, "install target: " + probe.target.describe());
        final boolean legacy = probe.target == InstallTarget.LEGACY_INITD;

        boolean bytesMatch = false;
        if (onlyIfChanged && legacy) {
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
        File recordDir = new File(app.getFilesDir(), INSTALL_RECORD_DIR);
        if (onlyIfChanged && !legacy) {
            // The modern target cannot read the installed copies back
            // (/data/adb is root-only): the ensure pass compares against
            // the local record of the last successful install instead
            // (needs the freshly staged bytes, hence the position after
            // the staging loop above).
            bytesMatch = localInstalledMatches(recordDir, stage, names);
            if (bytesMatch && heartbeatFresh(app)) {
                return new Result(true, false, "up to date");
            }
        }
        Result r = legacy
                ? runSu(buildSuCommand(stage.getAbsolutePath(), INITD_DIR,
                        names, DAEMON_SCRIPT))
                : runSu(buildServiceDSuCommand(stage.getAbsolutePath(),
                        names, DAEMON_SCRIPT));
        if (r.ok && !legacy) {
            recordLocalInstall(stage, recordDir, names);
        }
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
     * True when the local install record byte-matches the staged copies
     * (the staged bytes are the current APK asset bytes). The modern
     * target's mirror of {@link #installedMatches}: the installed copies
     * under /data/adb are root-only and unreadable for the app, so the
     * last successful install is recorded locally and compared against
     * that instead. Unreadable or missing files answer false so the
     * deploy re-installs them. Pure file check, pinned by the tests.
     */
    static boolean localInstalledMatches(File recordDir, File stageDir,
                                         String[] names) {
        for (int i = 0; i < names.length; i++) {
            File recorded = new File(recordDir, names[i]);
            File staged = new File(stageDir, names[i]);
            if (!recorded.isFile() || !staged.isFile()) {
                return false;
            }
            try {
                byte[] want = readAll(new FileInputStream(staged));
                byte[] have = readAll(new FileInputStream(recorded));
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
     * Records the staged bytes as the local install record after a
     * successful modern install (K30). Best effort: a missing or stale
     * record only costs one extra su run on the next ensure pass, which
     * reinstalls and refreshes the record (self-healing).
     */
    static void recordLocalInstall(File stageDir, File recordDir,
                                   String[] names) {
        if (!recordDir.isDirectory() && !recordDir.mkdirs()) {
            return;
        }
        for (int i = 0; i < names.length; i++) {
            File src = new File(stageDir, names[i]);
            File dst = new File(recordDir, names[i]);
            try {
                writeFile(dst, readAll(new FileInputStream(src)));
            } catch (IOException failure) {
                // the next ensure pass re-runs the install: nothing to do
            }
        }
    }

    /**
     * True when the watcher loop is alive: the heartbeat file exists in
     * the app-private files dir (the daemon protocol location) and was
     * refreshed within HEARTBEAT_MAX_AGE_MS. The watcher (root) writes
     * the beat on every 3 s poll; the app only stats it, so a root-only
     * file mode does not matter. A missing or stale beat answers false
     * and makes the ensure path restart the watcher through su even
     * when the bytes match.
     */
    static boolean heartbeatFresh(Context app) {
        File[] beats = beatFiles(app);
        return heartbeatFresh(System.currentTimeMillis(), beats);
    }

    /** The heartbeat location the daemon refreshes: the app-private
     *  files dir — the daemon protocol location (only the app writes
     *  it, root reads it; shared storage is not trusted, C3-SEC1). */
    static File[] beatFiles(Context app) {
        return new File[]{new File(app.getFilesDir(), HEARTBEAT_FILE)};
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

    /**
     * The on-device locations of the daemon boot scripts (K30): the
     * legacy init.d script and the Magisk service.d launcher. The app
     * can stat the legacy path directly (/system/etc is world-
     * readable); the Magisk path lives under root-only /data/adb and
     * is invisible to the app, so {@link #rootDaemonInstalled} mirrors
     * it with the local install record.
     */
    static File[] bootScriptFiles() {
        return new File[]{new File(INITD_DIR, DAEMON_SCRIPT),
                new File(SERVICE_D_DIR, SERVICE_D_LAUNCHER)};
    }

    /**
     * Pure presence check over candidate boot-script paths: null and
     * missing entries are skipped, a directory does not count as a
     * script. Pinned by the tests.
     */
    static boolean bootScriptInstalled(File[] candidates) {
        for (int i = 0; i < candidates.length; i++) {
            File f = candidates[i];
            if (f != null && f.isFile()) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the root daemon is installed on this device: a boot
     * script is in place. Decides the update hand-off (C3-K4): the
     * private files dir is writable on every device, so a writability
     * test alone sent the phones down a path no daemon would ever
     * read — the staged APK waited forever and no installer opened.
     * The legacy init.d script is app-statable; the Magisk launcher
     * is mirrored by the install record the app writes after every
     * successful modern install (K30, self-healing). Public: the
     * update hand-off gate lives in {@code net.UpdateClient}, which
     * asks sys where the daemon lives — the one seam, no path
     * duplication on the caller side.
     */
    public static boolean rootDaemonInstalled(Context app) {
        if (bootScriptInstalled(bootScriptFiles())) {
            return true;
        }
        String[] recorded =
                new File(app.getFilesDir(), INSTALL_RECORD_DIR).list();
        return recorded != null && recorded.length > 0;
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

    /**
     * The root shell script for the modern target (K30): refuse cleanly
     * when the Magisk hooks are absent, then install the daemon scripts
     * under {@link #DAEMON_HOME_DIR}, (re)write the fixed service.d
     * launcher, stop a previously running watcher loop of this daemon
     * (matched by its exact argv) and start a fresh one detached — the
     * same install-then-restart shape as {@link #buildSuCommand}, only
     * rooted at /data/adb instead of /system/etc/init.d. The daemon
     * protocol itself is location-agnostic (the backlight node is
     * auto-discovered, every control/heartbeat path is absolute), so
     * the same script bytes serve both layouts. Distinct non-zero codes
     * mark the failed step. Package-private and pure so the JVM tests
     * can assert the shape.
     */
    static String buildServiceDSuCommand(String stageDir, String[] names,
                                         String daemonName) {
        String daemonPath = DAEMON_HOME_DIR + "/" + daemonName;
        String launcherPath = SERVICE_D_DIR + "/" + SERVICE_D_LAUNCHER;
        StringBuilder sb = new StringBuilder();
        // Clean refusal when Magisk is not there: the classification
        // probe already answered, this is the belt-and-braces check at
        // install time (the hooks could disappear between the two runs).
        sb.append("[ -d ").append(MAGISK_ADB_DIR).append(" ] || exit 20\n");
        sb.append("[ -d ").append(SERVICE_D_DIR)
                .append(" ] || [ -d ").append(MAGISK_ADB_DIR)
                .append("/magisk ] || [ -d ").append(MAGISK_ADB_DIR)
                .append("/post-fs-data.d ] || exit 21\n");
        sb.append("mkdir -p '").append(DAEMON_HOME_DIR)
                .append("' || exit 22\n");
        sb.append("mkdir -p '").append(SERVICE_D_DIR)
                .append("' || exit 23\n");
        for (int i = 0; i < names.length; i++) {
            String src = stageDir + "/" + names[i];
            String dst = DAEMON_HOME_DIR + "/" + names[i];
            sb.append("cp '").append(src).append("' '").append(dst)
                    .append("' || exit 24\n");
            sb.append("chmod 755 '").append(dst).append("' || exit 25\n");
        }
        // The launcher: one fixed file, rewritten on every deploy (a
        // stale launcher from a previous install is replaced). The
        // quoted heredoc keeps the body literal — no outer expansion.
        sb.append("cat > '").append(launcherPath)
                .append("' <<'RIGWEB_SERVICE_D' || exit 26\n");
        sb.append(buildServiceDLauncher(daemonPath));
        sb.append("RIGWEB_SERVICE_D\n");
        sb.append("chmod 755 '").append(launcherPath).append("' || exit 27\n");
        sb.append("for d in /proc/[0-9]*; do\n");
        sb.append("  pid=${d#/proc/}\n");
        sb.append("  [ -r \"$d/cmdline\" ] || continue\n");
        sb.append("  set -- $(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null)\n");
        sb.append("  if [ \"$1\" = \"/system/bin/sh\" ] && [ \"$2\" = '")
                .append(daemonPath).append("' ]; then\n");
        sb.append("    kill \"$pid\" 2>/dev/null\n");
        sb.append("  fi\n");
        sb.append("done\n");
        sb.append("sleep 1\n");
        sb.append("( /system/bin/sh '").append(daemonPath)
                .append("' watchers </dev/null >/dev/null 2>&1 & )\n");
        sb.append("exit 0\n");
        return sb.toString();
    }

    /**
     * The fixed service.d launcher body (K30). Magisk executes this file
     * as root at late_start; it only detaches the watcher loop of the
     * deployed daemon — the daemon's boot-path side effects (adbd
     * restart, autostart, keyguard) stay on the legacy init.d path,
     * where they belong. Detached start with stdio on /dev/null: the
     * service.d environment has no controlling terminal (and the loop
     * needs none — it is a plain 3 s file poll), and the script exits
     * immediately so Magisk never waits on the watcher. Package-private
     * and pure so the JVM tests can assert the shape.
     */
    static String buildServiceDLauncher(String daemonPath) {
        return "#!/system/bin/sh\n"
                + "# rigweb-kiosk Magisk service.d launcher (K30).\n"
                + "# Installed by sys/ScriptDeployer under a fixed name:\n"
                + "# every deploy rewrites this one file, so re-ensuring\n"
                + "# kiosk mode never duplicates launchers.\n"
                + "DAEMON='" + daemonPath + "'\n"
                + "if [ -f \"$DAEMON\" ]; then\n"
                + "    ( /system/bin/sh \"$DAEMON\" watchers </dev/null >/dev/null 2>&1 & )\n"
                + "fi\n"
                + "exit 0\n";
    }

    /** The raw outcome of one su run (see {@link #suRun}). */
    static final class SuRun {
        /** Process exit code; -1 when it could not be read. */
        int code = -1;
        /** Bounded accumulated stdout+stderr, trimmed ("" on failure). */
        String out = "";
        /** Set when the watchdog destroyed an overlong run. */
        boolean timedOut;
        /** Exception detail of a run that could not complete (null otherwise). */
        String error;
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
        SuRun r = suRun(command);
        if (r.code == 0) {
            return new Result(true, true, "installed");
        }
        return suFailureResult(r);
    }

    /** The failure Result of a non-zero su run: runSu and the K30
     *  target probe share the shape, so a probe failure reads exactly
     *  like the su failure it is. The refusal only ever shows the first
     *  300 characters (the historical bound of finding 35). */
    static Result suFailureResult(SuRun r) {
        String out = r.out;
        if (out.length() > 300) {
            out = out.substring(0, 300);
        }
        if (r.timedOut) {
            return suTimedOut(out);
        }
        if (r.error != null) {
            return new Result(false, false, "su: " + r.error);
        }
        return new Result(false, false,
                "su exit " + r.code + (out.length() > 0 ? ": " + out : ""));
    }

    /**
     * The su process execution shared by runSu and the K30 target
     * probe: the old runSu body verbatim, filled into a {@link SuRun}
     * holder so the caller can inspect the exit code, the bounded
     * output and the timeout flag instead of a pre-mapped Result. The
     * mapping back to a Result ({@link #runSu}) keeps the historical
     * shapes branch for branch: timeout before exit code, the catch
     * path reporting suTimedOut("") when the watchdog's destroy broke
     * a blocked read.
     */
    private static SuRun suRun(String command) {
        SuRun r = new SuRun();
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
            r.out = new String(
                    readBounded(p.getInputStream(), SU_OUTPUT_MAX_BYTES),
                    Charset.forName("UTF-8")).trim();
            r.code = p.waitFor();
        } catch (Exception e) {
            if (p != null) {
                p.destroy();
            }
            r.error = String.valueOf(e);
            if (timedOut.get()) {
                // the watchdog's destroy() broke a blocked read: the
                // timeout is what to report, output discarded (the
                // historical shape)
                r.out = "";
            }
        } finally {
            r.timedOut = timedOut.get();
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
        return r;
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
