package io.llmhub.monitor.tools;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Format: value formatting helpers (plan §17.12 step 8/10).
 */
public class FormatTest {

    @Test
    public void oneDecimalFormatters() {
        assertEquals("41.5", Format.rate(41.5));
        assertEquals("0.0", Format.rate(-0.0001)); // negative zero normalized
        assertEquals("380.2", Format.ms(380.2));
        assertEquals("6.0", Format.perMinute(6.0));
        assertEquals("-", Format.rate(Double.NaN));
        assertEquals("-", Format.ms(Double.POSITIVE_INFINITY));
        assertEquals("-", Format.perMinute(Double.NEGATIVE_INFINITY));
    }

    @Test
    public void percentFormatter() {
        assertEquals("74.8%", Format.percent(74.8));
        assertEquals("0.0%", Format.percent(0.0));
        assertEquals("-", Format.percent(Double.NaN));
    }

    @Test
    public void countFormatterGroupsThousands() {
        assertEquals("0", Format.count(0));
        assertEquals("1,204", Format.count(1204));
        assertEquals("2,750,000", Format.count(2750000));
        assertEquals("-31", Format.count(-31));
    }

    @Test
    public void bytesFormatter() {
        assertEquals("0 B", Format.bytes(0));
        assertEquals("976 B", Format.bytes(976));
        assertEquals("1023 B", Format.bytes(1023));
        assertEquals("1.0 KB", Format.bytes(1024));
        assertEquals("1.5 KB", Format.bytes(1536));
        assertEquals("2.7 MB", Format.bytes(2831155));
        assertEquals("1.0 GB", Format.bytes(1024L * 1024L * 1024L));
        assertEquals("-", Format.bytes(-1));
    }

    @Test
    public void maskSecretNeverShowsTheSecret() {
        assertEquals("", Format.maskSecret(null));
        assertEquals("", Format.maskSecret(""));
        assertEquals("****", Format.maskSecret("abcd"));
        assertEquals("*".repeat(Format.MASK_CAP), Format.maskSecret("x".repeat(100)));
    }
}
