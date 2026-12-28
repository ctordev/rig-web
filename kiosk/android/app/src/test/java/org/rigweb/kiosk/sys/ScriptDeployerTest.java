package org.rigweb.kiosk.sys;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileOutputStream;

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
        boolean privateBeat = false;
        boolean beatsWritten = false;
        try {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("BEAT=")
                        && line.endsWith("/" + ScriptDeployer.HEARTBEAT_FILE)) {
                    privateBeat = true;
                }
                if (line.contains("date '+%s' > \"$BEAT\"")) {
                    beatsWritten = true;
                }
            }
        } finally {
            r.close();
        }
        assertTrue("the script must declare the private-dir beat path",
                privateBeat);
        assertTrue("the watcher loop must refresh the beat every poll",
                beatsWritten);
    }

    // ------------------------------------------- C3-K4 update hand-off

    @Test
    public void bootScriptPathsAreTheDocumentedDeviceLocations() {
        // The update hand-off gate (C3-K4) decides by these two
        // paths; a rename on either side would silently reroute the
        // rooted devices to the user-mode installer.
        File[] paths = ScriptDeployer.bootScriptFiles();
        assertEquals(2, paths.length);
        assertEquals("/system/etc/init.d/99rigweb-kiosk",
                paths[0].getPath());
        assertEquals("/data/adb/service.d/99rigweb-kiosk.sh",
                paths[1].getPath());
    }

    @Test
    public void bootScriptInstalledTracksPresence() throws Exception {
        File script = File.createTempFile("boot-script", ".sh");
        script.deleteOnExit();
        File missing = new File(script.getParentFile(),
                "boot-script-missing-9f2.tmp");
        // null and missing entries are skipped; a plain file counts
        assertFalse(ScriptDeployer.bootScriptInstalled(
                new File[]{null, missing}));
        assertTrue(ScriptDeployer.bootScriptInstalled(
                new File[]{missing, script}));
        // a directory is not a script
        assertFalse(ScriptDeployer.bootScriptInstalled(
                new File[]{script.getParentFile()}));
    }

    // ------------------------------------------------ K30 install target

    @Test
    public void classifyIsTheDocumentedDecisionTable() {
        // legacy layout wins whenever it exists: a working tablet is
        // never rerouted underneath (byte-identical path requirement)
        assertEquals(ScriptDeployer.InstallTarget.LEGACY_INITD,
                ScriptDeployer.classify(true, false));
        assertEquals(ScriptDeployer.InstallTarget.LEGACY_INITD,
                ScriptDeployer.classify(true, true));
        // no legacy layout + Magisk hooks -> the service.d route
        assertEquals(ScriptDeployer.InstallTarget.MAGISK_SERVICE_D,
                ScriptDeployer.classify(false, true));
        // neither -> nothing installable, the stage-1 dim stays
        assertEquals(ScriptDeployer.InstallTarget.UNROOTED,
                ScriptDeployer.classify(false, false));
        // every target has a log shape
        assertEquals("legacy init.d",
                ScriptDeployer.InstallTarget.LEGACY_INITD.describe());
        assertEquals("magisk service.d",
                ScriptDeployer.InstallTarget.MAGISK_SERVICE_D.describe());
        assertEquals("unrooted",
                ScriptDeployer.InstallTarget.UNROOTED.describe());
    }

    @Test
    public void probeVerdictMapsTheTokensOntoTheTable() {
        assertEquals(ScriptDeployer.InstallTarget.LEGACY_INITD,
                ScriptDeployer.parseProbeVerdict("LEGACY_INITD\n"));
        assertEquals(ScriptDeployer.InstallTarget.MAGISK_SERVICE_D,
                ScriptDeployer.parseProbeVerdict("noise\nMAGISK_SERVICE_D\n"));
        assertEquals(ScriptDeployer.InstallTarget.UNROOTED,
                ScriptDeployer.parseProbeVerdict("UNROOTED\n"));
        // empty output or garbage reads as "no target", never a guess
        assertEquals(ScriptDeployer.InstallTarget.UNROOTED,
                ScriptDeployer.parseProbeVerdict(""));
        assertEquals(ScriptDeployer.InstallTarget.UNROOTED,
                ScriptDeployer.parseProbeVerdict(null));
        assertEquals(ScriptDeployer.InstallTarget.UNROOTED,
                ScriptDeployer.parseProbeVerdict("su: permission denied"));
    }

    @Test
    public void probeCommandChecksTheLegacyLayoutFirst() {
        String cmd = ScriptDeployer.buildTargetProbeCommand();
        assertTrue(cmd.contains("[ -d /system/etc/init.d ]"));
        assertTrue("legacy layout must be probed before /data/adb",
                cmd.indexOf("/system/etc/init.d") < cmd.indexOf("/data/adb"));
        // the Magisk markers: /data/adb plus any hook directory Magisk
        // itself creates
        assertTrue(cmd.contains("[ -d /data/adb/magisk ]"));
        assertTrue(cmd.contains("[ -d /data/adb/service.d ]"));
        assertTrue(cmd.contains("[ -d /data/adb/post-fs-data.d ]"));
        assertTrue(cmd.contains("echo LEGACY_INITD"));
        assertTrue(cmd.contains("echo MAGISK_SERVICE_D"));
        assertTrue(cmd.contains("echo UNROOTED"));
        // a clean "no target" answer is a verdict, not a failure
        assertTrue(cmd.endsWith("fi\n"));
        assertFalse(cmd.contains("exit"));
    }

    @Test
    public void serviceDCommandInstallsDaemonThenLauncher() {
        String cmd = ScriptDeployer.buildServiceDSuCommand(
                "/data/data/org.rigweb.kiosk/files/kiosk-deploy",
                new String[]{"99rigweb-kiosk"}, "99rigweb-kiosk");
        // clean refusal codes when the Magisk hooks are absent
        assertTrue(cmd.contains("[ -d /data/adb ] || exit 20\n"));
        assertTrue(cmd.contains("exit 21\n"));
        // the daemon scripts land under /data/adb/rigweb-kiosk
        assertTrue(cmd.contains(
                "cp '/data/data/org.rigweb.kiosk/files/kiosk-deploy/"
                        + "99rigweb-kiosk' '/data/adb/rigweb-kiosk/"
                        + "99rigweb-kiosk' || exit 24\n"));
        assertTrue(cmd.contains(
                "chmod 755 '/data/adb/rigweb-kiosk/99rigweb-kiosk' || exit 25\n"));
        // the fixed launcher is rewritten (overwrite, quoted heredoc)
        assertTrue(cmd.contains(
                "cat > '/data/adb/service.d/99rigweb-kiosk.sh' "
                        + "<<'RIGWEB_SERVICE_D' || exit 26\n"));
        assertTrue(cmd.contains("#!/system/bin/sh\n"));
        assertTrue(cmd.contains(
                "DAEMON='/data/adb/rigweb-kiosk/99rigweb-kiosk'\n"));
        assertTrue(cmd.contains("\nRIGWEB_SERVICE_D\n"));
        assertTrue(cmd.contains(
                "chmod 755 '/data/adb/service.d/99rigweb-kiosk.sh' || exit 27\n"));
        // the previous watcher loop of THIS daemon is matched by its
        // exact argv and killed; a fresh one is started detached
        assertTrue(cmd.contains(
                "if [ \"$1\" = \"/system/bin/sh\" ] && [ \"$2\" = "
                        + "'/data/adb/rigweb-kiosk/99rigweb-kiosk' ]; then"));
        assertTrue(cmd.contains("kill \"$pid\" 2>/dev/null"));
        assertTrue(cmd.contains(
                "( /system/bin/sh '/data/adb/rigweb-kiosk/99rigweb-kiosk' "
                        + "watchers </dev/null >/dev/null 2>&1 & )\n"));
        assertTrue(cmd.endsWith("exit 0\n"));
    }

    @Test
    public void serviceDInstallIsIdempotent() {
        String cmd = ScriptDeployer.buildServiceDSuCommand(
                "/stage", new String[]{"99rigweb-kiosk"}, "99rigweb-kiosk");
        // one fixed launcher name: every deploy rewrites the same file
        // (a stale launcher from a previous install is replaced) and the
        // kill-before-start keeps exactly one watcher loop alive
        assertTrue(cmd.contains(
                "cat > '/data/adb/service.d/99rigweb-kiosk.sh'"));
        assertFalse("the launcher must be rewritten, never appended",
                cmd.contains(">>"));
        assertTrue(cmd.contains("kill \"$pid\""));
        assertTrue(cmd.contains("sleep 1\n"));
        // the builder is deterministic: re-ensuring produces the same
        // command, so a second run cannot drift or duplicate anything
        assertEquals(cmd, ScriptDeployer.buildServiceDSuCommand(
                "/stage", new String[]{"99rigweb-kiosk"}, "99rigweb-kiosk"));
    }

    @Test
    public void serviceDLauncherOnlyDetachesTheWatchers() {
        String body = ScriptDeployer.buildServiceDLauncher(
                "/data/adb/rigweb-kiosk/99rigweb-kiosk");
        assertTrue(body.startsWith("#!/system/bin/sh\n"));
        assertTrue(body.contains(
                "( /system/bin/sh \"$DAEMON\" watchers </dev/null >/dev/null 2>&1 & )"));
        // the launcher must never run the boot path (no adbd restart,
        // no autostart, no keyguard): Magisk runs it at late_start and
        // must not be blocked by it
        assertFalse(body.contains("adbd"));
        assertFalse(body.contains("keyevent"));
        assertFalse(body.contains("am start"));
        // exits immediately after detaching the loop
        assertTrue(body.endsWith("exit 0\n"));
    }

    @Test
    public void legacyCommandNeverTouchesTheMagiskLayout() {
        // the tablet path is pinned byte-identical: no /data/adb, no
        // service.d, nothing from the K30 branch leaks into it
        String cmd = ScriptDeployer.buildSuCommand(
                "/stage", ScriptDeployer.INITD_DIR,
                new String[]{"99rigweb-kiosk"}, ScriptDeployer.DAEMON_SCRIPT);
        assertFalse(cmd.contains("/data/adb"));
        assertFalse(cmd.contains("service.d"));
        assertTrue(cmd.startsWith(
                "mount -o rw,remount /system || exit 11\n"));
    }

    @Test
    public void localInstallRecordRoundTrips() throws Exception {
        File stage = tempDir();
        File record = tempDir();
        File staged = new File(stage, "99rigweb-kiosk");
        String[] names = {"99rigweb-kiosk"};
        writeText(staged, "# daemon v1\n");
        // nothing recorded yet: the ensure pass must install
        assertFalse(ScriptDeployer.localInstalledMatches(record, stage, names));
        ScriptDeployer.recordLocalInstall(stage, record, names);
        assertTrue(ScriptDeployer.localInstalledMatches(record, stage, names));
        // a new APK updates the staged bytes: the record no longer
        // matches and the su run reinstalls (and re-records)
        writeText(staged, "# daemon v2\n");
        assertFalse(ScriptDeployer.localInstalledMatches(record, stage, names));
        ScriptDeployer.recordLocalInstall(stage, record, names);
        assertTrue(ScriptDeployer.localInstalledMatches(record, stage, names));
        // recordLocalInstall creates the record directory when missing
        File nested = new File(record, "nested");
        ScriptDeployer.recordLocalInstall(stage, nested, names);
        assertTrue(ScriptDeployer.localInstalledMatches(nested, stage, names));
        // an unreadable name in the list answers false (re-install)
        assertFalse(ScriptDeployer.localInstalledMatches(nested, stage,
                new String[]{"99rigweb-kiosk", "missing.sh"}));
    }

    // ------------------------------------------------------------- helpers

    private static File tempDir() throws Exception {
        File dir = File.createTempFile("k30-dir", ".tmp");
        assertTrue(dir.delete());
        assertTrue(dir.mkdirs());
        return dir;
    }

    private static void writeText(File file, String content) throws Exception {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(content.getBytes("UTF-8"));
        } finally {
            out.close();
        }
    }
}
