package org.rigweb.kiosk.ui;

import java.util.Calendar;
import org.rigweb.android.common.Draw;

/** Shared wall-clock formatting helpers (refactor plan §2.2).
 *
 * fmtClockRu is a copy of StrataMonitorView.fmtClockRu — the logic is
 * verbatim, the only deviation is the pad2 call target (Draw.pad2 ->
 * Fmt.pad2, a verbatim copy of the same four-line helper) and the
 * visibility (private -> public, needed for cross-class use); track B
 * delegates the view method to here during the wave, output
 * byte-identical. The deviation is forced: Draw's static initializer
 * builds the android.graphics.Path icons, so any JVM unit test touching
 * Draw throws «not mocked» — and the plan requires this helper to be
 * tested in app/src/test.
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
        pad2(sb, c.get(Calendar.HOUR_OF_DAY));
        sb.append(':');
        pad2(sb, c.get(Calendar.MINUTE));
        sb.append(':');
        pad2(sb, c.get(Calendar.SECOND));
        return sb.toString();
    }

    /** Verbatim copy of Draw.pad2 (two-digit zero padding for the
     *  clock fields); see the class note for why it is not Draw.pad2. */
    private static void pad2(StringBuilder sb, long v) {
        if (v < 10L) {
            sb.append('0');
        }
        sb.append(v);
    }

    private Fmt() {
    }
}
