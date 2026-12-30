package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.HashMap;

import android.graphics.Paint;
import android.graphics.Typeface;
import org.rigweb.android.common.Draw;

/**
 * Geometry regression for the Stats screen (StatsView.layout): the
 * canonical unit u = max(0.4, min(w/1024, h/600)) and the typography
 * floors drive every number, the toolbar chips resolve through the
 * WidthPaint stub (the PopupPanels pattern — digits 0.62, spaces 0.30,
 * other glyphs 0.50 em; the stub's zero font metrics make Draw.chipH
 * deterministic too) and the card stack + scroll range follow the row
 * count. Three grids are pinned:
 *
 * <ul>
 * <li>the reference tablet (1024x600, u = 1) — the identity numbers,
 *     pinned never edited;</li>
 * <li>a 720x1280 phone — the floors bind (fTiny 12, fLabel 15, plotH
 *     110, rowH 24, gutter 30) exactly like the dashboard's;</li>
 * <li>200x800 — the chip groups WRAP instead of clipping (every chip
 *     stays tappable), and 320x480 — the u floor (0.4).</li>
 * </ul>
 *
 * <p>Plus the value-label cache seam (K1/K6): the unconditional reset
 * above the column threshold (a wider snapshot never inherits the
 * previous window's labels) and the per-card unit formulas (counts /
 * rubles / Wh; the rubles and Wh labels mirror the web's per-chart
 * fmt, the counts keep the kiosk's grouped convention — see the
 * buildValueLabels javadoc).
 *
 * <p>Plus the speed join key seam (K15): the nullish model_raw ??
 * model rule the unnamed rows depend on.
 */
public class StatsViewTest {

    private static final float EPS = 0.01f;

    /** The WidthPaint stub of PopupPanelsTest/MonitorViewGeometryTest:
     *  length-proportional widths scaled by the current text size. */
    private static final class WidthPaint extends Paint {
        private float size;

        @Override
        public Typeface setTypeface(Typeface tf) {
            return tf;
        }

        @Override
        public void setTextSize(float size) {
            this.size = size;
        }

        @Override
        public float measureText(CharSequence text, int start, int end) {
            float w = 0f;
            for (int i = start; i < end; i++) {
                char c = text.charAt(i);
                if (c >= '0' && c <= '9') {
                    w += 0.62f;
                } else if (c == ' ') {
                    w += 0.30f;
                } else {
                    w += 0.50f;
                }
            }
            return w * size;
        }

        @Override
        public float measureText(String text, int start, int end) {
            return measureText((CharSequence) text, start, end);
        }
    }

    /** The EN chip labels at the reference grid (fTiny = 12 px): the
     *  stub measures 0.50 em per letter, 0.30 per space. */
    private static final String[] CHIPS =
            {"Day", "Week", "Month", "All", "Cumulative", "Reused"};
    private static final String[] CHIPS_BACK =
            {"Day", "Week", "Month", "All", "\u2190 Back",
                    "Cumulative", "Reused"};

    // ------------------------------------------------- reference tablet

    /**
     * 1024x600, u = 1: every number is the canonical formula at u = 1
     * (pad 9, gap 7, fTiny 12, fLabel 15, plotH 130, rowH 26, gutter
     * 38). The toolbar is two single-row chip groups; the stub chip
     * heights collapse to 2 x (padV + border) = 14 (zero font metrics).
     */
    @Test
    public void tabletReferenceGridIdentity() {
        StatsView.Geom g = StatsView.layout(1024, 600,
                new StatsView.Geom(), 0, new WidthPaint(), CHIPS, false);

        assertEquals(1.0f, g.u, EPS);
        assertEquals(12f, g.fTiny, EPS);
        assertEquals(15f, g.fLabel, EPS);
        assertEquals(1f, g.borderW, EPS);
        assertEquals(9f, g.pad, EPS);
        assertEquals(7f, g.gap, EPS);
        assertEquals(14f, g.cardR, EPS);
        assertEquals(9f, g.innerPad, EPS);

        // toolbar: chips 38/44/50/38 (periods) + 80/56 (toggles)
        assertEquals(6, g.nChips);
        assertEquals(1, g.rowsA);
        assertEquals(1, g.rowsB);
        assertEquals(14f, g.chipH, EPS);       // 2 x (6 + 1), stub metrics
        assertArrayEquals(new float[]{38f, 44f, 50f, 38f, 80f, 56f},
                g.chipW, EPS);
        assertArrayEquals(new float[]{9f, 53f, 103f, 159f, 9f, 95f},
                g.chipX, EPS);
        assertArrayEquals(new float[]{9f, 9f, 9f, 9f, 36f, 36f},
                g.chipY, EPS);
        assertEquals(53f, g.toolbarH, EPS);    // 9+14+7+14+9
        assertEquals(60f, g.contentTop, EPS);

        // chart card: 2x9 + 21 + 2x15 + 130 + 16 + 18 + 18
        assertEquals(21f, g.titleH, EPS);
        assertEquals(15f, g.statRowH, EPS);
        assertEquals(130f, g.plotH, EPS);
        assertEquals(16f, g.xAxisH, EPS);
        assertEquals(18f, g.legendH, EPS);
        assertEquals(18f, g.readoutH, EPS);
        assertEquals(38f, g.axisGutterW, EPS);
        assertEquals(251f, g.chartCardH, EPS);

        // table (0 rows keep one slot) + prices strip
        assertEquals(18f, g.tableHeaderH, EPS);
        assertEquals(26f, g.rowH, EPS);
        assertEquals(83f, g.tableCardH, EPS);  // 18+21+18+26
        assertEquals(18f, g.priceH, EPS);

        // the stack: three chart cards, the table, the prices strip
        assertArrayEquals(new float[]{60f, 318f, 576f, 834f},
                g.cardY, EPS);
        assertEquals(924f, g.pricesY, EPS);    // 834+83+7
        assertEquals(951f, g.contentH, EPS);   // 924+18+9
        assertEquals(351f, g.scrollMax, EPS);  // 951-600
    }

    /** The table card grows with the rows; the scroll range follows
     *  (12 rows = the server's top-12 cap). */
    @Test
    public void tableRowsGrowTheCardAndTheScroll() {
        StatsView.Geom g = StatsView.layout(1024, 600,
                new StatsView.Geom(), 12, new WidthPaint(), CHIPS, false);

        assertEquals(18f + 21f + 18f + 12 * 26f, g.tableCardH, EPS);
        assertEquals(834f + g.tableCardH + 7f, g.pricesY, EPS);
        assertEquals(g.pricesY + 18f + 9f, g.contentH, EPS);
        assertEquals(g.contentH - 600f, g.scrollMax, EPS);
    }

    /** The «← Назад» chip inserts after the period group while
     *  drilled: 7 chips, the toggles shift one slot right, the toolbar
     *  keeps its height (both groups stay single-row on the tablet). */
    @Test
    public void backChipInsertsWhileDrilled() {
        StatsView.Geom g = StatsView.layout(1024, 600,
                new StatsView.Geom(), 0, new WidthPaint(), CHIPS_BACK,
                true);

        assertEquals(7, g.nChips);
        // both groups stay single-row on the tablet
        assertEquals(1, g.rowsA);
        assertEquals(1, g.rowsB);
        // «← Back» = 0.5 + 0.3 + 4x0.5 = 2.8 em x 12 = 33.6 + 20
        assertEquals(53.6f, g.chipW[4], EPS);
        assertEquals(203f, g.chipX[4], EPS);   // 159+38+6
        // the toggles ride at the group-B slots (indices 5/6)
        assertEquals(80f, g.chipW[5], EPS);
        assertEquals(56f, g.chipW[6], EPS);
        assertEquals(9f, g.chipX[5], EPS);
        assertEquals(95f, g.chipX[6], EPS);
        assertEquals(53f, g.toolbarH, EPS);
    }

    // ------------------------------------------------------ phone floors

    /** 720x1280: u = 0.703 — the typography/plot floors bind exactly
     *  like the dashboard's (fTiny 12, fLabel 15, plotH 110, rowH 24,
     *  gutter 30); the chips stay one row each. */
    @Test
    public void phoneGridFloorsBind() {
        StatsView.Geom g = StatsView.layout(720, 1280,
                new StatsView.Geom(), 0, new WidthPaint(), CHIPS, false);

        assertEquals(720 / 1024f, g.u, EPS);
        assertEquals(12f, g.fTiny, EPS);
        assertEquals(15f, g.fLabel, EPS);
        assertEquals(110f, g.plotH, EPS);
        assertEquals(24f, g.rowH, EPS);
        assertEquals(30f, g.axisGutterW, EPS);
        assertTrue("pad above its floor", g.pad > 5f);
        assertEquals(1, g.rowsA);
        assertEquals(1, g.rowsB);
    }

    /** 320x480: the u floor (0.4) binds — the smallest legal canvas
     *  still resolves a complete, tappable screen. */
    @Test
    public void tinyGridUsesTheUFloor() {
        StatsView.Geom g = StatsView.layout(320, 480,
                new StatsView.Geom(), 12, new WidthPaint(), CHIPS, false);

        assertEquals(0.4f, g.u, EPS);
        assertEquals(12f, g.fTiny, EPS);
        assertEquals(15f, g.fLabel, EPS);
        assertEquals(6f, g.cardR, EPS);        // max(6, 14x0.4)
        assertEquals(5f, g.innerPad, EPS);     // max(5, 9x0.4)
        assertEquals(110f, g.plotH, EPS);
        assertEquals(24f, g.rowH, EPS);
        // 1 row per group, toolbar 34 = 5+10+4+10+5
        assertEquals(1, g.rowsA);
        assertEquals(1, g.rowsB);
        assertEquals(34f, g.toolbarH, EPS);
        assertEquals(38f, g.contentTop, EPS);
        // chart card: 10 + 19 + 2x14 + 110 + 15 + 16 + 16
        assertEquals(214f, g.chartCardH, EPS);
        // table with 12 rows: 10+19+16+288
        assertEquals(333f, g.tableCardH, EPS);
        // stack: 38 / 256 / 474 / 692; prices 1029; content 1050
        assertArrayEquals(new float[]{38f, 256f, 474f, 692f},
                g.cardY, EPS);
        assertEquals(1029f, g.pricesY, EPS);
        assertEquals(1050f, g.contentH, EPS);
        assertEquals(570f, g.scrollMax, EPS);
    }

    // --------------------------------------------------------- wrapping

    /** 200x800 with long labels: the period group WRAPS to two rows
     *  instead of clipping — the wrapped chip returns to the left
     *  margin, every chip stays inside the viewport, the toggle group
     *  stays one row below. */
    @Test
    public void narrowGridWrapsChipsInsteadOfClipping() {
        String[] labels = {"Day", "Weekend", "Month", "Everything",
                "Cumulative", "Reused tokens"};
        StatsView.Geom g = StatsView.layout(200, 800,
                new StatsView.Geom(), 0, new WidthPaint(), labels,
                false);

        assertEquals(0.4f, g.u, EPS);
        assertEquals(5f, g.pad, EPS);
        assertEquals(2, g.rowsA);      // Everything wrapped
        assertEquals(1, g.rowsB);
        assertEquals(5f, g.chipX[3], EPS);              // left margin
        assertEquals(19f, g.chipY[3], EPS);             // row 2 top
        assertEquals(37f, g.chipY[4], EPS);             // toggles below
        assertEquals(37f, g.chipY[5], EPS);
        // toolbar: 5 + 2x10 + 4 + 4 + 10 + 5
        assertEquals(48f, g.toolbarH, EPS);
        // every chip inside the viewport
        for (int i = 0; i < g.nChips; i++) {
            assertTrue("chip " + i + " left", g.chipX[i] >= g.pad - EPS);
            assertTrue("chip " + i + " right",
                    g.chipX[i] + g.chipW[i] <= 200f - g.pad + EPS);
        }
        // no horizontal overlap inside a row
        assertEquals(g.chipX[0] + g.chipW[0], g.chipX[1] - g.chipGap,
                EPS);
        assertEquals(g.chipX[1] + g.chipW[1], g.chipX[2] - g.chipGap,
                EPS);
        assertEquals(g.chipX[4] + g.chipW[4], g.chipX[5] - g.chipGap,
                EPS);
    }

    // ------------------------------------------------------ tall viewport

    /** A viewport taller than the content: no scroll (scrollMax 0). */
    @Test
    public void tallViewportDoesNotScroll() {
        StatsView.Geom g = StatsView.layout(1024, 2000,
                new StatsView.Geom(), 12, new WidthPaint(), CHIPS, false);
        assertEquals(0f, g.scrollMax, EPS);
        assertTrue(g.contentH <= 2000f);
    }

    // ------------------------------------------------------ pinch zoom

    /**
     * The zoom-aware scroll band (user feature 2026-12-28: «зум
     * свайпом как на странице страта»): at 1x it reduces to the
     * layout's scrollMax (the exact pre-zoom clamp); zooming in grows
     * the band because the visible slice is viewport / zoom content
     * px. Out-of-range and NaN zooms clamp defensively (the ZoomMath
     * regime).
     */
    @Test
    public void scrollBandMaxRidesTheZoom() {
        // the tablet reference grid: contentH 951, viewH 600
        assertEquals(351f, StatsView.scrollBandMax(951f, 600f, 1f), EPS);
        // 2x: the band is 300 content px -> range 651; 4x: 150 -> 801
        assertEquals(651f, StatsView.scrollBandMax(951f, 600f, 2f), EPS);
        assertEquals(801f, StatsView.scrollBandMax(951f, 600f, 4f), EPS);
        // content shorter than the viewport: nothing to scroll at 1x,
        // until the zoomed band drops below the content (600/4 = 150)
        assertEquals(0f, StatsView.scrollBandMax(300f, 600f, 1f), EPS);
        assertEquals(150f, StatsView.scrollBandMax(300f, 600f, 4f), EPS);
        // defensive clamps: sub-1x and NaN collapse to the 1x band,
        // above the ceiling the 4x band
        assertEquals(351f, StatsView.scrollBandMax(951f, 600f, 0.2f), EPS);
        assertEquals(351f,
                StatsView.scrollBandMax(951f, 600f, Float.NaN), EPS);
        assertEquals(801f, StatsView.scrollBandMax(951f, 600f, 9f), EPS);
    }

    /** The 1x parity pin: the runtime band equals the layout's
     *  scrollMax on every grid — the pre-zoom scroll, exactly. */
    @Test
    public void scrollBandAtOneXRidesTheLayoutScrollMax() {
        int[][] grids = {{1024, 600}, {720, 1280}, {320, 480},
                {2560, 1600}, {1440, 720}};
        for (int[] grid : grids) {
            String tag = grid[0] + "x" + grid[1];
            StatsView.Geom g = StatsView.layout(grid[0], grid[1],
                    new StatsView.Geom(), 12, new WidthPaint(), CHIPS,
                    false);
            assertEquals(tag, g.scrollMax,
                    StatsView.scrollBandMax(g.contentH, grid[1], 1f),
                    EPS);
        }
    }

    // --------------------------------------------------- stack invariants

    /** The structural invariants on every grid: cards stacked without
     *  overlap, contentTop = toolbarH + gap, scrollMax = max(0,
     *  contentH - h), the chart card height equals the sum of its
     *  parts (the readout row is RESERVED — selecting a bucket never
     *  moves the cards). */
    @Test
    public void stackInvariantsAcrossGrids() {
        int[][] grids = {{1024, 600}, {720, 1280}, {320, 480},
                {2560, 1600}, {1440, 720}};
        for (int[] grid : grids) {
            String tag = grid[0] + "x" + grid[1];
            StatsView.Geom g = StatsView.layout(grid[0], grid[1],
                    new StatsView.Geom(), 12, new WidthPaint(), CHIPS,
                    false);
            assertEquals(tag + " contentTop", g.toolbarH + g.gap,
                    g.contentTop, EPS);
            assertEquals(tag + " card1", g.cardY[0] + g.chartCardH
                    + g.gap, g.cardY[1], EPS);
            assertEquals(tag + " card2", g.cardY[1] + g.chartCardH
                    + g.gap, g.cardY[2], EPS);
            assertEquals(tag + " card3", g.cardY[2] + g.chartCardH
                    + g.gap, g.cardY[3], EPS);
            assertEquals(tag + " prices", g.cardY[3] + g.tableCardH
                    + g.gap, g.pricesY, EPS);
            assertEquals(tag + " contentH", g.pricesY + g.priceH
                    + g.pad, g.contentH, EPS);
            assertEquals(tag + " scrollMax",
                    Math.max(0f, g.contentH - grid[1]), g.scrollMax,
                    EPS);
            assertEquals(tag + " chartCardH parts",
                    2f * g.innerPad + g.titleH + 2f * g.statRowH
                            + g.plotH + g.xAxisH + g.legendH
                            + g.readoutH, g.chartCardH, EPS);
            // chips inside the viewport, no overlap within a row
            for (int i = 0; i < g.nChips; i++) {
                assertTrue(tag + " chip " + i + " inside",
                        g.chipX[i] >= -EPS
                                && g.chipX[i] + g.chipW[i]
                                <= grid[0] + EPS);
            }
        }
    }

    // ------------------------------------------------- value labels

    /**
     * The value-label cache below the threshold (K6): one row per card,
     * each cell formatted with the card's own unit formula — the cost
     * in rubles and the energy Wh scaled to kWh mirror the web's
     * per-chart fmt, the usage counts keep the kiosk's grouped
     * convention with space separators below the ladder (1000) — above
     * it every number shortens к/М/Г (user decision 2026-12-28). A
     * zero sum carries no label.
     */
    @Test
    public void valueLabelsFollowThePerCardFormula() {
        double[][] totals = new double[3][3];
        totals[0][0] = 1234;        // usage: above the ladder -> «1.2к»
        totals[1][0] = 150;         // cost: whole rubles + the sign
        totals[1][1] = 12.5;        // cost under 100: two decimals
        totals[2][0] = 1500;        // energy: the kWh ladder
        totals[2][2] = 5;           // energy: the Wh ladder
        String[][] cache = StatsView.buildValueLabels(3, totals,
                "Wh", "kWh");
        assertNotNull(cache);
        assertEquals(3, cache.length);
        assertEquals(3, cache[0].length);
        assertEquals("1.2\u043a", cache[0][0]);
        assertNull(cache[0][1]);            // zero sum: no label
        assertEquals("150 \u20bd", cache[1][0]);
        assertEquals("12.50 \u20bd", cache[1][1]);
        assertEquals("1.50 kWh", cache[2][0]);
        assertNull(cache[2][1]);
        assertEquals("5.0 Wh", cache[2][2]);
    }

    /**
     * The K1 regression pin: above the threshold the cache is NULL —
     * the reset is unconditional inside rebuild(), so a wider snapshot
     * (a drill-down into a day: 24 hourly columns after a 7-column
     * week) never draws the previous window's sums over its columns.
     * The boundary itself keeps the labels; an empty bucket set stays
     * valid.
     */
    @Test
    public void valueLabelsResetAboveTheThreshold() {
        assertNull(StatsView.buildValueLabels(15, new double[3][15],
                "Wh", "kWh"));
        assertNull(StatsView.buildValueLabels(24, new double[3][24],
                "Wh", "kWh"));
        String[][] at = StatsView.buildValueLabels(14,
                new double[3][14], "Wh", "kWh");
        assertNotNull(at);
        assertEquals(14, at[0].length);
        assertNotNull(StatsView.buildValueLabels(0, new double[3][0],
                "Wh", "kWh"));
    }

    /**
     * The compact ladder on the value labels (user decision
     * 2026-12-28): above 1000 every card shortens к/М/Г — the axis
     * labels used to run off the screen with grouped counters; the
     * rounding cascade and the energy kWh step ride StatsMath, the
     * labels only place it.
     */
    @Test
    public void valueLabelsShortenAboveTheLadder() {
        double[][] totals = new double[3][4];
        totals[0][0] = 1_234_567;   // usage: «1.2М»
        totals[0][1] = 999_999;     // usage: the cascade -> «1.0М»
        totals[0][2] = 999;         // usage: below -> grouped «999»
        totals[1][0] = 1_500_000;   // cost: «1.5М ₽»
        totals[2][0] = 2_500_000;   // energy: 2500 kWh -> «2.5к kWh»
        totals[2][1] = 999;         // energy: below the kWh step
        String[][] cache = StatsView.buildValueLabels(4, totals,
                "Wh", "kWh");
        assertNotNull(cache);
        assertEquals("1.2\u041c", cache[0][0]);
        assertEquals("1.0\u041c", cache[0][1]);
        assertEquals("999", cache[0][2]);
        assertNull(cache[0][3]);            // zero sum: no label
        assertEquals("1.5\u041c \u20bd", cache[1][0]);
        assertEquals("2.5\u043a kWh", cache[2][0]);
        assertEquals("999 Wh", cache[2][1]);
    }

    /**
     * The measured axis gutter (user report 2026-12-28): the floor
     * stands while the labels are absent; a wide label widens it by
     * the drawn right gap plus the left margin. The WidthPaint stub:
     * 0.62 em per digit, 0.30 per space, 0.50 per other letter.
     */
    @Test
    public void axisGutterFitWidensToTheLabels() {
        WidthPaint p = new WidthPaint();
        p.setTextSize(12f);   // fTiny at the reference grid
        // «1.2М ₽» = (0.62+0.5+0.62+0.5+0.3+0.5) em = 3.04 -> 36.48 px;
        // u = 1 adds the drawn gap 4 + the left margin 3
        String[][] labels = new String[][]{{"1.2\u041c \u20bd"}, null, null};
        String[][] units = new String[][]{{""}, null, null};
        assertEquals(43.48f, StatsView.axisGutterFit(p, labels, units,
                38f, 1f), EPS);
        // the floor path: no labels, no widening
        assertEquals(38f, StatsView.axisGutterFit(p, new String[3][],
                null, 38f, 1f), EPS);
        // the unit line counts on its own: «кВт·ч» = 2.5 em -> 30 px;
        // u = 0.4 (phone): the gaps are 3 + 2, the floor 30
        String[][] labels2 = new String[][]{{null}, null, null};
        String[][] units2 = new String[][]{{
                "\u043a\u0412\u0442\u00b7\u0447"}, null, null};
        assertEquals(35f, StatsView.axisGutterFit(p, labels2, units2,
                30f, 0.4f), EPS);
    }

    // ------------------------------------------------- speed join key

    /**
     * The K15 pin: the speeds join follows the web's nullish rule
     * (s.model_raw ?? s.model) — an EMPTY modelRaw is a valid key, so
     * the unnamed model (model_raw="" in BOTH arrays, display «—»)
     * joins on "" and keeps its speeds row; a named model is
     * unaffected (model == modelRaw); a null modelRaw falls back to
     * the display model.
     */
    @Test
    public void speedJoinKeyJoinsUnnamedModelsOnTheRawKey() {
        // unnamed: "" is a valid key — the display dash must not leak
        assertEquals("", StatsView.speedJoinKey("", "\u2014"));
        // the join end to end: the speeds row and the by_model row of
        // the unnamed model resolve to the SAME key — the lookup hits
        HashMap<String, String> speedBy = new HashMap<String, String>();
        speedBy.put(StatsView.speedJoinKey("", ""), "12.5");
        assertEquals("12.5",
                speedBy.get(StatsView.speedJoinKey("", "\u2014")));
        // named models are unaffected: model == modelRaw
        assertEquals("llama-3",
                StatsView.speedJoinKey("llama-3", "llama-3"));
        // a null modelRaw falls back to the display model
        assertEquals("\u2014", StatsView.speedJoinKey(null, "\u2014"));
        assertEquals("llama-3",
                StatsView.speedJoinKey(null, "llama-3"));
    }
}
