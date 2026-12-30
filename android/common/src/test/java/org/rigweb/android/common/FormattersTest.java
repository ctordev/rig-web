package org.rigweb.android.common;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The canonical formatter engine (R2 phase 1.5): the zero-allocation
 * family is byte-identical to the Draw formatters it replaced, the
 * binding family is the Locale-ROOT engine the llm-hub monitor's
 * Format delegates to. NaN/absent values format as DASH, never as
 * zero; the boundary divergences (-0) are pinned, not accidental.
 */
public class FormattersTest {

    private static String fixed(double v, int decimals) {
        StringBuilder sb = new StringBuilder();
        Formatters.fixed(sb, v, decimals);
        return sb.toString();
    }

    @Test
    public void fixedDecimalsAndDash() {
        assertEquals("41.5", fixed(41.52, 1));
        assertEquals("0.0", fixed(0.0, 1));
        assertEquals("3.14", fixed(Math.PI, 2));
        // never truncate on the zero-decimal path (99.9 must not be "99")
        assertEquals("100", fixed(99.96, 0));
        assertEquals("3", fixed(2.5, 0));
        // NaN / Infinity are DASH, never zero.
        assertEquals(Formatters.DASH, fixed(Double.NaN, 1));
        assertEquals(Formatters.DASH, fixed(Double.NEGATIVE_INFINITY, 1));
        // the pinned divergence from the binding family: the canvas
        // fixed does NOT normalise -0 (Draw's historical behaviour).
        assertEquals("-0.0", fixed(-0.04, 1));
    }

    @Test
    public void pad2ZeroPads() {
        StringBuilder sb = new StringBuilder();
        Formatters.pad2(sb, 5);
        assertEquals("05", sb.toString());
        sb.setLength(0);
        Formatters.pad2(sb, 42);
        assertEquals("42", sb.toString());
    }

    @Test
    public void durLadder() {
        StringBuilder sb = new StringBuilder();
        Formatters.dur(sb, 5.24);
        assertEquals("5.2s", sb.toString());
        sb.setLength(0);
        Formatters.dur(sb, 42);
        assertEquals("42s", sb.toString());
        sb.setLength(0);
        Formatters.dur(sb, 205);
        assertEquals("3m25s", sb.toString());
        sb.setLength(0);
        Formatters.dur(sb, 3725);
        assertEquals("1h02m", sb.toString());
        sb.setLength(0);
        Formatters.dur(sb, -1);
        assertEquals(Formatters.DASH, sb.toString());
    }

    @Test
    public void contextBinaryUnits() {
        StringBuilder sb = new StringBuilder();
        Formatters.context(sb, 262144);
        assertEquals("256K", sb.toString());
        sb.setLength(0);
        Formatters.context(sb, 1048576);
        assertEquals("1M", sb.toString());
        sb.setLength(0);
        Formatters.context(sb, 1572864);
        assertEquals("1.5M", sb.toString());
        sb.setLength(0);
        Formatters.context(sb, 512);
        assertEquals("512", sb.toString());
        sb.setLength(0);
        Formatters.context(sb, 0);
        assertEquals(Formatters.DASH, sb.toString());
    }

    @Test
    public void countSpaceSeparators() {
        StringBuilder sb = new StringBuilder();
        Formatters.count(sb, 1234);
        assertEquals("1 234", sb.toString());
        sb.setLength(0);
        Formatters.count(sb, 2750000);
        assertEquals("2 750 000", sb.toString());
        sb.setLength(0);
        Formatters.count(sb, -31);
        assertEquals("-31", sb.toString());
        sb.setLength(0);
        Formatters.count(sb, Double.NaN);
        assertEquals(Formatters.DASH, sb.toString());
    }

    @Test
    public void bindingFamilyLocaleInvariant() {
        assertEquals("41.5", Formatters.fixedStr(41.52, 1));
        // the HALF_UP boundary the monitor rows pin: the JDK Formatter
        // rounds the decimal literal (2.675 -> 2.68), not the exact
        // binary expansion — pinned so the consolidation cannot drift.
        assertEquals("2.68", Formatters.fixedStr(2.675, 2));
        assertEquals("2,750,000", Formatters.countStr(2750000));
        assertEquals("-31", Formatters.countStr(-31));
    }

    @Test
    public void drawFacadeDelegatesByteIdentically() {
        // The Draw facade keeps the historical names; its output must
        // stay byte-identical to the Formatters engine (R2 phase 1.5).
        StringBuilder sb = new StringBuilder();
        Draw.fmtFixed(sb, 41.52, 1);
        assertEquals("41.5", sb.toString());
        sb.setLength(0);
        Draw.fmtCount(sb, 2750000);
        assertEquals("2 750 000", sb.toString());
        sb.setLength(0);
        Draw.fmtDur(sb, 205);
        assertEquals("3m25s", sb.toString());
        sb.setLength(0);
        Draw.fmtContext(sb, 262144);
        assertEquals("256K", sb.toString());
        assertEquals(Formatters.DASH, Draw.DASH);
    }
}
