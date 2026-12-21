package org.rigweb.kiosk.sys;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

import java.io.FileInputStream;
import java.io.IOException;

/**
 * Tablet battery watch for the dashboard CPU strip (user decision
 * 2026-12-20): charge level, charge DIRECTION and pack current, drawn next
 * to the load and temperature bars.
 *
 * Direction truth is the RAW gauge sign, measured on the SM-T210 with
 * three cables: a good cable charges (+711..+801 mA, voltage rising under
 * load) while weak cables discharge (−260..−524 mA) even though
 * BatteryManager reports status=CHARGING(2) for both — on this device the
 * status cannot tell the direction apart, so it is only a fallback hint
 * (USB-in) for when no usable current sign exists. Sign convention (user):
 * positive = charging, negative = discharging; the display shows the raw
 * value, no flips anywhere.
 *
 * Current source: sysfs (battery/current_now, sec-fuelgauge/current_now,
 * battery/current_avg — mA on this board; a driver reporting µA is
 * normalized by magnitude). There is no public EXTRA_CURRENT_NOW constant
 * in the SDK, and the user spec degrades to status/level (no current
 * figure) when no node is readable.
 *
 * ACTION_BATTERY_CHANGED is a sticky broadcast — registering on API 19
 * yields the current state immediately, and runtime registration keeps
 * working on modern Android. No permission is required; the receiver runs
 * on the main thread like every receiver in the app.
 *
 * The broadcasts are rare on this board (level/plug events only), so a
 * broadcast-only reading freezes the pack current at the last broadcast
 * value (user bug 2026-12-21: «разряд на планшете отображён -71 ма» while
 * sysfs read -583..-671) and the level at the last broadcast percent
 * (same day: «Показывает долгое время ровно 100» while the gauge drained
 * 98 -> 97 within 30 s). {@link #refresh()} re-reads the sysfs current
 * AND the sysfs capacity node on every MonitorView tick (10 Hz full /
 * 5 Hz eco); the receiver keeps owning the status hint. Like the
 * receiver, refresh() runs on the main thread.
 */
public final class BatteryMonitor extends BroadcastReceiver {

    /** sysfs current nodes to try, in order (first readable one wins and
     *  sticks for the rest of the session). */
    private static final String[] CURRENT_PATHS = {
            "/sys/class/power_supply/battery/current_now",
            "/sys/class/power_supply/sec-fuelgauge/current_now",
            "/sys/class/power_supply/battery/current_avg",
    };

    /** sysfs level node: the charge percent as-is — the node already
     *  reports percent, so no scale math (unlike the broadcast's
     *  level*100/scale). Verified on the SM-T210 2026-12-21: capacity
     *  reads a plain integer (97) while fg_capacity holds hex words, so
     *  a single path is enough and no fallback table is needed. */
    private static final String LEVEL_PATH =
            "/sys/class/power_supply/battery/capacity";

    /** A raw magnitude at or above this is treated as µA and scaled to mA.
     *  Real pack currents never reach 5 A on a tablet, while a µA driver
     *  always reads tens of thousands even at idle. */
    private static final int UA_THRESHOLD = 5000;

    /** No current reading available. */
    public static final int NO_CURRENT = Integer.MIN_VALUE;

    /** -1 until the first reading arrived (the strip shows a dash). */
    private int levelPct = -1;
    /** +1 charging, -1 discharging, 0 unknown (raw sign, status fallback). */
    private int dir;
    /** Signed mA in display convention (valid when hasCurrent()). */
    private int currentMa;
    private boolean hasCurrent;
    private boolean registered;
    /** Index of the first sysfs node that read OK; -1 = none yet. */
    private int currentPathIdx = -1;
    /** Direction hint from the last broadcast (status/plugged); refresh()
     *  falls back to it when the gauge reads exactly zero, mirroring the
     *  update() rule. 0 until the first broadcast arrives. */
    private int hintDir;
    /** The node table refresh() reads: the sysfs table in production,
     *  swappable for unit tests via {@link #setCurrentPaths}. */
    private String[] currentPaths = CURRENT_PATHS;
    /** The level node refresh() reads: swappable for unit tests via
     *  {@link #setLevelPath}; the default is the sysfs capacity node. */
    private String levelPath = LEVEL_PATH;

    /** Current charge percent (0..100), or -1 when unknown. */
    public int levelPct() {
        return levelPct;
    }

    /** True when the state reads charging (raw sign or status fallback). */
    public boolean isCharging() {
        return dir > 0;
    }

    /** +1 charging, -1 discharging, 0 unknown. */
    public int stateDir() {
        return dir;
    }

    /** True when a signed current reading is available. */
    public boolean hasCurrent() {
        return hasCurrent;
    }

    /** Raw pack current in mA, gauge sign as-is (positive = charging,
     *  negative = discharging); valid only when {@link #hasCurrent()}. */
    public int currentMa() {
        return currentMa;
    }

    /**
     * Pure mapper (unit-tested): direction from the raw gauge sign. This
     * device: positive = charging, negative = discharging (user decision
     * 2026-12-20, measured with three cables). 0 when the reading is zero.
     */
    static int dirOfRaw(int rawMa) {
        return rawMa > 0 ? 1 : (rawMa < 0 ? -1 : 0);
    }

    /**
     * Pure fallback (unit-tested): direction hint from EXTRA_STATUS when
     * no usable current sign exists. This device reports CHARGING(2) even
     * while discharging on weak cables, so the hint is weak by nature —
     * it only fires without a current reading.
     */
    static int statusHintOf(int status, boolean plugged) {
        if (status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL) {
            return 1;
        }
        if (status == BatteryManager.BATTERY_STATUS_DISCHARGING
                || status == BatteryManager.BATTERY_STATUS_NOT_CHARGING) {
            return -1;
        }
        // UNKNOWN: the plug state is the only hint left
        return plugged ? 1 : 0;
    }

    /** Pure unit normalizer: a magnitude at or above UA_THRESHOLD is µA. */
    static int normalizeMa(int raw) {
        int a = raw < 0 ? -raw : raw;
        return a >= UA_THRESHOLD ? raw / 1000 : raw;
    }

    /** Discharge turns red below this level (user decision 2026-12-20:
     *  «при разряде вернём янтарный, красный будет при батарее ниже
     *  30 процентов»); at or above it discharge shows amber. */
    static final int LOW_BATTERY_PCT = 30;

    /**
     * Pure tone mapper (unit-tested) for the strip indicator: 0 = grey
     * (unknown), 1 = green + bolt (charging), 2 = amber (discharging,
     * level OK), 3 = red (discharging, level below LOW_BATTERY_PCT).
     * An unknown level (-1) never triggers the red branch.
     */
    public static int toneOf(int dir, int levelPct) {
        if (dir > 0) {
            return 1;
        }
        if (dir < 0) {
            return levelPct >= 0 && levelPct < LOW_BATTERY_PCT ? 3 : 2;
        }
        return 0;
    }

    /**
     * True when the kiosk glide economy mode applies (user decision
     * 2026-12-20, refinement: «плавность вернуть; экономить только при
     * разряде ниже 30 процентов»). The sticky ACTION_BATTERY_CHANGED
     * broadcast re-evaluates this on every level/plug change, and since
     * the 2026-12-21 fix the MonitorView glide ticker also re-reads the
     * current and the level via {@link #refresh()} on every tick, so the
     * direction and the level follow the gauge between broadcasts;
     * callers that poll it per tick
     * switch back to full smoothness immediately — no listener.
     */
    public boolean lowPower() {
        return toneOf(dir, levelPct) == 3;
    }

    /**
     * Register on the main thread. On platforms that deliver the sticky
     * broadcast (API 19 always does) the current state is read at once;
     * elsewhere the first real broadcast fills it in.
     */
    public void register(Context context) {
        if (registered) {
            return;
        }
        registered = true;
        Intent sticky = context.registerReceiver(this,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (sticky != null) {
            update(sticky);
        }
    }

    public void unregister(Context context) {
        if (!registered) {
            return;
        }
        registered = false;
        context.unregisterReceiver(this);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent != null) {
            update(intent);
        }
    }

    private void update(Intent intent) {
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        levelPct = level >= 0 && scale > 0 ? level * 100 / scale : -1;
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        boolean plugged =
                intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        hintDir = statusHintOf(status, plugged);

        int raw = readSysfsCurrentMa();
        hasCurrent = raw != NO_CURRENT;
        currentMa = hasCurrent ? raw : 0;
        // the raw sign is the direction truth; the status hint only covers
        // the no-reading / zero-reading case
        dir = hasCurrent && raw != 0 ? dirOfRaw(raw) : hintDir;
    }

    /**
     * Re-reads the sysfs pack current AND the sysfs charge level and
     * refreshes currentMa/dir/hasCurrent/levelPct (user bugs 2026-12-21:
     * on this board ACTION_BATTERY_CHANGED fires only on level/plug
     * events, so the broadcast-only reading froze the mA text at the last
     * broadcast value — «разряд на планшете отображён -71 ма» while sysfs
     * read -583..-671 — and the level percent at 100 while the gauge
     * drained to 97-98). The MonitorView glide ticker calls this once per
     * tick (10 Hz full / 5 Hz eco): two small file reads per call, with
     * the allocation kept out of onDraw.
     *
     * Rules mirror update(): a zero current reading keeps currentMa = 0
     * and takes the direction from the last broadcast hint; an unreadable
     * node keeps the last known value (no dash flicker, no level jump)
     * until the next successful read or broadcast corrects it. The two
     * reads are independent: a dead current node must not block the level
     * update. The status hint stays broadcast-owned. Main thread only,
     * like the receiver.
     */
    public void refresh() {
        int raw = readSysfsCurrentMa();
        if (raw != NO_CURRENT) {
            hasCurrent = true;
            currentMa = raw;
            dir = raw != 0 ? dirOfRaw(raw) : hintDir;
        }
        int level = readIntFile(levelPath);
        if (level != NO_CURRENT) {
            levelPct = level;   // the node already reports percent
        }
    }

    /**
     * Test seam (package-private): swaps the node table refresh() reads so
     * JVM unit tests can point it at temp files that behave exactly like
     * the sysfs nodes. Production code never calls this; the default is the
     * sysfs table in CURRENT_PATHS.
     */
    void setCurrentPaths(String[] paths) {
        currentPaths = paths;
    }

    /**
     * Test seam (package-private): points the level read at a temp file
     * so JVM unit tests can drive levelPct through the real chain
     * (readIntFile). Production code never calls this; the default is
     * the sysfs capacity node in {@link #LEVEL_PATH}.
     */
    void setLevelPath(String path) {
        levelPath = path;
    }

    /** Reads the first reachable sysfs current node; NO_CURRENT when none. */
    private int readSysfsCurrentMa() {
        for (int i = Math.max(currentPathIdx, 0); i < currentPaths.length; i++) {
            int v = readIntFile(currentPaths[i]);
            if (v != NO_CURRENT) {
                currentPathIdx = i;   // stick to the working node
                return normalizeMa(v);
            }
        }
        return NO_CURRENT;
    }

    /** Parses a small integer sysfs file; NO_CURRENT on any failure
     *  (missing node, no permission, garbage) so the next path is tried. */
    private static int readIntFile(String path) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(path);
            byte[] buf = new byte[16];
            int n = in.read(buf);
            if (n <= 0) {
                return NO_CURRENT;
            }
            return Integer.parseInt(new String(buf, 0, n).trim());
        } catch (Exception e) {
            return NO_CURRENT;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // nothing useful to do on a failed close
                }
            }
        }
    }
}
