package org.rigweb.android.common;

import java.util.Locale;

/**
 * The canonical value formatters shared by both kiosk apps (owner
 * decision Q35, R2 phase 1.5: one formatter engine in common, the
 * apps keep their own display conventions on top). Pure JVM — no
 * Android classes — so every formatter is unit-testable without a
 * device (the Draw static initializer builds android.graphics.Path
 * icons and would throw «not mocked» in JVM tests; nothing here does).
 *
 * <p>Two families:</p>
 * <ul>
 *   <li>The ZERO-ALLOCATION canvas family (moved byte-identical from
 *       {@link Draw}): every method appends into a caller-owned
 *       StringBuilder — no String is created per frame. NaN/Infinity
 *       formats as {@link #DASH} (never as zero). The rig-web kiosk
 *       consumes them through the Draw facade; the llm-hub monitor's
 *       ChartView axis labels consume {@link #countStr}.</li>
 *   <li>The BINDING family (String-returning) for view-bound values
 *       (bound on data change, never per frame — allocation is fine
 *       there): {@link #fixedStr} and {@link #countStr}, both
 *       Locale-invariant ({@link Locale#ROOT}) — the rendered values
 *       never depend on the device locale; the two supported languages
 *       (English, Russian) differ in wording, not in number format.</li>
 * </ul>
 */
public final class Formatters {

    /** Stand-in for a missing sensor reading (NaN / null). The ui-layer
     *  twin of StatsMath.DASH (the net layer stays android-free for the
     *  JVM tests, hence the duplication): change one, change the other. */
    public static final String DASH = "\u2014";

    private static final long[] POW10 = {
            1L, 10L, 100L, 1000L, 10000L, 100000L, 1000000L,
    };

    private Formatters() {
    }

    // ------------------------------------------------- zero-allocation family

    /** Fixed-decimal formatting; NaN/Inf -> DASH. The ui-layer twin of
     *  StatsMath.fixed — the two live in different layers on purpose
     *  (the net layer stays android-free for the JVM tests) and DIVERGE
     *  on the boundary cases (-0, absurd magnitudes): change the
     *  rounding here only after checking StatsMath.fixed there. */
    public static void fixed(StringBuilder sb, double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            sb.append(DASH);
            return;
        }
        if (decimals <= 0) {
            // round half-away-from-zero like the fractional path, never
            // truncate (99.9 must not render as "99")
            boolean neg = v < 0;
            if (neg) {
                sb.append('-');
            }
            sb.append(Math.round(Math.abs(v)));
            return;
        }
        if (decimals > POW10.length - 1) {
            decimals = POW10.length - 1;
        }
        long scale = POW10[decimals];
        boolean neg = v < 0;
        long scaled = Math.round(Math.abs(v) * scale);
        if (neg) {
            sb.append('-');
        }
        sb.append(scaled / scale);
        sb.append('.');
        long fr = scaled % scale;
        // the fraction prints with exactly `decimals` digits: leading zeros
        // up to the digit count of fr (append(fr) always yields at least
        // one digit, 0 included), then fr itself
        long digits = 1;
        for (long d = fr; d >= 10; d /= 10) {
            digits++;
        }
        for (long i = decimals - digits; i > 0; i--) {
            sb.append('0');
        }
        sb.append(fr);
    }

    /** Two-digit zero padding (minutes/seconds inside durations). */
    public static void pad2(StringBuilder sb, long v) {
        if (v < 10L) {
            sb.append('0');
        }
        sb.append(v);
    }

    /**
     * Duration in seconds: "5.2s" below 10 s, "42s", "3m25s", "1h02m".
     * NaN/negative -> DASH.
     */
    public static void dur(StringBuilder sb, double sec) {
        if (Double.isNaN(sec) || sec < 0) {
            sb.append(DASH);
            return;
        }
        if (sec < 10) {
            fixed(sb, sec, 1);
            sb.append('s');
            return;
        }
        long s = (long) sec;
        if (sec < 60) {
            sb.append(s).append('s');
        } else if (sec < 3600) {
            sb.append(s / 60).append('m');
            pad2(sb, s % 60);
            sb.append('s');
        } else {
            sb.append(s / 3600).append('h');
            pad2(sb, (s % 3600) / 60);
            sb.append('m');
        }
    }

    /**
     * Context window size in binary units (format.ts fmtContext): a «256K»
     * model means 256×1024 tokens, so the divisor is 1024, not 1000. 0 /
     * negative / NaN formats as DASH; ≥1 Mi tokens as M (one decimal unless
     * exact), ≥1 K as K, otherwise the bare number.
     */
    public static void context(StringBuilder sb, double ctx) {
        if (!(ctx > 0)) {
            sb.append(DASH);
            return;
        }
        if (ctx >= 1048576) {
            boolean exact = ctx % 1048576 == 0;
            fixed(sb, ctx / 1048576, exact ? 0 : 1);
            sb.append('M');
            return;
        }
        if (ctx >= 1024) {
            sb.append(Math.round(ctx / 1024));
            sb.append('K');
            return;
        }
        sb.append((long) ctx);
    }

    /**
     * Integer counters and token counts (format.ts fmtCount): rounded to
     * whole units with digit separators («1 234 567», Intl ru-RU); NaN/Inf
     * formats as DASH. Appends into the caller's StringBuilder.
     */
    public static void count(StringBuilder sb, double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            sb.append(DASH);
            return;
        }
        long n = Math.round(v);
        if (n < 0) {
            sb.append('-');
            n = -n;
        }
        // digit count, then left-to-right digits with a space after every
        // group of three («1 234 567»)
        int digits = 1;
        long t = n / 10L;
        while (t > 0) {
            digits++;
            t /= 10L;
        }
        long div = 1;
        for (int i = 1; i < digits; i++) {
            div *= 10L;
        }
        for (int i = 0; i < digits; i++) {
            sb.append((char) ('0' + (int) (n / div % 10L)));
            div /= 10L;
            // separator after this digit when three more digit groups follow
            if (div > 0 && (digits - 1 - i) % 3 == 0) {
                sb.append(' ');
            }
        }
    }

    // ------------------------------------------------------------ binding family

    /**
     * The canonical String-returning fixed-decimal format: Locale-ROOT
     * "%.Nf" of {@code value} — the JDK Formatter rounds HALF_UP on the
     * decimal representation (2.675 at 2 decimals renders 2.68), pinned
     * by FormattersTest. The canvas family above is a zero-allocation
     * twin with a different rounding path — the two DIVERGE on the
     * boundary cases (-0, absurd magnitudes), like Draw.fmtFixed vs
     * StatsMath.fixed.
     */
    public static String fixedStr(double value, int decimals) {
        return String.format(Locale.ROOT, "%." + decimals + "f", value);
    }

    /**
     * The canonical String-returning counter format: Locale-ROOT
     * "%,d" (comma group separators, «2,750,000»). The canvas family's
     * {@link #count} is the space-separated zero-allocation twin for
     * the kiosk screens; the binding style keeps the comma convention
     * the llm-hub monitor's rows are pinned to.
     */
    public static String countStr(long value) {
        return String.format(Locale.ROOT, "%,d", value);
    }
}
