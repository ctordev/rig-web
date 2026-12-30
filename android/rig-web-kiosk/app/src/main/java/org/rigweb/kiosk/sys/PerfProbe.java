package org.rigweb.kiosk.sys;

import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;

/**
 * Temporary on-device perf probe (kiosk-perf loop, 2026-12-24): rolling
 * rings of frame cost, frame pacing, snapshot-to-frame latency and data
 * rebake cost, dumped as one logcat line every 5 s while enabled.
 *
 * Toggle WITHOUT restart (re-checked once per dump cycle; while disabled
 * the toggle file is re-stat'ed at most every 2 s):
 *   adb shell touch /data/local/tmp/rigweb-kiosk-perf   (on)
 *   adb shell rm    /data/local/tmp/rigweb-kiosk-perf   (off)
 * Collection: adb logcat -s KioskPerf
 *
 * Overhead while disabled: one volatile read per hook call. While
 * enabled: array writes only on the draw path (no allocations); the
 * percentile sort and the log line run once per 5 s dump. Remove this
 * class and its hooks once the perf loop is done (kiosk-perf PLAN.md).
 */
public final class PerfProbe {

    private static final String TAG = "KioskPerf";
    private static final String TOGGLE =
            "/data/local/tmp/rigweb-kiosk-perf";
    private static final int CAP = 600;
    private static final long FLAG_TTL_NS = 2_000_000_000L;
    private static final long DUMP_MS = 5_000L;

    /** One rolling ring of samples (nanoseconds converted at add time).
     *  Synchronized on both sides: the BAKE ring is written from the bake
     *  worker while the main thread dumps the stats — add() and every
     *  dump reader lock on the ring instance (probe-only cost). */
    private static final class Ring {
        final double[] v = new double[CAP];
        int n;
        int head;

        synchronized void add(double x) {
            v[head] = x;
            head = head + 1 == CAP ? 0 : head + 1;
            if (n < CAP) {
                n++;
            }
        }
    }

    private static final Ring FRAMES = new Ring();
    private static final Ring PACE = new Ring();
    // TICK — the real interval between consecutive chartTick runs
    // (kiosk-perf 0.6.21 diag: does postDelayed(17) physically tick at
    // 17 ms, or does the handler deliver late? compare with pace: if
    // tick ~= 17 and the frame period ~= 2xvsync, the draws skip every
    // other tick; if tick ~= 2xvsync, the handler itself is the limit).
    private static final Ring TICK = new Ring();
    // 0.6.23 diag: the tick decomposition — TICK (interval) = VSYNC-wait
    // + TICKB (tick body) + FRAMES (onDraw) + ACK (frame ack) + platform
    // rest. VSYNC is the Choreographer frame-time grid itself (the vsync
    // cadence as delivered — clean 16.7 ms means the platform is not the
    // limiter); TICKB/ACK are nanoTime spans of the two app blocks the
    // old rings could not see (tickOnce ran inside TICK, ackFrame ran
    // after the frameEnd hook, both hidden in PACE).
    private static final Ring VSYNC = new Ring();
    private static final Ring TICKB = new Ring();
    private static final Ring ACK = new Ring();
    // 0.6.24 diag: processing lag at doFrame entry — System.nanoTime()
    // minus the Choreographer frame-time stamp. Small lag while VSYNC
    // shows 33.3 ms intervals = the vsync events themselves arrive
    // spaced out (SF/DispSync/hardware grid); large lag = our thread
    // missed the slot (main-thread contention).
    private static final Ring LAGV = new Ring();
    private static final Ring LAT = new Ring();
    private static final Ring BAKE = new Ring();
    // latency-chain rings (kiosk-perf 2026-12-24, "dig into latency"):
    // AGE  — data age in device time (device epoch − snapshot ts, rig
    //        epoch): freshness + transport + poll phase + clock skew;
    //        negative = device clock behind the rig
    // ARR  — real arrival period of polls (includes RTT overhead)
    // EDGE — (viewEdge − lastPointTs): the visible gap between the
    //        curve end and the drawn edge (what "chart lags" feels like)
    private static final Ring AGE = new Ring();
    private static final Ring ARR = new Ring();
    private static final Ring EDGE = new Ring();
    // edge-motion rings (kiosk-perf smoothness dig): SPEED — the actual
    // crawl speed dViewEdge/dt in x-realtime (1.0 = steady 1x, 0 = held,
    // 2 = catch-up); LAG — target minus edge (ms), the catch-up driver;
    // DELAY — the offset estimate (skew+delay, ms) the target is built
    // from, to expose its poll-frequency ripple at the source.
    private static final Ring SPEED = new Ring();
    private static final Ring LAG = new Ring();
    private static final Ring DELAY = new Ring();
    private static final double[] SCRATCH = new double[CAP];
    /** Raw wave-tail length printed per dump (samples == seconds at 10 Hz). */
    private static final int TRACE_N = 50;

    // 0.6.25 diag: main-thread stack sampler — finds the hidden main-
    // thread CPU (the ~10 ms/frame outside tickb/frames/ack on the
    // tablet) by top frame. MonitorView registers the sampled thread
    // on attach; sampling runs only while the probe is enabled (the
    // loop checks `enabled` every iteration).
    private static volatile Thread sampledThread;
    private static final HashMap<String, Integer> SAMPLER_HIST =
            new HashMap<String, Integer>();
    private static int samplerFailures;
    private static boolean samplerStarted;
    private static final long SAMPLE_MS = 50L;

    private static volatile boolean enabled;
    private static long flagCheckedNs;
    private static long lastFrameEndNs;
    private static long lastTickNs;
    private static long lastFrameTimeNs;
    private static long pendingAppliedNs;
    private static long lastArrivalNs;
    private static long nextDumpMs;

    private PerfProbe() {
    }

    /** Cheap gate for the draw path: one volatile read, no file access. */
    public static boolean hooksOn() {
        return enabled;
    }

    /** Toggle re-check with TTL; logs transitions. */
    private static boolean refresh(long nowNs) {
        if (enabled) {
            return true;
        }
        if (flagCheckedNs != 0 && nowNs - flagCheckedNs < FLAG_TTL_NS) {
            return false;
        }
        boolean was = enabled;
        enabled = new File(TOGGLE).exists();
        flagCheckedNs = nowNs;
        if (enabled != was) {
            Log.i(TAG, enabled ? "probe ON" : "probe OFF");
        }
        return enabled;
    }

    /** Snapshot finished being applied on the main thread. {@code dataAgeSec}
     *  = device epoch seconds − snapshot ts (rig epoch seconds): how old the
     *  newest data is in device time (freshness + transport + poll phase +
     *  any clock skew; negative = device clock behind the rig). */
    public static void snapshotApplied(long nowNs, double dataAgeSec) {
        if (!enabled) {
            return;
        }
        pendingAppliedNs = nowNs;
        if (lastArrivalNs > 0 && nowNs > lastArrivalNs) {
            ARR.add((nowNs - lastArrivalNs) / 1e6);
        }
        lastArrivalNs = nowNs;
        AGE.add(dataAgeSec * 1000.0);
    }

    /** Drawn edge vs newest point, milliseconds: positive = gap between the
     *  curve end and the edge (edge ahead of the data), negative = newest
     *  point ahead of the edge (clipped until the edge catches up). */
    public static void edgeGap(double ms) {
        if (!enabled) {
            return;
        }
        EDGE.add(ms);
    }

    /** One edge step's motion (kiosk-perf smoothness dig): {@code speedX}
     *  is the actual crawl speed dViewEdge/dt in x-realtime (1.0 = steady
     *  1x, 0 = held, 2 = catch-up), {@code lagMs} the target-minus-edge
     *  gap that drives the catch-up, {@code delayMs} the offset estimate
     *  (skew+delay) the target is built from. Feeds the SPEED/LAG/DELAY
     *  rings; the dump also prints raw SPEED/EDGE tails so the wave shape
     *  the percentiles hide becomes visible. */
    public static void edgeMotion(double speedX, double lagMs,
                                  double delayMs) {
        if (!enabled) {
            return;
        }
        SPEED.add(speedX);
        LAG.add(lagMs);
        DELAY.add(delayMs);
    }

    /** One finished draw: duration, pacing gap to the previous frame end,
     *  and the age of the snapshot this frame carried (data-to-pixel
     *  latency of the newest applied snapshot). */
    public static void frameEnd(long startNs, long endNs) {
        if (!enabled) {
            return;
        }
        FRAMES.add((endNs - startNs) / 1e6);
        if (lastFrameEndNs > 0 && startNs > lastFrameEndNs) {
            PACE.add((startNs - lastFrameEndNs) / 1e6);
        }
        lastFrameEndNs = endNs;
        long applied = pendingAppliedNs;
        if (applied != 0 && applied >= startNs - 50_000_000L) {
            LAT.add((endNs - applied) / 1e6);
            pendingAppliedNs = 0;
        }
    }

    /** One ticker run: the real interval between consecutive chartTick
     *  executions (kiosk-perf 0.6.21 diag — the postDelayed(17) floor
     *  check; only meaningful while the probe flag is on). */
    public static void tickerTick() {
        if (!enabled) {
            return;
        }
        long now = System.nanoTime();
        if (lastTickNs > 0 && now > lastTickNs) {
            TICK.add((now - lastTickNs) / 1e6);
        }
        lastTickNs = now;
    }

    /** Choreographer frame-time grid (kiosk-perf 0.6.23 diag): the real
     *  interval between consecutive doFrame timestamps — the vsync
     *  cadence as the platform delivers it. */
    public static void vsync(long frameTimeNanos) {
        if (!enabled) {
            return;
        }
        if (lastFrameTimeNs > 0 && frameTimeNanos > lastFrameTimeNs) {
            VSYNC.add((frameTimeNanos - lastFrameTimeNs) / 1e6);
        }
        lastFrameTimeNs = frameTimeNanos;
    }

    /** Duration of one tickOnce body (kiosk-perf 0.6.23 diag). */
    public static void tickBody(long ns) {
        if (!enabled) {
            return;
        }
        TICKB.add(ns / 1e6);
    }

    /** Duration of one ackFrame block (kiosk-perf 0.6.23 diag). */
    public static void ack(long ns) {
        if (!enabled) {
            return;
        }
        ACK.add(ns / 1e6);
    }

    /** Processing lag at doFrame entry (kiosk-perf 0.6.24 diag): the gap
     *  between the frame-time stamp and the moment the callback actually
     *  runs — separates "the grid skips" from "we miss the slot". */
    public static void vsyncLag(long frameTimeNanos) {
        if (!enabled) {
            return;
        }
        LAGV.add((System.nanoTime() - frameTimeNanos) / 1e6);
    }

    /** Registers the thread the sampler watches (kiosk-perf 0.6.25
     *  diag): the UI thread, from the view's attach. */
    public static void setSampledThread(Thread t) {
        sampledThread = t;
    }

    /** Starts the sampler daemon once (probe-only). */
    private static synchronized void ensureSampler() {
        if (samplerStarted) {
            return;
        }
        samplerStarted = true;
        Thread s = new Thread(new Runnable() {
            @Override
            public void run() {
                samplerLoop();
            }
        }, "kiosk-probe-sampler");
        s.setDaemon(true);
        s.start();
    }

    /** The sampler loop (kiosk-perf 0.6.25 diag): every ~SAMPLE_MS while
     *  enabled, snapshot the app's thread stacks (Thread.getAllStackTraces
     *  briefly suspends every app thread — hence the slow 20 Hz rate; the
     *  hidden CPU is a ~48 % duty hotspot, 50 samples/dump find it) and
     *  count the "top<caller" frame pair of the UI thread. Note: the
     *  static Thread.getStackTrace(Thread) of Java SE does NOT exist in
     *  Android's Thread class — getAllStackTraces is the Android way. */
    private static void samplerLoop() {
        while (true) {
            if (enabled) {
                Thread t = sampledThread;
                if (t != null) {
                    try {
                        StackTraceElement[] st =
                                Thread.getAllStackTraces().get(t);
                        if (st != null && st.length > 0) {
                            String key = st[0].getClassName() + "."
                                    + st[0].getMethodName();
                            if (st.length > 1) {
                                key = key + "<" + st[1].getClassName() + "."
                                        + st[1].getMethodName();
                            }
                            synchronized (SAMPLER_HIST) {
                                Integer c = SAMPLER_HIST.get(key);
                                SAMPLER_HIST.put(key, c == null ? 1 : c + 1);
                            }
                        }
                    } catch (Throwable tr) {
                        synchronized (SAMPLER_HIST) {
                            samplerFailures++;
                        }
                    }
                }
            }
            try {
                Thread.sleep(SAMPLE_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Top-k histogram entries as "frame=count" pairs, most frequent
     *  first (kiosk-perf 0.6.25 diag). */
    private static String topFrames(HashMap<String, Integer> hist, int k) {
        if (hist.isEmpty()) {
            return "[]";
        }
        ArrayList<Map.Entry<String, Integer>> entries =
                new ArrayList<Map.Entry<String, Integer>>(hist.entrySet());
        Collections.sort(entries,
                new Comparator<Map.Entry<String, Integer>>() {
            @Override
            public int compare(Map.Entry<String, Integer> a,
                               Map.Entry<String, Integer> b) {
                return b.getValue() - a.getValue();
            }
        });
        StringBuilder sb = new StringBuilder();
        int m = Math.min(k, entries.size());
        for (int i = 0; i < m; i++) {
            Map.Entry<String, Integer> e = entries.get(i);
            sb.append(i == 0 ? "[" : ",").append(e.getKey())
                    .append('=').append(e.getValue());
        }
        return sb.append(']').toString();
    }

    /** One data rebuild + layer invalidation block. */
    public static void bake(long startNs, long endNs) {
        if (!enabled) {
            return;
        }
        BAKE.add((endNs - startNs) / 1e6);
    }

    /** Called from the ticker: dumps one summary line every 5 s while the
     *  toggle file exists. Works in both directions: while disabled the
     *  toggle file is re-stat'ed at most every FLAG_TTL_NS (so `touch`
     *  turns the probe on without a restart), while enabled the file is
     *  checked at every dump (so `rm` turns it off). */
    public static void maybeDump(long nowMs) {
        long nowNs = System.nanoTime();
        if (!enabled) {
            if (refresh(nowNs)) {
                // just turned on: first dump comes one cycle later
                ensureSampler();
                nextDumpMs = nowMs + DUMP_MS;
            }
            return;
        }
        if (nowMs < nextDumpMs) {
            return;
        }
        nextDumpMs = nowMs + DUMP_MS;
        enabled = new File(TOGGLE).exists();
        flagCheckedNs = nowNs;
        if (!enabled) {
            Log.i(TAG, "probe OFF");
            return;
        }
        Log.i(TAG, "frames=" + stats(FRAMES, SCRATCH)
                + " pace=" + stats(PACE, SCRATCH)
                + " tick=" + stats(TICK, SCRATCH)
                + " vsync=" + stats(VSYNC, SCRATCH)
                + " vslag=" + stats(LAGV, SCRATCH)
                + " tickb=" + stats(TICKB, SCRATCH)
                + " ack=" + stats(ACK, SCRATCH)
                + " lat=" + stats(LAT, SCRATCH)
                + " bake=" + stats(BAKE, SCRATCH)
                + " age=" + stats(AGE, SCRATCH)
                + " arr=" + stats(ARR, SCRATCH)
                + " edge=" + stats(EDGE, SCRATCH)
                + " speed=" + stats(SPEED, SCRATCH)
                + " lag=" + stats(LAG, SCRATCH)
                + " delay=" + stats(DELAY, SCRATCH)
                + " frame_gt50=" + countOver(FRAMES, 50)
                + " frame_gt100=" + countOver(FRAMES, 100)
                + " speedTail=" + rawTail(SPEED, TRACE_N)
                + " edgeTail=" + rawTail(EDGE, TRACE_N));
        String hist;
        int fails;
        synchronized (SAMPLER_HIST) {
            hist = topFrames(SAMPLER_HIST, 12);
            SAMPLER_HIST.clear();
            fails = samplerFailures;
        }
        Log.i(TAG, "sampler=" + hist
                + (fails > 0 ? " failures=" + fails : ""));
    }

    private static int countOver(Ring r, double ms) {
        int c = 0;
        synchronized (r) {
            for (int i = 0; i < r.n; i++) {
                if (r.v[i] > ms) {
                    c++;
                }
            }
        }
        return c;
    }

    /** n/avg/p90/max over the ring, sorted once per dump. The ring state
     *  is copied under the ring lock (finding 28: the BAKE ring is written
     *  from the bake worker); the sort and the formatting run on the copy. */
    private static String stats(Ring r, double[] scratch) {
        int n;
        synchronized (r) {
            n = r.n;
            if (n == 0) {
                return "n=0";
            }
            System.arraycopy(r.v, 0, scratch, 0, n);
        }
        Arrays.sort(scratch, 0, n);
        double sum = 0;
        for (int i = 0; i < n; i++) {
            sum += scratch[i];
        }
        int i90 = (int) (n * 0.9);
        if (i90 >= n) {
            i90 = n - 1;
        }
        return String.format(
                java.util.Locale.US,
                "[n=%d avg=%.1f p90=%.1f max=%.1f]",
                n, sum / n, scratch[i90], scratch[n - 1]);
    }

    /** Last k samples of a ring in chronological order (oldest first,
     *  newest last), for the raw wave-tail dump. Probe-only; the same
     *  ring-locked read as stats() (SPEED/EDGE are main-thread only, so
     *  the lock never contends there). Speed values ~1.0 mean a steady
     *  crawl; 0 / 0.75 / 2.0 expose a held / clamped / catch-up edge step. */
    private static String rawTail(Ring r, int k) {
        synchronized (r) {
            int m = Math.min(k, r.n);
            if (m == 0) {
                return "[]";
            }
            StringBuilder sb = new StringBuilder(m * 7 + 2);
            int start = r.head - m;
            while (start < 0) {
                start += CAP;
            }
            for (int i = 0; i < m; i++) {
                sb.append(i == 0 ? "[" : ",").append(String.format(
                        java.util.Locale.US, "%.3f",
                        r.v[(start + i) % CAP]));
            }
            return sb.append(']').toString();
        }
    }
}
