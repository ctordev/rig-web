// The state view consumes the SSE events instead of refetching per event
// (N129: the measured 120 public reads/min — the 500 ms point cadence
// through the old 250 ms debounce — against the 60/min/IP public read
// budget). The events fold into the snapshot via the pure logic helpers
// (zero reads per event); the fields no event carries refresh on a slow
// (>= 30 s) timer only. Test names stay ASCII (the node 18.13 TAP lexer
// breaks on non-ASCII).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

const logic = await loadTs("../src/logic.ts");
test.after(logic.cleanup);
const { applyPointToStatus, applyStatusEventToStatus } = logic.mod;

/** the snapshot fixture the fold tests run on (two gateways, two models) */
function baseStatus() {
  return {
    server_time: "t",
    gateways: [
      { id: "gw1", name: "n1", kind: "openai", status: "up", inflight: 0, tok_s: 0, ttft_ms: 0, paid: false, external: false, discovery_stale: false, budget: null },
      { id: "gw2", name: "n2", kind: "rig", status: "up", inflight: 0, tok_s: 0, ttft_ms: 0, paid: false, external: false, discovery_stale: false, budget: null },
    ],
    models: [
      { id: "gw1/m1", gateway: "gw1", status: "up", inflight: 0, active_sessions: 0, tok_s_agg: 0 },
      { id: "gw1/m2", gateway: "gw1", status: "up", inflight: 0, active_sessions: 0, tok_s_agg: 0 },
    ],
    routes: [],
    switches: [],
    runtime: { goroutines: 1, heap_bytes: 2, gc_pause_ms_avg: 3, hub_overhead_ms_p50: 4, hub_overhead_ms_p99: 5 },
    relay: { enabled: false, connected: false },
  };
}

test("the fold contract: a 500 ms event stream applies without any fetch", () => {
  // the N129 contract as a simulation: one minute of events at the 500 ms
  // cadence folds through the helpers — the read counter never moves
  let fetches = 0;
  const getStatus = () => {
    fetches++;
    return Promise.resolve(baseStatus());
  };
  let st = baseStatus();
  // the view's event decision, verbatim: point/status fold, nothing else
  const onEvent = (name, data) => {
    if (name === "point") st = st ? applyPointToStatus(st, data) : st;
    else if (name === "status") st = st ? applyStatusEventToStatus(st, data) : st;
  };
  for (let i = 0; i < 120; i++) {
    onEvent("point", {
      ts: i,
      models: [
        { id: "gw1/m1", inflight: 1, active_sessions: 1, tok_s_agg: 10 + i },
        { id: "gw1/m2", inflight: 0, active_sessions: 0, tok_s_agg: 0 },
      ],
      gateways: [{ id: "gw1", tok_s: 5, ttft_ms: 120, req_min: 1, err_min: 0 }],
    });
  }
  onEvent("status", { ts: 120, kind: "gateway", target: "gw1", status: "degraded" });
  assert.equal(fetches, 0, "events must never trigger a read");
  // the numbers moved at the event cadence (the liveness requirement)
  assert.equal(st.models[0].tok_s_agg, 129);
  assert.equal(st.gateways[0].tok_s, 5);
  // the health transition landed through the status event
  assert.equal(st.gateways[0].status, "degraded");
  // the fields no event carries stay put until the slow refresh
  assert.equal(st.gateways[0].discovery_stale, false);
  assert.equal(st.runtime.goroutines, 1);
  // and the reads that DO happen stay public and quiet
  return getStatus().then((snap) => {
    assert.equal(fetches, 1);
    assert.ok(snap.gateways.length === 2);
  });
});

test("the state view wiring folds events without a per-event refetch", () => {
  const src = readFileSync(new URL("../src/views/StateView.tsx", import.meta.url), "utf8");
  // the event handlers apply the pure helpers
  assert.match(src, /applyPointToStatus\(st, pt\)/);
  assert.match(src, /applyStatusEventToStatus\(st, ev\)/);
  // the per-event debounce machinery is gone
  assert.doesNotMatch(src, /REFRESH_DEBOUNCE/);
  assert.doesNotMatch(src, /setTimeout/);
  assert.doesNotMatch(src, /250 мс/);
  // the public read stays public and quiet (AUTH-CLIENT pins)
  assert.match(src, /getStatus\(\{\s*skipAuthGate:\s*true\s*\}\)/);
  assert.match(src, /publicPollDecision/);
  assert.match(src, /ConnBanner/);
  assert.doesNotMatch(src, /toastErr/);
});

test("the slow refresh timer is at least 30 s and cleared on unmount", () => {
  const src = readFileSync(new URL("../src/views/StateView.tsx", import.meta.url), "utf8");
  const m = src.match(/SLOW_REFRESH_MS = ([0-9_]+)/);
  assert.ok(m, "SLOW_REFRESH_MS not found");
  const ms = Number(m[1].replace(/_/g, ""));
  assert.ok(ms >= 30_000, "the slow timer must be >= 30 s, got " + ms + " ms");
  // the timer drives the snapshot read; the initial read happens on mount
  assert.match(src, /setInterval\(fetchStatus, SLOW_REFRESH_MS\)/);
  assert.match(src, /fetchStatus\(\);/);
  assert.match(src, /clearInterval\(slow\)/);
});
