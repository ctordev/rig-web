package io.llmhub.monitor.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONException;
import org.junit.Test;

/**
 * SnapshotParser against the exact examples of docs/API.md (plan §17.12
 * step 10). The test-only org.json artifact supplies the real org.json
 * implementation on the JVM classpath (the mockable android.jar stubs it).
 */
public class SnapshotParserTest {

    /** The docs/API.md GET /api/monitor/state example, verbatim. */
    static final String STATE_JSON = ""
            + "{\n"
            + "  \"server_time\": \"2026-12-29T12:00:00Z\",\n"
            + "  \"gateways\": [\n"
            + "    {\n"
            + "      \"id\": \"gateway-a\",\n"
            + "      \"name\": \"Gateway A\",\n"
            + "      \"kind\": \"openai\",\n"
            + "      \"status\": \"up\",\n"
            + "      \"paid\": true,\n"
            + "      \"external\": true,\n"
            + "      \"inflight\": 2,\n"
            + "      \"tok_s\": 41.5,\n"
            + "      \"ttft_ms\": 380.2\n"
            + "    }\n"
            + "  ],\n"
            + "  \"models\": [\n"
            + "    {\n"
            + "      \"id\": \"gateway-a/model-pro\",\n"
            + "      \"gateway\": \"gateway-a\",\n"
            + "      \"status\": \"up\",\n"
            + "      \"inflight\": 2,\n"
            + "      \"active_sessions\": 1,\n"
            + "      \"tok_s_agg\": 38.4\n"
            + "    }\n"
            + "  ],\n"
            + "  \"routes\": [\n"
            + "    {\"alias\": \"smart\", \"gateway\": \"gateway-a\", "
            + "\"model\": \"model-pro\", \"reason\": \"affinity\"}\n"
            + "  ],\n"
            + "  \"switches\": [\n"
            + "    {\n"
            + "      \"ts\": \"2026-12-29T11:58:02Z\",\n"
            + "      \"alias\": \"smart\",\n"
            + "      \"from\": \"gateway-b/model-pro\",\n"
            + "      \"to\": \"gateway-a/model-pro\",\n"
            + "      \"reason\": \"failover\"\n"
            + "    }\n"
            + "  ],\n"
            + "  \"stats_brief\": {\n"
            + "    \"requests_today\": 1204,\n"
            + "    \"tokens_today\": 2750000,\n"
            + "    \"errors_today\": 31,\n"
            + "    \"external_share_pct\": 74.8\n"
            + "  }\n"
            + "}";

    /** The docs/API.md GET /api/monitor/history example, verbatim. */
    static final String HISTORY_JSON = ""
            + "[\n"
            + "  {\n"
            + "    \"ts\": 1798766400,\n"
            + "    \"models\": [\n"
            + "      {\"id\": \"gateway-a/model-pro\", \"inflight\": 2, "
            + "\"active_sessions\": 1, \"tok_s_agg\": 38.4}\n"
            + "    ],\n"
            + "    \"gateways\": [\n"
            + "      {\"id\": \"gateway-a\", \"tok_s\": 41.5, "
            + "\"ttft_ms\": 380.2, \"req_min\": 6.0, \"err_min\": 0.5}\n"
            + "    ]\n"
            + "  }\n"
            + "]";

    /** The docs/API.md SSE point payload, verbatim. */
    static final String POINT_JSON = ""
            + "{\"ts\": 1798766400, \"models\": [{\"id\": \"gateway-a/model-pro\", "
            + "\"inflight\": 2, \"active_sessions\": 1, \"tok_s_agg\": 38.4}], "
            + "\"gateways\": [{\"id\": \"gateway-a\", \"tok_s\": 41.5, "
            + "\"ttft_ms\": 380.2, \"req_min\": 6.0, \"err_min\": 0.5}]}";

    static final String STATUS_JSON = ""
            + "{\"ts\": 1798766402, \"kind\": \"gateway\", \"target\": \"gateway-b\", "
            + "\"status\": \"down\"}";

    static final String TOOLCALL_BLOCKED_JSON = ""
            + "{\"ts\": 1798766403, \"gateway\": \"gateway-a\", "
            + "\"model\": \"gateway-a/model-pro\", \"alias\": \"smart\", "
            + "\"agent_class\": \"scout\", \"tool\": \"shell_exec\", "
            + "\"blocked\": true, \"reason\": \"class:scout deny\"}";

    static final String TOOLCALL_ALLOWED_JSON = ""
            + "{\"ts\": 1798766404, \"gateway\": \"gateway-a\", "
            + "\"model\": \"gateway-a/model-pro\", \"alias\": \"smart\", "
            + "\"agent_class\": \"builder\", \"tool\": \"shell_exec\", "
            + "\"blocked\": false}";

    @Test
    public void parseStateMatchesDocsExample() throws Exception {
        SnapshotParser.State state = SnapshotParser.parseState(STATE_JSON);
        assertEquals("2026-12-29T12:00:00Z", state.serverTime);
        // The docs example predates the version block (owner directive
        // 2026-12-31): a state without it parses with an empty version —
        // the connection header hides the hub part (old-hub parity).
        assertEquals("", state.version);

        assertEquals(1, state.gateways.length);
        SnapshotParser.Gateway gw = state.gateways[0];
        assertEquals("gateway-a", gw.id);
        assertEquals("Gateway A", gw.name);
        assertEquals("openai", gw.kind);
        assertEquals("up", gw.status);
        assertTrue(gw.paid);
        assertTrue(gw.external);
        assertEquals(2, gw.inflight);
        assertEquals(41.5, gw.tokS, 1e-9);
        assertEquals(380.2, gw.ttftMs, 1e-9);

        assertEquals(1, state.models.length);
        SnapshotParser.Model model = state.models[0];
        assertEquals("gateway-a/model-pro", model.id);
        assertEquals("gateway-a", model.gateway);
        assertEquals("up", model.status);
        assertEquals(2, model.inflight);
        assertEquals(1, model.activeSessions);
        assertEquals(38.4, model.tokSagg, 1e-9);

        assertEquals(1, state.routes.length);
        SnapshotParser.Route route = state.routes[0];
        assertEquals("smart", route.alias);
        assertEquals("gateway-a", route.gateway);
        assertEquals("model-pro", route.model);
        assertEquals("affinity", route.reason);

        assertEquals(1, state.switches.length);
        SnapshotParser.Switch sw = state.switches[0];
        assertEquals("2026-12-29T11:58:02Z", sw.ts);
        assertEquals("smart", sw.alias);
        assertEquals("gateway-b/model-pro", sw.from);
        assertEquals("gateway-a/model-pro", sw.to);
        assertEquals("failover", sw.reason);

        assertNotNull(state.statsBrief);
        assertEquals(1204L, state.statsBrief.requestsToday);
        assertEquals(2750000L, state.statsBrief.tokensToday);
        assertEquals(31L, state.statsBrief.errorsToday);
        assertEquals(74.8, state.statsBrief.externalSharePct, 1e-9);
    }

    @Test
    public void stateFirstSwitchHasEmptyFrom() throws Exception {
        String json = "{\"server_time\":\"2026-12-29T12:00:00Z\","
                + "\"gateways\":[],\"models\":[],\"routes\":[],"
                + "\"switches\":[{\"ts\":\"2026-12-29T11:00:00Z\","
                + "\"alias\":\"smart\",\"from\":\"\","
                + "\"to\":\"gateway-a/model-pro\",\"reason\":\"strategy:least_load\"}],"
                + "\"stats_brief\":{\"requests_today\":0,\"tokens_today\":0,"
                + "\"errors_today\":0,\"external_share_pct\":0}}";
        SnapshotParser.State state = SnapshotParser.parseState(json);
        assertEquals("", state.switches[0].from);
        assertEquals("strategy:least_load", state.switches[0].reason);
        assertEquals(0, state.gateways.length);
    }

    @Test
    public void stateMissingRequiredFieldFails() {
        try {
            SnapshotParser.parseState("{\"server_time\":\"2026-12-29T12:00:00Z\"}");
            fail("a state without gateways must fail");
        } catch (JSONException expected) {
            // expected
        }
    }

    @Test
    public void parseStateReadsHubVersion() throws Exception {
        // The version block of GET /api/monitor/state (owner directive
        // 2026-12-31): the connection header shows the hub version.
        String json = "{\"server_time\":\"2026-12-29T12:00:00Z\","
                + "\"version\":\"1.2.0\","
                + "\"gateways\":[],\"models\":[],\"routes\":[],"
                + "\"switches\":[],"
                + "\"stats_brief\":{\"requests_today\":0,\"tokens_today\":0,"
                + "\"errors_today\":0,\"external_share_pct\":0}}";
        SnapshotParser.State state = SnapshotParser.parseState(json);
        assertEquals("1.2.0", state.version);
    }

    @Test
    public void parseHistoryMatchesDocsExample() throws Exception {
        SnapshotParser.Point[] points = SnapshotParser.parseHistory(HISTORY_JSON);
        assertEquals(1, points.length);
        SnapshotParser.Point p = points[0];
        assertEquals(1798766400L, p.ts);
        assertEquals(1, p.models.length);
        assertEquals("gateway-a/model-pro", p.models[0].id);
        assertEquals(2, p.models[0].inflight);
        assertEquals(1, p.models[0].activeSessions);
        assertEquals(38.4, p.models[0].tokSagg, 1e-9);
        assertEquals(1, p.gateways.length);
        assertEquals("gateway-a", p.gateways[0].id);
        assertEquals(41.5, p.gateways[0].tokS, 1e-9);
        assertEquals(380.2, p.gateways[0].ttftMs, 1e-9);
        assertEquals(6.0, p.gateways[0].reqMin, 1e-9);
        assertEquals(0.5, p.gateways[0].errMin, 1e-9);
    }

    @Test
    public void parseHistoryEmptyRing() throws Exception {
        assertEquals(0, SnapshotParser.parseHistory("[]").length);
    }

    @Test
    public void parsePointMatchesHistoryPoint() throws Exception {
        SnapshotParser.Point p = SnapshotParser.parsePoint(POINT_JSON);
        assertEquals(1798766400L, p.ts);
        assertEquals(1, p.models.length);
        assertEquals(38.4, p.models[0].tokSagg, 1e-9);
        assertEquals(1, p.gateways.length);
        assertEquals(0.5, p.gateways[0].errMin, 1e-9);
    }

    @Test
    public void parseStatusEvent() throws Exception {
        SnapshotParser.StatusEvent e = SnapshotParser.parseStatus(STATUS_JSON);
        assertEquals(1798766402L, e.ts);
        assertEquals("gateway", e.kind);
        assertEquals("gateway-b", e.target);
        assertEquals("down", e.status);
    }

    @Test
    public void parseToolcallEventBlockedAndAllowed() throws Exception {
        SnapshotParser.ToolcallEvent blocked = SnapshotParser.parseToolcall(TOOLCALL_BLOCKED_JSON);
        assertEquals(1798766403L, blocked.ts);
        assertEquals("gateway-a", blocked.gateway);
        assertEquals("gateway-a/model-pro", blocked.model);
        assertEquals("smart", blocked.alias);
        assertEquals("scout", blocked.agentClass);
        assertEquals("shell_exec", blocked.tool);
        assertTrue(blocked.blocked);
        assertEquals("class:scout deny", blocked.reason);

        SnapshotParser.ToolcallEvent allowed = SnapshotParser.parseToolcall(TOOLCALL_ALLOWED_JSON);
        assertEquals(1798766404L, allowed.ts);
        assertEquals("builder", allowed.agentClass);
        assertFalse(allowed.blocked);
        assertNull(allowed.reason); // absent when allowed
    }

    @Test
    public void parseErrorEnvelope() throws Exception {
        SnapshotParser.ErrorEnvelope e = SnapshotParser.parseError(
                "{\"error\": \"unauthorized\", "
                        + "\"message\": \"missing or wrong credential for this scope\"}");
        assertEquals("unauthorized", e.code);
        assertEquals("missing or wrong credential for this scope", e.message);

        SnapshotParser.ErrorEnvelope e2 = SnapshotParser.parseError(
                "{\"error\": \"sse_clients_max\", \"message\": \"too many concurrent SSE clients\"}");
        assertEquals("sse_clients_max", e2.code);
    }

    @Test
    public void parseErrorWithoutEnvelopeFails() {
        try {
            SnapshotParser.parseError("{\"message\": \"no code\"}");
            fail("an error body without the error code must fail");
        } catch (JSONException expected) {
            // expected
        }
    }
}
