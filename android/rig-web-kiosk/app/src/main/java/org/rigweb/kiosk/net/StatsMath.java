package org.rigweb.kiosk.net;

import org.rigweb.android.common.Draw;

/**
 * Pure transforms and formatters of the Stats screen (contract:
 * android/rig-web-kiosk/docs/API.md «Статистика»). Every rule mirrors the web reference
 * (web/src/views/Stats.tsx + web/src/api/format.ts + web/src/components/
 * Bars.tsx) so the kiosk numbers match the dashboard's; the pieces are
 * static and android-free so the JVM tests pin them off-device (the
 * SnapshotParser pattern — no View, no Context).
 *
 * <p>Java 8 WITHOUT desugaring: no java.time, no streams — the calendar
 * math is the civil-from-days epoch arithmetic (Hinnant's algorithm,
 * public domain) on long epoch seconds, the same trick the web falls
 * back to with a UTC-shifted Date.
 *
 * <p>Formatting decisions (kiosk adaptations of the web):
 * <ul>
 * <li>decimals are dots everywhere (the web's toFixed is not localized
 *     either); numbers above 1000 shorten к/М/Г through {@link
 *     #compact} (user decision 2026-12-28 — the axis labels used to
 *     run off the screen), below that the view keeps the grouped
 *     Draw.fmtCount convention;</li>
 * <li>the unit WORDS (кВт·ч/ч/мин/…) arrive from the caller as strings —
 *     the dictionaries own the localization, this class only places
 *     them;</li>
 * <li>bucket labels render on the RIG's calendar (server_tz_offset_sec),
 *     never the tablet's.</li>
 * </ul>
 */
public final class StatsMath {

    /** The app-wide «no data» glyph. The duplication of Draw.DASH is
     *  forced, not an oversight: the net layer stays android-free so
     *  the JVM tests pin it off-device, hence StatsMath cannot borrow
     *  the constant from the ui layer — StatsMathTest pins this glyph
     *  instead. Rule: change one copy, change the other in the same
     *  commit (the pad2 copies follow the same rule). */
    public static final String DASH = "\u2014";

    private StatsMath() {
    }

    // ----------------------------------------------------------------- cost

    /**
     * The API-equivalent cost in USD, mirroring the server's _usd_for
     * (server/collectors/usage_stats.py): fresh prompt tokens at the
     * full input price, reused tokens at the cached price, output at the
     * output price, all per 1M tokens. With the «учитывать reused»
     * toggle OFF the caller passes reused = 0 — the web's costUsd
     * zeroes the cached term the same way, so the displayed numbers
     * match the dashboard in both modes.
     */
    public static double costUsd(double fresh, double reused, double out,
                                 double priceInUsd, double priceCachedUsd,
                                 double priceOutUsd) {
        double f = Math.max(fresh, 0.0);
        double r = Math.max(reused, 0.0);
        return (f * priceInUsd + r * priceCachedUsd + out * priceOutUsd)
                / 1_000_000.0;
    }

    /** Running totals of a per-bucket series (the «Накопительно» mode):
     *  each column becomes the sum from the period start through this
     *  bucket inclusive. A fresh array; NaN entries are treated as 0 so
     *  one poisoned bucket cannot poison the whole column. */
    public static double[] cumulative(double[] src) {
        double[] out = new double[src.length];
        double acc = 0.0;
        for (int i = 0; i < src.length; i++) {
            acc += Double.isNaN(src[i]) ? 0.0 : src[i];
            out[i] = acc;
        }
        return out;
    }

    // -------------------------------------------------------------- scales

    /**
     * ~4 gridlines at round steps (1/2/5 x 10^n) with the top rounded
     * up — the exact niceScale of web/src/components/Bars.tsx. Returns
     * {top, step}; a non-positive max yields {1, 0.25} like the web.
     */
    public static double[] niceScale(double max) {
        if (!(max > 0)) {
            return new double[]{1.0, 0.25};
        }
        double pow = Math.pow(10, Math.floor(Math.log10(max / 4)));
        double m = max / 4 / pow;
        double step = (m <= 1 ? 1 : m <= 2 ? 2 : m <= 5 ? 5 : 10) * pow;
        return new double[]{Math.ceil(max / step) * step, step};
    }

    // ------------------------------------------------------- rig calendar

    /**
     * Epoch seconds of the local midnight of the calendar date holding
     * {@code t} in the rig's zone ({@code tzOffsetSec} seconds east of
     * UTC). The drill-down range starts here: a daily bucket opens its
     * own local day, the same day the server aggregated into it.
     */
    public static long dayStart(double t, int tzOffsetSec) {
        long local = (long) Math.floor(t) + tzOffsetSec;
        long day = floorDiv(local, 86400L);
        return day * 86400L - tzOffsetSec;
    }

    /**
     * The drill-down range of one daily bucket: [dayStart, dayStart +
     * 1 day) — the web's normalizeCustomRange(dayTs, dayTs) with the
     * inclusive «to» day (a fixed 86400 like the web; a 23/25 h DST day
     * carries its boundary hour the same way the web does). The server
     * clamps the far end to now, so an open day never shows empty
     * buckets onto the axis.
     */
    public static long[] dayRange(double bucketT, int tzOffsetSec) {
        long from = dayStart(bucketT, tzOffsetSec);
        return new long[]{from, from + 86400L};
    }

    /**
     * X-axis label of a stats bucket: a date («5 дек») for the daily
     * buckets, a time («14:05») for the hourly ones, computed in the
     * RIG's zone (t + offset rendered on the shifted calendar — the
     * web's UTC-shifted Date). {@code months} carries the 12 short
     * month names of the active dictionary (index 0 = January); the
     * strings live in res, this class only places them.
     */
    public static String bucketLabel(double t, long bucketSec,
                                     int tzOffsetSec, String[] months) {
        long local = (long) Math.floor(t) + tzOffsetSec;
        if (bucketSec < 86400L) {
            long hour = floorMod(local, 86400L) / 3600L;
            long minute = floorMod(local, 3600L) / 60L;
            return pad2(hour) + ":" + pad2(minute);
        }
        long day = floorDiv(local, 86400L);
        int[] ym = civilFromDays(day);   // ym[1] is 1-based
        int month = ym[1] - 1;
        String name = (months != null && month >= 0 && month < months.length
                && months[month] != null) ? months[month] : "";
        return ym[0] + " " + name;
    }

    /** HH:MM of an epoch timestamp in the rig's zone (the table's
     *  «последний» column; the web's fmtClock on the same offset).
     *  Do not confuse with Fmt.fmtClockRu — a different zone (the
     *  tablet's wall clock) and a different format (HH:MM:SS); the
     *  similar names are a known collision, not a mirror. */
    public static String fmtClock(double t, int tzOffsetSec) {
        if (Double.isNaN(t) || Double.isInfinite(t) || t <= 0) {
            return DASH;
        }
        long local = (long) Math.floor(t) + tzOffsetSec;
        long hour = floorMod(local, 86400L) / 3600L;
        long minute = floorMod(local, 3600L) / 60L;
        return pad2(hour) + ":" + pad2(minute);
    }

    /**
     * Days-since-epoch to a civil date (Hinnant's civil_from_days):
     * returns {dayOfMonth, month (1-based), year}. Handles the shifted
     * 4-year cycle correctly for every day of the Gregorian calendar.
     */
    static int[] civilFromDays(long z) {
        z += 719468L;                       // shift epoch to 0000-03-01
        long era = floorDiv(z, 146097L);
        long doe = z - era * 146097L;       // [0, 146096]
        long yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
        long y = yoe + era * 400;
        long doy = doe - (365 * yoe + yoe / 4 - yoe / 100);   // [0, 365]
        long mp = (5 * doy + 2) / 153;                        // [0, 11]
        long d = doy - (153 * mp + 2) / 5 + 1;                // [1, 31]
        long m = mp < 10 ? mp + 3 : mp - 9;                   // [1, 12]
        return new int[]{(int) d, (int) m, (int) (y + (m <= 2 ? 1 : 0))};
    }

    /**
     * floorDiv/floorMod for longs — Math.floorDiv/floorMod are API 24+
     * and the app runs without desugaring (minSdk 19), so the semantics
     * are carried locally (the Euclidean division the calendar math and
     * the negative-offset timezones need).
     */
    static long floorDiv(long a, long b) {
        long q = a / b;
        if (a % b != 0 && (a < 0) != (b < 0)) {
            q--;
        }
        return q;
    }

    static long floorMod(long a, long b) {
        return a - floorDiv(a, b) * b;
    }

    // ---------------------------------------------------------- formatters

    /** Money in dollars: $100+ rounds, $1+ two decimals, cents four —
     *  the web's fmtUsd ladder. Non-finite formats as DASH. */
    public static String fmtUsd(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return DASH;
        }
        if (v >= 100) {
            return "$" + fixed(v, 0);
        }
        if (v >= 1) {
            return "$" + fixed(v, 2);
        }
        return "$" + fixed(v, 4);
    }

    /** Money in rubles: whole rubles once the amount reads so, cents
     *  below — the web's fmtRub. Non-finite formats as DASH. */
    public static String fmtRub(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return DASH;
        }
        return (v >= 100 ? fixed(v, 0) : fixed(v, 2)) + " \u20bd";
    }

    /** Energy in watt-hours scaled to kWh where it reads better — the
     *  web's fmtWh ladder; {@code unitWh}/{@code unitKwh} are the
     *  dictionary unit words. Non-positive formats as DASH (the web
     *  hides a zero reading the same way). */
    public static String fmtWh(double wh, String unitWh, String unitKwh) {
        if (Double.isNaN(wh) || Double.isInfinite(wh) || wh <= 0) {
            return DASH;
        }
        String[] parts = whParts(wh, unitWh, unitKwh);
        return parts[0] + " " + parts[1];
    }

    /** The fmtWh ladder split into {value, unit} for the two-line
     *  energy axis labels (a no-data read carries DASH with an empty
     *  unit, like the web's fmtWhParts). The kWh value shortens
     *  through the compact ladder above 1000 kWh (user decision
     *  2026-12-28); the measured axis gutter fits whatever remains. */
    public static String[] whParts(double wh, String unitWh, String unitKwh) {
        if (Double.isNaN(wh) || Double.isInfinite(wh) || wh <= 0) {
            return new String[]{DASH, ""};
        }
        if (wh >= 1000) {
            double kwh = wh / 1000.0;
            String c = compact(kwh);
            return new String[]{c != null ? c : fixed(kwh, 2), unitKwh};
        }
        if (wh < 10) {
            return new String[]{fixed(wh, 1), unitWh};
        }
        return new String[]{fixed(wh, 0), unitWh};
    }

    /**
     * The SI shortening of a very large number (user decision
     * 2026-12-28): 1000 reads «1.0к», 1 000 000 «1.0М», 1e9 «1.0Г» —
     * one decimal, dots everywhere (the fixed() convention), the
     * suffix rides the magnitude. Rounding cascades: 999 999 reads
     * «1.0М», never «1000.0к». Below 1000 the method answers null —
     * the caller keeps its precise small-value format; non-finite
     * reads DASH like the rest of the ladder. Г is the top tier (a
     * trillion-token journal does not exist on this rig).
     */
    public static String compact(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return DASH;
        }
        double a = Math.abs(v);
        if (a < 1000.0) {
            return null;
        }
        double div = 1000.0;
        char suffix = '\u043a';                     // «к» — thousand
        if (a >= 1_000_000_000.0) {
            div = 1_000_000_000.0;
            suffix = '\u0413';                      // «Г» — billion
        } else if (a >= 1_000_000.0) {
            div = 1_000_000.0;
            suffix = '\u041c';                      // «М» — million
        }
        // the rounding cascade: a scaled value that rounds to 1000.0
        // belongs to the next tier up
        double s = v / div;
        if (Math.abs(s) >= 999.95 && suffix != '\u0413') {
            div *= 1000.0;
            suffix = suffix == '\u043a' ? '\u041c' : '\u0413';
            s = v / div;
        }
        return fixed(s, 1) + suffix;
    }

    /** A duration carried in milliseconds (the decode time): hours
     *  above one, minutes above one, seconds below — the web's
     *  fmtHours ladder; the unit words arrive from the dictionaries.
     *  Non-positive formats as DASH. */
    public static String fmtHours(double ms, String unitH, String unitMin,
                                  String unitS) {
        if (Double.isNaN(ms) || Double.isInfinite(ms) || ms <= 0) {
            return DASH;
        }
        double h = ms / 3_600_000.0;
        if (h >= 1) {
            return fixed(h, 1) + " " + unitH;
        }
        double m = ms / 60_000.0;
        if (m >= 1) {
            return fixed(m, 0) + " " + unitMin;
        }
        return fixed(Math.round(ms / 1000.0), 0) + " " + unitS;
    }

    /** fixed() with rounding like JS toFixed (half away from zero at
     *  the digit), dot decimals, no grouping — the kiosk mirrors the
     *  web's toFixed output character for character. Public: the view
     *  layer formats the prices strip and the tps cells with it.
     *  Do not change the rounding without checking Draw.fmtFixed: the
     *  two fixed-decimal implementations live in different layers on
     *  purpose (this one android-free for the JVM tests, the ui twin
     *  appends into the frame StringBuilder) and DIVERGE on the
     *  boundary cases (-0, absurd magnitudes — floor(abs*f+0.5) with
     *  a long clamp vs Math.round with a POW10 cap). They agree on
     *  the current data; keep them deliberately in step. */
    public static String fixed(double v, int digits) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return DASH;
        }
        boolean neg = v < 0 || (v == 0 && (Double.doubleToRawLongBits(v)
                & Long.MIN_VALUE) != 0);
        double abs = Math.abs(v);
        // scale, round, and write back with exactly `digits` decimals —
        // integer arithmetic on the factor (a double division here would
        // lose the exactness of the rounding for large magnitudes)
        long factor = 1;
        for (int i = 0; i < digits; i++) {
            factor *= 10;
        }
        double scaledD = Math.floor(abs * factor + 0.5);
        if (scaledD > Long.MAX_VALUE - 1) {
            scaledD = Long.MAX_VALUE - 1;      // absurd magnitudes clamp
        }
        long scaled = (long) scaledD;
        long intPart = scaled / factor;
        long frac = scaled % factor;
        String fs = Long.toString(frac);
        StringBuilder sb = new StringBuilder();
        if (neg) {
            sb.append('-');
        }
        sb.append(intPart);
        if (digits > 0) {
            sb.append('.');
            for (int i = fs.length(); i < digits; i++) {
                sb.append('0');
            }
            sb.append(fs);
        }
        return sb.toString();
    }

    private static String pad2(long v) {
        return v < 10 ? "0" + v : Long.toString(v);
    }
}
