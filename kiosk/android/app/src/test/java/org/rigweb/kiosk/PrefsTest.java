package org.rigweb.kiosk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Prefs.pollMs tolerance (robustness wave 2026-12-20): an older build wrote
 * poll_ms as an Integer and a hand-edited XML can carry a string, which
 * makes SharedPreferences.getLong throw ClassCastException into the poll
 * loop. The reader coerces the stored value instead; the pure coercion
 * lives in Prefs.coercePollMs so it is testable off-device (the JVM test
 * classpath has no working SharedPreferences).
 */
public class PrefsTest {

    @Test
    public void coercesIntegerValue() {
        // the legacy shape: putInt where the current build reads getLong
        assertEquals(2000L, Prefs.coercePollMs(Integer.valueOf(2000)));
    }

    @Test
    public void coercesLongValue() {
        assertEquals(1500L, Prefs.coercePollMs(Long.valueOf(1500L)));
    }

    @Test
    public void coercesOtherNumberTypes() {
        // SharedPreferences can surface any Number from a mixed XML store
        assertEquals(1000L, Prefs.coercePollMs(Double.valueOf(1000.7)));
        assertEquals(3000L, Prefs.coercePollMs(Short.valueOf((short) 3000)));
    }

    @Test
    public void coercesNumericString() {
        assertEquals(2000L, Prefs.coercePollMs("2000"));
        assertEquals(2000L, Prefs.coercePollMs(" 2000 "));
    }

    @Test
    public void fallsBackOnGarbage() {
        assertEquals(Prefs.DEFAULT_POLL_MS, Prefs.coercePollMs("abc"));
        assertEquals(Prefs.DEFAULT_POLL_MS, Prefs.coercePollMs(""));
        assertEquals(Prefs.DEFAULT_POLL_MS, Prefs.coercePollMs(null));
        assertEquals(Prefs.DEFAULT_POLL_MS, Prefs.coercePollMs(Boolean.TRUE));
    }

    @Test
    public void fallsBackOnNonPositive() {
        // a zero or negative period would spin the poll loop
        assertEquals(Prefs.DEFAULT_POLL_MS, Prefs.coercePollMs(Integer.valueOf(0)));
        assertEquals(Prefs.DEFAULT_POLL_MS, Prefs.coercePollMs(Integer.valueOf(-5)));
        assertEquals(Prefs.DEFAULT_POLL_MS, Prefs.coercePollMs("-10"));
    }

    @Test
    public void idleDimIndexFindsTheStoredChoice() {
        // the settings row writes IDLE_DIM_CHOICES[idx] verbatim, so
        // the float equality holds exactly (the screenOffIndex pattern)
        assertEquals(0, Prefs.idleDimIndex(Prefs.IDLE_DIM_CHOICES[0]));
        assertEquals(3, Prefs.idleDimIndex(Prefs.IDLE_DIM_CHOICES[3]));
        assertEquals(4, Prefs.idleDimIndex(Prefs.IDLE_DIM_CHOICES[4]));
    }

    @Test
    public void idleDimIndexFallsBackToTheDefault() {
        // a foreign or hand-edited value selects the default choice
        // (20 %) instead of nothing in the settings row
        assertEquals(Prefs.idleDimIndex(Prefs.DEFAULT_IDLE_DIM_LEVEL),
                Prefs.idleDimIndex(0.17f));
        assertEquals(Prefs.idleDimIndex(Prefs.DEFAULT_IDLE_DIM_LEVEL),
                Prefs.idleDimIndex(5.0f));
        assertEquals(Prefs.idleDimIndex(Prefs.DEFAULT_IDLE_DIM_LEVEL),
                Prefs.idleDimIndex(Float.NaN));
        // the default choice is the 20 % pill
        assertEquals(3, Prefs.idleDimIndex(Prefs.DEFAULT_IDLE_DIM_LEVEL));
    }

    @Test
    public void safeMarginIndexFindsTheStoredChoice() {
        // the settings row writes SAFE_MARGIN_CHOICES_DP[idx] verbatim
        assertEquals(0, Prefs.safeMarginIndex(Prefs.SAFE_MARGIN_CHOICES_DP[0]));
        assertEquals(2, Prefs.safeMarginIndex(Prefs.SAFE_MARGIN_CHOICES_DP[2]));
        assertEquals(4, Prefs.safeMarginIndex(Prefs.SAFE_MARGIN_CHOICES_DP[4]));
    }

    @Test
    public void safeSidesMaskAcceptsOnlyValidMasks() {
        // the settings row toggles SIDE_* bits; a foreign stored value
        // (hand-edited XML, older build) falls back to the default
        assertEquals(Prefs.DEFAULT_SAFE_SIDES, Prefs.safeSidesMask(null));
        assertEquals(Prefs.DEFAULT_SAFE_SIDES, Prefs.safeSidesMask("2"));
        assertEquals(Prefs.DEFAULT_SAFE_SIDES,
                Prefs.safeSidesMask(Integer.valueOf(16)));
        assertEquals(Prefs.DEFAULT_SAFE_SIDES,
                Prefs.safeSidesMask(Integer.valueOf(-1)));
        assertEquals(Prefs.SIDE_TOP | Prefs.SIDE_BOTTOM,
                Prefs.safeSidesMask(Integer.valueOf(3)));
        assertEquals(Prefs.SAFE_SIDES_ALL,
                Prefs.safeSidesMask(Integer.valueOf(15)));
        // the default side is the bottom one (the rounded corners that
        // ate the dashboard on the POCO C51)
        assertEquals(Prefs.SIDE_BOTTOM, Prefs.DEFAULT_SAFE_SIDES);
    }

    @Test
    public void safeMarginIndexFallsBackToTheDefault() {
        // a foreign or hand-edited margin selects the default choice
        // (off) instead of nothing in the settings row
        assertEquals(Prefs.safeMarginIndex(Prefs.DEFAULT_SAFE_MARGIN_DP),
                Prefs.safeMarginIndex(7));
        assertEquals(Prefs.safeMarginIndex(Prefs.DEFAULT_SAFE_MARGIN_DP),
                Prefs.safeMarginIndex(-12));
        // the default choice is the «Выкл» pill
        assertEquals(0, Prefs.safeMarginIndex(Prefs.DEFAULT_SAFE_MARGIN_DP));
    }

    @Test
    public void drawRateAutoFollowsTheMeasuredSdkGate() {
        // auto = the 0.6.26 gate: fixed 30 Hz pre-Lollipop (the GL
        // replay snaps the blit channel to whole pixels there), vsync
        // (divider 1) on the GLES3 phones
        assertEquals(2, Prefs.resolveDrawDivider(Prefs.DRAW_RATE_AUTO, 19));
        assertEquals(1, Prefs.resolveDrawDivider(Prefs.DRAW_RATE_AUTO, 21));
        assertEquals(1, Prefs.resolveDrawDivider(Prefs.DRAW_RATE_AUTO, 33));
    }

    @Test
    public void drawRatePillsForceTheDividerOnEverySdk() {
        // 10 Hz = every 6th vsync, 30 Hz = every 2nd on the 60 Hz
        // grid — regardless of the device class
        assertEquals(6, Prefs.resolveDrawDivider(Prefs.DRAW_RATE_10, 19));
        assertEquals(6, Prefs.resolveDrawDivider(Prefs.DRAW_RATE_10, 33));
        assertEquals(2, Prefs.resolveDrawDivider(Prefs.DRAW_RATE_30, 19));
        assertEquals(2, Prefs.resolveDrawDivider(Prefs.DRAW_RATE_30, 33));
    }

    @Test
    public void seriesModeAutoFollowsTheSdkGate() {
        // auto = the 0.7.0 gate: vector paths pre-Lollipop (the blit
        // channel snaps whole pixels on the tablet replay), blit on
        // the phones that filter float origins smoothly
        assertTrue(Prefs.resolveSeriesMode(Prefs.SERIES_MODE_AUTO, 19));
        assertFalse(Prefs.resolveSeriesMode(Prefs.SERIES_MODE_AUTO, 27));
    }

    @Test
    public void seriesModePillsForceTheChannel() {
        assertTrue(Prefs.resolveSeriesMode(Prefs.SERIES_MODE_VECTOR, 33));
        assertFalse(Prefs.resolveSeriesMode(Prefs.SERIES_MODE_BLIT, 19));
    }
}
