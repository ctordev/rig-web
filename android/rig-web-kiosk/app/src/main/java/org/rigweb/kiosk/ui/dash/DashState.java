package org.rigweb.kiosk.ui.dash;

/**
 * Shared dashboard state the panels read and the facade orchestrator
 * writes (refactor plan §4.2, wave A step 5): the chart ceilings
 * (recomputed per snapshot in recomputeCeilings), the speed badge
 * (refreshSpeedBadge) and the chart window selection. One instance,
 * mutated in place — the panels keep the reference, so no per-frame
 * copying and no allocation anywhere.
 */
public final class DashState {

    /** == MonitorView MAX_GPU_SERIES (the GPU series slots). */
    public static final int GPU_SERIES = 8;
    /** Readable floor of the temp axis top (== MonitorView TEMP_YMAX_*). */
    public static final double TEMP_YMAX_AT_LEAST = 75.0;
    /** Temp axis floor (== MonitorView TEMP_YMIN). */
    public static final double TEMP_YMIN = 20.0;

    /** Chart window in seconds; the selection lives in Settings. */
    public double windowSec = 60.0;
    public int windowIdx;

    /** Speed badge (Dashboard.tsx speedBadge): text + pill tone. */
    public String speedBadgeText = "";
    public int speedBadgeTone = 4;   // TONE_DIM

    // speed-card chart ceilings (zero-based tops, web plot.ts)
    public double ansYMax = 1.0;
    public double preYMax = 1.0;
    public double pcieYMax = 1.0;

    // row-3 ceilings live in Row3Panel.Frame (only the row reads them)

    // GPU temp/pcie ceilings, one slot per host position
    public final double[] gpuTempYMax = new double[GPU_SERIES];
    public final double[] gpuTempYMin = new double[GPU_SERIES];
    public final double[] gpuPcieYMax = new double[GPU_SERIES];

    public DashState() {
        for (int i = 0; i < GPU_SERIES; i++) {
            gpuTempYMax[i] = TEMP_YMAX_AT_LEAST;
            gpuTempYMin[i] = TEMP_YMIN;
            gpuPcieYMax[i] = 1.0;
        }
    }
}