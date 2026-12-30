// Pure view-logic contracts (plan §12.1 parity): the transformations the
// views apply to API payloads and form state, one test per vanilla
// app.js behaviour.
import test from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/logic.ts");
test.after(cleanup);
const {
  csvToList,
  numOrNull,
  computeStatsSpan,
  appendSample,
  buildModelSeries,
  buildGatewayBody,
  buildAliasBody,
  aliasToForm,
  buildChainGroups,
  gatewayFlags,
  applyPointToStatus,
  relayStatusLine,
  qrErrorText,
  gatewayTestText,
  splitPriceKey,
  joinPriceKey,
  normalizeHidden,
  qualifyHidden,
  hiddenModelRows,
} = mod;

test("csvToList trims and drops empty items", () => {
  assert.deepEqual(csvToList("a, b ,, c"), ["a", "b", "c"]);
  assert.deepEqual(csvToList(""), []);
  assert.deepEqual(csvToList(null), []);
  assert.deepEqual(csvToList("  "), []);
});

test("numOrNull: empty and non-numeric read as null", () => {
  assert.equal(numOrNull("12.5"), 12.5);
  assert.equal(numOrNull(" 7 "), 7);
  assert.equal(numOrNull(""), null);
  assert.equal(numOrNull("abc"), null);
  assert.equal(numOrNull(null), null);
});

test("computeStatsSpan: span = max(60, lastT - firstT + 10)", () => {
  assert.equal(computeStatsSpan(100, 200), 110);
  assert.equal(computeStatsSpan(100, 100), 60); // floor
  assert.equal(computeStatsSpan(0, 50), 60);
});

test("appendSample: a point that does not advance is dropped", () => {
  const arr = appendSample([], 10, 1, 10, 60);
  assert.deepEqual(arr, [{ t: 10, v: 1 }]);
  // t <= last.t: dropped (the ring receives points in order)
  appendSample(arr, 10, 2, 10, 60);
  appendSample(arr, 9, 3, 10, 60);
  assert.equal(arr.length, 1);
  appendSample(arr, 11, 4, 11, 60);
  assert.equal(arr.length, 2);
});

test("appendSample: the ring trims to window*2 + 30 s past the edge, keeping >= 2", () => {
  const arr = [];
  // edge 1000, window 60 -> cut at 1000 - 120 - 30 = 850
  for (let t = 100; t <= 1000; t += 100) appendSample(arr, t, t / 1000, t, 60);
  assert.ok(arr.length >= 2);
  assert.ok(arr[0].t >= 850, `oldest sample must survive past the cut: ${arr[0].t}`);
  assert.equal(arr.at(-1).t, 1000);
  // the floor: even a far edge keeps the two newest samples
  const tiny = [{ t: 1, v: 1 }, { t: 2, v: 2 }];
  appendSample(tiny, 3, 3, 10_000, 60);
  assert.equal(tiny.length, 2);
  assert.equal(tiny[0].t, 2);
});

test("buildModelSeries groups history points per model id", () => {
  const points = [
    { ts: 1, models: [{ id: "m1", tok_s_agg: 5 }, { id: "m2", tok_s_agg: 7 }] },
    { ts: 2, models: [{ id: "m1", tok_s_agg: 6 }] },
    { ts: 3, models: [] },
  ];
  const series = buildModelSeries(points);
  assert.deepEqual(series.get("m1"), [
    { t: 1, v: 5 },
    { t: 2, v: 6 },
  ]);
  assert.deepEqual(series.get("m2"), [{ t: 1, v: 7 }]);
  assert.equal(series.has("m3"), false);
  assert.equal(buildModelSeries(null).size, 0);
});

const GW_FORM = {
  id: " gw1 ",
  name: "Шлюз 1",
  kind: "openai",
  baseUrl: " https://gw.example.invalid/v1 ",
  keyFile: "",
  paid: true,
  external: false,
  enabled: true,
  allowModelStart: false,
  timeout: "12.5",
  connectTimeout: "",
  maxInflight: "3.6",
  weight: "",
  allowClasses: "scout, ,verify",
};

test("buildGatewayBody: create keeps the id, trims, rounds and drops empties", () => {
  const body = buildGatewayBody(GW_FORM, null);
  assert.equal(body.id, "gw1");
  assert.equal(body.base_url, "https://gw.example.invalid/v1");
  assert.equal(body.timeout_s, 12.5);
  assert.equal(body.max_inflight, 4); // rounded integer knob
  assert.deepEqual(body.allow_classes, ["scout", "verify"]);
  assert.equal("api_key_file" in body, false); // empty knob omitted
  assert.equal("connect_timeout_s" in body, false);
  assert.equal("weight" in body, false);
  assert.equal(body.paid, true);
  assert.equal(body.external, false);
});

test("buildGatewayBody: edit drops the id (the PUT path value wins)", () => {
  const body = buildGatewayBody(GW_FORM, "gw1");
  assert.equal("id" in body, false);
});

test("buildGatewayBody: the hidden_models list rides through a modal edit", () => {
  // the gateway modal has no control for the hidden list — it preserves
  // the stored one verbatim so editing a gateway never drops it (the
  // «Скрытые модели» section is the only editor)
  const body = buildGatewayBody({ ...GW_FORM, hiddenModels: ["gw1/model-b", " gw1/model-c "] }, "gw1");
  assert.deepEqual(body.hidden_models, ["gw1/model-b", "gw1/model-c"]); // trimmed
  // an empty hidden list is omitted (the create form and gateways
  // without hidden models keep their objects clean)
  assert.equal("hidden_models" in buildGatewayBody(GW_FORM, null), false);
  assert.equal("hidden_models" in buildGatewayBody({ ...GW_FORM, hiddenModels: [] }, "gw1"), false);
});

test("buildGatewayBody: the state_url/state_ca_file pair rides through when present", () => {
  // the gateway modal has no editor for the rig state endpoint (owner
  // decision 2026-12-30): the form carries the stored pair verbatim so a
  // modal edit never wipes it — the PUT replaces the whole object
  const body = buildGatewayBody(
    {
      ...GW_FORM,
      stateUrl: "https://rig.example.invalid:8090/api/state",
      stateCaFile: "/etc/llm-hub/ca/rig.pem",
    },
    "gw1",
  );
  assert.equal(body.state_url, "https://rig.example.invalid:8090/api/state");
  assert.equal(body.state_ca_file, "/etc/llm-hub/ca/rig.pem");
  // absent or empty: the fields are omitted (the create form and
  // gateways without a state endpoint keep their objects clean)
  assert.equal("state_url" in buildGatewayBody(GW_FORM, null), false);
  assert.equal("state_ca_file" in buildGatewayBody(GW_FORM, null), false);
  assert.equal("state_url" in buildGatewayBody({ ...GW_FORM, stateUrl: "", stateCaFile: "" }, "gw1"), false);
});

const ALIAS_FORM = {
  id: " backup ",
  strategy: "weighted",
  chain: ["gateway-a/model-pro", "gateway-b/model-pro"],
  affinity: "off",
  ttlIdle: "1800",
  ttlMax: "",
  primary: "gateway-a",
};

test("buildAliasBody: create keeps the id, the chain order and the session block", () => {
  const body = buildAliasBody(ALIAS_FORM, null);
  assert.equal(body.id, "backup"); // trimmed
  assert.equal(body.strategy, "weighted");
  // the chain keeps its priority order verbatim (the wire format is the
  // ordered []string — the graphical builder changes the input, not the encoding)
  assert.deepEqual(body.chain, ["gateway-a/model-pro", "gateway-b/model-pro"]);
  assert.deepEqual(body.session, { affinity: "off", ttl_idle_s: 1800, ttl_max_s: 0 });
  assert.equal(body.primary_gateway, "gateway-a");
});

test("buildAliasBody: edit drops the id and an empty primary is omitted", () => {
  const body = buildAliasBody({ ...ALIAS_FORM, primary: "" }, "backup");
  assert.equal("id" in body, false);
  assert.equal("primary_gateway" in body, false);
});

test("buildAliasBody: an empty chain is rejected (null) and blanks are dropped", () => {
  assert.equal(buildAliasBody({ ...ALIAS_FORM, chain: [] }, null), null);
  assert.equal(buildAliasBody({ ...ALIAS_FORM, chain: ["  ", ""] }, null), null);
  // whitespace around entries is trimmed, empties filtered
  const body = buildAliasBody({ ...ALIAS_FORM, chain: [" gateway-a/m ", ""] }, null);
  assert.deepEqual(body.chain, ["gateway-a/m"]);
});

test("aliasToForm: the wire object prefills the form (chain order kept)", () => {
  const f = aliasToForm({
    id: "backup",
    strategy: "fastest",
    chain: ["gateway-b/model-pro", "gateway-a/model-pro"],
    primary_gateway: "gateway-b",
    session: { affinity: "off", ttl_idle_s: 60, ttl_max_s: 0 },
  });
  assert.equal(f.id, "backup");
  assert.equal(f.strategy, "fastest");
  assert.deepEqual(f.chain, ["gateway-b/model-pro", "gateway-a/model-pro"]);
  assert.equal(f.primary, "gateway-b");
  assert.equal(f.affinity, "off");
  assert.equal(f.ttlIdle, "60");
  assert.equal(f.ttlMax, "0"); // a stored zero shows as "0", not ""
});

test("aliasToForm: missing fields fall back to the form defaults", () => {
  const f = aliasToForm({ id: "x", strategy: "", chain: null, session: null });
  assert.equal(f.strategy, "priority");
  assert.deepEqual(f.chain, []);
  assert.equal(f.affinity, "auto");
  assert.equal(f.ttlIdle, "");
  assert.equal(f.primary, "");
});

test("buildChainGroups: models of enabled gateways only, grouped and sorted", () => {
  const groups = buildChainGroups(
    [
      { id: "gateway-b", enabled: true },
      { id: "gateway-a", enabled: true },
      { id: "gateway-off", enabled: false },
    ],
    [
      { id: "gateway-b/model-pro", gateway: "gateway-b" },
      { id: "gateway-a/model-z", gateway: "gateway-a" },
      { id: "gateway-a/model-a", gateway: "gateway-a" },
      { id: "gateway-off/model-x", gateway: "gateway-off" }, // disabled: excluded
      { id: "gateway-x/model-y", gateway: "gateway-x" }, // unknown gateway: excluded
    ],
  );
  // groups follow the gateway list order, entries sort inside a group
  assert.deepEqual(groups, [
    { gateway: "gateway-b", entries: ["gateway-b/model-pro"] },
    { gateway: "gateway-a", entries: ["gateway-a/model-a", "gateway-a/model-z"] },
  ]);
});

test("buildChainGroups: a bare model id is qualified with its gateway", () => {
  const groups = buildChainGroups([{ id: "gw", enabled: true }], [{ id: "model-pro", gateway: "gw" }]);
  assert.deepEqual(groups, [{ gateway: "gw", entries: ["gw/model-pro"] }]);
});

test("gatewayFlags: the vanilla flag list in order", () => {
  assert.deepEqual(
    gatewayFlags({ paid: true, external: true, discovery_stale: true, budget: { exhausted: true } }),
    ["платный", "внешний", "модели устарели", "бюджет исчерпан"],
  );
  assert.deepEqual(gatewayFlags({}), []);
  assert.deepEqual(gatewayFlags({ paid: false, budget: { exhausted: false } }), []);
});

test("applyPointToStatus patches only the whitelisted fields", () => {
  const st = {
    server_time: "t",
    gateways: [
      { id: "gw1", name: "n1", kind: "openai", status: "up", inflight: 0, tok_s: 0, ttft_ms: 0, paid: false, external: false, discovery_stale: false, budget: null },
      { id: "gw2", name: "n2", kind: "rig", status: "up", inflight: 1, tok_s: 2, ttft_ms: 3, paid: false, external: false, discovery_stale: false, budget: null },
    ],
    models: [
      { id: "m1", gateway: "gw1", status: "up", inflight: 0, active_sessions: 0, tok_s_agg: 0 },
      { id: "m2", gateway: "gw2", status: "up", inflight: 0, active_sessions: 0, tok_s_agg: 0 },
    ],
    routes: [],
    switches: [],
    runtime: { goroutines: 1, heap_bytes: 2, gc_pause_ms_avg: 3, hub_overhead_ms_p50: 4, hub_overhead_ms_p99: 5 },
    relay: { enabled: false, connected: false },
  };
  const pt = {
    ts: 100,
    models: [{ id: "m1", inflight: 2, active_sessions: 1, tok_s_agg: 5.5 }],
    gateways: [{ id: "gw1", tok_s: 3, ttft_ms: 120, req_min: 1, err_min: 0 }],
  };
  const next = applyPointToStatus(st, pt);
  // patched
  assert.equal(next.gateways[0].tok_s, 3);
  assert.equal(next.gateways[0].ttft_ms, 120);
  assert.equal(next.models[0].tok_s_agg, 5.5);
  assert.equal(next.models[0].inflight, 2);
  assert.equal(next.models[0].active_sessions, 1);
  // untouched fields keep their values
  assert.equal(next.gateways[0].name, "n1");
  assert.equal(next.gateways[0].status, "up");
  // entities the point does not mention are untouched (identity)
  assert.equal(next.gateways[1], st.gateways[1]);
  assert.equal(next.models[1], st.models[1]);
  // the input is not mutated
  assert.equal(st.gateways[0].tok_s, 0);
  assert.equal(st.models[0].tok_s_agg, 0);
});

test("relayStatusLine: the vanilla relay status line forms", () => {
  const since = "2026-12-30T12:00:00Z";
  assert.equal(
    relayStatusLine({ enabled: true, connected: false, since: null, url_masked: "" }),
    "ретранслятор: не подключён",
  );
  assert.equal(
    relayStatusLine({ enabled: false, connected: false, since: null, url_masked: "" }),
    "ретранслятор: выключен",
  );
  const line = relayStatusLine({
    enabled: true,
    connected: true,
    since,
    url_masked: "wss://hub.example.invalid",
    last_error: "boom",
  });
  assert.ok(line.startsWith("ретранслятор: подключён, с "), line);
  assert.ok(line.includes("(wss://hub.example.invalid)"), line);
  assert.ok(line.endsWith("— последняя ошибка: boom"), line);
  // no error, no url: the short form
  assert.ok(
    relayStatusLine({ enabled: true, connected: true, since: null, url_masked: "" }).startsWith(
      "ретранслятор: подключён",
    ),
  );
});

test("qrErrorText: the vanilla error map, then the fallback", () => {
  assert.equal(
    qrErrorText("payload_too_large"),
    "Данные слишком велики для QR-кода (максимум 271 байт)",
  );
  assert.equal(qrErrorText({ code: "no_monitor_token" }), "Токен монитора не настроен");
  assert.equal(qrErrorText({ code: "no_canvas_context" }), "Canvas недоступен в этом браузере");
  assert.equal(qrErrorText(new Error("сбой")), "Не удалось построить QR: сбой");
  assert.match(qrErrorText("something_else"), /^Не удалось построить QR/);
});

test("gatewayTestText: the vanilla toast forms", () => {
  assert.equal(gatewayTestText("gw1", { ok: true, latency_ms: 12 }), "Шлюз gw1: ответ за 12 мс");
  assert.equal(gatewayTestText("gw1", { ok: false, error: "таймаут" }), "Шлюз gw1: таймаут");
  assert.equal(gatewayTestText("gw1", { ok: false }), "Шлюз gw1: ошибка проверки");
  assert.equal(gatewayTestText("gw1", null), "Шлюз gw1: ошибка проверки");
});

// --------------------------------------------- per-gateway prices + hidden models

test("splitPriceKey: a qualified key splits at the first slash, a bare key stays the default", () => {
  assert.deepEqual(splitPriceKey("gateway-a/model-pro"), { gateway: "gateway-a", model: "model-pro" });
  // a model id carrying its own slash keeps everything after the FIRST "/"
  assert.deepEqual(splitPriceKey("gateway-a/ns/model"), { gateway: "gateway-a", model: "ns/model" });
  assert.deepEqual(splitPriceKey("model-pro"), { gateway: "", model: "model-pro" });
  // a leading slash means an empty gateway id (defensive, never produced)
  assert.deepEqual(splitPriceKey("/model-pro"), { gateway: "", model: "model-pro" });
});

test("joinPriceKey: the gateway selector serializes to the same flat map", () => {
  assert.equal(joinPriceKey("gateway-a", "model-pro"), "gateway-a/model-pro");
  // the empty selector keeps the bare key — the default for all gateways
  assert.equal(joinPriceKey("", "model-pro"), "model-pro");
  assert.equal(joinPriceKey("  ", " model-pro "), "model-pro");
  assert.equal(joinPriceKey(" gateway-a ", " model-pro "), "gateway-a/model-pro");
});

test("splitPriceKey and joinPriceKey round-trip both key forms", () => {
  for (const key of ["gateway-a/model-pro", "model-pro", "gateway-a/ns/model"]) {
    const p = splitPriceKey(key);
    assert.equal(joinPriceKey(p.gateway, p.model), key);
  }
});

test("normalizeHidden: trims, drops empties, deduplicates and sorts", () => {
  assert.deepEqual(normalizeHidden([" b ", "a", "", " b "]), ["a", "b"]);
  assert.deepEqual(normalizeHidden(null), []);
  assert.deepEqual(normalizeHidden(undefined), []);
  assert.deepEqual(normalizeHidden([]), []);
});

test("qualifyHidden: bare entries take their own gateway, the rest keeps its form", () => {
  assert.deepEqual(qualifyHidden("gw", ["model-b", "gw/model-c", " other/model-d ", ""]), [
    "gw/model-b",
    "gw/model-c",
    "other/model-d",
  ]);
  assert.deepEqual(qualifyHidden("gw", null), []);
  // deduplicated after qualification: the two forms of one model collapse
  assert.deepEqual(qualifyHidden("gw", ["model-b", "gw/model-b"]), ["gw/model-b"]);
});

test("hiddenModelRows: the inventory groups plus the stored entries they no longer carry", () => {
  const groups = buildChainGroups(
    [{ id: "gw-a", enabled: true }, { id: "gw-b", enabled: true }],
    [
      { id: "gw-a/model-1", gateway: "gw-a" },
      { id: "gw-b/model-2", gateway: "gw-b" },
    ],
  );
  const rows = hiddenModelRows(
    [
      { id: "gw-a", hidden_models: ["model-1", "model-gone"] }, // bare + stale stored entries
      { id: "gw-b" }, // inventory only, nothing hidden
      { id: "gw-empty", hidden_models: ["only-stale"] }, // no inventory at all
    ],
    groups,
  );
  // groups follow the gateway list order
  assert.deepEqual(rows, [
    {
      gateway: "gw-a",
      entries: [
        { entry: "gw-a/model-1", inCatalog: true },
        { entry: "gw-a/model-gone", inCatalog: false },
      ],
    },
    { gateway: "gw-b", entries: [{ entry: "gw-b/model-2", inCatalog: true }] },
    { gateway: "gw-empty", entries: [{ entry: "gw-empty/only-stale", inCatalog: false }] },
  ]);
});

test("hiddenModelRows: a gateway without inventory and without hidden entries is omitted", () => {
  const rows = hiddenModelRows([{ id: "gw-a" }, { id: "gw-b" }], []);
  assert.deepEqual(rows, []);
});
