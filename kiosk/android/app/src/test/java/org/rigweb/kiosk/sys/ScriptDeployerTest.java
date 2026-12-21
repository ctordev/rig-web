package org.rigweb.kiosk.sys;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/**
 * Pure parts of ScriptDeployer (user requirement 2026-12-21: the system
 * scripts ride inside the APK and are deployed on kiosk-mode entry via
 * su). The su process itself is device work; here the script-name filter,
 * the generated root shell command and the watcher-heartbeat freshness
 * rules are pinned.
 */
public class ScriptDeployerTest {

    @Test
    public void scriptNamesAreFilteredToSafeTokens() {
        assertTrue(ScriptDeployer.isScriptName("99rigweb-kiosk"));
        assertTrue(ScriptDeployer.isScriptName("helper_v2.sh"));
        assertFalse(ScriptDeployer.isScriptName(""));
        assertFalse(ScriptDeployer.isScriptName(null));
        assertFalse(ScriptDeployer.isScriptName(".hidden"));
        assertFalse(ScriptDeployer.isScriptName("sub/dir"));
        assertFalse(ScriptDeployer.isScriptName("bad name"));
        assertFalse(ScriptDeployer.isScriptName("x;rm -rf /"));
        assertFalse(ScriptDeployer.isScriptName("quote'name"));
    }

    @Test
    public void filterScriptsKeepsOnlyRegularEntries() {
        String[] raw = {"99rigweb-kiosk", ".DS_Store", "sub/dir", "bad name",
                "second.sh"};
        String[] out = ScriptDeployer.filterScripts(raw);
        assertEquals(2, out.length);
        assertEquals("99rigweb-kiosk", out[0]);
        assertEquals("second.sh", out[1]);
        assertEquals(0, ScriptDeployer.filterScripts(null).length);
    }

    @Test
    public void suCommandInstallsScriptsThenRestartsWatchers() {
        String cmd = ScriptDeployer.buildSuCommand(
                "/data/data/org.rigweb.kiosk/files/kiosk-deploy",
                "/system/etc/init.d",
                new String[]{"99rigweb-kiosk"}, "99rigweb-kiosk");
        // remount around the copy, distinct failure codes
        assertTrue(cmd.startsWith(
                "mount -o rw,remount /system || exit 11\n"));
        assertTrue(cmd.contains(
                "cp '/data/data/org.rigweb.kiosk/files/kiosk-deploy/"
                        + "99rigweb-kiosk' '/system/etc/init.d/99rigweb-kiosk'"
                        + " || exit 12\n"));
        assertTrue(cmd.contains(
                "chmod 755 '/system/etc/init.d/99rigweb-kiosk' || exit 13\n"));
        assertTrue(cmd.contains("mount -o ro,remount /system"));
        // the previous watcher loop is matched by its exact argv and
        // killed; a fresh one is started detached
        assertTrue(cmd.contains("set -- $(tr '\\0' ' ' < \"$d/cmdline\""));
        assertTrue(cmd.contains(
                "if [ \"$1\" = \"/system/bin/sh\" ] && [ \"$2\" = "
                        + "'/system/etc/init.d/99rigweb-kiosk' ]; then"));
        assertTrue(cmd.contains("kill \"$pid\" 2>/dev/null"));
        assertTrue(cmd.contains(
                "( /system/bin/sh '/system/etc/init.d/99rigweb-kiosk' "
                        + "watchers </dev/null >/dev/null 2>&1 & )\n"));
        assertTrue(cmd.endsWith("exit 0\n"));
    }

    @Test
    public void suCommandCoversEveryScript() {
        String cmd = ScriptDeployer.buildSuCommand(
                "/stage", "/initd", new String[]{"a.sh", "b.sh"},
                "a.sh");
        assertTrue(cmd.contains("cp '/stage/a.sh' '/initd/a.sh'"));
        assertTrue(cmd.contains("cp '/stage/b.sh' '/initd/b.sh'"));
        assertTrue(cmd.contains("chmod 755 '/initd/a.sh'"));
        assertTrue(cmd.contains("chmod 755 '/initd/b.sh'"));
        // watcher restart is tied to the daemon script only
        assertTrue(cmd.contains("'/initd/a.sh' watchers"));
        assertFalse(cmd.contains("'/initd/b.sh' watchers"));
    }

    @Test
    public void heartbeatFreshnessTracksTheBeatAge() throws Exception {
        long now = 1_000_000_000L;
        File fresh = File.createTempFile("beat-fresh", ".tmp");
        File stale = File.createTempFile("beat-stale", ".tmp");
        File future = File.createTempFile("beat-future", ".tmp");
        File edge = File.createTempFile("beat-edge", ".tmp");
        fresh.setLastModified(now - 1_000L);
        stale.setLastModified(now - (ScriptDeployer.HEARTBEAT_MAX_AGE_MS + 1_000L));
        future.setLastModified(now + 60_000L);
        edge.setLastModified(now - ScriptDeployer.HEARTBEAT_MAX_AGE_MS);
        fresh.deleteOnExit();
        stale.deleteOnExit();
        future.deleteOnExit();
        edge.deleteOnExit();
        // one fresh beat is enough (the daemon writes both locations)
        assertTrue(ScriptDeployer.heartbeatFresh(now, new File[]{fresh, null}));
        assertTrue(ScriptDeployer.heartbeatFresh(now,
                new File[]{null, stale, fresh}));
        // a stale beat means a dead watcher: the ensure path restarts it
        assertFalse(ScriptDeployer.heartbeatFresh(now, new File[]{stale, null}));
        // no beat file at all (first run, or the daemon never started)
        assertFalse(ScriptDeployer.heartbeatFresh(now, new File[]{null, null}));
        // a future mtime from a clock jump does not count as fresh
        assertFalse(ScriptDeployer.heartbeatFresh(now, new File[]{future}));
        // the age window boundary is inclusive
        assertTrue(ScriptDeployer.heartbeatFresh(now, new File[]{edge}));
    }

    @Test
    public void heartbeatProtocolIsPinnedWithTheWatcherScript() throws Exception {
        // The heartbeat name is the protocol between the daemon script
        // (asset) and the app (ScriptDeployer): a rename on one side
        // would silently break the liveness check (acceptance C-3).
        assertEquals("kiosk-daemon.beat", ScriptDeployer.HEARTBEAT_FILE);
        File script = new File("src/main/assets/kiosk/99rigweb-kiosk");
        assertTrue("watcher script not found at " + script.getPath()
                        + " (the test working dir must be the app module)",
                script.isFile());
        BufferedReader r = new BufferedReader(new FileReader(script));
        boolean topBeat = false;
        boolean altBeat = false;
        boolean beatsWritten = false;
        try {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("BEAT=")
                        && line.endsWith("/" + ScriptDeployer.HEARTBEAT_FILE)) {
                    topBeat = true;
                }
                if (line.startsWith("BEAT_ALT=")
                        && line.endsWith("/" + ScriptDeployer.HEARTBEAT_FILE)) {
                    altBeat = true;
                }
                if (line.contains("date '+%s' > \"$BEAT\"")) {
                    beatsWritten = true;
                }
            }
        } finally {
            r.close();
        }
        assertTrue("the script must declare the top-level beat path", topBeat);
        assertTrue("the script must declare the app-dir beat path", altBeat);
        assertTrue("the watcher loop must refresh the beat every poll",
                beatsWritten);
    }
}
