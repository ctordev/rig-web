package org.rigweb.kiosk.sys;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;

/**
 * Unit tests for the battery display mapper (user decision 2026-12-20,
 * final): the direction comes from the RAW gauge sign — measured on the
 * SM-T210 with three cables, a good cable charges (+711..+801 mA) while
 * weak cables discharge (−260..−524 mA) even though BatteryManager
 * reports status=CHARGING(2) for both. The sign is displayed as-is, no
 * flips; the status is only a fallback hint when no current reading exists.
 */
public class BatteryMonitorTest {

    @Test
    public void dirOfRawSignsDirection() {
        assertEquals(1, BatteryMonitor.dirOfRaw(711));    // good cable
        assertEquals(1, BatteryMonitor.dirOfRaw(1));
        assertEquals(-1, BatteryMonitor.dirOfRaw(-517));  // weak cable
        assertEquals(-1, BatteryMonitor.dirOfRaw(-1));
        assertEquals(0, BatteryMonitor.dirOfRaw(0));      // -> status hint
    }

    @Test
    public void statusHintOfMapsStatus() {
        // BatteryManager: UNKNOWN=1, CHARGING=2, DISCHARGING=3,
        // NOT_CHARGING=4, FULL=5
        assertEquals(1, BatteryMonitor.statusHintOf(2, false));   // CHARGING
        assertEquals(1, BatteryMonitor.statusHintOf(5, false));   // FULL
        assertEquals(-1, BatteryMonitor.statusHintOf(3, false));  // DISCHARGING
        assertEquals(-1, BatteryMonitor.statusHintOf(4, false));  // NOT_CHARGING
        assertEquals(0, BatteryMonitor.statusHintOf(1, false));   // UNKNOWN
        assertEquals(1, BatteryMonitor.statusHintOf(1, true));    // USB in
        assertEquals(0, BatteryMonitor.statusHintOf(-1, false));  // missing
    }

    @Test
    public void normalizeMaScalesMicroampsOnly() {
        assertEquals(517, BatteryMonitor.normalizeMa(517));
        assertEquals(-517, BatteryMonitor.normalizeMa(-517));
        assertEquals(250, BatteryMonitor.normalizeMa(250));
        // µA drivers: magnitudes at/above the 5000 threshold
        assertEquals(250, BatteryMonitor.normalizeMa(250000));
        assertEquals(-517, BatteryMonitor.normalizeMa(-517000));
        assertEquals(5, BatteryMonitor.normalizeMa(5000));
        assertEquals(4999, BatteryMonitor.normalizeMa(4999));
        assertEquals(0, BatteryMonitor.normalizeMa(0));
    }



    @Test
    public void weakCableDischargesDespiteChargingStatus() {
        // real SM-T210 case: status=2 but the gauge reads negative —
        // direction must follow the sign (discharging), not the status
        int raw = BatteryMonitor.normalizeMa(-517);
        assertEquals(-1, BatteryMonitor.dirOfRaw(raw));
        // ...and the status hint alone would have said "charging"
        assertEquals(1, BatteryMonitor.statusHintOf(2, true));
    }

    @Test
    public void goodCableChargesWithPositiveRaw() {
        int raw = BatteryMonitor.normalizeMa(801);
        assertEquals(1, BatteryMonitor.dirOfRaw(raw));
        assertEquals(801, raw);
    }

    @Test
    public void toneOfColorsDischargeByLevel() {
        // user 2026-12-20: discharge amber, red only below 30 %
        assertEquals(1, BatteryMonitor.toneOf(1, 50));    // charging: green
        assertEquals(1, BatteryMonitor.toneOf(1, 5));
        assertEquals(2, BatteryMonitor.toneOf(-1, 100));  // discharge: amber
        assertEquals(2, BatteryMonitor.toneOf(-1, 30));   // 30 is not red
        assertEquals(3, BatteryMonitor.toneOf(-1, 29));   // below: red
        assertEquals(3, BatteryMonitor.toneOf(-1, 0));
        assertEquals(0, BatteryMonitor.toneOf(0, 50));    // unknown: grey
        assertEquals(2, BatteryMonitor.toneOf(-1, -1));   // no level: amber
    }

    @Test
    public void zeroCurrentFallsBackToStatusHint() {
        // gauge reads 0 (trickle) -> the hint decides the ink
        int hint = BatteryMonitor.statusHintOf(2, true);
        assertEquals(1, hint);
        assertEquals(0, BatteryMonitor.statusHintOf(1, false));
    }

    // ------------------------------------------------- refresh() (bug 2026-12-21)
    //
    // On this board the broadcasts fire only on level/plug changes, so the
    // broadcast-only reading froze the mA text at the last broadcast value
    // («разряд на планшете отображён -71 ма» while sysfs read -583..-671).
    // refresh() re-reads the sysfs current on every MonitorView tick.
    //
    // Test seam: PATH INJECTION. setCurrentPaths() points the monitor at
    // temp files that behave exactly like the sysfs nodes, so the whole
    // chain (readSysfsCurrentMa -> readIntFile -> normalizeMa ->
    // dir/hasCurrent/currentMa) runs for real off-device; no Android call
    // is involved (the BroadcastReceiver constructor is a no-op in the
    // mockable jar, refresh() touches no framework method).

    private File tmpDir;

    @After
    public void removeTempDir() {
        if (tmpDir == null) {
            return;
        }
        File[] kids = tmpDir.listFiles();
        if (kids != null) {
            for (File kid : kids) {
                //noinspection ResultOfMethodCallIgnored
                kid.delete();
            }
        }
        //noinspection ResultOfMethodCallIgnored
        tmpDir.delete();
    }

    /** Writes (or rewrites) one fake sysfs node and returns its path. */
    private String writeNode(String name, String content) throws IOException {
        if (tmpDir == null) {
            tmpDir = new File(System.getProperty("java.io.tmpdir"),
                    "battery-monitor-test");
            //noinspection ResultOfMethodCallIgnored
            tmpDir.mkdirs();
        }
        File f = new File(tmpDir, name);
        FileWriter w = new FileWriter(f);
        try {
            w.write(content);
        } finally {
            w.close();
        }
        return f.getAbsolutePath();
    }

    @Test
    public void refreshReadsTheSysfsNodeAndUpdatesState() throws IOException {
        BatteryMonitor m = new BatteryMonitor();
        assertFalse("no reading before the first refresh", m.hasCurrent());
        m.setCurrentPaths(new String[]{writeNode("current_now", "-606\n")});
        m.refresh();
        assertTrue(m.hasCurrent());
        assertEquals(-606, m.currentMa());
        assertEquals(-1, m.stateDir());
    }

    @Test
    public void refreshTracksLiveChangesInsteadOfFreezing() throws IOException {
        // the exact bug shape: the display sat on the last broadcast value
        // while the gauge moved on
        BatteryMonitor m = new BatteryMonitor();
        m.setCurrentPaths(new String[]{writeNode("current_now", "-71\n")});
        m.refresh();
        assertEquals(-71, m.currentMa());
        writeNode("current_now", "-583\n");
        m.refresh();
        assertEquals(-583, m.currentMa());
        assertEquals(-1, m.stateDir());
        writeNode("current_now", "711\n");   // good cable: charging
        m.refresh();
        assertEquals(711, m.currentMa());
        assertEquals(1, m.stateDir());
    }

    @Test
    public void refreshNormalizesMicroampsLikeTheBroadcastPath()
            throws IOException {
        BatteryMonitor m = new BatteryMonitor();
        m.setCurrentPaths(new String[]{writeNode("current_now", "-583000\n")});
        m.refresh();
        assertEquals(-583, m.currentMa());
        assertEquals(-1, m.stateDir());
    }

    @Test
    public void refreshKeepsLastStateWhenTheNodeGoesUnreadable()
            throws IOException {
        BatteryMonitor m = new BatteryMonitor();
        String node = writeNode("current_now", "-583\n");
        m.setCurrentPaths(new String[]{node});
        m.refresh();
        assertTrue(m.hasCurrent());
        //noinspection ResultOfMethodCallIgnored
        new File(node).delete();
        m.refresh();   // transient failure: no dash flicker, value stays
        assertTrue(m.hasCurrent());
        assertEquals(-583, m.currentMa());
        assertEquals(-1, m.stateDir());
    }

    @Test
    public void refreshFallsBackToTheNextNodeInOrder() throws IOException {
        BatteryMonitor m = new BatteryMonitor();
        String good = writeNode("current_now", "-583\n");
        String missing = new File(tmpDir, "no-such-node").getAbsolutePath();
        m.setCurrentPaths(new String[]{missing, good});
        m.refresh();
        assertTrue(m.hasCurrent());
        assertEquals(-583, m.currentMa());
        // the working node sticks: rewrite it and refresh again
        writeNode("current_now", "-120\n");
        m.refresh();
        assertEquals(-120, m.currentMa());
    }

    @Test
    public void refreshZeroReadingKeepsZeroAndWaitsForTheHint()
            throws IOException {
        BatteryMonitor m = new BatteryMonitor();
        m.setCurrentPaths(new String[]{writeNode("current_now", "0\n")});
        m.refresh();
        // zero is a valid reading: hasCurrent stays true, current 0, and
        // the direction waits for the broadcast hint (none yet -> unknown)
        assertTrue(m.hasCurrent());
        assertEquals(0, m.currentMa());
        assertEquals(0, m.stateDir());
    }

    // ------------------------------------------------- refresh() level (bug 2026-12-21)
    //
    // «Показывает долгое время ровно 100»: levelPct came only from
    // ACTION_BATTERY_CHANGED, which is rare on this board, while the
    // gauge drained (capacity 98 -> 97 within 30 s, Discharging
    // -570..-614 mA, voltage sagging). refresh() now also re-reads the
    // sysfs capacity node through the same readIntFile chain; the node
    // already reports percent, so the value lands as-is (no scale math).

    @Test
    public void refreshTracksLevelDrainInsteadOfFreezingAtHundred()
            throws IOException {
        BatteryMonitor m = new BatteryMonitor();
        m.setCurrentPaths(new String[]{writeNode("current_now", "-590\n")});
        m.setLevelPath(writeNode("capacity", "100\n"));
        m.refresh();
        assertEquals(100, m.levelPct());
        // the gauge drains 98 -> 97, as measured on the SM-T210
        writeNode("capacity", "98\n");
        m.refresh();
        assertEquals(98, m.levelPct());
        writeNode("capacity", "97\n");
        m.refresh();
        assertEquals(97, m.levelPct());   // percent as-is, no scaling
    }

    @Test
    public void refreshKeepsLastLevelWhenTheNodeGoesUnreadable()
            throws IOException {
        BatteryMonitor m = new BatteryMonitor();
        String node = writeNode("capacity", "97\n");
        m.setLevelPath(node);
        m.refresh();
        assertEquals(97, m.levelPct());
        //noinspection ResultOfMethodCallIgnored
        new File(node).delete();
        m.refresh();   // transient failure: no dash flicker, level stays
        assertEquals(97, m.levelPct());
    }

    @Test
    public void refreshLevelUpdatesEvenWhenTheCurrentNodeIsDead()
            throws IOException {
        // the two reads are independent: a dead current node must not
        // block the level update (the old refresh() returned early)
        BatteryMonitor m = new BatteryMonitor();
        m.setLevelPath(writeNode("capacity", "97\n"));
        m.setCurrentPaths(new String[]{new File(tmpDir, "no-such-current")
                .getAbsolutePath()});
        m.refresh();
        assertEquals(97, m.levelPct());
        assertFalse(m.hasCurrent());
    }

    @Test
    public void refreshLevelAcceptsZeroAsAValidReading() throws IOException {
        // 0 is a real percent, not the "unreadable" sentinel; on
        // discharge it is the red tone (LOW_BATTERY_PCT rule)
        BatteryMonitor m = new BatteryMonitor();
        m.setLevelPath(writeNode("capacity", "0\n"));
        m.refresh();
        assertEquals(0, m.levelPct());
        assertEquals(3, BatteryMonitor.toneOf(-1, m.levelPct()));
    }

    // ------------------------------------------------- workers + hint
    // (user bugs 2026-12-26, backlog #49/#50)
    //
    // #49: the single battery worker was a single point of failure — a
    // stalled capacity read (witnessed on the SM-T210 node probe) or a
    // dead thread froze EVERY value at the last broadcast until a
    // lifecycle event recreated the view. The reads now run on two
    // independent workers and a dead one is revived.
    // #50: on phone-class devices (sealed sysfs + unsupported
    // BATTERY_PROPERTY_CURRENT_NOW) no current source ever answers; the
    // direction must follow the broadcast hint so the indicator survives
    // the documented status/level degradation.

    /** Polls levelPct until it equals the expected value (async path). */
    private boolean waitUntilLevel(BatteryMonitor m, int expected)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline
                && m.levelPct() != expected) {
            Thread.sleep(25L);
        }
        return m.levelPct() == expected;
    }

    /** Creates a FIFO (named pipe): open() blocks until a writer shows
     *  up — the deterministic stand-in for a fuel-gauge node that stalls
     *  in the kernel. Null when the platform lacks mkfifo (the tests
     *  then skip instead of faking coverage). */
    private String makeFifo(String name) throws IOException,
            InterruptedException {
        if (tmpDir == null) {
            tmpDir = new File(System.getProperty("java.io.tmpdir"),
                    "battery-monitor-test");
            //noinspection ResultOfMethodCallIgnored
            tmpDir.mkdirs();
        }
        File f = new File(tmpDir, name);
        Process p = new ProcessBuilder("mkfifo", f.getAbsolutePath())
                .start();
        return p.waitFor() == 0 ? f.getAbsolutePath() : null;
    }

    @Test
    public void refreshAsyncPublishesThroughTheWorkers() throws Exception {
        BatteryMonitor m = new BatteryMonitor();
        m.setCurrentPaths(new String[]{writeNode("current_now", "-583\n")});
        m.setLevelPath(writeNode("capacity", "97\n"));
        m.refreshAsync();
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline && !m.hasCurrent()) {
            Thread.sleep(25L);
        }
        assertTrue(m.hasCurrent());
        assertEquals(-583, m.currentMa());
        assertEquals(97, m.levelPct());
    }

    @Test
    public void refreshAsyncRevivesADeadWorkerAndKeepsReading()
            throws Exception {
        // the bug #49 shape: a worker thread left the pool while the
        // field stayed non-null, so every later request went to a dead
        // thread and the level froze at the last broadcast value
        BatteryMonitor m = new BatteryMonitor();
        m.setLevelPath(writeNode("capacity", "55\n"));
        m.setCurrentPaths(new String[]{new File(tmpDir, "no-such-current")
                .getAbsolutePath()});
        m.refreshAsync();
        assertTrue("first async read publishes", waitUntilLevel(m, 55));
        // kill both workers; the interrupt ends their loops
        m.interruptWorkersForTest();
        writeNode("capacity", "54\n");
        // the revived worker must publish the new value; the dying
        // thread may swallow one request, so retry within the floor
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline && m.levelPct() != 54) {
            m.refreshAsync();
            Thread.sleep(25L);
        }
        assertEquals(54, m.levelPct());
    }

    @Test
    public void stalledCurrentReadDoesNotFreezeTheLevel() throws Exception {
        // a node that blocks in open() (the kernel stall witnessed on
        // the SM-T210 capacity probe) must not freeze the other half
        String stall = makeFifo("stall-current");
        Assume.assumeTrue("mkfifo unavailable", stall != null);
        BatteryMonitor m = new BatteryMonitor();
        m.setCurrentPaths(new String[]{stall});
        m.setLevelPath(writeNode("capacity", "42\n"));
        m.refreshAsync();   // the current worker blocks inside the FIFO
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline && m.levelPct() != 42) {
            Thread.sleep(25L);
        }
        assertEquals(42, m.levelPct());
    }

    @Test
    public void stalledLevelReadDoesNotFreezeTheCurrent() throws Exception {
        // mirror of the previous test: the level node stalls, the current
        // half keeps publishing
        String stall = makeFifo("stall-level");
        Assume.assumeTrue("mkfifo unavailable", stall != null);
        BatteryMonitor m = new BatteryMonitor();
        m.setCurrentPaths(new String[]{writeNode("current_now", "-606\n")});
        m.setLevelPath(stall);
        m.refreshAsync();   // the level worker blocks inside the FIFO
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline && !m.hasCurrent()) {
            Thread.sleep(25L);
        }
        assertTrue(m.hasCurrent());
        assertEquals(-606, m.currentMa());
    }

    @Test
    public void hintFallbackKeepsTheIndicatorWhenNoCurrentSourceAnswers() {
        // the phone class: sysfs sealed + property unsupported -> every
        // read is NO_CURRENT; the broadcast hint must own dir
        BatteryMonitor m = new BatteryMonitor();
        m.setCurrentPaths(new String[]{new File(tmpDir, "no-such-current")
                .getAbsolutePath()});
        // no broadcast yet: hint unknown -> grey, as before
        m.refresh();
        assertEquals(0, m.stateDir());
        assertFalse(m.hasCurrent());
        // charging broadcast: the hint paints the ink, hasCurrent stays
        // false (no mA figure — the documented degradation)
        m.setHintDir(1);
        m.refresh();
        assertEquals(1, m.stateDir());
        assertFalse(m.hasCurrent());
        assertEquals(1, BatteryMonitor.toneOf(m.stateDir(), m.levelPct()));
        // discharge broadcast follows
        m.setHintDir(-1);
        m.refresh();
        assertEquals(-1, m.stateDir());
    }

    @Test
    public void hintFallbackDoesNotOverwriteAKnownCurrent() throws IOException {
        // once a current reading has landed, the last known values keep
        // (no dash flicker): a later hint must not repaint them
        BatteryMonitor m = new BatteryMonitor();
        String node = writeNode("current_now", "-500\n");
        m.setCurrentPaths(new String[]{node});
        m.refresh();
        assertEquals(-1, m.stateDir());
        assertTrue(m.hasCurrent());
        //noinspection ResultOfMethodCallIgnored
        new File(node).delete();
        m.setHintDir(1);
        m.refresh();
        assertEquals(-1, m.stateDir());
        assertTrue(m.hasCurrent());
        assertEquals(-500, m.currentMa());
    }
}
