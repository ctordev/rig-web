package org.rigweb.kiosk.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONException;
import org.junit.Test;

/**
 * JVM unit tests for the kiosk contract parser (android/rig-web-kiosk/docs/API.md).
 *
 * Fixtures mirror the contract examples and the real backend shapes:
 * - the full snapshot follows the API.md «GET /api/kiosk/state» example and
 *   the fake monitor block of server/collectors/strata.py _fake();
 * - the degraded snapshot follows the collectors/__init__.py _BLOCKS
 *   fallbacks (monitor == null, engine down);
 * - the history fixtures follow the server/events.py _compact() projection
 *   served by GET /api/kiosk/history (kiosk projection: no cores_pct,
 *   per-point rates carry the 30 s means).
 */
public class SnapshotParserTest {

    private static final double EPS = 1e-9;

    // ------------------------------------------------------------- fixtures

    /** Realistic full snapshot: live monitor, two devices, sensors present. */
    private static final String FULL = "{"
            + "\"ts\": 1734690000.0, \"build\": \"0.9.14-fake\","
            + " \"power_enabled\": true,"
            + " \"engine\": {\"up\": true, \"known\": true,"
            + "   \"reason\": \"ok\","
            + "   \"model_id\": \"qwen4-35b-a3b-ud-q4_k_xl-p16-256k\","
            + "   \"state\": \"loaded\", \"context\": 262144,"
            + "   \"parallel\": 14, \"loading\": null},"
            + " \"live\": {\"state\": \"generating\","
            + "   \"phase\": \"generating\", \"queued\": 0, \"running\": 1,"
            + "   \"prompt_read\": 1024, \"prompt_total\": 1024,"
            + "   \"generated\": 123, \"max_tokens\": 900,"
            + "   \"elapsed_s\": 5.2, \"tok_s\": 42.1,"
            + "   \"tok_s_mean\": 40.5, \"prefill_tok_s_mean\": 1800.0,"
            + "   \"reused\": 700},"
            + " \"slots\": ["
            + "   {\"slot\": 0, \"state\": \"busy\","
            + "    \"request_id\": \"fake-req-1\", \"held_tokens\": 128,"
            + "    \"prompt_tokens\": 1024, \"prompt_read\": 1024,"
            + "    \"generated\": 123, \"elapsed_s\": 5.2,"
            + "    \"tok_s\": 42.1},"
            + "   {\"slot\": 1, \"state\": \"idle\","
            + "    \"request_id\": null, \"held_tokens\": 0,"
            + "    \"prompt_tokens\": 0, \"prompt_read\": 0,"
            + "    \"generated\": 0, \"elapsed_s\": 0.0, \"tok_s\": 0.0}],"
            + " \"requests\": ["
            + "   {\"id\": \"fake-req-1\", \"state\": \"decoding\","
            + "    \"slot\": 0, \"prompt_tokens\": 1024,"
            + "    \"prompt_read\": 1024, \"generated\": 123,"
            + "    \"first_engine_token_s\": 0.1,"
            + "    \"queued_at\": 1734689995.0,"
            + "    \"admitted_at\": 1734689995.2}],"
            + " \"queue\": {\"queued\": 1, \"max_queue\": 16,"
            + "   \"admission_rejected\": 0, \"oldest_queue_s\": 3.5,"
            + "   \"active\": 1, \"slots_effective\": 4},"
            + " \"rates\": {\"answer_tok_s\": 42.1,"
            + "   \"answer_window_s\": 5.0, \"prefill_tok_s\": 1800.0,"
            + "   \"output_tokens_server_counter\": 999,"
             + "   \"answer_mean_30s\": 166.2, \"pcie_mean_30s\": 278.2},"
            + " \"totals\": {\"requests\": 1234,"
            + "   \"prompt_tokens\": 567890, \"output_tokens\": 424242},"
            + " \"recent\": [{\"time\": 1734689990.0, \"finish\": \"ok\"},"
            + "   {\"time\": 1734689995.0, \"finish\": \"error\"}],"
            + " \"topology\": {\"mode\": \"split\","
            + "   \"configured_split\": \"1:1\","
            + "   \"selected_devices\": [0, 1], \"engine_devs\": [0, 1],"
            + "   \"ram\": {\"used\": 75000000000,"
            + "     \"total\": 134000000000}},"
            + " \"devices\": ["
            + "   {\"index\": 0, \"name\": \"V100-SXM2-32GB\","
            + "    \"mem_used\": 16000000000, \"mem_total\": 34300000000,"
            + "    \"util\": 55.0, \"temp\": 65, \"power\": 180.0,"
            + "    \"power_limit\": 300},"
            + "   {\"index\": 1, \"name\": \"V100-SXM2-32GB\","
            + "    \"mem_used\": 15000000000, \"mem_total\": 34300000000,"
            + "    \"util\": 48.0, \"temp\": 62, \"power\": 170.0,"
            + "    \"power_limit\": 300}],"
            + " \"cpu\": {\"load1\": 0.5, \"load5\": 0.4,"
            + "   \"load15\": 0.3, \"cores_pct\": [12.0, 8.0],"
            + "   \"temp_c\": 55.0},"
            + " \"gpus\": ["
            + "   {\"idx\": 0, \"name\": \"V100-SXM2-32GB\","
            + "    \"util_pct\": 55.0, \"mem_used_mib\": 16000,"
            + "    \"mem_total_mib\": 32768, \"temp_c\": 65.0,"
            + "    \"power_w\": 180.0, \"power_limit\": 300,"
            + "    \"pcie_rx_mib_s\": 211.1, \"pcie_tx_mib_s\": 30.7,"
            + "    \"pcie_counters\": true},"
            + "   {\"idx\": 1, \"name\": \"V100-SXM2-32GB\","
            + "    \"util_pct\": 48.0, \"mem_used_mib\": 15000,"
            + "    \"mem_total_mib\": 32768, \"temp_c\": 62.0,"
            + "    \"power_w\": 170.0, \"power_limit\": 300,"
            + "    \"pcie_rx_mib_s\": 95.0, \"pcie_tx_mib_s\": 12.5,"
            + "    \"pcie_counters\": true}],"
            + " \"mem\": {\"total_gib\": 125.0, \"used_gib\": 70.0,"
            + "   \"avail_gib\": 50.0, \"swap_used_gib\": 0.5,"
            + "   \"hugepages_mib\": 47964},"
            + " \"disk\": {\"read_mib_s\": 10.0, \"write_mib_s\": 2.0,"
            + "   \"io_pct\": 3.0,"
            + "   \"top\": [{\"pid\": 1234, \"cmd\": \"strata\","
            + "     \"read_mib_s\": 1.0, \"write_mib_s\": 0.0}],"
            + "   \"fs\": [{\"mount\": \"/\","
            + "     \"device\": \"/dev/nvme0n1p2\", \"fstype\": \"ext4\","
            + "     \"free_gib\": 40.0, \"total_gib\": 100.0,"
            + "     \"pct\": 60}]},"
            + " \"net\": {\"rx_mib_s\": 1.0, \"tx_mib_s\": 0.5},"
            + " \"procs\": {\"total\": 100, \"top\": ["
            + "   {\"pid\": 1, \"name\": \"a\", \"cmd\": \"a --flag\","
            + "    \"cpu_pct\": 5.0, \"mem_pct\": 1.0,"
            + "    \"rss_mib\": 10.0}]},"
            + " \"comfy\": {\"state\": \"idle\", \"pct\": null,"
            + "   \"node_class\": null, \"link\": \"down\"}"
            + "}";

    /** Degraded snapshot: the collectors/_BLOCKS fallbacks projected. */
    private static final String DEGRADED = "{"
            + "\"ts\": 1734690100.0, \"build\": \"0.9.14-fake\","
            + " \"power_enabled\": true,"
            + " \"engine\": {\"up\": false, \"known\": false,"
            + "   \"reason\": \"error\", \"model_id\": \"\","
            + "   \"state\": \"down\", \"context\": 0, \"parallel\": 0,"
            + "   \"port\": 8080, \"loading\": null},"
            + " \"live\": null, \"slots\": [], \"requests\": [],"
            + " \"queue\": {\"queued\": 0, \"max_queue\": 0,"
            + "   \"admission_rejected\": 0, \"oldest_queue_s\": null,"
            + "   \"active\": 0, \"slots_effective\": 0},"
            + " \"rates\": null, \"totals\": {}, \"recent\": [],"
            + " \"topology\": null,"
            + " \"devices\": [],"
            + " \"cpu\": {\"load1\": 0.0, \"load5\": 0.0,"
            + "   \"load15\": 0.0, \"cores_pct\": [], \"temp_c\": null},"
            + " \"gpus\": [],"
            + " \"mem\": {\"total_gib\": 0.0, \"used_gib\": 0.0,"
            + "   \"avail_gib\": 0.0, \"swap_used_gib\": 0.0,"
            + "   \"hugepages_mib\": null},"
            + " \"disk\": {\"read_mib_s\": 0.0, \"write_mib_s\": 0.0,"
            + "   \"io_pct\": 0.0, \"top\": [], \"fs\": []},"
            + " \"net\": {\"rx_mib_s\": 0.0, \"tx_mib_s\": 0.0},"
            + " \"procs\": {\"top\": [], \"total\": 0},"
            + " \"comfy\": {\"state\": \"idle\", \"pct\": null,"
            + "   \"node_class\": null, \"link\": \"down\"}"
            + "}";

    /** monitor == null: the monitor-derived keys are null or absent. */
    private static final String MONITOR_NULL = "{"
            + "\"ts\": 1734690200.0, \"build\": null,"
            + " \"power_enabled\": false,"
            + " \"engine\": {\"up\": true, \"known\": true,"
            + "   \"reason\": \"ok\", \"model_id\": \"m1\","
            + "   \"state\": \"loaded\", \"context\": 4096,"
            + "   \"parallel\": 2},"
            + " \"live\": null, \"rates\": null, \"totals\": {},"
            + " \"recent\": [],"
            + " \"topology\": null"
            + "}";

    /** Explicit null sensors everywhere (finite_json turns NaN into null). */
    private static final String NULL_SENSORS = "{"
            + "\"ts\": 1734690300.0,"
            + " \"engine\": {\"up\": true, \"known\": true},"
            + " \"live\": {\"state\": \"generating\","
            + "   \"elapsed_s\": null, \"tok_s\": null,"
            + "   \"tok_s_mean\": null, \"prefill_tok_s_mean\": null},"
            + " \"slots\": [{\"slot\": 0, \"state\": \"busy\","
            + "   \"elapsed_s\": null, \"tok_s\": null}],"
            + " \"queue\": {\"queued\": 0, \"oldest_queue_s\": null},"
            + " \"rates\": {\"answer_tok_s\": null,"
            + "   \"answer_window_s\": null, \"prefill_tok_s\": null,"
            + "   \"output_tokens_server_counter\": null,"
             + "   \"answer_mean_30s\": null, \"pcie_mean_30s\": null},"
            + " \"cpu\": {\"load1\": null, \"load5\": null,"
            + "   \"load15\": null, \"cores_pct\": null,"
            + "   \"temp_c\": null},"
            + " \"gpus\": [{\"idx\": 0, \"util_pct\": null,"
            + "   \"temp_c\": null, \"power_w\": null,"
            + "   \"pcie_rx_mib_s\": null, \"pcie_tx_mib_s\": 5.0,"
            + "   \"pcie_counters\": false}],"
            + " \"mem\": {\"total_gib\": null, \"used_gib\": null,"
            + "   \"avail_gib\": null, \"swap_used_gib\": null,"
            + "   \"hugepages_mib\": null},"
            + " \"disk\": {\"read_mib_s\": null, \"write_mib_s\": null,"
            + "   \"io_pct\": null,"
            + "   \"top\": [{\"pid\": 7, \"read_mib_s\": null,"
            + "     \"write_mib_s\": null}],"
            + "   \"fs\": [{\"mount\": \"/\", \"free_gib\": null,"
            + "     \"total_gib\": null, \"pct\": null}]},"
            + " \"net\": {\"rx_mib_s\": null, \"tx_mib_s\": null},"
            + " \"procs\": {\"total\": 5, \"top\": ["
            + "   {\"pid\": 9, \"name\": null, \"cmd\": null,"
            + "    \"cpu_pct\": null, \"mem_pct\": null,"
            + "    \"rss_mib\": null}]},"
            + " \"recent\": [{\"time\": null, \"finish\": null}],"
            + " \"comfy\": {\"state\": \"active\", \"pct\": null,"
            + "   \"node_class\": \"comfy\", \"link\": \"up\"}"
            + "}";

    /** Wrong-typed values on every new field: defaults, never a crash. */
    private static final String JUNK = "{"
            + " \"totals\": {\"requests\": \"junk\","
            + "   \"prompt_tokens\": null},"
            + " \"rates\": {\"output_tokens_server_counter\": \"junk\"},"
            + " \"gpus\": [{\"idx\": 0, \"pcie_rx_mib_s\": \"junk\","
            + "   \"pcie_counters\": \"yes\"}],"
            + " \"mem\": {\"swap_used_gib\": \"junk\","
            + "   \"hugepages_mib\": null},"
            + " \"disk\": {\"top\": [{\"pid\": \"x\","
            + "     \"read_mib_s\": \"junk\"}],"
            + "   \"fs\": [{\"pct\": \"junk\", \"free_gib\": []}]},"
            + " \"procs\": {\"total\": \"junk\", \"top\": ["
            + "   {\"pid\": \"junk\", \"cpu_pct\": \"junk\","
            + "    \"mem_pct\": [], \"rss_mib\": {}}]},"
            + " \"recent\": [\"junk\", {\"finish\": \"error\"}]"
            + "}";

    /** Full history point: the events.py _compact() shape. */
    private static final String HISTORY_FULL = "{"
            + " \"points\": [{"
            + "   \"ts\": 1734690000.0,"
            + "   \"cpu\": {\"load1\": 0.5, \"load5\": 0.4,"
            + "     \"load15\": 0.3, \"cores_pct\": [12.0, 8.0],"
            + "     \"temp_c\": 55.0},"
            + "   \"gpus\": ["
            + "     {\"idx\": 0, \"name\": \"V100-SXM2-32GB\","
            + "       \"util_pct\": 55.0, \"mem_used_mib\": 16000,"
            + "       \"mem_total_mib\": 32768, \"temp_c\": 65.0,"
            + "       \"power_w\": 180.0, \"power_limit\": 300,"
            + "       \"pcie_rx_mib_s\": 100.0, \"pcie_tx_mib_s\": 50.0,"
            + "       \"pcie_counters\": true},"
            + "     {\"idx\": 1, \"name\": \"V100-SXM2-32GB\","
            + "       \"util_pct\": 48.0, \"mem_used_mib\": 15000,"
            + "       \"mem_total_mib\": 32768, \"temp_c\": 62.0,"
            + "       \"power_w\": 170.0, \"power_limit\": 300,"
            + "       \"pcie_rx_mib_s\": null, \"pcie_tx_mib_s\": null,"
            + "       \"pcie_counters\": true}],"
            + "   \"mem\": {\"total_gib\": 125.0, \"used_gib\": 70.0,"
            + "     \"avail_gib\": 50.0, \"swap_used_gib\": 0.0,"
            + "     \"hugepages_mib\": null},"
            + "   \"disk\": {\"read_mib_s\": 10.0, \"write_mib_s\": 2.0,"
            + "     \"io_pct\": 3.0, \"top\": [], \"fs\": []},"
            + "   \"net\": {\"rx_mib_s\": 1.0, \"tx_mib_s\": 0.5},"
            + "   \"procs\": {\"top\": [], \"total\": 120},"
            + "   \"strata\": {"
            + "     \"engine\": {\"up\": true, \"known\": true,"
            + "       \"reason\": \"ok\", \"model_id\": \"qwen4-35b\","
            + "       \"state\": \"loaded\", \"context\": 262144,"
            + "       \"parallel\": 14},"
            + "     \"monitor\": {"
            + "       \"sampled_at\": 1734690000.0,"
            + "       \"engine_devs\": [0, 1],"
            + "       \"rates\": {\"answer_tok_s\": 42.1,"
            + "         \"prefill_tok_s\": 1800.0,"
             + "         \"answer_mean_30s\": 40.0,"
             + "         \"pcie_mean_30s\": 150.0},"
            + "       \"work\": {\"active\": 1, \"slots\": ["
            + "         {\"slot\": 0, \"state\": \"busy\","
            + "           \"tok_s\": 42.1}]}}},"
            + "   \"comfy\": {\"progress\": null}"
            + " }]}";

    /** History point with null sensors (chart gaps) and monitor == null. */
    private static final String HISTORY_NULL_SENSORS = "{"
            + " \"points\": [{"
            + "   \"ts\": 1734690002.0,"
            + "   \"cpu\": {\"load1\": 0.0, \"load5\": 0.0,"
            + "     \"load15\": 0.0, \"cores_pct\": [], \"temp_c\": null},"
            + "   \"gpus\": ["
            + "     {\"idx\": 0, \"util_pct\": null, \"temp_c\": null,"
            + "       \"pcie_rx_mib_s\": null, \"pcie_tx_mib_s\": null},"
            + "     {\"idx\": 1, \"util_pct\": 30.0, \"temp_c\": null,"
            + "       \"pcie_rx_mib_s\": \"junk\","
            + "       \"pcie_tx_mib_s\": 5.0}],"
            + "   \"mem\": {\"total_gib\": null, \"used_gib\": null,"
            + "     \"avail_gib\": null},"
            + "   \"disk\": {\"read_mib_s\": null, \"write_mib_s\": null,"
            + "     \"io_pct\": null},"
            + "   \"net\": {\"rx_mib_s\": null, \"tx_mib_s\": null},"
            + "   \"strata\": {\"engine\": {\"up\": false},"
            + "     \"monitor\": null}"
            + " }]}";

    /** batch-K2 header mapping fixture: the diverse work.slots[] states
     *  the state chips count ("idle" | "reading" | "decoding",
     *  defensively any string), the engine context/known flags and a
     *  state-less slot entry. */
    private static final String HISTORY_K2_HEADER = "{"
            + " \"points\": [{"
            + "   \"ts\": 1734690001.0,"
            + "   \"strata\": {"
            + "     \"engine\": {\"up\": true, \"known\": true,"
            + "       \"context\": 131072},"
            + "     \"monitor\": {"
            + "       \"engine_devs\": null,"
            + "       \"rates\": {\"answer_tok_s\": 10.0},"
            + "       \"work\": {\"active\": 3, \"slots\": ["
            + "         {\"slot\": 0, \"state\": \"reading\"},"
            + "         {\"slot\": 1, \"state\": \"decoding\"},"
            + "         {\"slot\": 2, \"state\": \"generating\"},"
            + "         {\"slot\": 3, \"state\": \"thinking\"},"
            + "         {\"slot\": 4, \"state\": \"idle\"},"
            + "         {\"slot\": 5, \"state\": \"busy\"},"
            + "         {\"slot\": 6}]}}}},"
            + "   {\"ts\": 1734690002.0,"
            + "   \"strata\": {\"engine\": {\"up\": true},"
            + "     \"monitor\": null}}]}";

    /** Normal GET /api/models payload (items carry starter/config extras). */
    private static final String MODELS_NORMAL = "{"
            + " \"current\": \"qwen4-35b-a3b-ud-q4_k_xl-p16-256k\","
            + " \"items\": ["
            + "   {\"id\": \"qwen4-35b-a3b-ud-q4_k_xl-p16-256k\","
            + "    \"name\": \"Qwen4 35B A3B UD Q6\", \"family\": \"qwen4\","
            + "    \"starter\": \"strata-q4-p16.sh\","
            + "    \"config\": \"q4-p16.json\", \"context\": 262144,"
            + "    \"parallel\": 14, \"running\": true},"
            + "   {\"id\": \"swift-1.5-iq3_s\","
            + "    \"name\": \"swift-1.5-iq3_s\", \"family\": \"swift\","
            + "    \"context\": 0, \"parallel\": 0, \"running\": false}],"
            + " \"speeds\": ["
            + "   {\"model\": \"qwen4-35b-a3b-ud-q4_k_xl-p16-256k\","
            + "    \"requests\": 42, \"tps_stream\": 38.2, \"tps\": 41.7,"
            + "    \"active\": true},"
            + "   {\"model\": \"swift-1.5-iq3_s\", \"requests\": 7,"
            + "    \"tps_stream\": 0.0, \"tps\": 12.5, \"active\": false}]"
            + "}";

    /** Degraded GET /api/models: empty lists plus the error marker. */
    private static final String MODELS_DEGRADED =
            "{\"current\": \"\", \"items\": [], \"speeds\": [],"
                    + " \"error\": \"starter scan failed\"}";

    // ----------------------------------------------------------- state tests

    @Test
    public void parseFullSnapshot() throws JSONException {
        Snapshot s = SnapshotParser.parse(FULL);

        assertEquals(1734690000.0, s.ts, EPS);
        assertEquals("0.9.14-fake", s.build);
        assertTrue(s.powerEnabled);

        // engine
        assertNotNull(s.engine);
        assertTrue(s.engine.up);
        assertTrue(s.engine.known);
        assertEquals("ok", s.engine.reason);
        assertEquals("qwen4-35b-a3b-ud-q4_k_xl-p16-256k", s.engine.modelId);
        assertEquals("loaded", s.engine.state);
        assertEquals(262144, s.engine.context);
        assertEquals(14, s.engine.parallel);
        assertNull(s.engine.loading);

        // live (camelCase conversions)
        assertNotNull(s.live);
        assertEquals("generating", s.live.state);
        assertEquals("generating", s.live.phase);
        assertEquals(0, s.live.queued);
        assertEquals(1, s.live.running);
        assertEquals(1024L, s.live.promptRead);
        assertEquals(1024L, s.live.promptTotal);
        assertEquals(123L, s.live.generated);
        assertEquals(900L, s.live.maxTokens);
        assertEquals(700L, s.live.reused);
        assertEquals(5.2, s.live.elapsedS, EPS);
        assertEquals(42.1, s.live.tokS, EPS);
        assertEquals(40.5, s.live.tokSMean, EPS);
        assertEquals(1800.0, s.live.prefillTokS, EPS);

        // slots
        assertEquals(2, s.slots.length);
        Snapshot.Slot s0 = s.slots[0];
        assertEquals(0, s0.slot);
        assertEquals("busy", s0.state);
        assertEquals("fake-req-1", s0.requestId);
        assertEquals(128L, s0.heldTokens);
        assertEquals(1024L, s0.promptTokens);
        assertEquals(1024L, s0.promptRead);
        assertEquals(123L, s0.generated);
        assertEquals(5.2, s0.elapsedS, EPS);
        assertEquals(42.1, s0.tokS, EPS);
        Snapshot.Slot s1 = s.slots[1];
        assertEquals(1, s1.slot);
        assertEquals("idle", s1.state);
        assertNull(s1.requestId);
        assertEquals(0L, s1.heldTokens);

        // requests
        assertEquals(1, s.requests.length);
        Snapshot.RequestRow r0 = s.requests[0];
        assertEquals("fake-req-1", r0.id);
        assertEquals("decoding", r0.state);
        assertEquals(0, r0.slot);
        assertEquals(1024L, r0.promptTokens);
        assertEquals(1024L, r0.promptRead);
        assertEquals(123L, r0.generated);
        assertEquals(0.1, r0.firstEngineTokenS, EPS);
        assertEquals(1734689995.0, r0.queuedAt, EPS);
        assertEquals(1734689995.2, r0.admittedAt, EPS);

        // queue
        assertEquals(1, s.queue.queued);
        assertEquals(16, s.queue.maxQueue);
        assertEquals(0, s.queue.admissionRejected);
        assertEquals(3.5, s.queue.oldestQueueS, EPS);
        assertEquals(1, s.queue.active);
        assertEquals(4, s.queue.slotsEffective);

        // rates
        assertNotNull(s.rates);
        assertEquals(42.1, s.rates.answerTokS, EPS);
        assertEquals(5.0, s.rates.answerWindowS, EPS);
        assertEquals(1800.0, s.rates.prefillTokS, EPS);
        assertEquals(999.0, s.rates.outputTokensServerCounter, EPS);
        // offload wave: TOP-LEVEL rates carry the server 30 s means
        assertEquals(166.2, s.rates.answerMean30s, EPS);
        assertEquals(278.2, s.rates.pcieMean30s, EPS);
        assertEquals(166.2, s.rates.answerMean30s(), EPS);
        assertEquals(278.2, s.rates.pcieMean30s(), EPS);

        // totals (monitor.totals verbatim)
        assertEquals(567890L, s.totals.promptTokens);
        assertEquals(1234L, s.totals.requests);
        assertEquals(424242L, s.totals.outputTokens);

        // recent (monitor.recent reduced to {time, finish})
        assertEquals(2, s.recent.length);
        assertEquals(1734689990.0, s.recent[0].time, EPS);
        assertEquals("ok", s.recent[0].finish);
        assertEquals(1734689995.0, s.recent[1].time, EPS);
        assertEquals("error", s.recent[1].finish);

        // topology (ram merged from monitor.ram)
        assertNotNull(s.topology);
        assertEquals("split", s.topology.mode);
        assertEquals("1:1", s.topology.configuredSplit);
        assertArrayEquals(new int[]{0, 1}, s.topology.selectedDevices);
        assertArrayEquals(new int[]{0, 1}, s.topology.engineDevs);
        assertEquals(75000000000.0, s.topology.ramUsed, 1.0);
        assertEquals(134000000000.0, s.topology.ramTotal, 1.0);

        // monitor devices (bytes, int temp coerced to double)
        assertEquals(2, s.devices.length);
        Snapshot.MonitorDevice d0 = s.devices[0];
        assertEquals(0, d0.index);
        assertEquals("V100-SXM2-32GB", d0.name);
        assertEquals(16000000000L, d0.memUsed);
        assertEquals(34300000000L, d0.memTotal);
        assertEquals(55.0, d0.util, EPS);
        assertEquals(65.0, d0.temp, EPS);
        assertEquals(180.0, d0.power, EPS);
        assertEquals(300, d0.powerLimit);

        // cpu
        assertEquals(0.5, s.cpu.load1, EPS);
        assertEquals(0.4, s.cpu.load5, EPS);
        assertEquals(0.3, s.cpu.load15, EPS);
        assertArrayEquals(new float[]{12.0f, 8.0f}, s.cpu.coresPct, 1e-6f);
        assertEquals(55.0, s.cpu.tempC, EPS);

        // gpus
        assertEquals(2, s.gpus.length);
        Snapshot.Gpu g0 = s.gpus[0];
        assertEquals(0, g0.idx);
        assertEquals("V100-SXM2-32GB", g0.name);
        assertEquals(55.0, g0.utilPct, EPS);
        assertEquals(16000L, g0.memUsedMib);
        assertEquals(32768L, g0.memTotalMib);
        assertEquals(65.0, g0.tempC, EPS);
        assertEquals(180.0, g0.powerW, EPS);
        assertEquals(300, g0.powerLimit);
        assertEquals(211.1, g0.pcieRxMibS, EPS);
        assertEquals(30.7, g0.pcieTxMibS, EPS);
        assertTrue(g0.pcieCounters);
        assertEquals(95.0, s.gpus[1].pcieRxMibS, EPS);
        assertEquals(12.5, s.gpus[1].pcieTxMibS, EPS);
        assertTrue(s.gpus[1].pcieCounters);

        // system blocks
        assertEquals(125.0, s.mem.totalGib, EPS);
        assertEquals(70.0, s.mem.usedGib, EPS);
        assertEquals(50.0, s.mem.availGib, EPS);
        assertEquals(0.5, s.mem.swapGib, EPS);
        assertEquals(47964.0, s.mem.hugepagesMib, EPS);
        assertEquals(10.0, s.disk.readMibS, EPS);
        assertEquals(2.0, s.disk.writeMibS, EPS);
        assertEquals(3.0, s.disk.ioPct, EPS);
        // disk top process rows
        assertEquals(1, s.disk.top.length);
        assertEquals(1234, s.disk.top[0].pid);
        assertEquals("strata", s.disk.top[0].cmd);
        assertEquals(1.0, s.disk.top[0].readMibS, EPS);
        assertEquals(0.0, s.disk.top[0].writeMibS, EPS);
        // disk filesystem rows
        assertEquals(1, s.disk.fs.length);
        assertEquals("/", s.disk.fs[0].mount);
        assertEquals("/dev/nvme0n1p2", s.disk.fs[0].device);
        assertEquals("ext4", s.disk.fs[0].fstype);
        assertEquals(40.0, s.disk.fs[0].freeGib, EPS);
        assertEquals(100.0, s.disk.fs[0].totalGib, EPS);
        assertEquals(60.0, s.disk.fs[0].pct, EPS);
        assertEquals(1.0, s.net.rxMibS, EPS);
        assertEquals(0.5, s.net.txMibS, EPS);

        // procs (the web processes card's source)
        assertEquals(100, s.procs.total);
        assertEquals(1, s.procs.top.length);
        assertEquals(1, s.procs.top[0].pid);
        assertEquals("a", s.procs.top[0].name);
        assertEquals("a --flag", s.procs.top[0].cmd);
        assertEquals(5.0, s.procs.top[0].cpuPct, EPS);
        assertEquals(1.0, s.procs.top[0].memPct, EPS);
        assertEquals(10.0, s.procs.top[0].rssMib, EPS);

        // comfy: pct null -> NaN, node_class null
        assertEquals("idle", s.comfy.state);
        assertNull(s.comfy.nodeClass);
        assertEquals("down", s.comfy.link);
        assertTrue(Double.isNaN(s.comfy.pct));
    }

    /** The wire shape during generation: live carries prompt_tokens while
     *  prompt_read/prompt_total are null, and a slot may carry either
     *  counter or neither — the ctx bar's ?? chain (derive.ts ctxFill)
     *  must see counter presence, which the coerced longs lose. */
    @Test
    public void parseCtxBarCountersKeepWireNullAwareness() throws JSONException {
        Snapshot s = SnapshotParser.parse("{"
                + " \"ts\": 1.0,"
                + " \"live\": {\"state\": \"generating\","
                + "   \"prompt_tokens\": 188887, \"prompt_read\": null,"
                + "   \"prompt_total\": null, \"generated\": 1054},"
                + " \"slots\": ["
                + "   {\"slot\": 0, \"state\": \"decoding\","
                + "    \"prompt_tokens\": 66641, \"prompt_read\": null,"
                + "    \"generated\": 2175},"
                + "   {\"slot\": 1, \"state\": \"prefilling\","
                + "    \"prompt_tokens\": null, \"prompt_read\": 512,"
                + "    \"generated\": null},"
                + "   {\"slot\": 2, \"state\": \"loading\","
                + "    \"prompt_tokens\": null, \"prompt_read\": null,"
                + "    \"generated\": null}],"
                + " \"requests\": [], \"queue\": {}}"
                + "}");

        // live: prompt_tokens present (the tracked request's full prompt),
        // prompt_read null — the web ?? chain picks prompt_tokens
        assertTrue(s.live.promptTokensKnown);
        assertFalse(s.live.promptReadKnown);
        assertEquals(188887L, s.live.promptTokens);
        assertEquals(1054L, s.live.generated);

        // slot 0: prompt_tokens present, prompt_read null
        assertTrue(s.slots[0].promptTokensKnown);
        assertFalse(s.slots[0].promptReadKnown);
        assertEquals(66641L, s.slots[0].promptTokens);

        // slot 1: prompt_tokens null, prompt_read present
        assertFalse(s.slots[1].promptTokensKnown);
        assertTrue(s.slots[1].promptReadKnown);
        assertEquals(512L, s.slots[1].promptRead);

        // slot 2: both null — neither counter counts as present
        assertFalse(s.slots[2].promptTokensKnown);
        assertFalse(s.slots[2].promptReadKnown);
    }

    @Test
    public void parseDegradedSnapshot() throws JSONException {
        Snapshot s = SnapshotParser.parse(DEGRADED);

        // engine down (the extra "port" key is ignored by the contract)
        assertFalse(s.engine.up);
        assertFalse(s.engine.known);
        assertEquals("error", s.engine.reason);
        assertEquals("", s.engine.modelId);
        assertEquals("down", s.engine.state);
        assertEquals(0, s.engine.context);
        assertEquals(0, s.engine.parallel);
        assertNull(s.engine.loading);

        // monitor == null projection
        assertNull(s.live);
        assertEquals(0, s.slots.length);
        assertEquals(0, s.requests.length);
        assertNull(s.rates);
        assertNull(s.topology);
        assertEquals(0, s.devices.length);

        // zeroed queue, null oldest_queue_s -> NaN
        assertEquals(0, s.queue.queued);
        assertEquals(0, s.queue.maxQueue);
        assertEquals(0, s.queue.admissionRejected);
        assertTrue(Double.isNaN(s.queue.oldestQueueS));
        assertEquals(0, s.queue.active);
        assertEquals(0, s.queue.slotsEffective);

        // fallback cpu/gpus/mem/disk/net shapes
        assertEquals(0.0, s.cpu.load1, EPS);
        assertEquals(0.0, s.cpu.load5, EPS);
        assertEquals(0.0, s.cpu.load15, EPS);
        assertEquals(0, s.cpu.coresPct.length);
        assertTrue(Double.isNaN(s.cpu.tempC));
        assertEquals(0, s.gpus.length);
        assertEquals(0.0, s.mem.totalGib, EPS);
        assertEquals(0.0, s.mem.usedGib, EPS);
        assertEquals(0.0, s.mem.availGib, EPS);
        assertEquals(0.0, s.mem.swapGib, EPS);
        assertTrue(Double.isNaN(s.mem.hugepagesMib)); // fallback keeps null
        assertEquals(0.0, s.disk.readMibS, EPS);
        assertEquals(0, s.disk.top.length);
        assertEquals(0, s.disk.fs.length);
        assertEquals(0.0, s.net.rxMibS, EPS);
        assertEquals(0.0, s.net.txMibS, EPS);

        // empty totals / empty procs (the _no_monitor + _BLOCKS shapes)
        assertNotNull(s.totals);
        assertEquals(0L, s.totals.promptTokens);
        assertEquals(0L, s.totals.requests);
        assertNotNull(s.procs);
        assertEquals(0, s.procs.total);
        assertEquals(0, s.procs.top.length);
        // _no_monitor emits recent: []
        assertNotNull(s.recent);
        assertEquals(0, s.recent.length);

        // comfy fallback: pct null -> NaN
        assertEquals("idle", s.comfy.state);
        assertEquals("down", s.comfy.link);
        assertTrue(Double.isNaN(s.comfy.pct));
    }

    @Test
    public void parseMonitorNullAbsentKeys() throws JSONException {
        Snapshot s = SnapshotParser.parse(MONITOR_NULL);

        assertNull(s.build);
        assertFalse(s.powerEnabled);
        assertTrue(s.engine.up);
        assertEquals("m1", s.engine.modelId);
        assertEquals(4096, s.engine.context);
        assertEquals(2, s.engine.parallel);

        // monitor-derived blocks null or absent -> contract defaults
        assertNull(s.live);
        assertNull(s.rates);
        assertNull(s.topology);
        assertEquals(0, s.slots.length);
        assertEquals(0, s.requests.length);
        assertEquals(0, s.devices.length);
        assertEquals(0, s.queue.queued);
        assertTrue(Double.isNaN(s.queue.oldestQueueS));

        // totals {} -> 0/0; procs absent -> neutral shape
        assertNotNull(s.totals);
        assertEquals(0L, s.totals.promptTokens);
        assertEquals(0L, s.totals.requests);
        assertNotNull(s.procs);
        assertEquals(0, s.procs.total);
        assertEquals(0, s.procs.top.length);
        // recent: [] in the fixture; absent would also be empty
        assertNotNull(s.recent);
        assertEquals(0, s.recent.length);

        // system blocks absent -> NaN sensors, never-null containers
        assertNotNull(s.cpu);
        assertTrue(Double.isNaN(s.cpu.load1));
        assertEquals(0, s.cpu.coresPct.length);
        assertTrue(Double.isNaN(s.cpu.tempC));
        assertEquals(0, s.gpus.length);
        assertNotNull(s.mem);
        assertTrue(Double.isNaN(s.mem.totalGib));
        assertNotNull(s.disk);
        assertTrue(Double.isNaN(s.disk.ioPct));
        assertNotNull(s.net);
        assertTrue(Double.isNaN(s.net.rxMibS));
        assertTrue(Double.isNaN(s.net.txMibS));
    }

    @Test
    public void parseNullSensors() throws JSONException {
        Snapshot s = SnapshotParser.parse(NULL_SENSORS);

        // strings survive, sensors become NaN
        assertNotNull(s.live);
        assertEquals("generating", s.live.state);
        assertTrue(Double.isNaN(s.live.elapsedS));
        assertTrue(Double.isNaN(s.live.tokS));
        assertTrue(Double.isNaN(s.live.tokSMean));
        assertTrue(Double.isNaN(s.live.prefillTokS));
        // missing counters default to 0
        assertEquals(0L, s.live.promptRead);

        assertEquals(1, s.slots.length);
        assertTrue(Double.isNaN(s.slots[0].elapsedS));
        assertTrue(Double.isNaN(s.slots[0].tokS));

        assertTrue(Double.isNaN(s.queue.oldestQueueS));
        assertEquals(0, s.queue.queued);

        assertNotNull(s.rates);
        assertTrue(Double.isNaN(s.rates.answerTokS));
        assertTrue(Double.isNaN(s.rates.answerWindowS));
        assertTrue(Double.isNaN(s.rates.prefillTokS));
        assertTrue(Double.isNaN(s.rates.outputTokensServerCounter));
        // offload wave: null means stay NaN (getter NaN-safe)
        assertTrue(Double.isNaN(s.rates.answerMean30s));
        assertTrue(Double.isNaN(s.rates.pcieMean30s));
        assertTrue(Double.isNaN(s.rates.answerMean30s()));
        assertTrue(Double.isNaN(s.rates.pcieMean30s()));

        assertTrue(Double.isNaN(s.cpu.load1));
        assertTrue(Double.isNaN(s.cpu.load5));
        assertTrue(Double.isNaN(s.cpu.load15));
        assertEquals(0, s.cpu.coresPct.length); // null array -> empty
        assertTrue(Double.isNaN(s.cpu.tempC));

        assertEquals(1, s.gpus.length);
        assertTrue(Double.isNaN(s.gpus[0].utilPct));
        assertTrue(Double.isNaN(s.gpus[0].tempC));
        assertTrue(Double.isNaN(s.gpus[0].powerW));
        assertTrue(Double.isNaN(s.gpus[0].pcieRxMibS));
        assertEquals(5.0, s.gpus[0].pcieTxMibS, EPS);
        assertFalse(s.gpus[0].pcieCounters);

        assertTrue(Double.isNaN(s.mem.totalGib));
        assertTrue(Double.isNaN(s.mem.usedGib));
        assertTrue(Double.isNaN(s.mem.availGib));
        assertTrue(Double.isNaN(s.mem.swapGib));
        assertTrue(Double.isNaN(s.mem.hugepagesMib));
        assertTrue(Double.isNaN(s.disk.readMibS));
        assertTrue(Double.isNaN(s.disk.writeMibS));
        assertTrue(Double.isNaN(s.disk.ioPct));
        // null-rate disk rows: strings survive, sensors are gaps
        assertEquals(1, s.disk.top.length);
        assertEquals(7, s.disk.top[0].pid);
        assertNull(s.disk.top[0].cmd);
        assertTrue(Double.isNaN(s.disk.top[0].readMibS));
        assertTrue(Double.isNaN(s.disk.top[0].writeMibS));
        assertEquals(1, s.disk.fs.length);
        assertEquals("/", s.disk.fs[0].mount);
        assertNull(s.disk.fs[0].device);
        assertNull(s.disk.fs[0].fstype);
        assertTrue(Double.isNaN(s.disk.fs[0].freeGib));
        assertTrue(Double.isNaN(s.disk.fs[0].totalGib));
        assertTrue(Double.isNaN(s.disk.fs[0].pct));
        assertTrue(Double.isNaN(s.net.rxMibS));
        assertTrue(Double.isNaN(s.net.txMibS));

        // procs rows: null strings stay null, sensors are gaps
        assertEquals(5, s.procs.total);
        assertEquals(1, s.procs.top.length);
        assertEquals(9, s.procs.top[0].pid);
        assertNull(s.procs.top[0].name);
        assertNull(s.procs.top[0].cmd);
        assertTrue(Double.isNaN(s.procs.top[0].cpuPct));
        assertTrue(Double.isNaN(s.procs.top[0].memPct));
        assertTrue(Double.isNaN(s.procs.top[0].rssMib));

        // recent rows: null time -> NaN gap, null finish stays null
        assertEquals(1, s.recent.length);
        assertTrue(Double.isNaN(s.recent[0].time));
        assertNull(s.recent[0].finish);

        // comfy: explicit strings kept, pct null -> NaN
        assertEquals("active", s.comfy.state);
        assertEquals("comfy", s.comfy.nodeClass);
        assertEquals("up", s.comfy.link);
        assertTrue(Double.isNaN(s.comfy.pct));
    }

    @Test
    public void parseEmptyObjectYieldsDefaults() throws JSONException {
        Snapshot s = SnapshotParser.parse("{}");

        // ts is 0, never NaN: a NaN ts would poison MonitorView's dedupe
        // and viewport state (0 degrades to "no point yet")
        assertEquals(0.0, s.ts, 0.0);
        assertNull(s.build);
        assertFalse(s.powerEnabled);

        assertNotNull(s.engine);
        assertFalse(s.engine.up);
        assertFalse(s.engine.known);
        assertNull(s.engine.reason);
        assertNull(s.engine.modelId);
        assertNull(s.engine.state);
        assertEquals(0, s.engine.context);
        assertEquals(0, s.engine.parallel);
        assertNull(s.engine.loading);

        assertNull(s.live);
        assertEquals(0, s.slots.length);
        assertEquals(0, s.requests.length);
        assertNotNull(s.queue);
        assertEquals(0, s.queue.queued);
        assertTrue(Double.isNaN(s.queue.oldestQueueS));
        assertNull(s.rates);
        assertNull(s.topology);
        assertEquals(0, s.devices.length);

        assertNotNull(s.cpu);
        assertTrue(Double.isNaN(s.cpu.load1));
        assertEquals(0, s.cpu.coresPct.length);
        assertTrue(Double.isNaN(s.cpu.tempC));
        assertEquals(0, s.gpus.length);
        assertNotNull(s.mem);
        assertTrue(Double.isNaN(s.mem.totalGib));
        assertNotNull(s.disk);
        assertTrue(Double.isNaN(s.disk.readMibS));
        assertNotNull(s.net);
        assertTrue(Double.isNaN(s.net.rxMibS));
        assertTrue(Double.isNaN(s.net.txMibS));

        // totals/procs never null: neutral 0 shapes
        assertNotNull(s.totals);
        assertEquals(0L, s.totals.promptTokens);
        assertEquals(0L, s.totals.requests);
        assertNotNull(s.procs);
        assertEquals(0, s.procs.total);
        assertEquals(0, s.procs.top.length);
        // disk arrays never null
        assertEquals(0, s.disk.top.length);
        assertEquals(0, s.disk.fs.length);
        // recent never null: empty when the block is absent
        assertNotNull(s.recent);
        assertEquals(0, s.recent.length);

        // comfy state/link are never null: honest defaults
        assertNotNull(s.comfy);
        assertEquals("unknown", s.comfy.state);
        assertNull(s.comfy.nodeClass);
        assertEquals("down", s.comfy.link);
        assertTrue(Double.isNaN(s.comfy.pct));
    }

    @Test
    public void parsePartialObject() throws JSONException {
        Snapshot s = SnapshotParser.parse(
                "{\"ts\": 5.5, \"power_enabled\": true,"
                        + " \"engine\": {\"up\": true}}");

        assertEquals(5.5, s.ts, EPS);
        assertTrue(s.powerEnabled);
        assertTrue(s.engine.up);
        assertFalse(s.engine.known);
        assertNull(s.engine.reason);
    }

    @Test
    public void parseJunkValuesFallBackToDefaults() throws JSONException {
        Snapshot s = SnapshotParser.parse(JUNK);

        // counters: junk/null -> 0
        assertEquals(0L, s.totals.promptTokens);
        assertEquals(0L, s.totals.requests);
        assertTrue(Double.isNaN(s.rates.outputTokensServerCounter));

        // gpu pcie: junk sensor -> NaN, non-boolean string -> false
        assertEquals(1, s.gpus.length);
        assertTrue(Double.isNaN(s.gpus[0].pcieRxMibS));
        assertTrue(Double.isNaN(s.gpus[0].pcieTxMibS));
        assertFalse(s.gpus[0].pcieCounters);

        // mem: junk/null sensors -> NaN
        assertTrue(Double.isNaN(s.mem.swapGib));
        assertTrue(Double.isNaN(s.mem.hugepagesMib));

        // disk rows: junk pid -> 0, junk sensors -> NaN, junk array -> NaN
        assertEquals(1, s.disk.top.length);
        assertEquals(0, s.disk.top[0].pid);
        assertTrue(Double.isNaN(s.disk.top[0].readMibS));
        assertEquals(1, s.disk.fs.length);
        assertTrue(Double.isNaN(s.disk.fs[0].pct));
        assertTrue(Double.isNaN(s.disk.fs[0].freeGib));

        // procs: junk counters -> 0, junk/array/object sensors -> NaN
        assertEquals(0, s.procs.total);
        assertEquals(1, s.procs.top.length);
        assertEquals(0, s.procs.top[0].pid);
        assertNull(s.procs.top[0].name);
        assertTrue(Double.isNaN(s.procs.top[0].cpuPct));
        assertTrue(Double.isNaN(s.procs.top[0].memPct));
        assertTrue(Double.isNaN(s.procs.top[0].rssMib));

        // recent: a non-dict row becomes an inert default entry (NaN/null,
        // the lamp never fires on it); a row missing time gaps to NaN
        assertEquals(2, s.recent.length);
        assertTrue(Double.isNaN(s.recent[0].time));
        assertNull(s.recent[0].finish);
        assertTrue(Double.isNaN(s.recent[1].time));
        assertEquals("error", s.recent[1].finish);
    }

    @Test
    public void parseRecentReducedToTimeFinish() throws JSONException {
        Snapshot s = SnapshotParser.parse("{"
                + " \"ts\": 1734690000.0,"
                + " \"recent\": ["
                + "   {\"time\": 1734689880.0, \"finish\": \"ok\"},"
                + "   {\"time\": 1734689995.0, \"finish\": \"error\"},"
                + "   {\"time\": null, \"finish\": \"error\"},"
                + "   {\"finish\": \"error\"},"
                + "   \"junk\","
                + "   {\"time\": 1734689996.0, \"extra\": 1}]"
                + "}");

        assertEquals(6, s.recent.length);
        // the Error lamp's inputs ride verbatim (errors120 formula inputs)
        assertEquals(1734689880.0, s.recent[0].time, EPS);
        assertEquals("ok", s.recent[0].finish);
        assertEquals(1734689995.0, s.recent[1].time, EPS);
        assertEquals("error", s.recent[1].finish);
        // null/missing time -> NaN (the lamp never fires on the row);
        // missing finish -> null; a non-dict row -> inert default entry
        assertTrue(Double.isNaN(s.recent[2].time));
        assertEquals("error", s.recent[2].finish);
        assertTrue(Double.isNaN(s.recent[3].time));
        assertEquals("error", s.recent[3].finish);
        assertTrue(Double.isNaN(s.recent[4].time));
        assertNull(s.recent[4].finish);
        // unknown row keys are ignored
        assertEquals(1734689996.0, s.recent[5].time, EPS);
        assertNull(s.recent[5].finish);
    }

    @Test
    public void parseRecentAbsentOrJunk() throws JSONException {
        // absent block -> empty, never null (the projection emits [] then)
        Snapshot a = SnapshotParser.parse("{\"ts\": 1.0}");
        assertNotNull(a.recent);
        assertEquals(0, a.recent.length);
        // wrong-typed block -> empty, never a crash
        Snapshot b = SnapshotParser.parse("{\"recent\": \"junk\"}");
        assertNotNull(b.recent);
        assertEquals(0, b.recent.length);
        Snapshot c = SnapshotParser.parse("{\"recent\": []}");
        assertNotNull(c.recent);
        assertEquals(0, c.recent.length);
    }

    /** A slot-less request row carries slot: null (or no key at all): the
     *  row must read as slot-less (-1), never as slot 0 — 0 is a real slot. */
    @Test
    public void parseRequestSlotNullIsSlotLess() throws JSONException {
        String json = "{\"requests\": ["
                + " {\"id\": \"a\", \"state\": \"queued\", \"slot\": null},"
                + " {\"id\": \"b\", \"state\": \"reading\"}"
                + "]}";
        Snapshot s = SnapshotParser.parse(json);
        assertEquals(2, s.requests.length);
        assertEquals(-1, s.requests[0].slot);
        assertEquals(-1, s.requests[1].slot);
    }

    /** held/gen presence travels like the prompt counters: the slot plate
     *  hides a line whose counter is null and prints «—» for held. */
    @Test
    public void parseSlotHeldGeneratedKnownFlags() throws JSONException {
        String json = "{\"slots\": ["
                + " {\"slot\": 0, \"state\": \"decoding\", \"held_tokens\": 7040,"
                + " \"prompt_tokens\": 5800, \"generated\": 1240},"
                + " {\"slot\": 1, \"state\": \"idle\"}"
                + "]}";
        Snapshot s = SnapshotParser.parse(json);
        assertTrue(s.slots[0].heldTokensKnown);
        assertTrue(s.slots[0].generatedKnown);
        assertTrue(s.slots[0].promptTokensKnown);
        assertFalse(s.slots[1].heldTokensKnown);
        assertFalse(s.slots[1].generatedKnown);
        assertEquals(0L, s.slots[1].heldTokens);
    }

    @Test
    public void parseEngineLoading() throws JSONException {
        Snapshot s = SnapshotParser.parse(
                "{\"engine\": {\"up\": true, \"known\": true,"
                        + " \"state\": \"loading\","
                        + " \"loading\": {\"model_id\": \"qwen3-x\","
                        + "   \"since\": 1734689900.0, \"ttl_sec\": 120}}}");

        assertNotNull(s.engine.loading);
        assertEquals("qwen3-x", s.engine.loading.modelId);
        assertEquals(1734689900.0, s.engine.loading.since, EPS);
        assertEquals(120, s.engine.loading.ttlSec);
    }

    @Test
    public void parseRejectsMalformedJson() {
        try {
            SnapshotParser.parse("{not json");
            fail("expected JSONException");
        } catch (JSONException expected) {
            // malformed input must surface as JSONException
        }
    }

    // ---------------------------------------------------------- models tests

    @Test
    public void parseModelsNormal() throws JSONException {
        ModelsSnapshot m = SnapshotParser.parseModels(MODELS_NORMAL);

        assertEquals("qwen4-35b-a3b-ud-q4_k_xl-p16-256k", m.current);

        assertEquals(2, m.items.length);
        ModelsSnapshot.Item i0 = m.items[0];
        assertEquals("qwen4-35b-a3b-ud-q4_k_xl-p16-256k", i0.id);
        assertEquals("Qwen4 35B A3B UD Q6", i0.name);
        assertEquals("qwen4", i0.family);
        assertEquals(262144, i0.context);
        assertEquals(14, i0.parallel);
        assertTrue(i0.running);
        ModelsSnapshot.Item i1 = m.items[1];
        assertEquals("swift-1.5-iq3_s", i1.id);
        assertEquals(0, i1.context);
        assertEquals(0, i1.parallel);
        assertFalse(i1.running);

        assertEquals(2, m.speeds.length);
        ModelsSnapshot.Speed sp0 = m.speeds[0];
        assertEquals("qwen4-35b-a3b-ud-q4_k_xl-p16-256k", sp0.model);
        assertEquals(42, sp0.requests);
        assertEquals(38.2, sp0.tpsStream, EPS);
        assertEquals(41.7, sp0.tps, EPS);
        assertTrue(sp0.active);
        ModelsSnapshot.Speed sp1 = m.speeds[1];
        assertEquals("swift-1.5-iq3_s", sp1.model);
        assertEquals(0.0, sp1.tpsStream, EPS);
        assertEquals(12.5, sp1.tps, EPS);
        assertFalse(sp1.active);
    }

    @Test
    public void parseModelsDegradedThrowsWithErrorText() throws JSONException {
        // the server's degraded 200 body must reach the ModelsActivity
        // error plate: "list could not be read" must not look like
        // "no models" (server/app.py embeds the error for exactly this)
        try {
            SnapshotParser.parseModels(MODELS_DEGRADED);
            fail("degraded body must throw");
        } catch (JSONException e) {
            assertEquals("starter scan failed", e.getMessage());
        }
    }

    @Test
    public void parseModelsDefaults() throws JSONException {
        ModelsSnapshot m = SnapshotParser.parseModels("{}");

        assertNull(m.current);
        assertNotNull(m.items);
        assertNotNull(m.speeds);
        assertEquals(0, m.items.length);
        assertEquals(0, m.speeds.length);
    }

    // --------------------------------------------------------- history tests

    @Test
    public void parseHistoryFullPoint() throws JSONException {
        HistoryPoint[] p = SnapshotParser.parseHistory(HISTORY_FULL);

        assertEquals(1, p.length);
        HistoryPoint h = p[0];
        assertEquals(1734690000.0, h.ts, EPS);
        assertEquals(0.5, h.cpuLoad1, EPS);
        assertEquals(0.4, h.cpuLoad5, EPS);
        assertEquals(0.3, h.cpuLoad15, EPS);
        assertEquals(55.0, h.cpuTemp, EPS);
        // wave-2: the per-core grid series (per-element: junk-tolerant)
        assertEquals(2, h.coresPct.length);
        assertEquals(12.0f, h.coresPct[0], 1e-6f);
        assertEquals(8.0f, h.coresPct[1], 1e-6f);
        // per-GPU series aligned by index (pcie_* ignored in Snapshot,
        // but the history point sums rx+tx into gpuPcie)
        assertArrayEquals(new double[]{55.0, 48.0}, h.gpuUtil, EPS);
        assertArrayEquals(new double[]{65.0, 62.0}, h.gpuTemp, EPS);
        // gpuPcie: 100.0 + 50.0 for entry 0; entry 1 carries nulls -> gap
        assertEquals(2, h.gpuPcie.length);
        assertEquals(150.0, h.gpuPcie[0], EPS);
        assertTrue(Double.isNaN(h.gpuPcie[1]));
        // batch-K2: the raw PCIe sides ride the point (the web-mapped
        // overall sum reads them; entry 1 nulls both sides -> gaps)
        assertEquals(2, h.gpuPcieRx.length);
        assertEquals(2, h.gpuPcieTx.length);
        assertEquals(100.0, h.gpuPcieRx[0], EPS);
        assertEquals(50.0, h.gpuPcieTx[0], EPS);
        assertTrue(Double.isNaN(h.gpuPcieRx[1]));
        assertTrue(Double.isNaN(h.gpuPcieTx[1]));
        // batch-K2: the GPU card side-bar feeds (VRAM / power) ride the
        // ring with the same position alignment as the series above
        assertArrayEquals(new double[]{16000.0, 15000.0},
                h.gpuMemUsedMib, EPS);
        assertArrayEquals(new double[]{32768.0, 32768.0},
                h.gpuMemTotalMib, EPS);
        assertArrayEquals(new double[]{180.0, 170.0}, h.gpuPowerW, EPS);
        assertArrayEquals(new double[]{300.0, 300.0},
                h.gpuPowerLimit, EPS);
        // strata.monitor.rates
        assertEquals(42.1, h.ansTokS, EPS);
        assertEquals(1800.0, h.prefillTokS, EPS);
        // offload wave: server 30 s means over the point's rates block
        assertEquals(40.0, h.answerMean30s(), EPS);
        assertEquals(150.0, h.pcieMean30s(), EPS);
        assertEquals(40.0, h.answerMean30s, EPS);
        assertEquals(150.0, h.pcieMean30s, EPS);
        // charts unification C1: the active series reads work.active
        assertEquals(1.0, h.activeNow, EPS);
        // batch-K2 header mapping: the engine known flag + the context
        // window the CtxBar total reads
        assertTrue(h.engineKnown);
        assertEquals(262144.0, h.ctxTokens, EPS);
        // the fixture's single slot carries "busy": non-idle for the busy
        // total, but none of the reading/generating/thinking rows
        assertEquals(1, h.slotBusyCount);
        assertEquals(0, h.slotReadCount);
        assertEquals(0, h.slotGenCount);
        assertEquals(0, h.slotThinkCount);
        // wave-2: the engine device set (PCIe-sum seed parity with web)
        assertArrayEquals(new int[]{0, 1}, h.engineDevs);
        // host idx per GPU (the seed resolves the engine set by idx)
        assertArrayEquals(new int[]{0, 1}, h.gpuIdx);
        // speedHist zero-fill inputs: engine confirmed up + monitor present
        assertTrue(h.engineUp);
        assertTrue(h.hasMonitor);
        // mem/net/disk
        assertEquals(70.0, h.memUsedGiB, EPS);
        assertEquals(50.0, h.memAvailGiB, EPS);
        assertEquals(125.0, h.memTotalGiB, EPS);
        // hugepages_mib is null in the fixture -> gap (the third RAM
        // series breaks the line, never zeroes)
        assertTrue(Double.isNaN(h.memHugepagesMib));
        assertEquals(10.0, h.diskReadMibS, EPS);
        assertEquals(2.0, h.diskWriteMibS, EPS);
        assertEquals(3.0, h.diskIoPct, EPS);
        assertEquals(1.0, h.netRxMiBs, EPS);
        assertEquals(0.5, h.netTxMiB, EPS);
    }

    @Test
    public void parseHistoryNullSensors() throws JSONException {
        HistoryPoint[] p =
                SnapshotParser.parseHistory(HISTORY_NULL_SENSORS);

        assertEquals(1, p.length);
        HistoryPoint h = p[0];
        assertEquals(1734690002.0, h.ts, EPS);
        // present loads stay, null sensor is a gap
        assertEquals(0.0, h.cpuLoad1, EPS);
        assertTrue(Double.isNaN(h.cpuTemp));
        // gpuUtil keeps index alignment: entry 1 has a value, entry 0 gaps
        // (per-element: delta-based array compare does not treat NaN == NaN
        // uniformly across JUnit versions)
        assertEquals(2, h.gpuUtil.length);
        assertTrue(Double.isNaN(h.gpuUtil[0]));
        assertEquals(30.0, h.gpuUtil[1], EPS);
        assertEquals(2, h.gpuTemp.length);
        assertTrue(Double.isNaN(h.gpuTemp[0]));
        assertTrue(Double.isNaN(h.gpuTemp[1]));
        // gpuPcie: entry 0 has null rx/tx -> gap; entry 1 has a junk rx
        // (junk sensor -> NaN -> the whole sum is a gap, never 0+5)
        assertEquals(2, h.gpuPcie.length);
        assertTrue(Double.isNaN(h.gpuPcie[0]));
        assertTrue(Double.isNaN(h.gpuPcie[1]));
        // batch-K2 raw sides: each side stands alone — entry 1's junk rx
        // gaps its rx side while the finite tx side survives
        assertTrue(Double.isNaN(h.gpuPcieRx[0]));
        assertTrue(Double.isNaN(h.gpuPcieTx[0]));
        assertTrue(Double.isNaN(h.gpuPcieRx[1]));
        assertEquals(5.0, h.gpuPcieTx[1], EPS);
        // batch-K2 side-bar feeds: absent counters are gaps, never zeroes
        assertEquals(2, h.gpuMemUsedMib.length);
        assertTrue(Double.isNaN(h.gpuMemUsedMib[0]));
        assertTrue(Double.isNaN(h.gpuMemUsedMib[1]));
        assertTrue(Double.isNaN(h.gpuMemTotalMib[0]));
        assertTrue(Double.isNaN(h.gpuPowerW[0]));
        assertTrue(Double.isNaN(h.gpuPowerLimit[1]));
        // monitor == null -> rates gaps, engineDevs empty, hugepages gap
        assertTrue(Double.isNaN(h.ansTokS));
        assertTrue(Double.isNaN(h.prefillTokS));
        // offload wave: no monitor -> no means, getters stay NaN-safe
        assertTrue(Double.isNaN(h.answerMean30s()));
        assertTrue(Double.isNaN(h.pcieMean30s()));
        // no monitor -> no work block -> the active series is a gap
        assertTrue(Double.isNaN(h.activeNow));
        assertEquals(0, h.engineDevs.length);
        // unproven point: no engine flag, no monitor -> seed stays a gap
        assertFalse(h.engineUp);
        assertFalse(h.hasMonitor);
        // batch-K2 header mapping degrades the same way: no known flag,
        // no context, no slot table
        assertFalse(h.engineKnown);
        assertTrue(Double.isNaN(h.ctxTokens));
        assertEquals(0, h.slotReadCount);
        assertEquals(0, h.slotGenCount);
        assertEquals(0, h.slotThinkCount);
        assertEquals(0, h.slotBusyCount);
        assertEquals(0, h.coresPct.length);
        assertTrue(Double.isNaN(h.memUsedGiB));
        assertTrue(Double.isNaN(h.memAvailGiB));
        assertTrue(Double.isNaN(h.memTotalGiB));
        assertTrue(Double.isNaN(h.memHugepagesMib));
        assertTrue(Double.isNaN(h.diskReadMibS));
        assertTrue(Double.isNaN(h.diskWriteMibS));
        assertTrue(Double.isNaN(h.diskIoPct));
        assertTrue(Double.isNaN(h.netRxMiBs));
        assertTrue(Double.isNaN(h.netTxMiB));
    }

    /** batch-K2 header mapping: the slot-state counts, the context total
     *  and the known flag the badge/chips/CtxBar read from the ring. */
    @Test
    public void parseHistoryK2HeaderMapping() throws JSONException {
        HistoryPoint[] p = SnapshotParser.parseHistory(HISTORY_K2_HEADER);

        assertEquals(2, p.length);
        HistoryPoint h = p[0];
        assertEquals(1734690001.0, h.ts, EPS);
        assertTrue(h.engineUp);
        assertTrue(h.engineKnown);
        assertEquals(131072.0, h.ctxTokens, EPS);
        assertEquals(3.0, h.activeNow, EPS);
        // reading -> 1; decoding + generating -> 2 (the chip row merges
        // them); thinking -> 1; idle does not count; "busy" (defensive
        // any-string state) counts as busy only; the state-less entry
        // counts as nothing
        assertEquals(1, h.slotReadCount);
        assertEquals(2, h.slotGenCount);
        assertEquals(1, h.slotThinkCount);
        assertEquals(5, h.slotBusyCount);
        // no monitor work block -> the rates are still parsed (the point
        // carries a rates block), the engine devs stay empty
        assertEquals(0, h.engineDevs.length);

        // the second point: engine without the known flag -> unknown,
        // no monitor -> no context, no slots (the badge's fallback path)
        HistoryPoint h2 = p[1];
        assertTrue(h2.engineUp);
        assertFalse(h2.engineKnown);
        assertTrue(Double.isNaN(h2.ctxTokens));
        assertTrue(Double.isNaN(h2.activeNow));
        assertEquals(0, h2.slotBusyCount);
    }

    @Test
    public void parseHistoryWave2Fields() throws JSONException {
        // coresPct (present, with junk/null entries), hugepages (present),
        // engine_devs (present, junk variants) — the wave-2 seed series
        HistoryPoint[] p = SnapshotParser.parseHistory("{"
                + " \"points\": ["
                + "   {\"ts\": 10.0,"
                + "    \"cpu\": {\"cores_pct\": [12.5, \"junk\", null,"
                + "      80.0, 3]},"
                + "    \"mem\": {\"hugepages_mib\": 47964},"
                + "    \"strata\": {\"monitor\": {\"engine_devs\": [0, 1]}}},"
                + "   {\"ts\": 11.0,"
                + "    \"strata\": {\"monitor\": {\"engine_devs\": \"junk\"}}},"
                + "   {\"ts\": 12.0,"
                + "    \"cpu\": {\"cores_pct\": \"junk\"},"
                + "    \"strata\": {\"monitor\": {"
                + "      \"engine_devs\": [0, \"junk\", null]}}}"
                + "]}");

        assertEquals(3, p.length);

        // point 0: all three series present
        HistoryPoint h0 = p[0];
        assertEquals(5, h0.coresPct.length);
        assertEquals(12.5f, h0.coresPct[0], 1e-6f);
        assertTrue(Double.isNaN(h0.coresPct[1]));  // junk entry -> gap
        assertTrue(Double.isNaN(h0.coresPct[2]));  // null entry -> gap
        assertEquals(80.0f, h0.coresPct[3], 1e-6f);
        assertEquals(3.0f, h0.coresPct[4], 1e-6f);  // int -> float
        assertEquals(47964.0, h0.memHugepagesMib, EPS);
        assertArrayEquals(new int[]{0, 1}, h0.engineDevs);

        // point 1: junk engine_devs (not a list) -> empty; no cpu/mem
        HistoryPoint h1 = p[1];
        assertEquals(0, h1.engineDevs.length);
        assertEquals(0, h1.coresPct.length);
        assertTrue(Double.isNaN(h1.memHugepagesMib));

        // point 2: junk cores_pct (not a list) -> empty; engine_devs with
        // junk/null entries -> the integer rule (0), positions kept
        HistoryPoint h2 = p[2];
        assertEquals(0, h2.coresPct.length);
        assertEquals(3, h2.engineDevs.length);
        assertEquals(0, h2.engineDevs[0]);
        assertEquals(0, h2.engineDevs[1]);
        assertEquals(0, h2.engineDevs[2]);
    }

    @Test
    public void parseHistoryKioskMeansPresent() throws JSONException {
        // offload wave (GET /api/kiosk/history): each point's
        // strata.monitor.rates carries the server-side 30 s means
        HistoryPoint[] p = SnapshotParser.parseHistory("{"
                + " \"points\": [{\"ts\": 100.0,"
                + "   \"strata\": {\"monitor\": {\"rates\": {"
                + "     \"answer_mean_30s\": 166.2,"
                + "     \"pcie_mean_30s\": 278.2}}}}]}");

        assertEquals(1, p.length);
        assertEquals(166.2, p[0].answerMean30s(), EPS);
        assertEquals(278.2, p[0].pcieMean30s(), EPS);
        // getters are plain field access — NaN-safe, no surprises
        // (delta form: JUnit rejects assertEquals on bare doubles)
        assertEquals(p[0].answerMean30s, p[0].answerMean30s(), EPS);
        assertEquals(p[0].pcieMean30s, p[0].pcieMean30s(), EPS);
    }

    @Test
    public void parseHistoryKioskMeansAbsentOrNullAreGap() throws JSONException {
        // absent rates block, rates without the keys, and explicit nulls
        // (a gap point carries a gap mean) all yield NaN — the mean line
        // breaks together with the raw series, never zeroes
        HistoryPoint[] p = SnapshotParser.parseHistory("{"
                + " \"points\": ["
                + "   {\"ts\": 100.0},"
                + "   {\"ts\": 101.0, \"strata\": {\"monitor\": {}}},"
                + "   {\"ts\": 102.0, \"strata\": {\"monitor\": {"
                + "     \"rates\": {\"answer_tok_s\": 10.0}}}},"
                + "   {\"ts\": 103.0, \"strata\": {\"monitor\": {"
                + "     \"rates\": {\"answer_mean_30s\": null,"
                + "       \"pcie_mean_30s\": null}}}}]}");

        assertEquals(4, p.length);
        for (int i = 0; i < p.length; i++) {
            assertTrue(Double.isNaN(p[i].answerMean30s()));
            assertTrue(Double.isNaN(p[i].pcieMean30s()));
        }
    }

    @Test
    public void parseHistoryKioskUnknownKeysTolerated() throws JSONException {
        // the kiosk projection trims cores_pct and may grow keys; unknown
        // wire keys must not break parsing and the known fields stay exact
        HistoryPoint[] p = SnapshotParser.parseHistory("{"
                + " \"points\": [{\"ts\": 100.0, \"future_block\": {\"a\": 1},"
                + "   \"strata\": {\"monitor\": {"
                + "     \"rates\": {\"answer_mean_30s\": 12.5,"
                + "       \"pcie_mean_30s\": 34.5,"
                + "       \"mystery\": [1, 2, \"x\"]}}}}]}");

        assertEquals(1, p.length);
        assertEquals(12.5, p[0].answerMean30s(), EPS);
        assertEquals(34.5, p[0].pcieMean30s(), EPS);
        // kiosk wire carries no cores_pct: the field stays an empty array
        assertEquals(0, p[0].coresPct.length);
    }

    @Test
    public void parseHistoryActiveNowGapVariants() throws JSONException {
        // charts unification C1: the active mini chart reads the ring's
        // strata.monitor.work.active — every shape that carries no number
        // there is a gap (NaN), never an invented zero
        HistoryPoint[] p = SnapshotParser.parseHistory("{"
                + " \"points\": ["
                + "   {\"ts\": 100.0},"
                + "   {\"ts\": 101.0, \"strata\": {\"monitor\": {}}},"
                + "   {\"ts\": 102.0, \"strata\": {\"monitor\":"
                + "     {\"work\": null}}},"
                + "   {\"ts\": 103.0, \"strata\": {\"monitor\":"
                + "     {\"work\": {\"slots\": []}}}},"
                + "   {\"ts\": 104.0, \"strata\": {\"monitor\":"
                + "     {\"work\": {\"active\": null}}}},"
                + "   {\"ts\": 105.0, \"strata\": {\"monitor\":"
                + "     {\"work\": {\"active\": \"junk\"}}}},"
                + "   {\"ts\": 106.0, \"strata\": {\"monitor\":"
                + "     {\"work\": \"junk\"}}},"
                + "   {\"ts\": 107.0, \"strata\": {\"monitor\":"
                + "     {\"work\": {\"active\": 7}}}}]}");

        assertEquals(8, p.length);
        for (int i = 0; i < 7; i++) {
            assertTrue("point " + i + " has no active number -> gap",
                    Double.isNaN(p[i].activeNow));
        }
        // the wire value passes through untouched (int on the wire ->
        // double sample, exactly like the other rate fields)
        assertEquals(7.0, p[7].activeNow, EPS);
    }

    @Test
    public void parseHistoryEmptyPoints() throws JSONException {
        HistoryPoint[] p = SnapshotParser.parseHistory("{\"points\": []}");

        assertNotNull(p);
        assertEquals(0, p.length);
    }

    @Test
    public void parseHistoryMissingKeys() throws JSONException {
        HistoryPoint[] p = SnapshotParser.parseHistory(
                "{\"points\": ["
                        + "   {},"
                        + "   {\"ts\": 7.0,"
                        + "    \"gpus\": [{\"util_pct\": 10.0},"
                        + "              {\"idx\": 1}]}"
                        + "]}");

        assertEquals(2, p.length);
        // bare point: ts 0, every sensor a gap, gpu arrays empty
        HistoryPoint h0 = p[0];
        assertEquals(0.0, h0.ts, EPS);
        assertTrue(Double.isNaN(h0.cpuLoad1));
        assertTrue(Double.isNaN(h0.cpuTemp));
        assertEquals(0, h0.coresPct.length);
        assertEquals(0, h0.gpuUtil.length);
        assertEquals(0, h0.gpuTemp.length);
        assertEquals(0, h0.gpuPcie.length);
        assertTrue(Double.isNaN(h0.ansTokS));
        assertTrue(Double.isNaN(h0.prefillTokS));
        // no monitor -> no work block -> the active series is a gap
        assertTrue(Double.isNaN(h0.activeNow));
        assertEquals(0, h0.engineDevs.length);
        assertTrue(Double.isNaN(h0.memUsedGiB));
        assertTrue(Double.isNaN(h0.memAvailGiB));
        assertTrue(Double.isNaN(h0.memTotalGiB));
        assertTrue(Double.isNaN(h0.memHugepagesMib));
        assertTrue(Double.isNaN(h0.diskReadMibS));
        assertTrue(Double.isNaN(h0.diskWriteMibS));
        assertTrue(Double.isNaN(h0.diskIoPct));
        assertTrue(Double.isNaN(h0.netRxMiBs));
        assertTrue(Double.isNaN(h0.netTxMiB));

        // gpu arrays stay aligned even when entries miss fields
        HistoryPoint h1 = p[1];
        assertEquals(7.0, h1.ts, EPS);
        assertEquals(2, h1.gpuUtil.length);
        assertEquals(10.0, h1.gpuUtil[0], EPS);
        assertTrue(Double.isNaN(h1.gpuUtil[1]));
        assertEquals(2, h1.gpuTemp.length);
        assertTrue(Double.isNaN(h1.gpuTemp[0]));
        assertTrue(Double.isNaN(h1.gpuTemp[1]));
    }

    @Test
    public void parseHistoryErrorObjectThrows() {
        try {
            SnapshotParser.parseHistory("{\"error\": \"hub not ready\"}");
            fail("expected JSONException");
        } catch (JSONException e) {
            assertEquals("hub not ready", e.getMessage());
        }
    }

    // ------------------------------------------- contract wave 2026-12-20

    /** instance/model/source ride at the top level; unknown keys inside the
     *  model block (vision) must not break the parse. */
    @Test
    public void parseInstanceModelSource() throws JSONException {
        String json = "{"
                + "\"instance\": {\"id\": \"i-1\", \"state\": \"ready\","
                + " \"server\": \"rig-6\", \"boot_time\": 1734686400.0,"
                + " \"uptime_s\": 3600},"
                + "\"model\": {\"id\": \"m-1\", \"loaded\": true,"
                + " \"context\": 262144, \"parallel\": 14,"
                + " \"vision\": {\"enabled\": false}},"
                + "\"source\": \"nvml\"}";
        Snapshot s = SnapshotParser.parse(json);
        assertNotNull(s.instance);
        assertEquals("i-1", s.instance.id);
        assertEquals("ready", s.instance.state);
        assertEquals("rig-6", s.instance.server);
        assertEquals(1734686400.0, s.instance.bootTime, EPS);
        assertEquals(3600.0, s.instance.uptimeS, EPS);
        assertNotNull(s.model);
        assertEquals("m-1", s.model.id);
        assertTrue(s.model.loaded);
        assertTrue(s.model.loadedKnown);
        assertEquals(262144, s.model.context);
        assertEquals(14, s.model.parallel);
        assertEquals("nvml", s.source);
    }

    /** A monitor-less snapshot carries nulls; a model block without the
     *  loaded key keeps loadedKnown false (the badge's «неизвестно»). */
    @Test
    public void parseModelLoadedPresence() throws JSONException {
        Snapshot bare = SnapshotParser.parse("{}");
        assertNull(bare.instance);
        assertNull(bare.model);
        assertNull(bare.source);
        Snapshot noLoaded = SnapshotParser.parse(
                "{\"model\": {\"id\": \"m\", \"context\": 8192}}");
        assertFalse(noLoaded.model.loaded);
        assertFalse(noLoaded.model.loadedKnown);
        Snapshot loadedFalse = SnapshotParser.parse(
                "{\"model\": {\"loaded\": false}}");
        assertFalse(loadedFalse.model.loaded);
        assertTrue(loadedFalse.model.loadedKnown);
    }

    /** The queue card's second row reads the extended counters. */
    @Test
    public void parseQueueExtendedCounters() throws JSONException {
        String json = "{\"queue\": {\"queued\": 2, \"waiting\": 1,"
                + " \"groups\": 3, \"occupied_slots\": 4,"
                + " \"outside_slots\": 5, \"queue_timeouts\": 6,"
                + " \"client_disconnect_cancels\": 7}}";
        Snapshot s = SnapshotParser.parse(json);
        assertEquals(2, s.queue.queued);
        assertEquals(1, s.queue.waiting);
        assertEquals(3, s.queue.groups);
        assertEquals(4, s.queue.occupiedSlots);
        assertEquals(5, s.queue.outsideSlots);
        assertEquals(6, s.queue.queueTimeouts);
        assertEquals(7, s.queue.clientDisconnectCancels);
    }

    /** group/replica on slots and requests travel with presence flags: the
     *  slot plate prints «G<group>», the live table «R<replica>/S<slot>». */
    @Test
    public void parseGroupReplicaPresence() throws JSONException {
        String json = "{"
                + "\"slots\": [{\"slot\": 0, \"state\": \"busy\","
                + " \"group\": 1, \"replica\": 2},"
                + " {\"slot\": 1, \"state\": \"idle\"}],"
                + "\"requests\": [{\"id\": \"r1\", \"slot\": 0,"
                + " \"group\": 1, \"replica\": 2,"
                + " \"prompt_tokens\": 100, \"prompt_read\": null},"
                + " {\"id\": \"r2\", \"slot\": null}]}";
        Snapshot s = SnapshotParser.parse(json);
        assertEquals(1, s.slots[0].group);
        assertEquals(2, s.slots[0].replica);
        assertTrue(s.slots[0].groupKnown);
        assertTrue(s.slots[0].replicaKnown);
        assertFalse(s.slots[1].groupKnown);
        assertFalse(s.slots[1].replicaKnown);
        assertEquals(1, s.requests[0].group);
        assertEquals(2, s.requests[0].replica);
        assertTrue(s.requests[0].replicaKnown);
        assertTrue(s.requests[0].promptTokensKnown);
        assertFalse(s.requests[0].promptReadKnown);
        assertEquals(-1, s.requests[1].slot);
        assertFalse(s.requests[1].replicaKnown);
    }

    /** recent rows carry the whole table row; the Error lamp keys stay. */
    @Test
    public void parseRecentFullRow() throws JSONException {
        String json = "{\"recent\": [{\"id\": \"r1\","
                + " \"time\": 1734689983.0, \"finish\": \"stop\","
                + " \"duration_s\": 2.7, \"prompt_tokens\": 900,"
                + " \"reused\": 700, \"output_tokens\": 121,"
                + " \"prompt_ms\": 520.0, \"decode_ms\": 1600.0,"
                + " \"first_engine_token_s\": 0.2},"
                + " {\"id\": \"r2\", \"finish\": \"error\"}]}";
        Snapshot s = SnapshotParser.parse(json);
        assertEquals(2, s.recent.length);
        assertEquals("r1", s.recent[0].id);
        assertEquals("stop", s.recent[0].finish);
        assertEquals(2.7, s.recent[0].durationS, EPS);
        assertEquals(900L, s.recent[0].promptTokens);
        assertEquals(700L, s.recent[0].reused);
        assertEquals(121L, s.recent[0].outputTokens);
        assertTrue(s.recent[0].reusedKnown);
        assertEquals(520.0, s.recent[0].promptMs, EPS);
        assertEquals(1600.0, s.recent[0].decodeMs, EPS);
        assertEquals(0.2, s.recent[0].firstEngineTokenS, EPS);
        // a row without counters keeps the lamp keys and NaN sensors
        assertEquals("error", s.recent[1].finish);
        assertTrue(Double.isNaN(s.recent[1].time));
        assertFalse(s.recent[1].promptTokensKnown);
        assertTrue(Double.isNaN(s.recent[1].decodeMs));
    }

    /** topology keeps stages/source/resolved for the devices hint. */
    @Test
    public void parseTopologyStagesSourceResolved() throws JSONException {
        String json = "{\"topology\": {\"mode\": \"split\","
                + " \"stages\": [{\"stage\": 0, \"layer_start\": 0,"
                + " \"layer_end\": 15, \"engine_ordinal\": 0,"
                + " \"device_index\": 0}],"
                + " \"source\": \"nvml\", \"resolved\": true}}";
        Snapshot s = SnapshotParser.parse(json);
        assertNotNull(s.topology);
        assertEquals(1, s.topology.stages.length);
        assertEquals(0, s.topology.stages[0].layerStart);
        assertEquals(15, s.topology.stages[0].layerEnd);
        assertEquals(0, s.topology.stages[0].deviceIndex);
        assertEquals("nvml", s.topology.source);
        assertTrue(s.topology.resolved);
    }

    /** devices carry the PCIe link keys; absent keys coerce to 0 («?»). */
    @Test
    public void parseDevicePcieKeys() throws JSONException {
        String json = "{\"devices\": ["
                + " {\"index\": 0, \"pcie_gen\": 3, \"pcie_gen_max\": 4,"
                + "  \"pcie_width\": 16, \"pcie_width_max\": 16},"
                + " {\"index\": 1}]}";
        Snapshot s = SnapshotParser.parse(json);
        assertEquals(3, s.devices[0].pcieGen);
        assertEquals(4, s.devices[0].pcieGenMax);
        assertEquals(16, s.devices[0].pcieWidth);
        assertEquals(16, s.devices[0].pcieWidthMax);
        assertEquals(0, s.devices[1].pcieGen);
        assertEquals(0, s.devices[1].pcieWidthMax);
    }
}
