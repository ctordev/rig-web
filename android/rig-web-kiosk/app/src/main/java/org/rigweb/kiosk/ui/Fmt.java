package org.rigweb.kiosk.ui;

import java.util.Calendar;
import org.rigweb.android.common.Formatters;

/** Shared wall-clock formatting helpers (refactor plan §2.2).
 *
 * fmtClockRu is a copy of StrataMonitorView.fmtClockRu — the logic is
 * verbatim; the pad2 call target is the canonical shared engine
 * {@link Formatters#pad2} (R2 phase 1.5: the formatter engine lives in
 * common, pure JVM — the old reason for a verbatim private copy, the
 * Draw static initializer building android.graphics.Path icons that
 * broke JVM tests, is gone: Formatters touches no Android class).
 * track B delegated the view method to here during the wave, output
 * byte-identical.
 *
 * The view-bound siblings are deliberately NOT copied:
 * InstancePanel.fmtDuration reads the strUnit* string fields and sbStat
 * reads the sb3 StringBuilder field, so neither is a self-contained
 * identical copy (plan §2.2 condition: identical copies only, «почти
 * одинаковое» stays a duplicate). */
public final class Fmt {

    /** web fmtClock (format.ts): the local wall clock «HH:MM:SS» of an epoch
      *  second. Allocation is fine here: the snapshot path calls this only
      *  when the boot stamp changes. Do not confuse with StatsMath.fmtClock
      *  — the Stats screen's HH:MM in the RIG's zone (a different zone and
      *  format; similar names, a known collision, not a mirror). */
    public static String fmtClockRu(double epochSec) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis((long) (epochSec * 1000.0));
        StringBuilder sb = new StringBuilder(8);
        Formatters.pad2(sb, c.get(Calendar.HOUR_OF_DAY));
        sb.append(':');
        Formatters.pad2(sb, c.get(Calendar.MINUTE));
        sb.append(':');
        Formatters.pad2(sb, c.get(Calendar.SECOND));
        return sb.toString();
    }

    private Fmt() {
    }
}
