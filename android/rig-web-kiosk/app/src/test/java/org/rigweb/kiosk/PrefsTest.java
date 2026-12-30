package org.rigweb.kiosk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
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
        // (hand-edited XML, older build) falls back to the default.
        // Since K8 the stored mask is the PHYSICAL-side frame — the
        // coercion itself is frame-agnostic (0..15 either way).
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
        // ate the dashboard on the POCO C51); since K8 it means the
        // PHYSICAL bottom edge (the natural-portrait charging-port side)
        assertEquals(Prefs.SIDE_BOTTOM, Prefs.DEFAULT_SAFE_SIDES);
    }

    // ------------------------------------------- K8 physical side frame

    @Test
    public void sideFrameRoundTripsAcrossAllRotations() {
        // K8 invariant: physical -> logical at rotation R and back at
        // the same R is the identity — for all 16 masks x 4 rotations
        for (int physical = 0; physical <= Prefs.SAFE_SIDES_ALL; physical++) {
            for (int rotation : new int[]{0, 90, 180, 270}) {
                int logical =
                        Prefs.physicalMaskForLogical(physical, rotation);
                assertEquals(physical,
                        Prefs.logicalMaskForPhysical(logical, rotation));
            }
        }
    }

    @Test
    public void logicalPlacementFollowsTheRotationTable() {
        // anchored on the natural-portrait reference (AOSP
        // DisplayRotation: Display rotation = degrees the device is
        // rotated counter-clockwise from its natural orientation):
        // rotation 90 puts the physical TOP edge on the screen LEFT
        assertEquals(Prefs.SIDE_TOP,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_TOP, 0));
        assertEquals(Prefs.SIDE_LEFT,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_TOP, 90));
        assertEquals(Prefs.SIDE_BOTTOM,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_TOP, 180));
        assertEquals(Prefs.SIDE_RIGHT,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_TOP, 270));
        assertEquals(Prefs.SIDE_BOTTOM,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_LEFT, 90));
        assertEquals(Prefs.SIDE_RIGHT,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_BOTTOM, 90));
        assertEquals(Prefs.SIDE_TOP,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_RIGHT, 90));
        assertEquals(Prefs.SIDE_RIGHT,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_LEFT, 180));
        assertEquals(Prefs.SIDE_TOP,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_BOTTOM, 180));
        assertEquals(Prefs.SIDE_RIGHT,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_TOP, 270));
        assertEquals(Prefs.SIDE_BOTTOM,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_RIGHT, 270));
        assertEquals(Prefs.SIDE_LEFT,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_BOTTOM, 270));
        assertEquals(Prefs.SIDE_TOP,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_LEFT, 270));
    }

    @Test
    public void redmiReportedCaseStaysAnchored() {
        // user bug report 2026-12-26 (Redmi, landscape_rev): the old
        // build stored logical LEFT (4); the migration reads it in the
        // frame the setting forced (REVERSE_LANDSCAPE -> 270), so the
        // physical reservation is BOTTOM (2) — the charging-port edge.
        // The same physical bottom edge is logical LEFT at 270 and
        // logical RIGHT at 90: the band follows the device hardware,
        // not the orientation setting.
        assertEquals(Prefs.SIDE_BOTTOM, Prefs.migratedPhysicalSides(true,
                Prefs.SIDE_LEFT, Prefs.ORIENT_LANDSCAPE_REV, 0));
        assertEquals(Prefs.SIDE_LEFT,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_BOTTOM, 270));
        assertEquals(Prefs.SIDE_RIGHT,
                Prefs.logicalMaskForPhysical(Prefs.SIDE_BOTTOM, 90));
    }

    @Test
    public void migrationReadsEachForcedOrientationInItsOwnFrame() {
        // a forced setting is deterministic (natural-portrait
        // reference): the legacy logical mask is converted at the
        // rotation the setting forces, whatever the current rotation is
        assertEquals(Prefs.SIDE_TOP, Prefs.migratedPhysicalSides(true,
                Prefs.SIDE_TOP, Prefs.ORIENT_PORTRAIT, 270));
        assertEquals(Prefs.SIDE_RIGHT, Prefs.migratedPhysicalSides(true,
                Prefs.SIDE_LEFT, Prefs.ORIENT_PORTRAIT_REV, 0));
        // legacy logical BOTTOM at landscape (90): the physical LEFT
        // edge is the one that appears at logical BOTTOM there
        assertEquals(Prefs.SIDE_LEFT, Prefs.migratedPhysicalSides(true,
                Prefs.SIDE_BOTTOM, Prefs.ORIENT_LANDSCAPE, 0));
        // "auto" and a foreign value: the current display rotation decides
        assertEquals(Prefs.SIDE_TOP, Prefs.migratedPhysicalSides(true,
                Prefs.SIDE_LEFT, Prefs.ORIENT_AUTO, 90));
        assertEquals(Prefs.SIDE_TOP, Prefs.migratedPhysicalSides(true,
                Prefs.SIDE_LEFT, "bogus", 90));
    }

    @Test
    public void migrationWithoutLegacyKeyStoresThePhysicalDefault() {
        // the fresh-install shape (legacy key missing): the physical
        // default (bottom) + the frame marker, whatever the orientation
        // setting or the current rotation happens to be
        assertEquals(Prefs.DEFAULT_SAFE_SIDES, Prefs.migratedPhysicalSides(
                false, 0, Prefs.ORIENT_LANDSCAPE_REV, 180));
        assertEquals(Prefs.DEFAULT_SAFE_SIDES, Prefs.migratedPhysicalSides(
                false, Prefs.SAFE_SIDES_ALL, Prefs.ORIENT_AUTO, 270));
    }

    @Test
    public void rotationForOrientationMapsTheFourForcedModes() {
        // natural-portrait reference (AOSP DisplayRotation.configure);
        // auto/foreign force no rotation and read as -1
        assertEquals(0, Prefs.rotationForOrientation(Prefs.ORIENT_PORTRAIT));
        assertEquals(180,
                Prefs.rotationForOrientation(Prefs.ORIENT_PORTRAIT_REV));
        assertEquals(90,
                Prefs.rotationForOrientation(Prefs.ORIENT_LANDSCAPE));
        assertEquals(270,
                Prefs.rotationForOrientation(Prefs.ORIENT_LANDSCAPE_REV));
        assertEquals(-1, Prefs.rotationForOrientation(Prefs.ORIENT_AUTO));
        assertEquals(-1, Prefs.rotationForOrientation("bogus"));
        assertEquals(-1, Prefs.rotationForOrientation(null));
    }

    @Test
    public void normalizeRotationSnapsToTheLegalSteps() {
        // a broken rotation source must never scramble the frame: only
        // 0/90/180/270 survive, everything else reads as rotation 0
        assertEquals(0, Prefs.normalizeRotation(0));
        assertEquals(0, Prefs.normalizeRotation(360));
        assertEquals(90, Prefs.normalizeRotation(90));
        assertEquals(270, Prefs.normalizeRotation(-90));
        assertEquals(180, Prefs.normalizeRotation(180));
        assertEquals(0, Prefs.normalizeRotation(45));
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

    // -------------------------------------------------- device auth secret

    @Test
    public void authSecretKeyIsStable() {
        // the storage key is part of the persisted shape: a rename would
        // orphan every installed kiosk's secret
        assertEquals("auth_secret", Prefs.KEY_AUTH_SECRET);
    }

    @Test
    public void normalizeSecretTrimsBothEnds() {
        assertEquals("s3cret", Prefs.normalizeSecret("s3cret"));
        assertEquals("s3cret", Prefs.normalizeSecret("  s3cret  "));
    }

    @Test
    public void normalizeSecretRejectsInternalWhitespace() {
        // a device secret is one token: whitespace inside is a paste
        // artifact — the settings save flow rejects such an input with a
        // toast instead of saving it (Auth + TLS milestone)
        assertNull(Prefs.normalizeSecret("two words"));
        assertNull(Prefs.normalizeSecret("two\twords"));
        assertNull(Prefs.normalizeSecret("two\nwords"));
    }

    @Test
    public void normalizeSecretEmptyClears() {
        // null/empty/whitespace-only all mean "not configured" ("" clears
        // the stored secret)
        assertEquals("", Prefs.normalizeSecret(null));
        assertEquals("", Prefs.normalizeSecret(""));
        assertEquals("", Prefs.normalizeSecret("   "));
    }

    // -------------------------------------------------------- stats screen

    /** The stats period validator (the pure part): the four chip names
     *  pass through verbatim, anything else — a hand-edited XML, an
     *  older build, a renamed server window — falls back to the default
     *  (week), never to "nothing selected". */
    @Test
    public void statsPeriodAcceptsOnlyTheChipSet() {
        assertEquals("day", Prefs.statsPeriod("day"));
        assertEquals("week", Prefs.statsPeriod("week"));
        assertEquals("month", Prefs.statsPeriod("month"));
        assertEquals("all", Prefs.statsPeriod("all"));
        assertEquals("week", Prefs.statsPeriod((String) null));
        assertEquals("week", Prefs.statsPeriod(""));
        assertEquals("week", Prefs.statsPeriod("custom"));
        assertEquals("week", Prefs.statsPeriod("YEAR"));
        assertEquals("week", Prefs.statsPeriod("Week"));
    }

    /** The default and the chip order are the wire contract (the server
     *  _WINDOWS names; StatsView.PERIODS mirrors the same order). */
    @Test
    public void statsPeriodContract() {
        assertEquals("week", Prefs.DEFAULT_STATS_PERIOD);
        assertEquals(4, Prefs.STATS_PERIODS.length);
        assertEquals("day", Prefs.STATS_PERIODS[0]);
        assertEquals("week", Prefs.STATS_PERIODS[1]);
        assertEquals("month", Prefs.STATS_PERIODS[2]);
        assertEquals("all", Prefs.STATS_PERIODS[3]);
        // the persisted keys are part of the stored shape: a rename
        // would orphan every installed kiosk's choice
        assertEquals("stats_period", Prefs.KEY_STATS_PERIOD);
        assertEquals("stats_cum", Prefs.KEY_STATS_CUM);
        assertEquals("stats_reused", Prefs.KEY_STATS_REUSED);
    }
}
