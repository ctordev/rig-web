package org.rigweb.kiosk.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONException;
import org.junit.Test;

/**
 * parseStats (GET /api/stats → StatsSnapshot): the full answer maps
 * field for field, {@code {}} parses into a valid empty snapshot (the
 * lenient mapping: numbers 0, strings null, booleans false, arrays
 * empty — first_ts keeps its null: it is the empty-journal marker),
 * and the server's error body throws (the screen must tell «the data
 * could not be read» apart from «the journal is empty»).
 */
public class StatsSnapshotTest {

    /** The full wire shape of the reference answer (every key the
     *  server sends, realistic values). */
    private static final String FULL = "{"
            + "\"window\": \"week\","
            + "\"bucket_sec\": 86400,"
            + "\"from\": 1734000000.0,"
            + "\"to\": 1734600000.0,"
            + "\"first_ts\": 1730000000.0,"
            + "\"server_tz_offset_sec\": 10800,"
            + "\"totals\": {"
            + "  \"requests\": 42,"
            + "  \"prompt_tokens\": 123456,"
            + "  \"fresh\": 100000,"
            + "  \"reused\": 23456,"
            + "  \"output_tokens\": 7890,"
            + "  \"prompt_ms\": 12000,"
            + "  \"decode_ms\": 340000,"
            + "  \"api_cost_usd\": 0.123456,"
            + "  \"api_cost_rub\": 11.1,"
            + "  \"energy_wh\": {\"gpu\": 12.3, \"cpu\": 1.1},"
            + "  \"measured_sec\": 3600.0,"
            + "  \"energy_rub\": 0.5"
            + "},"
            + "\"buckets\": ["
            + "  {\"t\": 1734000000, \"requests\": 3, \"prompt\": 9000,"
            + "   \"fresh\": 7000, \"reused\": 2000, \"output\": 500,"
            + "   \"gpu_wh\": 1.2, \"cpu_wh\": 0.1,"
            + "   \"measured_sec\": 900.0, \"api_cost_usd\": 0.01}"
            + "],"
            + "\"by_model\": ["
            + "  {\"model\": \"qwen3\", \"model_raw\": \"qwen3:32b\","
            + "   \"requests\": 40, \"prompt\": 120000,"
            + "   \"fresh\": 98000, \"reused\": 22000, \"output\": 7000,"
            + "   \"decode_ms\": 330000, \"last_ts\": 1734599000.0,"
            + "   \"api_cost_usd\": 0.12, \"active\": true}"
            + "],"
            + "\"speeds\": ["
            + "  {\"model\": \"qwen3\", \"model_raw\": \"qwen3:32b\","
            + "   \"requests\": 40, \"solo_requests\": 10,"
            + "   \"tps_stream\": 21.5, \"multi_requests\": 30,"
            + "   \"tps\": 34.0, \"active\": true}"
            + "],"
            + "\"prices\": {\"label\": \"qwen3 pricing\","
            + "  \"price_in_usd\": 0.6, \"price_cached_usd\": 0.15,"
            + "  \"price_out_usd\": 1.2, \"usd_rub\": 90.0,"
            + "  \"tariff_rub_kwh\": 6.0}"
            + "}";

    @Test
    public void parseFullStatsAnswer() throws JSONException {
        StatsSnapshot s = SnapshotParser.parseStats(FULL);

        assertEquals("week", s.window);
        assertEquals(86400L, s.bucketSec);
        assertEquals(1734000000.0, s.from, 0.0);
        assertEquals(1734600000.0, s.to, 0.0);
        assertNotNull("first_ts rides the value", s.firstTs);
        assertEquals(1730000000.0, s.firstTs.doubleValue(), 0.0);
        assertEquals(10800, s.tzOffsetSec);

        StatsSnapshot.Totals t = s.totals;
        assertEquals(42L, t.requests);
        assertEquals(123456.0, t.promptTokens, 0.0);
        assertEquals(100000.0, t.fresh, 0.0);
        assertEquals(23456.0, t.reused, 0.0);
        assertEquals(7890.0, t.outputTokens, 0.0);
        assertEquals(12000.0, t.promptMs, 0.0);
        assertEquals(340000.0, t.decodeMs, 0.0);
        assertEquals(0.123456, t.apiCostUsd, 0.0);
        assertEquals(11.1, t.apiCostRub, 0.0);
        assertEquals(12.3, t.energyGpuWh, 0.0);
        assertEquals(1.1, t.energyCpuWh, 0.0);
        assertEquals(3600.0, t.measuredSec, 0.0);
        assertEquals(0.5, t.energyRub, 0.0);

        assertEquals(1, s.buckets.length);
        StatsSnapshot.Bucket b = s.buckets[0];
        assertEquals(1734000000.0, b.t, 0.0);
        assertEquals(3.0, b.requests, 0.0);
        assertEquals(9000.0, b.prompt, 0.0);
        assertEquals(7000.0, b.fresh, 0.0);
        assertEquals(2000.0, b.reused, 0.0);
        assertEquals(500.0, b.output, 0.0);
        assertEquals(1.2, b.gpuWh, 0.0);
        assertEquals(0.1, b.cpuWh, 0.0);
        assertEquals(900.0, b.measuredSec, 0.0);
        assertEquals(0.01, b.apiCostUsd, 0.0);

        assertEquals(1, s.byModel.length);
        StatsSnapshot.ModelRow m = s.byModel[0];
        assertEquals("qwen3", m.model);
        assertEquals("qwen3:32b", m.modelRaw);
        assertEquals(40.0, m.requests, 0.0);
        assertEquals(120000.0, m.prompt, 0.0);
        assertEquals(98000.0, m.fresh, 0.0);
        assertEquals(22000.0, m.reused, 0.0);
        assertEquals(7000.0, m.output, 0.0);
        assertEquals(330000.0, m.decodeMs, 0.0);
        assertEquals(1734599000.0, m.lastTs, 0.0);
        assertEquals(0.12, m.apiCostUsd, 0.0);
        assertTrue(m.active);

        assertEquals(1, s.speeds.length);
        StatsSnapshot.SpeedRow sp = s.speeds[0];
        assertEquals("qwen3", sp.model);
        assertEquals("qwen3:32b", sp.modelRaw);
        assertEquals(40.0, sp.requests, 0.0);
        assertEquals(10.0, sp.soloRequests, 0.0);
        assertEquals(21.5, sp.tpsStream, 0.0);
        assertEquals(30.0, sp.multiRequests, 0.0);
        assertEquals(34.0, sp.tps, 0.0);
        assertTrue(sp.active);

        StatsSnapshot.Prices p = s.prices;
        assertEquals("qwen3 pricing", p.label);
        assertEquals(0.6, p.priceInUsd, 0.0);
        assertEquals(0.15, p.priceCachedUsd, 0.0);
        assertEquals(1.2, p.priceOutUsd, 0.0);
        assertEquals(90.0, p.usdRub, 0.0);
        assertEquals(6.0, p.tariffRubKwh, 0.0);
    }

    /** {@code {}} parses into a valid empty snapshot: every default of
     *  the lenient mapping (window week, numbers 0, strings null,
     *  booleans false, arrays empty) — the screen shows the empty
     *  state, never a crash. */
    @Test
    public void parseEmptyObjectYieldsDefaults() throws JSONException {
        StatsSnapshot s = SnapshotParser.parseStats("{}");

        assertEquals("week", s.window);
        assertEquals(0L, s.bucketSec);
        assertEquals(0.0, s.from, 0.0);
        assertEquals(0.0, s.to, 0.0);
        assertNull("first_ts absent stays null", s.firstTs);
        assertEquals(0, s.tzOffsetSec);
        assertEquals(0L, s.totals.requests);
        assertEquals(0.0, s.totals.promptTokens, 0.0);
        assertEquals(0.0, s.totals.energyGpuWh, 0.0);
        assertEquals(0, s.buckets.length);
        assertEquals(0, s.byModel.length);
        assertEquals(0, s.speeds.length);
        assertNull(s.prices.label);
        assertEquals(0.0, s.prices.priceInUsd, 0.0);
    }

    /** The empty-journal marker: first_ts present but null keeps its
     *  null (the generic number mapping would fold it into 0 and the
     *  screen would draw zero cards over an empty journal). */
    @Test
    public void parseFirstTsNullIsTheEmptyJournalMarker()
            throws JSONException {
        StatsSnapshot s = SnapshotParser.parseStats(
                "{\"window\": \"all\", \"first_ts\": null}");
        assertNull(s.firstTs);
        assertEquals("all", s.window);
    }

    /** A degraded answer keeps the numbers it carries and defaults the
     *  rest (numbers 0 — the stats aggregates have no NaN semantics:
     *  a missing aggregate means «nothing recorded»). */
    @Test
    public void parsePartialAnswerDefaultsTheRest() throws JSONException {
        StatsSnapshot s = SnapshotParser.parseStats(
                "{\"totals\": {\"requests\": 7},"
                + " \"buckets\": [{\"t\": 100}]}"
                + "}");
        assertEquals(7L, s.totals.requests);
        assertEquals(0.0, s.totals.fresh, 0.0);
        assertEquals(1, s.buckets.length);
        assertEquals(100.0, s.buckets[0].t, 0.0);
        assertEquals(0.0, s.buckets[0].gpuWh, 0.0);
        assertNotNull(s.prices);   // the default Prices, never null
        assertEquals(0.0, s.prices.tariffRubKwh, 0.0);
    }

    /** Junk values fall back like every other missing key (a string
     *  where a number belongs reads 0, not a parse crash). */
    @Test
    public void parseJunkValuesFallBackToZero() throws JSONException {
        StatsSnapshot s = SnapshotParser.parseStats(
                "{\"bucket_sec\": \"x\", \"server_tz_offset_sec\": null,"
                + " \"totals\": {\"requests\": [], \"fresh\": \"abc\"},"
                + " \"by_model\": [null, 5]}"
                + "}");
        assertEquals(0L, s.bucketSec);
        assertEquals(0, s.tzOffsetSec);
        assertEquals(0L, s.totals.requests);
        assertEquals(0.0, s.totals.fresh, 0.0);
        // the null/junk rows keep their slots with defaults
        assertEquals(2, s.byModel.length);
        assertNull(s.byModel[0].model);
        assertTrue(s.byModel[0].active);
        assertNull(s.byModel[1].modelRaw);
    }

    /** The server's error body throws with the server's own text (the
     *  screen shows «данные недоступны», the detail rides the error
     *  banner) — exactly like the other parsers' error markers. */
    @Test
    public void parseErrorBodyThrows() {
        try {
            SnapshotParser.parseStats(
                    "{\"error\": \"stats unavailable: db locked\"}");
            fail("the error body must throw");
        } catch (JSONException e) {
            assertEquals("stats unavailable: db locked", e.getMessage());
        }
    }

    /** Malformed JSON throws (RigClient turns it into a listener
     *  error, never a crash). */
    @Test
    public void parseMalformedThrows() {
        try {
            SnapshotParser.parseStats("{not json");
            fail("malformed JSON must throw");
        } catch (JSONException expected) {
            // ok
        }
    }
}
