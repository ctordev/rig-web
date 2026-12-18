import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/api/project.ts");
after(cleanup);
const { projectHistoryPoint } = mod;

function snapshot(overrides = {}) {
  return {
    ts: 1234,
    cpu: { load1: 1, load5: 2, load15: 3, cores_pct: [10, 20], temp_c: 45 },
    gpus: [
      {
        idx: 1,
        name: "GPU",
        util_pct: null,
        mem_used_mib: 10,
        mem_total_mib: 20,
        temp_c: 50,
        power_w: 100,
        power_limit: 200,
        pcie_rx_mib_s: 1,
        pcie_tx_mib_s: 2,
        pcie_counters: true,
      },
    ],
    mem: { total_gib: 1, used_gib: 2, avail_gib: 3, swap_used_gib: 0, hugepages_mib: null },
    disk: { read_mib_s: 1, write_mib_s: 2, io_pct: 3, top: [{ pid: 1 }], fs: [{ mount: "/" }] },
    net: { rx_mib_s: 1, tx_mib_s: 2 },
    procs: { top: [{ pid: 1 }], total: 7 },
    strata: {
      engine: {
        up: true,
        known: true,
        reason: "ok",
        model_id: "m",
        state: "loaded",
        context: 4096,
        parallel: 4,
        port: 8080,
        loading: null,
      },
      monitor: {
        sampled_at: 1233,
        engine_devs: [1],
        rates: { answer_tok_s: 12, prefill_tok_s: 34 },
        work: {
          active: 2,
          slots: [{ slot: 1, state: "decoding", tok_s: 5, held_tokens: 99 }],
          requests: [{ id: "r" }],
        },
        topology: { selected_devices: [0, 1] },
        devices: [{ index: 0 }, { index: 1 }],
      },
    },
    comfy: { progress: { state: "running", value: 1, max: 2 } },
    ...overrides,
  };
}

test("projects the chart fields and keeps engine_devs", () => {
  const p = projectHistoryPoint(snapshot());
  assert.equal(p.ts, 1234);
  assert.deepEqual(p.strata.monitor.engine_devs, [1]);
  assert.deepEqual(p.strata.monitor.work.slots, [{ slot: 1, state: "decoding", tok_s: 5 }]);
  assert.deepEqual(p.strata.monitor.rates, { answer_tok_s: 12, prefill_tok_s: 34 });
  assert.equal(p.strata.engine.up, true);
  assert.equal("port" in p.strata.engine, false);
  assert.equal("loading" in p.strata.engine, false);
});

test("drops process tables and keeps comfy progress", () => {
  const p = projectHistoryPoint(snapshot());
  assert.deepEqual(p.procs, { top: [], total: 7 });
  assert.deepEqual(p.disk.top, []);
  assert.deepEqual(p.disk.fs, [{ mount: "/" }]);
  assert.deepEqual(p.comfy.progress, { state: "running", value: 1, max: 2 });
});

test("falls back to topology device indices when no set is carried", () => {
  const snap = snapshot();
  delete snap.strata.monitor.engine_devs;
  const p = projectHistoryPoint(snap);
  assert.deepEqual(p.strata.monitor.engine_devs, [0, 1]);
});

test("falls back to stages, then the monitor device table", () => {
  const snap = snapshot();
  delete snap.strata.monitor.engine_devs;
  snap.strata.monitor.topology = {
    selected_devices: [],
    stages: [{ device_index: 2 }, { device_index: null }],
  };
  assert.deepEqual(projectHistoryPoint(snap).strata.monitor.engine_devs, [2]);
  snap.strata.monitor.topology = { selected_devices: [], stages: [] };
  snap.strata.monitor.devices = [{ index: 3 }, { index: null }];
  assert.deepEqual(projectHistoryPoint(snap).strata.monitor.engine_devs, [3]);
  // stages present but all invalid -> fall through to the device table
  snap.strata.monitor.topology = { stages: [{ device_index: null }] };
  assert.deepEqual(projectHistoryPoint(snap).strata.monitor.engine_devs, [3]);
});

test("null sensors stay null", () => {
  const p = projectHistoryPoint(snapshot());
  assert.equal(p.gpus[0].util_pct, null);
  assert.equal(p.mem.hugepages_mib, null);
});