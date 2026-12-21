package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;

import java.util.TimeZone;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * JVM unit tests for {@link Fmt} (refactor plan §2.2: fmtClockRu moved
 * out of StrataMonitorView as-is, test required there).
 *
 * The zone is pinned to UTC so the expected «HH:MM:SS» strings are
 * machine-checkable; the original and the restored zone keep the suite
 * side-effect free.
 */
public class FmtTest {

    private TimeZone originalZone;

    @Before
    public void pinZoneToUtc() {
        originalZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @After
    public void restoreZone() {
        TimeZone.setDefault(originalZone);
    }

    @Test
    public void epochZeroIsMidnight() {
        assertEquals("00:00:00", Fmt.fmtClockRu(0.0));
    }

    @Test
    public void singleDigitsAreZeroPadded() {
        // 3725 s = 01:02:05
        assertEquals("01:02:05", Fmt.fmtClockRu(3725.0));
    }

    @Test
    public void knownInstant() {
        // 2025-01-01T09:30:15Z
        assertEquals("09:30:15", Fmt.fmtClockRu(1735723815.0));
    }

    @Test
    public void fractionalSecondsAreTruncated() {
        // (long)(sec * 1000.0): 7.999 s is still inside second 7 —
        // the copy keeps the original truncation, not rounding.
        assertEquals("00:00:07", Fmt.fmtClockRu(7.999));
    }

    @Test
    public void endOfDayCarriesNoRolloverArtifact() {
        // 86399.9 s = 23:59:59.9 -> 23:59:59 (truncation, not 24:00:00)
        assertEquals("23:59:59", Fmt.fmtClockRu(86399.9));
    }
}
