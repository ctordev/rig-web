package org.rigweb.kiosk.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure transforms and formatters of the Stats screen (StatsMath): the
 * cost mirror of the server's _usd_for, the cumulative mode, the
 * niceScale of Bars.tsx, the rig-calendar math and the formatting
 * ladders. Every expected value is hand-computed (or cross-checked
 * against the web reference in a comment) so a regression shows up as
 * a wrong number, not a re-pinned one. JVM-only: the class is
 * android-free (the SnapshotParser pattern).
 */
public class StatsMathTest {

    private static final double EPS = 1e-12;
    private static final String[] MON_RU = {
            "янв", "фев", "мар", "апр", "май", "июн",
            "июл", "авг", "сен", "окт", "ноя", "дек"};

    // ---------------------------------------------------------------- cost

    /** _usd_for mirror: (fresh x in + reused x cached + out x out)/1M.
     *  Hand-computed: (1000x3 + 500x0.5 + 200x6)/1e6 = 4450/1e6. */
    @Test
    public void costUsdMirrorsTheServerFormula() {
        double usd = StatsMath.costUsd(1000, 500, 200, 3.0, 0.5, 6.0);
        assertEquals(0.00445, usd, EPS);
    }

    /** The «учитывать reused» toggle OFF: the caller passes reused = 0
     *  (the web's costUsd zeroes the cached term the same way). */
    @Test
    public void costUsdWithReusedOffZeroesTheCachedTerm() {
        double usd = StatsMath.costUsd(1000, 0, 200, 3.0, 0.5, 6.0);
        assertEquals(0.0042, usd, EPS);
    }

    /** Negative aggregates clamp to zero (a poisoned journal row cannot
     *  subtract from the cost). */
    @Test
    public void costUsdClampsNegatives() {
        assertEquals(0.0, StatsMath.costUsd(-100, -50, 0, 1, 1, 1), EPS);
    }

    /** All-zero tokens: the cost is zero, not NaN. */
    @Test
    public void costUsdZeroTokens() {
        assertEquals(0.0, StatsMath.costUsd(0, 0, 0, 3, 0.5, 6), EPS);
    }

    // ---------------------------------------------------------- cumulative

    /** Prefix sums: [1, 2, 3] -> [1, 3, 6]. */
    @Test
    public void cumulativePrefixSums() {
        assertArrayEquals(new double[]{1, 3, 6},
                StatsMath.cumulative(new double[]{1, 2, 3}), EPS);
    }

    /** One poisoned bucket cannot poison the column: NaN counts as 0. */
    @Test
    public void cumulativeTreatsNaNAsZero() {
        assertArrayEquals(new double[]{0, 2, 2},
                StatsMath.cumulative(
                        new double[]{Double.NaN, 2, Double.NaN}), EPS);
    }

    /** The empty series stays empty. */
    @Test
    public void cumulativeEmpty() {
        assertEquals(0, StatsMath.cumulative(new double[0]).length);
    }

    // ----------------------------------------------------------- niceScale

    /** The non-positive fallback of Bars.tsx: {1, 0.25}. */
    @Test
    public void niceScaleNonPositive() {
        assertArrayEquals(new double[]{1, 0.25},
                StatsMath.niceScale(0), EPS);
        assertArrayEquals(new double[]{1, 0.25},
                StatsMath.niceScale(-5), EPS);
    }

    /** 10 -> step 5, top 10 (m = 10/4 = 2.5 lands in the <= 5 bucket). */
    @Test
    public void niceScaleTen() {
        assertArrayEquals(new double[]{10, 5},
                StatsMath.niceScale(10), EPS);
    }

    /** 7 -> step 2, top 8 (m = 1.75 lands in the <= 2 bucket). */
    @Test
    public void niceScaleSeven() {
        assertArrayEquals(new double[]{8, 2},
                StatsMath.niceScale(7), EPS);
    }

    /** The decade walk: 100 -> {100, 50}, 1000 -> {1000, 500}. */
    @Test
    public void niceScaleDecades() {
        assertArrayEquals(new double[]{100, 50},
                StatsMath.niceScale(100), EPS);
        assertArrayEquals(new double[]{1000, 500},
                StatsMath.niceScale(1000), EPS);
    }

    /** The top always covers the max: no bar overflows the plot. */
    @Test
    public void niceScaleTopCoversMax() {
        double[] s = StatsMath.niceScale(1234.5);
        assertTrue("top covers max", s[0] >= 1234.5);
        assertEquals("top is a step multiple",
                0.0, s[0] % s[1], EPS);
    }

    // -------------------------------------------------------- rig calendar

    /** Epoch zero is the UTC midnight of 1970-01-01. */
    @Test
    public void dayStartEpoch() {
        assertEquals(0L, StatsMath.dayStart(0, 0));
        assertEquals(0L, StatsMath.dayStart(3600, 0));
        assertEquals(0L, StatsMath.dayStart(86399, 0));
        assertEquals(86400L, StatsMath.dayStart(86400, 0));
    }

    /** A positive offset (Moscow, +3h): 03:00 UTC on Jan 1 is already
     *  Jan 1 locally, so the local midnight sits at -10800 (Dec 31
     *  21:00 UTC). */
    @Test
    public void dayStartPositiveOffset() {
        assertEquals(-10800L, StatsMath.dayStart(0, 10800));
        assertEquals(-10800L, StatsMath.dayStart(10799, 10800));
        assertEquals(86400L - 10800L, StatsMath.dayStart(86400, 10800));
    }

    /** A negative offset (-1h): the local midnight of Jan 1 is 01:00
     *  UTC; one second earlier the local day is still Dec 31, whose
     *  midnight sits at -82800 (Dec 31 01:00 UTC). */
    @Test
    public void dayStartNegativeOffset() {
        assertEquals(3600L, StatsMath.dayStart(3600, -3600));
        assertEquals(-82800L, StatsMath.dayStart(3599, -3600));
    }

    /** Pre-epoch: Dec 31 1969 23:59:59 opens Dec 31 1969 (-86400). */
    @Test
    public void dayStartBeforeEpoch() {
        assertEquals(-86400L, StatsMath.dayStart(-1, 0));
        assertEquals(-86400L, StatsMath.dayStart(-86400, 0));
        assertEquals(-172800L, StatsMath.dayStart(-86401, 0));
    }

    /** The drill-down range: [dayStart, dayStart + 1 day). */
    @Test
    public void dayRange() {
        assertArrayEquals(new long[]{0L, 86400L},
                StatsMath.dayRange(3600, 0));
        assertArrayEquals(new long[]{-10800L, 86400L - 10800L},
                StatsMath.dayRange(-1, 10800));
    }

    /** Hourly label: HH:MM on the rig calendar. */
    @Test
    public void bucketLabelHourly() {
        assertEquals("01:05",
                StatsMath.bucketLabel(3900, 3600, 0, MON_RU));
        // -1h offset: 23:30 UTC on Dec 31 1969 reads 22:30 locally
        assertEquals("22:30",
                StatsMath.bucketLabel(-1800, 3600, -3600, MON_RU));
    }

    /** Daily label: «день месяц» — 1 янв at epoch zero. */
    @Test
    public void bucketLabelDaily() {
        assertEquals("1 янв",
                StatsMath.bucketLabel(0, 86400, 0, MON_RU));
        // Dec 31 1969 21:00 UTC is Jan 1 00:00 in Moscow (+3h)
        assertEquals("1 янв",
                StatsMath.bucketLabel(-10800, 86400, 10800, MON_RU));
        // and one second earlier is still Dec 31
        assertEquals("31 дек",
                StatsMath.bucketLabel(-10801, 86400, 10800, MON_RU));
    }

    /** A missing month word degrades to the bare day number (never a
     *  crash on a partial dictionary). */
    @Test
    public void bucketLabelMissingMonths() {
        assertEquals("1 ", StatsMath.bucketLabel(0, 86400, 0, null));
    }

    /** fmtClock: HH:MM in the rig zone; a non-positive timestamp (the
     *  absent last_ts) reads DASH. */
    @Test
    public void fmtClock() {
        assertEquals("01:05", StatsMath.fmtClock(3900, 0));
        // Jan 1 23:30 UTC reads 22:30 at a -1h offset
        assertEquals("22:30", StatsMath.fmtClock(84600, -3600));
        assertEquals(StatsMath.DASH, StatsMath.fmtClock(0, 0));
        assertEquals(StatsMath.DASH,
                StatsMath.fmtClock(-100, 0));
        assertEquals(StatsMath.DASH,
                StatsMath.fmtClock(Double.NaN, 0));
    }

    /** Hinnant's civil_from_days against known dates: epoch, pre-epoch,
     *  the 2024 leap day and the year boundary. */
    @Test
    public void civilFromDaysKnownDates() {
        assertArrayEquals(new int[]{1, 1, 1970},
                StatsMath.civilFromDays(0));
        assertArrayEquals(new int[]{31, 12, 1969},
                StatsMath.civilFromDays(-1));
        // 2024-01-01 = day 19723 (1704067200 / 86400)
        assertArrayEquals(new int[]{1, 1, 2024},
                StatsMath.civilFromDays(19723));
        // 2024 is a leap year: day 19723 + 59 = Feb 29
        assertArrayEquals(new int[]{29, 2, 2024},
                StatsMath.civilFromDays(19723 + 59));
        // 2024 has 366 days: +366 lands on Jan 1 2025, +365 on Dec 31
        assertArrayEquals(new int[]{31, 12, 2024},
                StatsMath.civilFromDays(19723 + 365));
        assertArrayEquals(new int[]{1, 1, 2025},
                StatsMath.civilFromDays(19723 + 366));
    }

    /** floorDiv/floorMod carry the API-24 semantics locally (minSdk 19,
     *  no desugaring): Euclidean division for negative operands. */
    @Test
    public void floorDivFloorMod() {
        assertEquals(-1L, StatsMath.floorDiv(-1, 86400));
        assertEquals(86399L, StatsMath.floorMod(-1, 86400));
        assertEquals(1L, StatsMath.floorDiv(86400, 86400));
        assertEquals(0L, StatsMath.floorMod(86400, 86400));
        assertEquals(-2L, StatsMath.floorDiv(-86401, 86400));
        assertEquals(86399L, StatsMath.floorMod(-86401, 86400));
        // both operands negative: the quotient is positive, floor keeps
        // it at 0 (floor(+0.0000116))
        assertEquals(0L, StatsMath.floorDiv(-1, -86400));
    }

    // ---------------------------------------------------------- formatters

    /** fixed(): JS toFixed semantics — half away from zero at the digit,
     *  dot decimals. */
    @Test
    public void fixedRounding() {
        assertEquals("3", StatsMath.fixed(2.5, 0));
        assertEquals("1", StatsMath.fixed(0.5, 0));
        assertEquals("-3", StatsMath.fixed(-2.5, 0));
        assertEquals("0.13", StatsMath.fixed(0.125, 2));
        // 1.005 is 1.00499… in binary — JS toFixed gives "1.00" too
        assertEquals("1.00", StatsMath.fixed(1.005, 2));
        assertEquals("123.00", StatsMath.fixed(123, 2));
        assertEquals("0.00", StatsMath.fixed(0, 2));
        assertEquals(StatsMath.DASH, StatsMath.fixed(Double.NaN, 0));
        assertEquals(StatsMath.DASH,
                StatsMath.fixed(Double.POSITIVE_INFINITY, 2));
    }

    /** The fmtUsd ladder: $100+ rounds, $1+ two decimals, cents four. */
    @Test
    public void fmtUsdLadder() {
        assertEquals("$150", StatsMath.fmtUsd(150));
        assertEquals("$1.50", StatsMath.fmtUsd(1.5));
        assertEquals("$0.0123", StatsMath.fmtUsd(0.0123));
        assertEquals("$0.0000", StatsMath.fmtUsd(0));
        assertEquals(StatsMath.DASH, StatsMath.fmtUsd(Double.NaN));
    }

    /** The fmtRub ladder: whole rubles once the amount reads so. */
    @Test
    public void fmtRubLadder() {
        assertEquals("150 ₽", StatsMath.fmtRub(150));
        assertEquals("1.50 ₽", StatsMath.fmtRub(1.5));
        assertEquals("0.00 ₽", StatsMath.fmtRub(0));
        assertEquals(StatsMath.DASH, StatsMath.fmtRub(Double.NaN));
    }

    /** The fmtWh ladder: kWh above 1000 Wh, one decimal below 10. */
    @Test
    public void fmtWhLadder() {
        assertEquals("1.50 кВт·ч",
                StatsMath.fmtWh(1500, "Вт·ч", "кВт·ч"));
        assertEquals("5.0 Вт·ч",
                StatsMath.fmtWh(5, "Вт·ч", "кВт·ч"));
        assertEquals("50 Вт·ч",
                StatsMath.fmtWh(50, "Вт·ч", "кВт·ч"));
        // above 1000 kWh the value shortens through the compact ladder
        assertEquals("1.5к кВт·ч",
                StatsMath.fmtWh(1_500_000, "Вт·ч", "кВт·ч"));
        // non-positive reads DASH (the web hides a zero reading)
        assertEquals(StatsMath.DASH,
                StatsMath.fmtWh(0, "Вт·ч", "кВт·ч"));
        assertEquals(StatsMath.DASH,
                StatsMath.fmtWh(-1, "Вт·ч", "кВт·ч"));
    }

    /** whParts feeds the two-line energy axis: value over unit; a
     *  no-data read carries DASH with an empty unit. */
    @Test
    public void whPartsSplit() {
        assertArrayEquals(new String[]{"1.50", "кВт·ч"},
                StatsMath.whParts(1500, "Вт·ч", "кВт·ч"));
        // above 1000 kWh the value shortens (user decision 2026-12-28)
        assertArrayEquals(new String[]{"1.5к", "кВт·ч"},
                StatsMath.whParts(1_500_000, "Вт·ч", "кВт·ч"));
        assertArrayEquals(new String[]{StatsMath.DASH, ""},
                StatsMath.whParts(0, "Вт·ч", "кВт·ч"));
    }

    /** The compact ladder (user decision 2026-12-28): к/М/Г above
     *  1000, null below, DASH on non-finite, rounding cascades. */
    @Test
    public void compactLadder() {
        assertNull(StatsMath.compact(999));
        assertNull(StatsMath.compact(0));
        assertEquals("1.0к", StatsMath.compact(1000));
        assertEquals("1.2к", StatsMath.compact(1234));
        assertEquals("10.0к", StatsMath.compact(10_000));
        assertEquals("500.0к", StatsMath.compact(500_000));
        // the cascade: 999 999 reads «1.0М», never «1000.0к»
        assertEquals("1.0М", StatsMath.compact(999_999));
        assertEquals("1.2М", StatsMath.compact(1_234_567));
        assertEquals("1.0Г", StatsMath.compact(1_000_000_000.0));
        assertEquals("1.5Г", StatsMath.compact(1_500_000_000.0));
        assertEquals("-1.2к", StatsMath.compact(-1234));
        assertEquals(StatsMath.DASH, StatsMath.compact(Double.NaN));
        assertEquals(StatsMath.DASH,
                StatsMath.compact(Double.POSITIVE_INFINITY));
    }

    /** The fmtHours ladder: hours above one, minutes above one,
     *  seconds below; non-positive reads DASH. */
    @Test
    public void fmtHoursLadder() {
        assertEquals("1.5 ч",
                StatsMath.fmtHours(3_600_000 + 1_800_000, "ч", "мин", "с"));
        assertEquals("2 мин",
                StatsMath.fmtHours(120_000, "ч", "мин", "с"));
        assertEquals("45 с",
                StatsMath.fmtHours(45_000, "ч", "мин", "с"));
        assertEquals(StatsMath.DASH,
                StatsMath.fmtHours(0, "ч", "мин", "с"));
    }

    /** The DASH glyph is the app-wide em dash. */
    @Test
    public void dashGlyph() {
        assertEquals("\u2014", StatsMath.DASH);
        assertEquals(1, StatsMath.DASH.length());
    }
}
