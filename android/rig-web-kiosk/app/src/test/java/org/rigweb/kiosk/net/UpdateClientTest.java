package org.rigweb.kiosk.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileWriter;

/**
 * Unit tests for the self-update staging skip rule (audit S8, extended
 * for the user-mode hand-off 2026-12-23): stagedIn decides whether a
 * staged APK plus its sidecar match the exact versionCode and rig URL,
 * so a pending update is never re-downloaded on every check tick — and
 * a version change or rig switch always falls through to a fresh one.
 */
public class UpdateClientTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private void write(String name, String content) throws Exception {
        FileWriter w = new FileWriter(new File(tmp.getRoot(), name));
        try {
            w.write(content);
        } finally {
            w.close();
        }
    }

    @Test
    public void missingFilesAreNotStaged() throws Exception {
        // nothing at all
        assertFalse(UpdateClient.stagedIn(tmp.getRoot(), 13, "http://rig"));
        // APK without the sidecar
        write(UpdateClient.STAGED_APK_NAME, "apk");
        assertFalse(UpdateClient.stagedIn(tmp.getRoot(), 13, "http://rig"));
    }

    @Test
    public void emptyApkIsNotStaged() throws Exception {
        // a zero-byte APK (interrupted download) never counts as staged
        new File(tmp.getRoot(), UpdateClient.STAGED_APK_NAME).createNewFile();
        write(UpdateClient.STAGED_VERSION_NAME, "13\nhttp://rig\n");
        assertFalse(UpdateClient.stagedIn(tmp.getRoot(), 13, "http://rig"));
    }

    @Test
    public void exactVersionAndUrlMatch() throws Exception {
        write(UpdateClient.STAGED_APK_NAME, "apk");
        write(UpdateClient.STAGED_VERSION_NAME, "13\nhttp://rig\n");
        assertTrue(UpdateClient.stagedIn(tmp.getRoot(), 13, "http://rig"));
    }

    @Test
    public void nextCheckDelayKeepsOneIntervalEverywhere() {
        // never checked (process start): due now
        assertEquals(0L, UpdateClient.nextCheckDelay(0L, 5000L));
        // four minutes into the ten-minute interval: six minutes left
        assertEquals(6 * 60 * 1000L, UpdateClient.nextCheckDelay(1000L,
                1000L + 4 * 60 * 1000L));
        // interval elapsed: due now, never negative
        assertEquals(0L, UpdateClient.nextCheckDelay(1000L,
                1000L + 30 * 60 * 1000L));
    }

    @Test
    public void versionOrUrlMismatchFallsThrough() throws Exception {
        write(UpdateClient.STAGED_APK_NAME, "apk");
        write(UpdateClient.STAGED_VERSION_NAME, "13\nhttp://rig\n");
        // different rig version: re-download
        assertFalse(UpdateClient.stagedIn(tmp.getRoot(), 14, "http://rig"));
        // different rig URL: re-download (the rig switched)
        assertFalse(UpdateClient.stagedIn(tmp.getRoot(), 13, "http://other"));
        // sidecar without the URL line only matches the empty URL
        write(UpdateClient.STAGED_VERSION_NAME, "13\n");
        assertFalse(UpdateClient.stagedIn(tmp.getRoot(), 13, "http://rig"));
        assertTrue(UpdateClient.stagedIn(tmp.getRoot(), 13, ""));
    }
}