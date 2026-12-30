package org.rigweb.kiosk.net;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Lenient parser for the kiosk API payloads (contract: android/rig-web-kiosk/docs/API.md).
 *
 * Pure org.json, zero android.* imports — unit-testable on the JVM. Every
 * missing/null key falls back to the mapping rule defaults: sensor numbers
 * NaN, integer counts 0, strings null, arrays empty, optional nested objects
 * null. An empty object {@code {}} parses into a valid default Snapshot.
 */
public final class SnapshotParser {

    private SnapshotParser() {
    }

    // ------------------------------------------------------------------ state

    /** Parse GET /api/kiosk/state. Throws JSONException on malformed JSON. */
    public static Snapshot parse(String json) throws JSONException {
        JSONObject root = object(json);

        return new Snapshot(
                // tsOr0, never dbl: a NaN ts would poison MonitorView's
                // dedupe/viewport state (every comparison false, the charts
                // freeze); 0 degrades to "no point yet" instead
                tsOr0(root, "ts"),
                str(root, "build"),
                bool(root, "power_enabled"),
                engine(root.optJSONObject("engine")),
                instance(root.optJSONObject("instance")),
                model(root.optJSONObject("model")),
                str(root, "source"),
                live(root.optJSONObject("live")),
                slots(arr(root, "slots")),
                requests(arr(root, "requests")),
                queue(root.optJSONObject("queue")),
                rates(root.optJSONObject("rates")),
                totals(root.optJSONObject("totals")),
                recent(arr(root, "recent")),
                topology(root.optJSONObject("topology")),
                devices(arr(root, "devices")),
                cpu(root.optJSONObject("cpu")),
                gpus(arr(root, "gpus")),
                mem(root.optJSONObject("mem")),
                disk(root.optJSONObject("disk")),
                net(root.optJSONObject("net")),
                procs(root.optJSONObject("procs")),
                comfy(root.optJSONObject("comfy")));
    }

    private static Snapshot.Engine engine(JSONObject o) {
        if (o == null) {
            return new Snapshot.Engine(false, false, null, null, null, 0, 0,
                    null);
        }
        return new Snapshot.Engine(
                bool(o, "up"),
                bool(o, "known"),
                str(o, "reason"),
                str(o, "model_id"),
                str(o, "state"),
                intg(o, "context"),
                intg(o, "parallel"),
                loading(o.optJSONObject("loading")));
    }

    private static Snapshot.Loading loading(JSONObject o) {
        if (o == null) {
            return null;
        }
        return new Snapshot.Loading(str(o, "model_id"), dbl(o, "since"),
                intg(o, "ttl_sec"));
    }

    private static Snapshot.Instance instance(JSONObject o) {
        if (o == null) {
            return null;
        }
        return new Snapshot.Instance(
                str(o, "id"),
                str(o, "state"),
                str(o, "server"),
                dbl(o, "boot_time"),
                dbl(o, "uptime_s"));
    }

    private static Snapshot.ModelInfo model(JSONObject o) {
        if (o == null) {
            return null;
        }
        return new Snapshot.ModelInfo(
                str(o, "id"),
                bool(o, "loaded"),
                known(o, "loaded"),
                intg(o, "context"),
                intg(o, "parallel"));
    }

    private static Snapshot.Live live(JSONObject o) {
        if (o == null) {
            return null;
        }
        return new Snapshot.Live(
                str(o, "state"),
                str(o, "phase"),
                intg(o, "queued"),
                intg(o, "running"),
                lng(o, "prompt_read"),
                lng(o, "prompt_total"),
                lng(o, "generated"),
                lng(o, "max_tokens"),
                lng(o, "reused"),
                dbl(o, "elapsed_s"),
                dbl(o, "tok_s"),
                dbl(o, "tok_s_mean"),
                dbl(o, "prefill_tok_s_mean"),
                lng(o, "prompt_tokens"),
                known(o, "prompt_tokens"),
                known(o, "prompt_read"));
    }

    private static Snapshot.Slot[] slots(JSONArray a) {
        if (a == null) {
            return new Snapshot.Slot[0];
        }
        Snapshot.Slot[] out = new Snapshot.Slot[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new Snapshot.Slot(i, null, null, 0, 0, 0, 0,
                        Double.NaN, Double.NaN, false, false, false, false,
                        0, 0, false, false);
                continue;
            }
            out[i] = new Snapshot.Slot(
                    intg(o, "slot"),
                    str(o, "state"),
                    str(o, "request_id"),
                    lng(o, "held_tokens"),
                    lng(o, "prompt_tokens"),
                    lng(o, "prompt_read"),
                    lng(o, "generated"),
                    dbl(o, "elapsed_s"),
                    dbl(o, "tok_s"),
                    known(o, "prompt_tokens"),
                    known(o, "prompt_read"),
                    known(o, "held_tokens"),
                    known(o, "generated"),
                    intg(o, "group"),
                    intg(o, "replica"),
                    known(o, "group"),
                    known(o, "replica"));
        }
        return out;
    }

    private static Snapshot.RequestRow[] requests(JSONArray a) {
        if (a == null) {
            return new Snapshot.RequestRow[0];
        }
        Snapshot.RequestRow[] out = new Snapshot.RequestRow[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new Snapshot.RequestRow(null, null, 0, 0, 0, 0,
                        Double.NaN, Double.NaN, Double.NaN,
                        false, false, false, 0, 0, false, false);
                continue;
            }
            out[i] = new Snapshot.RequestRow(
                    str(o, "id"),
                    str(o, "state"),
                    slotIdx(o),
                    lng(o, "prompt_tokens"),
                    lng(o, "prompt_read"),
                    lng(o, "generated"),
                    dbl(o, "first_engine_token_s"),
                    dbl(o, "queued_at"),
                    dbl(o, "admitted_at"),
                    known(o, "prompt_tokens"),
                    known(o, "prompt_read"),
                    known(o, "generated"),
                    intg(o, "group"),
                    intg(o, "replica"),
                    known(o, "group"),
                    known(o, "replica"));
        }
        return out;
    }

    private static Snapshot.QueueInfo queue(JSONObject o) {
        if (o == null) {
            return new Snapshot.QueueInfo(0, 0, 0, Double.NaN, 0, 0,
                    0, 0, 0, 0, 0, 0);
        }
        return new Snapshot.QueueInfo(
                intg(o, "queued"),
                intg(o, "max_queue"),
                intg(o, "admission_rejected"),
                dbl(o, "oldest_queue_s"),
                intg(o, "active"),
                intg(o, "slots_effective"),
                intg(o, "waiting"),
                intg(o, "groups"),
                intg(o, "occupied_slots"),
                intg(o, "outside_slots"),
                intg(o, "queue_timeouts"),
                intg(o, "client_disconnect_cancels"));
    }

    private static Snapshot.Rates rates(JSONObject o) {
        if (o == null) {
            return null;
        }
        return new Snapshot.Rates(dbl(o, "answer_tok_s"),
                dbl(o, "answer_window_s"), dbl(o, "prefill_tok_s"),
                dbl(o, "output_tokens_server_counter"),
                dbl(o, "answer_mean_30s"), dbl(o, "pcie_mean_30s"));
    }

    private static Snapshot.Totals totals(JSONObject o) {
        if (o == null) {
            return new Snapshot.Totals(0L, 0L, 0L);
        }
        return new Snapshot.Totals(lng(o, "prompt_tokens"),
                lng(o, "requests"), lng(o, "output_tokens"));
    }

    /** monitor.recent rows verbatim (the «Последние запросы» table); a
     *  non-dict entry becomes an inert default entry — the Error lamp
     *  never fires on it and the table prints dashes. */
    private static Snapshot.RecentEntry[] recent(JSONArray a) {
        if (a == null) {
            return new Snapshot.RecentEntry[0];
        }
        Snapshot.RecentEntry[] out = new Snapshot.RecentEntry[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new Snapshot.RecentEntry(null, Double.NaN, null,
                        Double.NaN, 0, 0, 0, false, false, false,
                        Double.NaN, Double.NaN, Double.NaN);
                continue;
            }
            out[i] = new Snapshot.RecentEntry(
                    str(o, "id"),
                    dbl(o, "time"),
                    str(o, "finish"),
                    dbl(o, "duration_s"),
                    lng(o, "prompt_tokens"),
                    lng(o, "reused"),
                    lng(o, "output_tokens"),
                    known(o, "prompt_tokens"),
                    known(o, "reused"),
                    known(o, "output_tokens"),
                    dbl(o, "prompt_ms"),
                    dbl(o, "decode_ms"),
                    dbl(o, "first_engine_token_s"));
        }
        return out;
    }

    private static Snapshot.Topology topology(JSONObject o) {
        if (o == null) {
            return null;
        }
        JSONObject ram = o.optJSONObject("ram");
        return new Snapshot.Topology(
                str(o, "mode"),
                str(o, "configured_split"),
                ints(arr(o, "selected_devices")),
                ints(arr(o, "engine_devs")),
                dbl(ram, "used"),
                dbl(ram, "total"),
                stages(arr(o, "stages")),
                str(o, "source"),
                bool(o, "resolved"));
    }

    private static Snapshot.Stage[] stages(JSONArray a) {
        if (a == null) {
            return new Snapshot.Stage[0];
        }
        Snapshot.Stage[] out = new Snapshot.Stage[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new Snapshot.Stage(0, 0, 0, 0, 0);
                continue;
            }
            out[i] = new Snapshot.Stage(
                    intg(o, "stage"),
                    intg(o, "layer_start"),
                    intg(o, "layer_end"),
                    intg(o, "engine_ordinal"),
                    intg(o, "device_index"));
        }
        return out;
    }

    private static Snapshot.MonitorDevice[] devices(JSONArray a) {
        if (a == null) {
            return new Snapshot.MonitorDevice[0];
        }
        Snapshot.MonitorDevice[] out = new Snapshot.MonitorDevice[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new Snapshot.MonitorDevice(i, null, 0, 0,
                        Double.NaN, Double.NaN, Double.NaN, 0,
                        0, 0, 0, 0);
                continue;
            }
            out[i] = new Snapshot.MonitorDevice(
                    intg(o, "index"),
                    str(o, "name"),
                    lng(o, "mem_used"),
                    lng(o, "mem_total"),
                    dbl(o, "util"),
                    dbl(o, "temp"),
                    dbl(o, "power"),
                    intg(o, "power_limit"),
                    intg(o, "pcie_gen"),
                    intg(o, "pcie_gen_max"),
                    intg(o, "pcie_width"),
                    intg(o, "pcie_width_max"));
        }
        return out;
    }

    private static Snapshot.Cpu cpu(JSONObject o) {
        if (o == null) {
            return new Snapshot.Cpu(Double.NaN, Double.NaN, Double.NaN,
                    new float[0], Double.NaN);
        }
        return new Snapshot.Cpu(
                dbl(o, "load1"),
                dbl(o, "load5"),
                dbl(o, "load15"),
                floats(arr(o, "cores_pct")),
                dbl(o, "temp_c"));
    }

    private static Snapshot.Gpu[] gpus(JSONArray a) {
        if (a == null) {
            return new Snapshot.Gpu[0];
        }
        Snapshot.Gpu[] out = new Snapshot.Gpu[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new Snapshot.Gpu(i, null, Double.NaN, 0, 0,
                        Double.NaN, Double.NaN, 0,
                        Double.NaN, Double.NaN, false);
                continue;
            }
            out[i] = new Snapshot.Gpu(
                    intg(o, "idx"),
                    str(o, "name"),
                    dbl(o, "util_pct"),
                    lng(o, "mem_used_mib"),
                    lng(o, "mem_total_mib"),
                    dbl(o, "temp_c"),
                    dbl(o, "power_w"),
                    intg(o, "power_limit"),
                    dbl(o, "pcie_rx_mib_s"),
                    dbl(o, "pcie_tx_mib_s"),
                    bool(o, "pcie_counters"));
        }
        return out;
    }

    private static Snapshot.Mem mem(JSONObject o) {
        if (o == null) {
            return new Snapshot.Mem(Double.NaN, Double.NaN, Double.NaN,
                    Double.NaN, Double.NaN);
        }
        return new Snapshot.Mem(dbl(o, "total_gib"), dbl(o, "used_gib"),
                dbl(o, "avail_gib"),
                dbl(o, "swap_used_gib"), dbl(o, "hugepages_mib"));
    }

    private static Snapshot.Disk disk(JSONObject o) {
        if (o == null) {
            return new Snapshot.Disk(Double.NaN, Double.NaN, Double.NaN,
                    new Snapshot.DiskTopProc[0], new Snapshot.DiskFs[0]);
        }
        return new Snapshot.Disk(dbl(o, "read_mib_s"), dbl(o, "write_mib_s"),
                dbl(o, "io_pct"),
                diskTop(arr(o, "top")), diskFs(arr(o, "fs")));
    }

    private static Snapshot.DiskTopProc[] diskTop(JSONArray a) {
        if (a == null) {
            return new Snapshot.DiskTopProc[0];
        }
        Snapshot.DiskTopProc[] out = new Snapshot.DiskTopProc[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new Snapshot.DiskTopProc(i, null, Double.NaN,
                        Double.NaN);
                continue;
            }
            out[i] = new Snapshot.DiskTopProc(intg(o, "pid"), str(o, "cmd"),
                    dbl(o, "read_mib_s"), dbl(o, "write_mib_s"));
        }
        return out;
    }

    private static Snapshot.DiskFs[] diskFs(JSONArray a) {
        if (a == null) {
            return new Snapshot.DiskFs[0];
        }
        Snapshot.DiskFs[] out = new Snapshot.DiskFs[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new Snapshot.DiskFs(null, null, null, Double.NaN,
                        Double.NaN, Double.NaN);
                continue;
            }
            out[i] = new Snapshot.DiskFs(str(o, "mount"), str(o, "device"),
                    str(o, "fstype"),
                    dbl(o, "free_gib"), dbl(o, "total_gib"), dbl(o, "pct"));
        }
        return out;
    }

    private static Snapshot.Net net(JSONObject o) {
        if (o == null) {
            return new Snapshot.Net(Double.NaN, Double.NaN);
        }
        return new Snapshot.Net(dbl(o, "rx_mib_s"), dbl(o, "tx_mib_s"));
    }

    private static Snapshot.Procs procs(JSONObject o) {
        if (o == null) {
            return new Snapshot.Procs(new Snapshot.Proc[0], 0);
        }
        return new Snapshot.Procs(procRows(arr(o, "top")), intg(o, "total"));
    }

    private static Snapshot.Proc[] procRows(JSONArray a) {
        if (a == null) {
            return new Snapshot.Proc[0];
        }
        Snapshot.Proc[] out = new Snapshot.Proc[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new Snapshot.Proc(i, null, null, Double.NaN,
                        Double.NaN, Double.NaN);
                continue;
            }
            out[i] = new Snapshot.Proc(intg(o, "pid"), str(o, "name"),
                    str(o, "cmd"),
                    dbl(o, "cpu_pct"), dbl(o, "mem_pct"), dbl(o, "rss_mib"));
        }
        return out;
    }

    private static Snapshot.ComfyProgress comfy(JSONObject o) {
        if (o == null) {
            return new Snapshot.ComfyProgress("unknown", null, "down",
                    Double.NaN);
        }
        // state/link are never null in the model: fall back to honest
        // defaults instead of null when the block omits them.
        String state = str(o, "state");
        String link = str(o, "link");
        return new Snapshot.ComfyProgress(
                state != null ? state : "unknown",
                str(o, "node_class"),
                link != null ? link : "down",
                dbl(o, "pct"));
    }

    // ----------------------------------------------------------------- models

    /** Parse GET /api/models. Throws JSONException on malformed JSON and
     *  for the server's degraded 200 body ({@code {"error": ...}}): the
     *  error plate in ModelsActivity must tell "the list could not be read"
     *  apart from "no models", exactly like parseHistory. */
    public static ModelsSnapshot parseModels(String json) throws JSONException {
        JSONObject root = object(json);
        if (!root.isNull("error")) {
            String detail = str(root, "error");
            throw new JSONException(detail != null ? detail : "server error");
        }
        return new ModelsSnapshot(
                str(root, "current"),
                items(arr(root, "items")),
                speeds(arr(root, "speeds")));
    }

    private static ModelsSnapshot.Item[] items(JSONArray a) {
        if (a == null) {
            return new ModelsSnapshot.Item[0];
        }
        ModelsSnapshot.Item[] out = new ModelsSnapshot.Item[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new ModelsSnapshot.Item(null, null, null, 0, 0, false);
                continue;
            }
            out[i] = new ModelsSnapshot.Item(
                    str(o, "id"),
                    str(o, "name"),
                    str(o, "family"),
                    intg(o, "context"),
                    intg(o, "parallel"),
                    bool(o, "running"));
        }
        return out;
    }

    private static ModelsSnapshot.Speed[] speeds(JSONArray a) {
        if (a == null) {
            return new ModelsSnapshot.Speed[0];
        }
        ModelsSnapshot.Speed[] out = new ModelsSnapshot.Speed[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new ModelsSnapshot.Speed(null, 0, Double.NaN,
                        Double.NaN, false);
                continue;
            }
            out[i] = new ModelsSnapshot.Speed(
                    str(o, "model"),
                    intg(o, "requests"),
                    dbl(o, "tps_stream"),
                    dbl(o, "tps"),
                    bool(o, "active"));
        }
        return out;
    }

    // ------------------------------------------------------------------ stats

    /** Parse GET /api/stats (contract: android/rig-web-kiosk/docs/API.md «Статистика»). Throws
     *  JSONException on malformed JSON and for the server's error body
     *  ({@code {"error": "stats unavailable: ..."}}), exactly like
     *  parseModels/parseHistory: the Stats screen must tell «the data
     *  could not be read» apart from «the journal is empty».
     *
     *  first_ts keeps its null (the empty-journal marker); every other
     *  missing key falls back to the generic mapping defaults, so a
     *  degraded/partial answer still parses into a usable snapshot. */
    public static StatsSnapshot parseStats(String json) throws JSONException {
        JSONObject root = object(json);
        if (!root.isNull("error")) {
            String detail = str(root, "error");
            throw new JSONException(detail != null ? detail : "server error");
        }
        // first_ts: null is the empty-journal marker — presence decides
        Double firstTs = known(root, "first_ts") ? dblOrNull(root, "first_ts")
                : null;
        return new StatsSnapshot(
                str(root, "window"),
                lng(root, "bucket_sec"),
                dbl0(root, "from"),
                dbl0(root, "to"),
                firstTs,
                intg(root, "server_tz_offset_sec"),
                statsTotals(root.optJSONObject("totals")),
                buckets(arr(root, "buckets")),
                byModel(arr(root, "by_model")),
                statsSpeeds(arr(root, "speeds")),
                prices(root.optJSONObject("prices")));
    }

    /** Stats aggregate number: 0 when null/missing/not a number — the
     *  lenient mapping of StatsSnapshot (a missing aggregate means
     *  «nothing recorded», unlike the live sensors whose dbl() keeps
     *  NaN to draw a line break instead of a fake zero). */
    private static double dbl0(JSONObject o, String key) {
        if (o == null || o.isNull(key)) {
            return 0.0;
        }
        try {
            double v = o.getDouble(key);
            return Double.isNaN(v) || Double.isInfinite(v) ? 0.0 : v;
        } catch (JSONException e) {
            return 0.0;
        }
    }

    /** The stats totals block (the models snapshot carries its own
     *  totals(JSONObject) with a different shape — the names keep them
     *  apart). */
    private static StatsSnapshot.Totals statsTotals(JSONObject o) {
        if (o == null) {
            return new StatsSnapshot.Totals();
        }
        JSONObject energy = o.optJSONObject("energy_wh");
        return new StatsSnapshot.Totals(
                lng(o, "requests"),
                dbl0(o, "prompt_tokens"),
                dbl0(o, "fresh"),
                dbl0(o, "reused"),
                dbl0(o, "output_tokens"),
                dbl0(o, "prompt_ms"),
                dbl0(o, "decode_ms"),
                dbl0(o, "api_cost_usd"),
                dbl0(o, "api_cost_rub"),
                energy != null ? dbl0(energy, "gpu") : 0.0,
                energy != null ? dbl0(energy, "cpu") : 0.0,
                dbl0(o, "measured_sec"),
                dbl0(o, "energy_rub"));
    }

    private static StatsSnapshot.Bucket[] buckets(JSONArray a) {
        if (a == null) {
            return new StatsSnapshot.Bucket[0];
        }
        StatsSnapshot.Bucket[] out = new StatsSnapshot.Bucket[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new StatsSnapshot.Bucket(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
                continue;
            }
            out[i] = new StatsSnapshot.Bucket(
                    dbl0(o, "t"),
                    dbl0(o, "requests"),
                    dbl0(o, "prompt"),
                    dbl0(o, "fresh"),
                    dbl0(o, "reused"),
                    dbl0(o, "output"),
                    dbl0(o, "gpu_wh"),
                    dbl0(o, "cpu_wh"),
                    dbl0(o, "measured_sec"),
                    dbl0(o, "api_cost_usd"));
        }
        return out;
    }

    private static StatsSnapshot.ModelRow[] byModel(JSONArray a) {
        if (a == null) {
            return new StatsSnapshot.ModelRow[0];
        }
        StatsSnapshot.ModelRow[] out = new StatsSnapshot.ModelRow[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new StatsSnapshot.ModelRow(null, null, 0, 0, 0, 0, 0,
                        0, 0, 0, true);
                continue;
            }
            out[i] = new StatsSnapshot.ModelRow(
                    str(o, "model"),
                    str(o, "model_raw"),
                    dbl0(o, "requests"),
                    dbl0(o, "prompt"),
                    dbl0(o, "fresh"),
                    dbl0(o, "reused"),
                    dbl0(o, "output"),
                    dbl0(o, "decode_ms"),
                    dbl0(o, "last_ts"),
                    dbl0(o, "api_cost_usd"),
                    bool(o, "active"));
        }
        return out;
    }

    /** The stats speeds rows (the models snapshot carries its own
     *  speeds(JSONArray) — same collision as totals above). */
    private static StatsSnapshot.SpeedRow[] statsSpeeds(JSONArray a) {
        if (a == null) {
            return new StatsSnapshot.SpeedRow[0];
        }
        StatsSnapshot.SpeedRow[] out = new StatsSnapshot.SpeedRow[a.length()];
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                out[i] = new StatsSnapshot.SpeedRow(null, null, 0, 0, 0, 0, 0,
                        true);
                continue;
            }
            out[i] = new StatsSnapshot.SpeedRow(
                    str(o, "model"),
                    str(o, "model_raw"),
                    dbl0(o, "tps"),
                    dbl0(o, "tps_stream"),
                    dbl0(o, "requests"),
                    dbl0(o, "solo_requests"),
                    dbl0(o, "multi_requests"),
                    bool(o, "active"));
        }
        return out;
    }

    private static StatsSnapshot.Prices prices(JSONObject o) {
        if (o == null) {
            return new StatsSnapshot.Prices();
        }
        return new StatsSnapshot.Prices(
                str(o, "label"),
                dbl0(o, "price_in_usd"),
                dbl0(o, "price_cached_usd"),
                dbl0(o, "price_out_usd"),
                dbl0(o, "usd_rub"),
                dbl0(o, "tariff_rub_kwh"));
    }

    /** Sensor number that keeps its null: null when the key is absent,
     *  NaN-free 0 when the wire carried null, the value otherwise. The
     *  first_ts marker needs null and the value apart (the generic dbl()
     *  would fold both into NaN). */
    private static Double dblOrNull(JSONObject o, String key) {
        if (o == null || o.isNull(key)) {
            return null;
        }
        try {
            return Double.valueOf(o.getDouble(key));
        } catch (JSONException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- history

    /**
     * Parse GET /api/kiosk/history ({@code {"points": [...]}}; points are
     * the kiosk chart projection of server/events.py _compact(), oldest
     * first — no cpu.cores_pct, per-point rates carry the 30 s means).
     *
     * A top-level error object ({@code {"error": ...}}) throws a
     * JSONException carrying the server text — RigClient maps it to the
     * error callback. A missing/empty points array yields a zero-length
     * array.
     *
     * This whole-body path is the semantic reference for the streamed
     * parser (E-5 phase 2): {@link HistoryStreamParser} consumes the same
     * body chunk-by-chunk into the same ring and funnels every point
     * through the shared {@link #historyPoint(JSONObject)} conversion.
     */
    public static HistoryPoint[] parseHistory(String json) throws JSONException {
        JSONObject root = object(json);
        if (!root.isNull("error")) {
            String detail = str(root, "error");
            throw new JSONException(detail != null ? detail : "server error");
        }
        JSONArray points = arr(root, "points");
        if (points == null) {
            return new HistoryPoint[0];
        }
        HistoryPoint[] out = new HistoryPoint[points.length()];
        for (int i = 0; i < points.length(); i++) {
            JSONObject o = points.optJSONObject(i);
            out[i] = o == null ? emptyHistoryPoint() : historyPoint(o);
        }
        return out;
    }

    /** Package-private (E-5 phase 2): the streamed parser funnels every
     *  point object through this very conversion — one shared field
     *  semantics, no second copy to drift. */
    static HistoryPoint historyPoint(JSONObject o) {
        JSONObject cpu = o.optJSONObject("cpu");
        JSONObject mem = o.optJSONObject("mem");
        JSONObject disk = o.optJSONObject("disk");
        JSONObject net = o.optJSONObject("net");
        JSONObject strata = o.optJSONObject("strata");
        JSONObject engine = strata == null ? null : strata.optJSONObject("engine");
        JSONObject monitor = strata == null ? null : strata.optJSONObject("monitor");
        JSONObject rates = monitor == null ? null : monitor.optJSONObject("rates");
        // charts unification C1 (2026-12-30): the active mini chart reads
        // the ring's work.active instead of the live poll's queue.active
        JSONObject work = monitor == null ? null : monitor.optJSONObject("work");
        JSONArray workSlots = work == null ? null : arr(work, "slots");
        // speedHist zero-fill inputs (derive.ts): a point is only
        // zero-fillable when the engine is CONFIRMED up AND the monitor is
        // present; both flags travel with the point.
        boolean engineUp = engine != null && engine.optBoolean("up", false);
        boolean hasMonitor = monitor != null;

        // Per-GPU series stay aligned by index: a non-object entry (or a
        // missing sensor inside an entry) becomes a NaN gap, never a shift.
        // gpuPcie is the rx+tx sum — a null on either side is a gap, not 0.
        JSONArray gpus = arr(o, "gpus");
        int n = gpus == null ? 0 : gpus.length();
        double[] util = new double[n];
        double[] temp = new double[n];
        double[] pcie = new double[n];
        double[] pcieRx = new double[n];
        double[] pcieTx = new double[n];
        double[] memUsed = new double[n];
        double[] memTotal = new double[n];
        double[] powerW = new double[n];
        double[] powerLimit = new double[n];
        int[] idx = new int[n];
        for (int i = 0; i < n; i++) {
            JSONObject g = gpus.optJSONObject(i);
            if (g == null) {
                util[i] = Double.NaN;
                temp[i] = Double.NaN;
                pcie[i] = Double.NaN;
                pcieRx[i] = Double.NaN;
                pcieTx[i] = Double.NaN;
                memUsed[i] = Double.NaN;
                memTotal[i] = Double.NaN;
                powerW[i] = Double.NaN;
                powerLimit[i] = Double.NaN;
                idx[i] = -1;
                continue;
            }
            util[i] = dbl(g, "util_pct");
            temp[i] = dbl(g, "temp_c");
            double rx = dbl(g, "pcie_rx_mib_s");
            double tx = dbl(g, "pcie_tx_mib_s");
            pcie[i] = Double.isNaN(rx) || Double.isNaN(tx)
                    ? Double.NaN : rx + tx;
            // raw sides for the web-mapped overall PCIe sum (batch-K2)
            pcieRx[i] = rx;
            pcieTx[i] = tx;
            // GPU card side-bar feeds (batch-K2): the ring carries the same
            // counters the live poll's gpus[] entries carry
            memUsed[i] = dbl(g, "mem_used_mib");
            memTotal[i] = dbl(g, "mem_total_mib");
            powerW[i] = dbl(g, "power_w");
            powerLimit[i] = dbl(g, "power_limit");
            double hostIdx = dbl(g, "idx");
            idx[i] = Double.isNaN(hostIdx) ? -1 : (int) hostIdx;
        }

        // batch-K2 header mapping: the state chips / badge read the ring's
        // newest point instead of the device's own poll phase. work.slots[]
        // carries the busy-slot states ("idle" | "reading" | "decoding",
        // defensively any string); queued and error have no counterpart on
        // the compact wire and stay poll-fed.
        int wn = workSlots == null ? 0 : workSlots.length();
        int read = 0;
        int gen = 0;
        int think = 0;
        int busy = 0;
        for (int i = 0; i < wn; i++) {
            JSONObject sl = workSlots.optJSONObject(i);
            String st = sl == null ? null : str(sl, "state");
            if (st == null || "idle".equals(st)) {
                continue;
            }
            busy++;
            if ("reading".equals(st)) {
                read++;
            } else if ("decoding".equals(st) || "generating".equals(st)) {
                gen++;
            } else if ("thinking".equals(st)) {
                think++;
            }
        }

        return new HistoryPoint(
                tsOr0(o, "ts"),
                dbl(cpu, "load1"),
                dbl(cpu, "load5"),
                dbl(cpu, "load15"),
                dbl(cpu, "temp_c"),
                floats(cpu == null ? null : arr(cpu, "cores_pct")),
                util,
                temp,
                pcie,
                idx,
                pcieRx,
                pcieTx,
                memUsed,
                memTotal,
                powerW,
                powerLimit,
                dbl(rates, "answer_tok_s"),
                dbl(rates, "prefill_tok_s"),
                dbl(rates, "answer_mean_30s"),
                dbl(rates, "pcie_mean_30s"),
                dbl(work, "active"),
                engine != null && engine.optBoolean("known", false),
                dbl(engine, "context"),
                read,
                gen,
                think,
                busy,
                ints(monitor == null ? null : arr(monitor, "engine_devs")),
                engineUp,
                hasMonitor,
                dbl(mem, "used_gib"),
                dbl(mem, "avail_gib"),
                dbl(mem, "total_gib"),
                dbl(mem, "hugepages_mib"),
                dbl(disk, "read_mib_s"),
                dbl(disk, "write_mib_s"),
                dbl(disk, "io_pct"),
                dbl(net, "rx_mib_s"),
                dbl(net, "tx_mib_s"));
    }

    /** Package-private (E-5 phase 2): the streamed parser maps
     *  non-object array elements to the same empty point (the
     *  optJSONObject(i) == null fallback of parseHistory). */
    static HistoryPoint emptyHistoryPoint() {
        return new HistoryPoint(0.0,
                Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                new float[0],
                new double[0], new double[0], new double[0],
                new int[0],
                new double[0], new double[0],
                new double[0], new double[0],
                new double[0], new double[0],
                Double.NaN, Double.NaN,
                Double.NaN, Double.NaN,
                Double.NaN,
                false, Double.NaN,
                0, 0, 0, 0,
                new int[0],
                false, false,
                Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN);
    }

    // ---------------------------------------------------------------- helpers

    private static JSONObject object(String json) throws JSONException {
        if (json == null) {
            throw new JSONException("json body is null");
        }
        return new JSONObject(json);
    }

    private static JSONArray arr(JSONObject o, String key) {
        return o.optJSONArray(key);
    }

    /** Slot index of a request row: -1 when the wire carries none (null or
     *  missing). 0 is a real slot, so the generic integer coercion (null to
     *  0) would invent a slot for slot-less requests. */
    private static int slotIdx(JSONObject o) {
        if (o == null || o.isNull("slot")) {
            return -1;
        }
        return intg(o, "slot");
    }

    /** Sensor number: NaN when null/missing/not a number. */
    private static double dbl(JSONObject o, String key) {
        if (o == null || o.isNull(key)) {
            return Double.NaN;
        }
        try {
            return o.getDouble(key);
        } catch (JSONException e) {
            return Double.NaN;
        }
    }

    /** Timestamp: 0 when null/missing/not a number (never NaN on the axis). */
    private static double tsOr0(JSONObject o, String key) {
        if (o == null || o.isNull(key)) {
            return 0.0;
        }
        try {
            return o.getDouble(key);
        } catch (JSONException e) {
            return 0.0;
        }
    }

    /** Integer counter: 0 when null/missing/not a number. */
    private static long lng(JSONObject o, String key) {
        if (o == null || o.isNull(key)) {
            return 0L;
        }
        try {
            return (long) o.getDouble(key);
        } catch (JSONException e) {
            return 0L;
        }
    }

    /** True when the wire carried a non-null value for the key. The
     *  coercion rules above map null/missing to 0, and the ctx bar needs
     *  the web's null-aware ``prompt_tokens ?? prompt_read ?? null`` chain
     *  (derive.ts ctxFill), so presence is tracked separately. */
    private static boolean known(JSONObject o, String key) {
        return o != null && o.has(key) && !o.isNull(key);
    }

    /** Small integer counter: 0 when null/missing/not a number. */
    private static int intg(JSONObject o, String key) {
        if (o == null || o.isNull(key)) {
            return 0;
        }
        try {
            return o.getInt(key);
        } catch (JSONException e) {
            try {
                return (int) o.getDouble(key);
            } catch (JSONException e2) {
                return 0;
            }
        }
    }

    /** String: null when null/missing; non-strings are stringified. */
    private static String str(JSONObject o, String key) {
        if (o == null || o.isNull(key)) {
            return null;
        }
        Object v = o.opt(key);
        return v == null ? null : String.valueOf(v);
    }

    /** Boolean: false when null/missing. */
    private static boolean bool(JSONObject o, String key) {
        if (o == null) {
            return false;
        }
        return o.optBoolean(key, false);
    }

    private static float[] floats(JSONArray a) {
        if (a == null) {
            return new float[0];
        }
        float[] out = new float[a.length()];
        for (int i = 0; i < a.length(); i++) {
            out[i] = (float) a.optDouble(i, Double.NaN);
        }
        return out;
    }

    private static int[] ints(JSONArray a) {
        if (a == null) {
            return new int[0];
        }
        int[] out = new int[a.length()];
        for (int i = 0; i < a.length(); i++) {
            out[i] = a.optInt(i, 0);
        }
        return out;
    }
}
