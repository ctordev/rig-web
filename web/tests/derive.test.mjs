import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/api/derive.ts");
after(cleanup);
const { effRequestState, speedHist } = mod;

function point(ts, { up = true, monitor = null } = {}) {
  return {
    ts,
    cpu: { load1: 0, load5: 0, load15: 0, cores_pct: [] },
    gpus: [],
    mem: { total_gib: 0, used_gib: 0, avail_gib: 0, swap_used_gib: 0, hugepages_mib: null },
    disk: { read_mib_s: 0, write_mib_s: 0, io_pct: 0, top: [], fs: [] },
    net: { rx_mib_s: 0, tx_mib_s: 0 },
    procs: { top: [], total: 0 },
    strata: { engine: { up, model_id: "m", state: "", context: null, parallel: null }, monitor },
    comfy: {},
  };
}

test("speedHist: monitor=null is a gap even when engine.up is true", () => {
  const h = speedHist([point(1, { up: true, monitor: null })]);
  assert.equal(h.ans0[0], null);
  assert.equal(h.pre0[0], null);
  assert.equal(h.act0[0], null);
});

test("speedHist: a present monitor confirms idle as zero", () => {
  const mon = { rates: { answer_tok_s: null, prefill_tok_s: null }, work: { active: null } };
  const h = speedHist([point(1, { up: true, monitor: mon })]);
  assert.equal(h.ans0[0], 0);
  assert.equal(h.pre0[0], 0);
  assert.equal(h.act0[0], 0);
});

test("speedHist: engine down stays a gap even with a stale monitor", () => {
  const mon = { rates: { answer_tok_s: 12, prefill_tok_s: 3 }, work: { active: 2 } };
  const h = speedHist([point(1, { up: false, monitor: mon })]);
  assert.equal(h.ans0[0], null);
  assert.equal(h.pre0[0], null);
  assert.equal(h.act0[0], null);
  // the raw series still carries what the monitor reported
  assert.equal(h.ans[0], 12);
});

test("speedHist: measured values pass through", () => {
  const mon = { rates: { answer_tok_s: 12, prefill_tok_s: 3 }, work: { active: 2 } };
  const h = speedHist([point(1, { up: true, monitor: mon })]);
  assert.equal(h.ans0[0], 12);
  assert.equal(h.pre0[0], 3);
  assert.equal(h.act0[0], 2);
});

test("effRequestState does not pin the global live phase on the tracked row", () => {
  const r = { id: "a", state: "decoding", slot: 1 };
  const live = { state: "generating", phase: "thinking" };
  assert.equal(effRequestState(r, "a", live), "decoding");
  // the slot-less solo path still borrows the live state
  const solo = { id: "b", state: "admitted", slot: null };
  assert.equal(effRequestState(solo, "b", live), "generating");
  // queued keeps its own state
  const queued = { id: "c", state: "queued", slot: null };
  assert.equal(effRequestState(queued, "c", live), "queued");
});