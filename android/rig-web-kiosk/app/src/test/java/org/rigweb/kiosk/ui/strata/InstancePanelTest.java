package org.rigweb.kiosk.ui.strata;

import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.android.common.Draw;
import org.rigweb.kiosk.ui.Geometry;

import android.graphics.Paint;
import android.graphics.Typeface;

/**
 * Geometry regression for the «Инстанс · модель» stat columns (wave E,
 * caps-fix / InstancePanel collision): the row-2 token counts are the
 * widest values on the card, but columns 1 and 2 sized to their labels
 * only — the FAKE-data output count «71 915 687 585» ran into the
 * boot-time column. computeColumns now measures each row-2 value into
 * its column; the test drives the real method and pins that.
 *
 * The android.jar in unit tests is stubbed (Paint cannot measure text),
 * so {@link WidthPaint} stands in for the real metrics with a documented,
 * monotone width model. The assertions are about WHICH strings the
 * measurement pulls into each column, not about exact pixels — the real
 * rendering is verified by the device crops. A pre-fix build drops the
 * value widths back out of the columns, so the inclusion assertions
 * below fail on it (they are discriminating, not tautological).
 */
public class InstancePanelTest {

    /**
     * Paint stub with a length-proportional width model: digits 0.62,
     * spaces 0.30, other glyphs 0.50 (per em). Monotone in length, and
     * digits wider than letters, so a 12-digit count clearly outwidths
     * its label — the inclusion assertions stay discriminating. The state
     * setters are no-ops (computeColumns only needs the widths).
     */
    private static final class WidthPaint extends Paint {
        @Override
        public Typeface setTypeface(Typeface tf) {
            return tf;
        }

        @Override
        public void setTextSize(float size) {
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
            return w;
        }

        @Override
        public float measureText(String text, int start, int end) {
            return measureText((CharSequence) text, start, end);
        }
    }

    // worst-case profile (FAKE data): a long model id, huge token counts
    private static final String LONG_MODEL =
            "qwen4-35b-a3b-ud-q6_k_xl-p14-256k-mfix";
    /** «71 915 687 585» — the output count from the sweep crops. */
    private static final long OUTPUT_TOKENS = 71915687585L;
    /** «987 654 321 098» — a 12-digit prompt count. */
    private static final long PROMPT_TOKENS = 987654321098L;
    private static final long REQUESTS = 123456789L;

    /** A panel wired for computeColumns only: the draw-path references
     *  (pCard / pBorder / chrome) stay null — computeColumns touches
     *  none of them. The strings are the ru dictionary values. */
    private InstancePanel newPanel(WidthPaint p) {
        Geometry geo = new Geometry();
        geo.u = 0.78f;                 // 800x480 landscape
        geo.fTiny = 12f;
        geo.fLabel = 15f;
        geo.pad = 7f;
        geo.innerPad = 7f;
        return new InstancePanel(null, null, p, new StringBuilder(), null,
                geo,
                "Инстанс · модель", "загружена", "модель не загружена",
                "неизвестно", "ID модели", "Контекст", "Слоты", "Групп",
                "Аптайм", "Запросов с загрузки", "Prompt токенов",
                "Output токенов", "Boot time", "Источник",
                "с", "д", "ч", "мин");
    }

    /** Worst-case snapshot: long model id, huge token counts, big request
     *  count. Only the fields computeColumns reads are populated. */
    private Snapshot snapshot() {
        Snapshot.Engine engine = new Snapshot.Engine(true, true, null,
                LONG_MODEL, "loaded", 131072, 8, null);
        Snapshot.Instance instance = new Snapshot.Instance("inst-1",
                "running", "srv", 1000.0, 5000.0);
        Snapshot.ModelInfo model = new Snapshot.ModelInfo(LONG_MODEL, true,
                true, 131072, 8);
        Snapshot.QueueInfo queue = new Snapshot.QueueInfo(0, 0, 0,
                Double.NaN, 0, 4, 0, 1, 0, 0, 0, 0);
        Snapshot.Totals totals = new Snapshot.Totals(PROMPT_TOKENS,
                REQUESTS, OUTPUT_TOKENS);
        return new Snapshot(0.0, "test", false, engine, instance, model,
                "probe", null, new Snapshot.Slot[0],
                new Snapshot.RequestRow[0], queue, null, totals,
                new Snapshot.RecentEntry[0], null,
                new Snapshot.MonitorDevice[0],
                new Snapshot.Cpu(0, 0, 0, new float[0], Double.NaN),
                new Snapshot.Gpu[0],
                new Snapshot.Mem(0, 0, 0, Double.NaN, Double.NaN),
                new Snapshot.Disk(0, 0, 0, null, null),
                new Snapshot.Net(0, 0), new Snapshot.Procs(null, 0),
                new Snapshot.ComfyProgress("idle", null, "down",
                        Double.NaN));
    }

    /** The width of a string under the stub model (what computeColumns
     *  measures with). */
    private static float width(WidthPaint p, String s) {
        return p.measureText(s, 0, s.length());
    }

    /** The formatted value computeColumns measures, via the real
     *  formatter (so the test tracks fmtCount, not a copy of it). */
    private static String formatted(long value) {
        StringBuilder sb = new StringBuilder();
        Draw.fmtCount(sb, value);
        return sb.toString();
    }

    /** Column 2 (output tokens) must reserve the width of the row-2 value:
     *  the FAKE-data collision was a 12-digit count reaching the boot-time
     *  column because column 2 sized to its label only. */
    @Test
    public void outputTokensValueSizesColumnTwo() {
        WidthPaint p = new WidthPaint();
        InstancePanel panel = newPanel(p);
        panel.setMetrics(12.87f);          // the facade's fStatValue at u=0.78
        panel.layout(0f, 786f);            // card width ~ 800 - 2*pad
        panel.computeColumns(snapshot());
        String outStr = formatted(OUTPUT_TOKENS);
        float outW = width(p, outStr);
        assertTrue("column 2 must be at least the output value wide",
                panel.col[1] >= outW);
        // discriminating: the value outwidths its label, so a build that
        // drops the value measurement back out fails the assertion above
        assertTrue("the output value must outwidth its label",
                outW > width(p, "Output токенов"));
    }

    /** Column 1 (prompt tokens) must reserve the width of the row-2 value
     *  (the same omission as column 2, one column to the left). */
    @Test
    public void promptTokensValueSizesColumnOne() {
        WidthPaint p = new WidthPaint();
        InstancePanel panel = newPanel(p);
        panel.setMetrics(12.87f);
        panel.layout(0f, 786f);
        panel.computeColumns(snapshot());
        String promptStr = formatted(PROMPT_TOKENS);
        float promptW = width(p, promptStr);
        assertTrue("column 1 must be at least the prompt value wide",
                panel.col[0] >= promptW);
        assertTrue("the prompt value must outwidth its label",
                promptW > width(p, "Prompt токенов"));
    }

    /** The packing stays right-to-left and the row-2 output value never
     *  reaches the boot-time column: x2 + valueWidth <= x3. */
    @Test
    public void columnsPackRightToLeftAndOutputFitsColumnTwo() {
        WidthPaint p = new WidthPaint();
        InstancePanel panel = newPanel(p);
        panel.setMetrics(12.87f);
        panel.layout(0f, 786f);
        panel.computeColumns(snapshot());
        assertTrue("x4 > x3", panel.col[4] > panel.col[5]);
        assertTrue("x3 > x2", panel.col[5] > panel.col[6]);
        assertTrue("x2 > x1", panel.col[6] > panel.col[7]);
        float outW = width(p, formatted(OUTPUT_TOKENS));
        assertTrue("the output value must not reach the boot-time column",
                panel.col[6] + outW <= panel.col[5]);
    }
}