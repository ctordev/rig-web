package io.llmhub.monitor.tools;

import java.util.Locale;

import org.rigweb.android.common.Formatters;

/**
 * Value-formatting helpers for the monitor UI (plan §13.1: tools owns
 * dependency-free helpers; §17.12 step 8). Pure JVM.
 *
 * <p>Every formatter is Locale-invariant ({@link Locale#ROOT}): the
 * rendered values never depend on the device locale — the two supported
 * languages (English, Russian) differ in wording, not in number format.
 * The Russian localization dictionaries are batch 4B.</p>
 *
 * <p>The canonical formatter engine lives in common
 * (org.rigweb.android.common.Formatters — R2 phase 1.5: one engine for
 * both kiosk apps). This class keeps the monitor's BINDING conventions
 * on top of it: the ASCII {@link #N_A} placeholder (the canvas screens
 * use the standard em-dash, common's {@code Formatters.DASH}), the
 * comma-grouped {@link #count} (the kiosk canvas twin is the
 * space-separated {@code Formatters.count}) and the −0 normalisation.</p>
 */
public final class Format {

    /** Fallback for values the UI cannot show as a number. */
    public static final String N_A = "-";

    /** Longest mask length for {@link #maskSecret}. */
    public static final int MASK_CAP = 24;

    private Format() {
    }

    /**
     * Rates — tokens per second and similar: one decimal, e.g. "41.5".
     */
    public static String rate(double value) {
        return fixed(value, 1);
    }

    /**
     * Latencies in milliseconds (TTFT and similar): one decimal.
     */
    public static String ms(double value) {
        return fixed(value, 1);
    }

    /**
     * Per-minute rates (req_min, err_min): one decimal.
     */
    public static String perMinute(double value) {
        return fixed(value, 1);
    }

    /**
     * Percent shares (external_share_pct and similar): one decimal plus
     * the percent sign, e.g. "74.8%".
     */
    public static String percent(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return N_A;
        }
        return fixed(value, 1) + "%";
    }

    /**
     * Counts with thousands separators, e.g. "2,750,000". The canonical
     * Locale-ROOT engine lives in common (Formatters.countStr, R2 phase
     * 1.5); the comma convention is the monitor's binding style.
     */
    public static String count(long value) {
        return Formatters.countStr(value);
    }

    /**
     * Byte sizes in 1024-based units: "976 B", "1.5 KB", "2.7 MB", ...
     * One decimal above the byte unit.
     */
    public static String bytes(long value) {
        if (value < 0) {
            return N_A;
        }
        if (value < 1024L) {
            return value + " B";
        }
        double scaled = value;
        String[] units = {"KB", "MB", "GB", "TB"};
        int unit = -1;
        while (scaled >= 1024.0 && unit < units.length - 1) {
            scaled /= 1024.0;
            unit++;
        }
        return fixed(scaled, 1) + " " + units[unit];
    }

    /**
     * Mask a secret for display (§13.5: the token is never shown in
     * clear): every character becomes '*', the length preserved up to
     * {@link #MASK_CAP}. Empty and null map to the empty string.
     */
    public static String maskSecret(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        int n = Math.min(value.length(), MASK_CAP);
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append('*');
        }
        return sb.toString();
    }

    /**
     * Fixed-decimal formatting with the negative-zero normalisation, on
     * the canonical Locale-ROOT engine (Formatters.fixedStr, R2 phase
     * 1.5 — byte-identical output: the same String.format expression the
     * class carried before the consolidation).
     */
    private static String fixed(double value, int decimals) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return N_A;
        }
        String s = Formatters.fixedStr(value, decimals);
        // Normalise "-0.0" to "0.0" (a tiny negative value must not show
        // a minus sign on the dashboard).
        boolean allZero = true;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch != '0' && ch != '.' && ch != '-') {
                allZero = false;
                break;
            }
        }
        if (allZero && s.startsWith("-")) {
            s = s.substring(1);
        }
        return s;
    }
}
