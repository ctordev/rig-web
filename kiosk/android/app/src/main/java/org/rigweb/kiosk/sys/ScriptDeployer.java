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
 * Threading: the sync work blocks on the su process (SuperSU may show
 * its grant prompt on screen), so {@link #deployAsync} runs it on a
 * background thread and posts the result to the main thread.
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

    public interface Callback {
        /**
         * Called on the main thread. {@code changed} is true when su ran
         * and installed the scripts (false for an up-to-date no-op).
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
                final Result r = deploySync(app, onlyIfChanged);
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
        if (onlyIfChanged && installedMatches(am, names)) {
            return new Result(true, false, "up to date");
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
        return runSu(buildSuCommand(stage.getAbsolutePath(), INITD_DIR,
                names, DAEMON_SCRIPT));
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

    /** Runs su -c with the command; exit 0 is success. */
    static Result runSu(String command) {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true).start();
            p.getOutputStream().close();
            String out = new String(readAll(p.getInputStream()),
                    Charset.forName("UTF-8")).trim();
            if (out.length() > 300) {
                out = out.substring(0, 300);
            }
            int code = p.waitFor();
            if (code == 0) {
                return new Result(true, true, "installed");
            }
            return new Result(false, false,
                    "su exit " + code + (out.length() > 0 ? ": " + out : ""));
        } catch (Exception e) {
            if (p != null) {
                p.destroy();
            }
            return new Result(false, false, "su: " + e);
        }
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
