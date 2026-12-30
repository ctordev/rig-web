package org.rigweb.kiosk.ui.dash;

/** Ring buffer for one chart series: parallel ts/value arrays, no shifting.
 *  Moved verbatim from MonitorView's nested class (refactor plan §4.2,
 *  wave A step 2): the facade allocates the rings and the panels read
 *  them, so the type lives in its own package.
 *
 *  Threading (kiosk-perf iteration 3): the main thread is the only
 *  writer (seedHistory / appendLivePoint); the chart bake worker reads
 *  the rings WITHOUT a lock while building paths. head/count are
 *  volatile so a worker that sees an advanced head also sees the ts/v
 *  writes that preceded it (publication order). A concurrent append can
 *  still tear the single in-flight slot (one stale point in one bake,
 *  fixed by the next one) — bounded, self-healing, never a crash: every
 *  index stays within the fixed arrays. */
public final class Ring {
    public final double[] ts;
    public final double[] v;
    public volatile int head;   // next write slot
    public volatile int count;

    public Ring(int cap) {
        ts = new double[cap];
        v = new double[cap];
    }

    public void clear() {
        head = 0;
        count = 0;
    }

    public void add(double t, double val) {
        ts[head] = t;
        v[head] = val;
        head++;
        if (head == ts.length) {
            head = 0;
        }
        if (count < ts.length) {
            count++;
        }
    }

    /** Array index of the oldest sample. */
    public int start() {
        int s = head - count;
        return s < 0 ? s + ts.length : s;
    }

    /**
     * Binary search: array index of the first logical sample with
     * ts >= minTs (audit B.1 — the window scans start at the window
     * edge instead of re-reading the whole ring). Invariant: ts is
     * strictly increasing in logical (insertion) order — appendLivePoint
     * dedupes non-advancing timestamps against the newest point and
     * seedHistory inserts the history oldest-first — so the occupied
     * slots [start(), head) are ts-sorted even when the array wraps.
     * Edge cases: empty ring -> start(); minTs at or below the oldest
     * ts -> start(). Returns an array index (mod capacity).
     */
    public int firstInWindow(double minTs) {
        int n = count;
        if (n == 0) {
            return start();
        }
        int st = start();
        int cap = ts.length;
        if (ts[st] >= minTs) {
            return st;
        }
        int lo = 0;
        int hi = n - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            int idx = st + mid;
            if (idx >= cap) {
                idx -= cap;
            }
            if (ts[idx] < minTs) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        int idx = st + lo;
        if (idx >= cap) {
            idx -= cap;
        }
        // no sample reaches minTs (whole ring older than the window):
        // head means "iterate over nothing"
        return ts[idx] < minTs ? head : idx;
    }

    /** Newest value of a ring (legend chips); NaN when the ring is empty.
     *  Insertion order, not array order. Shared by the dash panels
     *  (kiosk-perf cycle 2 dedup of four identical copies). */
    public static double lastVal(Ring ring) {
        if (ring.count == 0) {
            return Double.NaN;
        }
        int idx = ring.head - 1;
        if (idx < 0) {
            idx += ring.ts.length;
        }
        return ring.v[idx];
    }
}
