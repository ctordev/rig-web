package org.rigweb.kiosk.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The history request path (E-5 phase 3): the kiosk asks the server for
 * its chart window instead of the whole ring (API.md «GET
 * /api/kiosk/history» → «window_s»). Pure string constants — the same
 * off-device pattern as PrefsTest: the JVM test classpath has no
 * Android runtime, so only the wire shape and the coverage invariant
 * are pinned here.
 */
public class RigClientTest {

    @Test
    public void historyPathCarriesTheWindowParameter() {
        assertEquals("/api/kiosk/history?window_s=960",
                RigClient.historyPath());
    }

    @Test
    public void windowCoversTheWidestChartWindow() {
        // The widest dashboard window is 900 s (MonitorView.WINDOW_SEC
        // = {60, 300, 900}); the seed must span it plus what the
        // viewport draws around it: LEAD_SEC 6 s (left-edge lead),
        // VIEW_DELAY 1.2 s and the 5 s draw lead (Smooth) — strictly
        // ≈912 s. A smaller window would leave the left chart edge
        // short until the window scrolls past.
        String path = RigClient.historyPath();
        String marker = "window_s=";
        int at = path.indexOf(marker);
        assertTrue("path must carry the window parameter: " + path, at >= 0);
        int window = Integer.parseInt(path.substring(at + marker.length()));
        assertTrue("window must cover 900 s + lead/delay, got " + window,
                window >= 912);
    }
}
