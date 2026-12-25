package org.rigweb.kiosk.ui.dash;

import android.content.Context;

import org.rigweb.kiosk.ui.DebugClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Debug-only clock freeze for the pixel-diff fixtures (refactor plan
 * §4.4.2, s0-fixture stand README). At construction the facade reads
 * «files/debug-clock.txt» (one epoch-millis value) when the file exists
 * and pins the {@link DebugClock} overrides to it, so a capture run and
 * the run it is diffed against see the same time: the stand freezes its
 * served ts through s0-frozen-ts.txt, the app freezes its clocks
 * through this file.
 *
 * Production never creates the file: the check is one exists() stat per
 * process start (the path is built from the application info, no
 * directory side effect), there is no allocation in the draw path, and
 * without the file {@link DebugClock} keeps reading the platform clocks
 * — behavior 1:1 with the unwired view. The dataDir form is used
 * instead of Context.getFilesDir() because getFilesDir() would create
 * the directory as a side effect on first launch.
 */
public final class DebugClockHook {

    private static final String FILE_NAME = "debug-clock.txt";

    /** Pins the DebugClock overrides when the hook file exists; a no-op
     * (one exists() stat) otherwise. Called once from the facade
     * constructor, before any clock read happens. */
    public static void applyIfPresent(Context ctx) {
        File f = new File(ctx.getApplicationInfo().dataDir,
                "files/" + FILE_NAME);
        if (!f.exists()) {
            return;
        }
        long v = readMillis(f);
        if (v >= 0L) {
            DebugClock.nowMsOverride = v;
            DebugClock.upMsOverride = v;
            // Frozen clocks mean a pixel-diff capture: the chart bake must
            // be synchronous too, or the worker's publication would race
            // the screenshot (kiosk-perf iteration 3).
            DebugClock.syncWorkerBake = true;
        }
    }

    /** Leading digits of the file as epoch millis; -1 when unreadable
     * or empty (a broken file must never freeze the clocks at 0). */
    private static long readMillis(File f) {
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[32];
            int n = in.read(buf);
            if (n <= 0) {
                return -1L;
            }
            int end = 0;
            while (end < n && buf[end] >= '0' && buf[end] <= '9') {
                end++;
            }
            if (end == 0) {
                return -1L;
            }
            long v = 0;
            for (int i = 0; i < end; i++) {
                v = v * 10 + (buf[i] - '0');
            }
            return v;
        } catch (IOException e) {
            return -1L;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // best effort: the clocks stay on the platform
                }
            }
        }
    }

    private DebugClockHook() {
    }
}
