package org.rigweb.kiosk.ui.strata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.ui.Geometry;

/**
 * Grid regression for the K35 kiosk bug (user report 2026-12-27:
 * «графики скорости на двух строках» on the Huawei): the 1440 px view
 * landed inside the web's 1201-1599 px two-column band, so the four
 * mini-charts stacked 2×2 on a page whose speed card has a NATURAL
 * height — the web's card-stretch rationale for that band does not
 * apply to the scrollable kiosk canvas. SpeedPanel now mirrors only
 * the web BASE rule (four columns above 900 px, two below): every
 * width above 900 renders ONE row (user decision 2026-12-27).
 *
 * <p>The pins below cover the fleet widths and the band edges:
 * Huawei (1440) one row with the 16:9 margin documented (plotH fixed
 * at max(44, 68u) vs 9/16 of the narrowed cells), POCO (1600) and the
 * tablet class (1024) byte-identical to the pre-fix layout (their
 * mediaCols never changed — the changed expression is the only input
 * that moved), the 900/901 two-column fallback boundary, the
 * 1200/1201/1599/1600 band edges, the chart-count variants (solo
 * engine hides active, missing PCIe counters hide the fourth chart)
 * and the 16:9 invariant on the narrowest four-column grid (901 px).</p>
 *
 * <p>Fixture pattern as InstancePanelTest/CpuPanelGeometryTest: the
 * android.jar is stubbed (isReturnDefaultValues), layout() touches
 * neither canvas nor paints (the draw-path references stay null), and
 * {@link Layout} mirrors StrataMonitorView.computeLayout's arithmetic
 * for a viewport. The view heights below (675 = 720 minus the compact
 * header band) are representative — the media band reads viewW ONLY,
 * and the 16:9 margin holds across the whole plausible unit range
 * (u = 0.4…1.41), so the conclusions do not depend on the exact
 * header height; the real rendering stays the device check.</p>
 */
public class SpeedPanelGridTest {

    private static final float EPS = 0.001f;
    /** The web 16:9 rule (Chart.tsx:140): a chart is never taller than
     *  9/16 of its width. */
    private static final float RATIO_9_16 = 0.5625f;

    // ------------------------------------------------- layout fixture

    /**
     * Mirrors StrataMonitorView.computeLayout for a viewport: the unit
     * clamp, pad/innerPad (both max(5, 9u)) and the opW/innerW chain
     * computeContent feeds to speed.layout. geo.viewW is the raw view
     * width in px — the media band reads exactly that value.
     */
    private static final class Layout {
        final Geometry geo;
        final float u;
        final float opW;
        final float innerW;

        Layout(int w, int h) {
            float u0 = Math.min(w / 1024f, h / 600f);
            u = u0 < 0.4f ? 0.4f : u0;
            geo = new Geometry();
            geo.u = u;
            geo.pad = Math.max(5f, 9f * u);
            geo.innerPad = geo.pad;   // computeLayout: both max(5, 9u)
            geo.viewW = w;
            geo.viewH = h;
            opW = w - 2 * geo.pad;
            innerW = opW - 2 * geo.innerPad;
        }

        /** The grid gap SpeedPanel.layout derives from the unit. */
        float gridGap() {
            return Math.max(6f, 10f * u);
        }

        /** The cell width of a `cols`-column grid at this viewport. */
        float cellW(int cols) {
            return (innerW - (cols - 1) * gridGap()) / cols;
        }
    }

    /**
     * A panel wired for layout() only: the draw-path references (paints,
     * chrome, builders, strings) stay null — layout() reads none of
     * them, only the geometry, the two metrics hooks and the tracer's
     * axis size (the legend-band reserve).
     */
    private static SpeedPanel panel(Layout L) {
        SpeedPanel p = new SpeedPanel(null, null, null, null, null, null,
                null, null, null, null, L.geo,
                null, null, null, null, null, null,
                null, null, null, null, null, null, null);
        // the facade metrics (computeLayout): fStatValue + the legend
        // chip size, and the mini-chart y tick size
        p.setMetrics(Math.max(12f, 16.5f * L.u), Math.max(8f, 11f * L.u));
        SpeedCharts charts = new SpeedCharts(null, null, null, L.geo, null,
                p);
        charts.setAxisF(Math.max(7f, 9.5f * L.u));
        p.setCharts(charts);
        return p;
    }

    /** Runs layout() at the viewport with the given snapshot shape. */
    private static SpeedPanel laid(SpeedPanel p, Layout L, Snapshot s) {
        p.layout(s, 0f, L.opW, L.innerW);
        return p;
    }

    /** A fresh panel laid out with the full chart set (multi + pcie). */
    private static SpeedPanel laidFour(Layout L) {
        return laid(panel(L), L, snapshot(4, true));
    }

    /**
     * Pins the four-column mapping: one chart per column (the old band
     * gave [0,1,0,1]) and every visible chart on row zero — the row's
     * plot band is shared (a second row advances sy, so spPlotY would
     * differ), plus the 16:9 invariant on the resulting cells.
     */
    private static void assertFourColsOneRow(Layout L) {
        SpeedPanel p = laidFour(L);
        assertEquals(0, p.spChartCol[0]);
        assertEquals(1, p.spChartCol[1]);
        assertEquals(2, p.spChartCol[2]);
        assertEquals(3, p.spChartCol[3]);
        assertEquals(p.spPlotY[0], p.spPlotY[1], EPS);
        assertEquals(p.spPlotY[0], p.spPlotY[2], EPS);
        assertEquals(p.spPlotY[0], p.spPlotY[3], EPS);
        assertTrue("16:9 cap holds on the cells",
                p.spPlotH[0] <= RATIO_9_16 * p.spChartCellW);
    }

    // ------------------------------------------------ snapshot fixture

    /**
     * A snapshot with the two shape knobs layout() reads: the slot
     * count (solo ⇔ ≤ 1, via queue.slotsEffective) and one GPU with/
     * without PCIe throughput counters (web pcieOk).
     */
    private static Snapshot snapshot(int slots, boolean pcie) {
        Snapshot.Engine engine = new Snapshot.Engine(true, true, null,
                "test-model", "loaded", 8192, slots, null);
        Snapshot.QueueInfo queue = new Snapshot.QueueInfo(0, 0, 0,
                Double.NaN, 0, slots, 0, 0, 0, 0, 0, 0);
        Snapshot.Gpu[] gpus = pcie
                ? new Snapshot.Gpu[] {new Snapshot.Gpu(0, "gpu-0", 0, 0, 0,
                        0, 0, 0, Double.NaN, Double.NaN, true)}
                : new Snapshot.Gpu[0];
        return new Snapshot(0.0, "test", false, engine, null, null,
                "probe", null, new Snapshot.Slot[0],
                new Snapshot.RequestRow[0], queue, null,
                new Snapshot.Totals(0, 0, 0),
                new Snapshot.RecentEntry[0], null,
                new Snapshot.MonitorDevice[0],
                new Snapshot.Cpu(0, 0, 0, new float[0], Double.NaN),
                gpus,
                new Snapshot.Mem(0, 0, 0, Double.NaN, Double.NaN),
                new Snapshot.Disk(0, 0, 0, null, null),
                new Snapshot.Net(0, 0), new Snapshot.Procs(null, 0),
                new Snapshot.ComfyProgress("idle", null, "down",
                        Double.NaN));
    }

    // --------------------------------------------- Huawei band (the bug)

    /**
     * The Huawei grid (1440x675 view, u = 1.125): viewW = 1440 sits in
     * the old web band (1200, 1599], which stacked the four charts 2×2
     * — the reported bug. The base rule now applies: four columns on
     * ONE row. Hand-computed chain: u = min(1440/1024, 675/600) =
     * 1.125, pad = innerPad = 10.125, opW = 1419.75, innerW = 1399.5,
     * gap = 11.25 → cellW = (1399.5 − 3·11.25)/4 = 341.4375 (the old
     * two-column cell was 694.125). plotH stays fixed at 68·1.125 =
     * 76.5 while the 9/16 cap of the narrowed cell is 192.06 — the
     * plot sits at ~40 % of the cap (2.5× margin), the 16:9 rule holds.
     */
    @Test
    public void huaweiBandRendersOneRow() {
        Layout L = new Layout(1440, 675);
        assertEquals(1.125f, L.u, EPS);
        assertEquals(1399.5f, L.innerW, EPS);   // fixture sanity
        SpeedPanel p = laidFour(L);

        // four columns, one chart each — the old band gave [0,1,0,1]
        assertEquals(0, p.spChartCol[0]);
        assertEquals(1, p.spChartCol[1]);
        assertEquals(2, p.spChartCol[2]);
        assertEquals(3, p.spChartCol[3]);
        // ONE row: every visible chart shares the row's plot band
        assertEquals(p.spPlotY[0], p.spPlotY[1], EPS);
        assertEquals(p.spPlotY[0], p.spPlotY[2], EPS);
        assertEquals(p.spPlotY[0], p.spPlotY[3], EPS);

        // the cell width is the four-column formula (341.4375), not the
        // old two-column one (694.125)
        assertEquals(341.4375f, p.spChartCellW, EPS);
        assertEquals(L.cellW(4), p.spChartCellW, EPS);
        // the fixed plot height and the 16:9 margin on it
        assertEquals(76.5f, p.spPlotH[0], EPS);
        assertTrue("16:9 cap holds on the narrowed cells",
                p.spPlotH[0] <= RATIO_9_16 * p.spChartCellW);
    }

    // ------------------------------------------- band edges (the fix)

    /**
     * The old band opened strictly inside (1200, 1599]. 1200 already
     * rendered the base four before the fix (the band condition read
     * viewW > 1200); 1201 and 1599 now join the base four; 1600 was
     * always four (unchanged upper edge).
     */
    @Test
    public void bandBoundariesMatchTheBaseRule() {
        assertFourColsOneRow(new Layout(1200, 675));
        assertFourColsOneRow(new Layout(1201, 675));
        assertFourColsOneRow(new Layout(1599, 675));
        assertFourColsOneRow(new Layout(1600, 675));
    }

    // --------------------------------------- narrow fallback + 901 edge

    /**
     * The ≤ 900 px two-column fallback is unchanged: at exactly 900 the
     * four charts still stack 2×2 (the web max-width: 900 rule), and at
     * 901 the base four return — the narrowest four-column grid, where
     * the 16:9 margin is tightest (cellW 210.73, plotH 59.83, cap
     * 118.54 — still ~2× margin).
     */
    @Test
    public void narrowBoundaryUnchanged() {
        // 900x600: two columns, two rows
        Layout narrow = new Layout(900, 600);
        SpeedPanel p = laidFour(narrow);
        assertEquals(0, p.spChartCol[0]);
        assertEquals(1, p.spChartCol[1]);
        assertEquals(0, p.spChartCol[2]);
        assertEquals(1, p.spChartCol[3]);
        // two rows: the second row's plots sit below the first
        assertEquals(p.spPlotY[0], p.spPlotY[1], EPS);
        assertTrue("row two sits below row one", p.spPlotY[2] > p.spPlotY[0]);
        assertEquals(p.spPlotY[2], p.spPlotY[3], EPS);
        assertEquals(narrow.cellW(2), p.spChartCellW, EPS);

        // 901x600: base four again, tightest 16:9 margin of the fleet
        Layout wide = new Layout(901, 600);
        SpeedPanel w = laidFour(wide);
        assertEquals(0, w.spChartCol[0]);
        assertEquals(3, w.spChartCol[3]);
        assertEquals(w.spPlotY[0], w.spPlotY[3], EPS);
        assertEquals(210.7319f, w.spChartCellW, EPS);
        assertEquals(59.832f, w.spPlotH[0], EPS);
        assertTrue("16:9 cap holds on the narrowest four-column grid",
                w.spPlotH[0] <= RATIO_9_16 * w.spChartCellW);
    }

    // ---------------------------------- fleet identity outside the band

    /**
     * Byte-identity pins: the POCO (1600x675, viewW = 1600 > 1599) and
     * the tablet class (1024x600, viewW = 1024) rendered the base four
     * before the fix too — the changed mediaCols expression is the only
     * input that moved, identical column counts mean identical layout
     * output. Their cell/plot numbers are pinned so any future drift in
     * the shared chain shows up here.
     */
    @Test
    public void fleetWidthsOutsideTheBandUnchanged() {
        // POCO: cellW 381.4375, plotH 76.5 — exactly as before
        Layout poco = new Layout(1600, 675);
        SpeedPanel pp = laidFour(poco);
        assertEquals(0, pp.spChartCol[0]);
        assertEquals(3, pp.spChartCol[3]);
        assertEquals(pp.spPlotY[0], pp.spPlotY[3], EPS);
        assertEquals(381.4375f, pp.spChartCellW, EPS);
        assertEquals(76.5f, pp.spPlotH[0], EPS);

        // tablet class (SM-T210 landscape): cellW 239.5, plotH 68
        Layout tab = new Layout(1024, 600);
        SpeedPanel tp = laidFour(tab);
        assertEquals(0, tp.spChartCol[0]);
        assertEquals(3, tp.spChartCol[3]);
        assertEquals(tp.spPlotY[0], tp.spPlotY[3], EPS);
        assertEquals(239.5f, tp.spChartCellW, EPS);
        assertEquals(68f, tp.spPlotH[0], EPS);
    }

    // ------------------------------------------ chart-count variants

    /**
     * The shape variants stay on one row above 900 px: the solo engine
     * hides the active chart (three charts: answer/prefill/pcie), a
     * card without PCIe throughput counters hides the fourth chart, and
     * both hidden together leave two side by side. The mapping follows
     * the visible order (web DOM order: answer, prefill, active, pcie),
     * so the hidden slot stays -1 and the visible charts keep one row.
     */
    @Test
    public void chartCountVariantsStayOnOneRow() {
        Layout L = new Layout(1440, 675);

        // solo engine WITH pcie counters: answer/prefill/pcie, one row
        // (the old band stacked this 2+1 as well)
        SpeedPanel solo = panel(L);
        laid(solo, L, snapshot(1, true));
        assertEquals(0, solo.spChartCol[0]);
        assertEquals(1, solo.spChartCol[1]);
        assertEquals(-1, solo.spChartCol[2]);   // active hidden on solo
        assertEquals(2, solo.spChartCol[3]);    // pcie takes the third cell
        assertEquals(solo.spPlotY[0], solo.spPlotY[1], EPS);
        assertEquals(solo.spPlotY[0], solo.spPlotY[3], EPS);
        assertEquals(459f, solo.spChartCellW, EPS);   // (1399.5-22.5)/3

        // multi WITHOUT pcie counters: answer/prefill/active, one row
        SpeedPanel noPcie = panel(L);
        laid(noPcie, L, snapshot(4, false));
        assertEquals(0, noPcie.spChartCol[0]);
        assertEquals(1, noPcie.spChartCol[1]);
        assertEquals(2, noPcie.spChartCol[2]);
        assertEquals(-1, noPcie.spChartCol[3]);
        assertEquals(noPcie.spPlotY[0], noPcie.spPlotY[2], EPS);

        // solo WITHOUT pcie counters: two charts side by side (one row
        // at every width — the two-column fallback maps them alike)
        SpeedPanel duo = panel(L);
        laid(duo, L, snapshot(1, false));
        assertEquals(0, duo.spChartCol[0]);
        assertEquals(1, duo.spChartCol[1]);
        assertEquals(-1, duo.spChartCol[2]);
        assertEquals(-1, duo.spChartCol[3]);
        assertEquals(duo.spPlotY[0], duo.spPlotY[1], EPS);
    }
}
