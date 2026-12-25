package org.rigweb.kiosk.ui.dash;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.rigweb.kiosk.net.Snapshot;

/**
 * computeGrid geometry regression (acceptance P3-1): the two-height GPU
 * row must compare the available height against the WHOLE card stack
 * (rows * stackMin + (rows - 1) * cg), not one card's minimum — with
 * rows >= 2 the old compare squeezed the cards instead of scrolling
 * (4 GPUs at 1024x600: the share sat between the one-card floor and the
 * two-card stack total). The 2-GPU branches must stay bit-identical:
 * landscape has rows = 1 (the predicate is the same float expression as
 * before) and the tablet portrait stack still fits its share.
 *
 * The tests drive the real computeGrid with the layout numbers
 * MonitorView.computeLayout derives per viewport (mirrored in Layout
 * below); the draw-path references stay null — the layout method touches
 * none of them — and every expected number is an exact float (delta 0).
 */
public class GpuPanelTest {

    /** The readable floor of one GPU plot (== GpuPanel.GPU_PLOT_MIN). */
    private static final float PLOT_MIN = 44f;

    // ------------------------------------------------------------ fixtures

    /** The layout numbers MonitorView.computeLayout derives for a
     *  viewport: typography floors, banner off, SHOW_ROW3 off, the CPU bar
     *  + speed card stack with the GPU row filling the rest. */
    private static final class Layout {
        final float mainW;
        final float gap;
        final float pad;
        final float innerPad;
        final float fLabel;
        final float fTiny;
        final float fLegend;
        final float fBadge;
        final float u;
        final float chartLegPad;
        final float axisGutterW;
        final float cardR;
        final float borderW;
        final boolean portrait;
        final float row2Y;
        final float row2HAvail;

        Layout(int w, int h) {
            float u0 = Math.min(w / 1024f, h / 600f);
            if (u0 < 0.4f) {
                u0 = 0.4f;
            }
            u = u0;
            fTiny = Math.max(12f, 12f * u);
            fLabel = Math.max(15f, 14.5f * u);
            fBadge = Math.max(12f, 12.5f * u);
            fLegend = Math.max(13f, 13.5f * u);
            pad = Math.max(5f, 9f * u);
            gap = Math.max(4f, 7f * u);
            innerPad = Math.max(5f, 9f * u);
            cardR = Math.max(6f, 14f * u);
            borderW = Math.max(1f, u);
            chartLegPad = fTiny + Math.max(1f, 2f * u);
            axisGutterW = Math.max(30f, 38f * u);
            portrait = h > w;
            // [banner off][CPU bar][speed][GPUs]; no footer strip reserved
            float mainY = pad;
            float mainH = (h - pad) - mainY;
            float cpuH = Math.max(20f, 26f * u);
            float availH = mainH - cpuH - gap;
            float row1Y = mainY + cpuH + gap;
            float row1H = availH * (portrait ? 0.52f : 0.60f);
            row2Y = row1Y + row1H + gap;
            row2HAvail = availH - row1H - gap;
            mainW = w - 2 * pad;
        }

        float run(GpuPanel panel) {
            return panel.computeGrid(mainW, gap, pad, innerPad, fLabel,
                    fTiny, fLegend, fBadge, u, chartLegPad, axisGutterW,
                    portrait, row2Y, row2HAvail, cardR, borderW);
        }

        /** The ONE-card readable floor (the stack formula is unchanged by
         *  P3-1; only the comparison became rows-aware). Same expression
         *  order as computeGrid, so the result is bit-identical. */
        float stackMin() {
            float headOff = innerPad + fLabel * 0.85f;
            float badgeBot = headOff - fLabel * 0.30f + fBadge * 0.875f;
            float bodyTopOff = badgeBot + Math.max(4f, 6f * u);
            float legendH = fLegend + Math.max(2f, 3f * u);
            float gapG = Math.max(4f, 6f * u);
            float bottomPad = Math.max(innerPad, chartLegPad);
            return bodyTopOff + 2f * (legendH + chartLegPad + PLOT_MIN)
                    + gapG + bottomPad;
        }

        /** The pre-fix compact predicate (one-card floor). */
        boolean oldCompact() {
            return row2HAvail < stackMin();
        }

        /** The post-fix compact predicate (whole stack total). */
        boolean newCompact(int rows) {
            return row2HAvail < rows * stackMin() + (rows - 1) * gap;
        }
    }

    /** A panel wired for the layout path only: the draw-path references
     *  (rings, series paths, layers, the fill LUTs) stay null —
     *  computeGrid and the onSnapshot selection path touch none of
     *  them. */
    private static GpuPanel panel(int gpuCount) {
        GpuPanel panel = new GpuPanel(new GpuPanel.Inputs(
                null, null, null, null, null, null, null, null, null,
                null, null, null, new DashState(),
                new GpuPanel.Strings()));
        panel.onSnapshot(snapshot(gpuCount), new HostStub());
        return panel;
    }

    /** A hand-built snapshot with gpuCount cards and no topology filter
     *  (all visible); only the fields onSnapshot reads are populated. */
    private static Snapshot snapshot(int gpuCount) {
        Snapshot.Gpu[] gpus = new Snapshot.Gpu[gpuCount];
        for (int i = 0; i < gpuCount; i++) {
            gpus[i] = new Snapshot.Gpu(i, "GPU " + i, 50.0, 1000L, 2000L,
                    60.0, 100.0, 250, 10.0, 5.0, true);
        }
        Snapshot.Engine engine = new Snapshot.Engine(true, true, null, null,
                "loaded", 0, 0, null);
        Snapshot.QueueInfo queue = new Snapshot.QueueInfo(0, 0, 0,
                Double.NaN, 0, 0, 0, 0, 0, 0, 0, 0);
        return new Snapshot(0.0, "test", false, engine, null, null, null,
                null, new Snapshot.Slot[0], new Snapshot.RequestRow[0],
                queue, null, new Snapshot.Totals(0, 0, 0),
                new Snapshot.RecentEntry[0], null,
                new Snapshot.MonitorDevice[0],
                new Snapshot.Cpu(0, 0, 0, new float[0], Double.NaN),
                gpus,
                new Snapshot.Mem(0, 0, 0, Double.NaN, Double.NaN),
                new Snapshot.Disk(0, 0, 0, null, null),
                new Snapshot.Net(0, 0),
                new Snapshot.Procs(null, 0),
                new Snapshot.ComfyProgress("idle", null, "down",
                        Double.NaN));
    }

    /** The GpuHost surface the layout path may touch (onSnapshot calls
     *  setRow2H / invalidateChartLayers); the draw services must never
     *  run in a geometry test. */
    private static final class HostStub implements GpuHost {
        float lastRow2H;

        @Override
        public void invalidateChartLayers(boolean geometry) {
        }

        @Override
        public boolean layersDirty() {
            return false;
        }

        @Override
        public boolean rectVisible(float y, float h) {
            return true;
        }

        @Override
        public int fillCyan() {
            return 0;
        }

        @Override
        public void setRow2H(float row2H) {
            lastRow2H = row2H;
        }

        @Override
        public void drawLegendChip(android.graphics.Canvas canvas,
                float x, float yTop, int color, String label, double value,
                int decimals, float font) {
            throw new AssertionError("draw path in a geometry test");
        }

        @Override
        public void drawCardHead(android.graphics.Canvas canvas,
                float cardX, float cardW, float headY, CharSequence title,
                CharSequence badge, int tone) {
            throw new AssertionError("draw path in a geometry test");
        }

        @Override
        public void blitChromeLayer(android.graphics.Canvas canvas,
                ChartLayer[] arr, int slot, float x, float y, float w,
                float h, float plotX, float plotY, float plotW, float plotH,
                double yMin, double yMax, float font, boolean frame) {
            throw new AssertionError("draw path in a geometry test");
        }

        @Override
        public void blitRampSeries(android.graphics.Canvas canvas,
                ChartLayer[] arr, int slot, float plotX, float plotY,
                float plotW, float plotH, float pxPerSec, RampLine ramp,
                int[] lut, int[] fillLut) {
            throw new AssertionError("draw path in a geometry test");
        }

        @Override
        public void blitPlainSeries(android.graphics.Canvas canvas,
                ChartLayer[] arr, int slot, float plotX, float plotY,
                float plotW, float plotH, float pxPerSec,
                android.graphics.Path fill, android.graphics.Path line,
                int fillCol, int lineCol, android.graphics.Path mean,
                int meanCol) {
            throw new AssertionError("draw path in a geometry test");
        }
    }

    // ------------------------------------------------------------- tests

    /** P3-1 regression: 4 GPUs at 1024x600 landscape (rows = 2). The
     *  available share sits between the one-card floor and the two-card
     *  stack total — the old predicate missed that band and squeezed the
     *  cards with no scroll (scrollMax = 0). The rows-aware predicate
     *  must take the compact branch: every card at the readable floor and
     *  the excess over the share becoming the scrollable content. */
    @Test
    public void fourGpuLandscape1024x600ScrollsInsteadOfSqueezing() {
        Layout f = new Layout(1024, 600);
        // the fixture sits exactly in the P3-1 band: the one-card floor
        // fits (old predicate false), the two-card stack total does not
        assertFalse("old predicate must miss the band", f.oldCompact());
        assertTrue(f.newCompact(2));

        GpuPanel panel = panel(4);
        float ret = f.run(panel);
        assertTrue("compact branch", panel.gridCompact());
        assertEquals("card height at the readable floor", f.stackMin(),
                panel.gridKH(), 0f);
        float natural = 2 * f.stackMin() + (2 - 1) * f.gap;
        assertEquals("content height = the full two-card stack", natural,
                ret, 0f);
        assertTrue("the excess over the share is the scroll (scrollMax>0)",
                ret > f.row2HAvail);
        assertEquals("plots at the floor", PLOT_MIN, panel.plotHUtil(), 0f);
        assertEquals("plots at the floor", PLOT_MIN, panel.plotHTemp(), 0f);
    }

    /** 2-GPU landscape (rows = 1): rows * stackMin + (rows - 1) * cg is
     *  the same float expression as the old stackMin compare, so the
     *  branch choice AND the whole geometry stay bit-identical. */
    @Test
    public void twoGpuLandscapeGeometryBitIdentical() {
        assertTwoGpuBitIdentical(new Layout(1024, 600));
        assertTwoGpuBitIdentical(new Layout(800, 480));
    }

    /** 2-GPU tablet portrait (rows = 2): the stack total still fits the
     *  share, so both predicates stay false and the non-compact geometry
     *  (untouched by the fix) runs bit-identical. */
    @Test
    public void twoGpuTabletGeometryBitIdentical() {
        assertTwoGpuBitIdentical(new Layout(600, 1024));
    }

    /** 4 GPUs at 800x480 (the fixture that already scrolled correctly):
     *  the old predicate compacted there; the widened predicate keeps the
     *  same branch and the same numbers. */
    @Test
    public void fourGpuLandscape800x480CompactUnchanged() {
        Layout f = new Layout(800, 480);
        assertTrue("old predicate already compacted", f.oldCompact());
        assertTrue(f.newCompact(2));

        GpuPanel panel = panel(4);
        float ret = f.run(panel);
        assertTrue(panel.gridCompact());
        assertEquals(2 * f.stackMin() + (2 - 1) * f.gap, ret, 0f);
        assertEquals(f.stackMin(), panel.gridKH(), 0f);
        assertEquals(PLOT_MIN, panel.plotHUtil(), 0f);
        assertEquals(PLOT_MIN, panel.plotHTemp(), 0f);
    }

    /** The same latent squeeze existed on the portrait tablet with 4 GPUs
     *  (rows = 4): the widened predicate compacts there too. */
    @Test
    public void fourGpuTabletPortraitAlsoCompacts() {
        Layout f = new Layout(600, 1024);
        assertFalse("old predicate missed the tablet band too",
                f.oldCompact());
        assertTrue(f.newCompact(4));

        GpuPanel panel = panel(4);
        float ret = f.run(panel);
        assertTrue(panel.gridCompact());
        assertEquals(4 * f.stackMin() + (4 - 1) * f.gap, ret, 0f);
        assertTrue("the excess over the share is the scroll",
                ret > f.row2HAvail);
    }

    /** The 2-GPU fixtures must run the SAME branch as the pre-fix code
     *  (the predicate may not move) and produce the bit-identical
     *  geometry of that branch. */
    private static void assertTwoGpuBitIdentical(Layout f) {
        int rows = f.portrait ? 2 : 1;   // 2 cards: one column in portrait
        float stackMin = f.stackMin();
        boolean oldCompact = f.oldCompact();
        assertEquals("the branch choice must not move (2-GPU)",
                oldCompact, f.newCompact(rows));

        GpuPanel panel = panel(2);
        float ret = f.run(panel);
        assertEquals(oldCompact, panel.gridCompact());
        if (oldCompact) {
            // 800x480: the compact branch (unchanged formulas)
            assertEquals(rows * stackMin + (rows - 1) * f.gap, ret, 0f);
            assertEquals(stackMin, panel.gridKH(), 0f);
            assertEquals(PLOT_MIN, panel.plotHUtil(), 0f);
            assertEquals(PLOT_MIN, panel.plotHTemp(), 0f);
        } else {
            // 1024x600 / tablet: the proportional share fits
            assertEquals(f.row2HAvail, ret, 0f);
            float kh = (f.row2HAvail - (rows - 1) * f.gap) / rows;
            assertEquals(kh, panel.gridKH(), 0f);
            // non-compact plot heights (the branch formulas are unchanged
            // by P3-1; the temp reserve below is the E-4 3.2 fix: -0.6 em
            // keeps the bottom tick's ink off the card trim)
            float headOff = f.innerPad + f.fLabel * 0.85f;
            float badgeBot = headOff - f.fLabel * 0.30f + f.fBadge * 0.875f;
            float bodyTopOff = badgeBot + Math.max(4f, 6f * f.u);
            float legendH = f.fLegend + Math.max(2f, 3f * f.u);
            float gapG = Math.max(4f, 6f * f.u);
            float bodyH = kh - bodyTopOff - f.innerPad;
            float utilH = bodyH * 0.52f;
            float row2H = bodyH - utilH - gapG;
            assertEquals(Math.max(16f, utilH - legendH - 2f * f.chartLegPad),
                    panel.plotHUtil(), 0f);
            assertEquals(Math.max(16f, row2H - legendH - f.chartLegPad
                            - 0.6f * f.fTiny),
                    panel.plotHTemp(), 0f);
        }
    }
}
