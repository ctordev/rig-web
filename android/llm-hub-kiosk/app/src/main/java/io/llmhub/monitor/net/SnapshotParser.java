package io.llmhub.monitor.net;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Parsers of the monitor API bodies — docs/API.md is the only server
 * contract (plan §17.12 step 4) — and of the SSE event payloads of
 * GET /api/monitor/events.
 *
 * <p>Pure JVM: org.json only (the framework library, §13.2), no Android
 * classes. The JVM tests run the exact examples of docs/API.md against
 * these parsers.</p>
 *
 * <p>Field mapping: the wire is snake_case (docs/API.md), the Java fields
 * camelCase. Timestamps: the ring points and the SSE events carry unix
 * seconds in {@code ts} (long); the state snapshot and the switch history
 * carry RFC3339 strings, kept as-is for display and ordering.</p>
 */
public final class SnapshotParser {

    private SnapshotParser() {
    }

    // ---- state snapshot (GET /api/monitor/state) --------------------------

    /**
     * Parse the compact state snapshot of docs/API.md.
     *
     * @throws JSONException when a required field is missing or malformed
     */
    public static State parseState(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        State state = new State();
        state.serverTime = o.getString("server_time");
        // The hub version block (owner directive 2026-12-31): optional —
        // an older hub does not carry it, the field then stays empty
        // and the connection header hides the hub part.
        state.version = o.optString("version", "");
        JSONArray gwArr = o.getJSONArray("gateways");
        state.gateways = new Gateway[gwArr.length()];
        for (int i = 0; i < gwArr.length(); i++) {
            JSONObject g = gwArr.getJSONObject(i);
            Gateway gw = new Gateway();
            gw.id = g.getString("id");
            gw.name = g.optString("name", gw.id);
            gw.kind = g.optString("kind", "");
            gw.status = g.getString("status");
            gw.paid = g.optBoolean("paid", false);
            gw.external = g.optBoolean("external", false);
            gw.inflight = g.optInt("inflight", 0);
            gw.tokS = g.optDouble("tok_s", 0.0);
            gw.ttftMs = g.optDouble("ttft_ms", 0.0);
            state.gateways[i] = gw;
        }
        JSONArray modelArr = o.getJSONArray("models");
        state.models = new Model[modelArr.length()];
        for (int i = 0; i < modelArr.length(); i++) {
            JSONObject m = modelArr.getJSONObject(i);
            Model model = new Model();
            model.id = m.getString("id");
            model.gateway = m.optString("gateway", "");
            model.status = m.getString("status");
            model.inflight = m.optInt("inflight", 0);
            model.activeSessions = m.optInt("active_sessions", 0);
            model.tokSagg = m.optDouble("tok_s_agg", 0.0);
            state.models[i] = model;
        }
        JSONArray routeArr = o.getJSONArray("routes");
        state.routes = new Route[routeArr.length()];
        for (int i = 0; i < routeArr.length(); i++) {
            JSONObject r = routeArr.getJSONObject(i);
            Route route = new Route();
            route.alias = r.getString("alias");
            route.gateway = r.getString("gateway");
            route.model = r.getString("model");
            route.reason = r.optString("reason", "");
            state.routes[i] = route;
        }
        JSONArray switchArr = o.getJSONArray("switches");
        state.switches = new Switch[switchArr.length()];
        for (int i = 0; i < switchArr.length(); i++) {
            JSONObject s = switchArr.getJSONObject(i);
            Switch sw = new Switch();
            sw.ts = s.getString("ts");
            sw.alias = s.getString("alias");
            // `from` is empty for the first switch of an alias (docs/API.md).
            sw.from = s.optString("from", "");
            sw.to = s.getString("to");
            sw.reason = s.optString("reason", "");
            state.switches[i] = sw;
        }
        JSONObject brief = o.getJSONObject("stats_brief");
        state.statsBrief = new StatsBrief();
        state.statsBrief.requestsToday = brief.optLong("requests_today", 0L);
        state.statsBrief.tokensToday = brief.optLong("tokens_today", 0L);
        state.statsBrief.errorsToday = brief.optLong("errors_today", 0L);
        state.statsBrief.externalSharePct = brief.optDouble("external_share_pct", 0.0);
        return state;
    }

    /** One row of {@code state.gateways}. */
    public static final class Gateway {
        public String id;
        public String name;
        public String kind;
        /** up | degraded | down | misconfigured. */
        public String status;
        public boolean paid;
        public boolean external;
        public int inflight;
        public double tokS;
        public double ttftMs;
    }

    /** One row of {@code state.models}. */
    public static final class Model {
        public String id;
        public String gateway;
        /** up | degraded | down | misconfigured. */
        public String status;
        public int inflight;
        public int activeSessions;
        public double tokSagg;
    }

    /** One row of {@code state.routes}. */
    public static final class Route {
        public String alias;
        public String gateway;
        public String model;
        /** affinity | strategy:&lt;name&gt; | failover. */
        public String reason;
    }

    /** One row of {@code state.switches} (new switch history). */
    public static final class Switch {
        /** RFC3339 timestamp. */
        public String ts;
        public String alias;
        /** Empty for the first switch of an alias. */
        public String from;
        public String to;
        public String reason;
    }

    /** The day brief of the state snapshot. */
    public static final class StatsBrief {
        public long requestsToday;
        public long tokensToday;
        public long errorsToday;
        public double externalSharePct;
    }

    /** The full state snapshot. */
    public static final class State {
        /** RFC3339 server time. */
        public String serverTime;
        /** The subproject version of the connected hub (the llm-hub
         *  VERSION stamp carried by GET /api/monitor/state); empty when
         *  the hub does not report it (an older build). */
        public String version;
        public Gateway[] gateways;
        public Model[] models;
        public Route[] routes;
        public Switch[] switches;
        public StatsBrief statsBrief;
    }

    // ---- history points (GET /api/monitor/history, SSE `point`) -----------

    /**
     * Parse the history array — oldest first — or a single point object
     * (the SSE `point` payload is exactly a history point, docs/API.md).
     *
     * @throws JSONException when the shape is wrong
     */
    public static Point[] parseHistory(String json) throws JSONException {
        JSONArray arr = new JSONArray(json);
        Point[] points = new Point[arr.length()];
        for (int i = 0; i < arr.length(); i++) {
            points[i] = parsePointObject(arr.getJSONObject(i));
        }
        return points;
    }

    /** Parse one SSE `point` event payload. */
    public static Point parsePoint(String dataJson) throws JSONException {
        return parsePointObject(new JSONObject(dataJson));
    }

    private static Point parsePointObject(JSONObject o) throws JSONException {
        Point point = new Point();
        point.ts = o.getLong("ts");
        point.models = new ModelPoint[o.getJSONArray("models").length()];
        JSONArray models = o.getJSONArray("models");
        for (int i = 0; i < models.length(); i++) {
            JSONObject m = models.getJSONObject(i);
            ModelPoint mp = new ModelPoint();
            mp.id = m.getString("id");
            mp.inflight = m.optInt("inflight", 0);
            mp.activeSessions = m.optInt("active_sessions", 0);
            mp.tokSagg = m.optDouble("tok_s_agg", 0.0);
            point.models[i] = mp;
        }
        point.gateways = new GatewayPoint[o.getJSONArray("gateways").length()];
        JSONArray gateways = o.getJSONArray("gateways");
        for (int i = 0; i < gateways.length(); i++) {
            JSONObject g = gateways.getJSONObject(i);
            GatewayPoint gp = new GatewayPoint();
            gp.id = g.getString("id");
            gp.tokS = g.optDouble("tok_s", 0.0);
            gp.ttftMs = g.optDouble("ttft_ms", 0.0);
            gp.reqMin = g.optDouble("req_min", 0.0);
            gp.errMin = g.optDouble("err_min", 0.0);
            point.gateways[i] = gp;
        }
        return point;
    }

    /** One ring point: the three per-model series and four per-gateway ones. */
    public static final class Point {
        /** Unix seconds. */
        public long ts;
        public ModelPoint[] models;
        public GatewayPoint[] gateways;
    }

    /** Per-model series of a ring point: inflight, active_sessions, tok_s_agg. */
    public static final class ModelPoint {
        public String id;
        public int inflight;
        public int activeSessions;
        public double tokSagg;
    }

    /** Per-gateway series of a ring point: tok_s, ttft_ms, req_min, err_min. */
    public static final class GatewayPoint {
        public String id;
        public double tokS;
        public double ttftMs;
        public double reqMin;
        public double errMin;
    }

    // ---- SSE events (GET /api/monitor/events) ------------------------------

    /** Parse an SSE `status` event payload. */
    public static StatusEvent parseStatus(String dataJson) throws JSONException {
        JSONObject o = new JSONObject(dataJson);
        StatusEvent event = new StatusEvent();
        event.ts = o.getLong("ts");
        event.kind = o.getString("kind");
        event.target = o.getString("target");
        event.status = o.getString("status");
        return event;
    }

    /** A health transition: kind gateway|model, target, status. */
    public static final class StatusEvent {
        /** Unix seconds. */
        public long ts;
        /** "gateway" or "model". */
        public String kind;
        /** The gateway id or "gateway/model". */
        public String target;
        /** up | degraded | down | misconfigured. */
        public String status;
    }

    /** Parse an SSE `toolcall` event payload. */
    public static ToolcallEvent parseToolcall(String dataJson) throws JSONException {
        JSONObject o = new JSONObject(dataJson);
        ToolcallEvent event = new ToolcallEvent();
        event.ts = o.getLong("ts");
        event.gateway = o.getString("gateway");
        event.model = o.getString("model");
        event.alias = o.optString("alias", "");
        event.agentClass = o.optString("agent_class", "");
        event.tool = o.getString("tool");
        event.blocked = o.optBoolean("blocked", false);
        // `reason` carries the blocking rule and is absent when allowed.
        event.reason = o.optString("reason", null);
        return event;
    }

    /** One observed tool call with the policy verdict. */
    public static final class ToolcallEvent {
        /** Unix seconds. */
        public long ts;
        public String gateway;
        public String model;
        public String alias;
        public String agentClass;
        public String tool;
        public boolean blocked;
        /** The rule that blocked the call; null when allowed. */
        public String reason;
    }

    // ---- error envelope (every error response) -----------------------------

    /**
     * Parse the error envelope {@code {"error": "<code>", "message":
     * "<text>"}} of docs/API.md.
     *
     * @throws JSONException when the envelope is missing fields
     */
    public static ErrorEnvelope parseError(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        ErrorEnvelope envelope = new ErrorEnvelope();
        envelope.code = o.getString("error");
        envelope.message = o.optString("message", "");
        return envelope;
    }

    /** The error envelope body. */
    public static final class ErrorEnvelope {
        /** The error code, e.g. "unauthorized", "sse_clients_max". */
        public String code;
        public String message;
    }
}
