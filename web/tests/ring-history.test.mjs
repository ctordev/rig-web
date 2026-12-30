// charts-unification batch W: the ring-driven chart history (spec C1 web
// half). The hook module carries the pure mapping (mapRingPoints) and the
// polling fetcher factory next to the React wiring, so the tests exercise the
// REAL series mapping and the REAL refetch rules without a renderer:
// ring replacement from a mock fetch (series mapping incl. the pcie sum over
// engine_devs and the gap semantics), the window-change refetch and the
// keep-last-good-on-failure rule.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

// window stub BEFORE the bundle loads (monitor-url.test.mjs pattern): the api
// client resolves its timers through window at call time
globalThis.window = {
  setTimeout: (fn, ms) => setTimeout(fn, ms),
  clearTimeout: (id) => clearTimeout(id),
};

const { mod, cleanup } = await loadTs("../src/hooks/useRingHistory.ts");
after(cleanup);

/** let pending microtasks (and the fetcher's await chain) settle */
const flush = () => new Promise((r) => setTimeout(r, 0));

/** manual timer queue: the fetcher loop runs on injected timers */
function manualTimers() {
  const q = new Map();
  let nextId = 1;
  return {
    timers: {
      setTimeout: (fn) => {
        const id = nextId++;
        q.set(id, fn);
        return id;
      },
      clearTimeout: (id) => {
        q.delete(id);
      },
    },
    size: () => q.size,
    async fire() {
      const fns = [...q.values()];
      q.clear();
      for (const fn of fns) fn();
      await flush();
    },
  };
}

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

/** one ring point in the events.py _compact shape; every block overridable */
function ringPoint(blocks = {}) {
  return {
    ts: 1000,
    cpu: { load1: 0.5, load5: 0.4, load15: 0.3, cores_pct: [10, 20], temp_c: 55 },
    gpus: [],
    mem: {
      total_gib: 63.5,
      used_gib: 10.25,
      avail_gib: 50.5,
      swap_used_gib: 0,
      hugepages_mib: null,
    },
    disk: { read_mib_s: 1.5, write_mib_s: 2.5, io_pct: 3.5, top: [], fs: [] },
    net: { rx_mib_s: 4.5, tx_mib_s: 5.5 },
    procs: { top: [], total: 0 },
    strata: {
      engine: {
        up: true,
        known: true,
        reason: null,
        model_id: "m1",
        state: "idle",
        context: 4096,
        parallel: 4,
      },
      monitor: {
        sampled_at: 1000,
        engine_devs: [0],
        rates: { answer_tok_s: 12.5, prefill_tok_s: 200.25 },
        work: { active: 1, slots: [] },
      },
    },
    comfy: { progress: null },
    ...blocks,
  };
}

const gpu = (idx, over = {}) => ({
  idx,
  name: `gpu${idx}`,
  util_pct: null,
  mem_used_mib: null,
  mem_total_mib: null,
  temp_c: null,
  power_w: null,
  power_limit: null,
  pcie_rx_mib_s: null,
  pcie_tx_mib_s: null,
  pcie_counters: false,
  ...over,
});

// --------------------------------------------------------------- mapping

test("the speed block keeps the zero-vs-gap semantics of the plotted series", () => {
  const s = mod.mapRingPoints([
    // verifiably UP engine with rates: the values ride through
    ringPoint(),
    // UP engine, monitor present, rates null: a real idle tick -> zero fill
    ringPoint({
      ts: 1001,
      strata: {
        engine: { up: true, known: true, reason: null, model_id: "m1", state: "idle", context: 4096, parallel: 4 },
        monitor: {
          sampled_at: 1001,
          engine_devs: [0],
          rates: { answer_tok_s: null, prefill_tok_s: null },
          work: { active: null, slots: [] },
        },
      },
    }),
    // UP engine, monitor absent: unproven -> gap (nothing was measured)
    ringPoint({ ts: 1002, strata: { engine: { up: true, known: false, reason: null, model_id: null, state: "", context: null, parallel: null }, monitor: null } }),
    // engine DOWN with a monitor left over: gap as well
    ringPoint({ ts: 1003, strata: { engine: { up: false, known: true, reason: "x", model_id: "m1", state: "stopped", context: 4096, parallel: 4 }, monitor: { sampled_at: 1003, engine_devs: [0], rates: { answer_tok_s: 5, prefill_tok_s: 5 }, work: { active: 0, slots: [] } } } }),
  ]);
  assert.deepEqual(s.times, [1000, 1001, 1002, 1003]);
  assert.deepEqual(s.ans0, [12.5, 0, null, null]);
  assert.deepEqual(s.pre0, [200.25, 0, null, null]);
  assert.deepEqual(s.act0, [1, 0, null, null]);
});

test("the pcie sum runs over the point's engine_devs, gaps preserved", () => {
  const three = [
    gpu(0, { pcie_rx_mib_s: 10, pcie_tx_mib_s: 5 }),
    gpu(1, { pcie_rx_mib_s: 20, pcie_tx_mib_s: 7 }),
    gpu(2, { pcie_rx_mib_s: 99, pcie_tx_mib_s: 99 }),
  ];
  const withDevs = (devs) =>
    ringPoint({ gpus: three, strata: { engine: { up: true, known: true, reason: null, model_id: "m1", state: "idle", context: 4096, parallel: 4 }, monitor: { sampled_at: 1000, engine_devs: devs, rates: { answer_tok_s: null, prefill_tok_s: null }, work: { active: 0, slots: [] } } } });

  // the engine set excludes the second card's traffic
  assert.equal(mod.mapRingPoints([withDevs([0, 1])]).pcieTotal[0], 42);
  // no set carried: the whole host (the chain's null terminus)
  assert.equal(mod.mapRingPoints([withDevs(null)]).pcieTotal[0], 240);
  // an empty set is the same as none
  assert.equal(mod.mapRingPoints([withDevs([])]).pcieTotal[0], 240);
  // no monitor at all: the chart stays EMPTY even with counters present
  assert.equal(
    mod.mapRingPoints([ringPoint({ gpus: three, ts: 1000, strata: { engine: { up: false, known: true, reason: null, model_id: null, state: "", context: null, parallel: null }, monitor: null } })]).pcieTotal[0],
    null,
  );
  // one-directional counters still sum (a missing direction is not a gap)
  const oneWay = ringPoint({
    gpus: [gpu(0, { pcie_rx_mib_s: 8, pcie_tx_mib_s: null })],
    strata: { engine: { up: true, known: true, reason: null, model_id: "m1", state: "idle", context: 4096, parallel: 4 }, monitor: { sampled_at: 1000, engine_devs: [0], rates: { answer_tok_s: null, prefill_tok_s: null }, work: { active: 0, slots: [] } } },
  });
  assert.equal(mod.mapRingPoints([oneWay]).pcieTotal[0], 8);
  // no counters at all on any card: gap, not zero traffic
  assert.equal(mod.mapRingPoints([ringPoint({ gpus: [gpu(0)] })]).pcieTotal[0], null);
});

test("the means are the 30 s trailing mean of the plotted series, blanked with gaps", () => {
  const at = (ts, ans) =>
    ringPoint({
      ts,
      strata: { engine: { up: true, known: true, reason: null, model_id: "m1", state: "idle", context: 4096, parallel: 4 }, monitor: { sampled_at: ts, engine_devs: [0], rates: { answer_tok_s: ans, prefill_tok_s: null }, work: { active: 0, slots: [] } } },
    });
  // an unproven state (no monitor) is a real gap in the plotted series
  const unproven = (ts) =>
    ringPoint({ ts, strata: { engine: { up: true, known: false, reason: null, model_id: null, state: "", context: null, parallel: null }, monitor: null } });
  const s = mod.mapRingPoints([at(1000, 10), unproven(1010), at(1020, 20)]);
  assert.deepEqual(s.ans0, [10, null, 20]);
  // the gap blanks the mean AND drops out of the divisor: 1000's value still
  // counts at 1020 (within 30 s), the mean there is (10+20)/2
  assert.deepEqual(s.ansMean, [10, null, 15]);
  // an UP engine with a null rate is a real idle tick: zero-filled, and the
  // zero counts toward the mean (idle stretches drag it down, by design)
  const z = mod.mapRingPoints([at(1000, 10), at(1010, null), at(1020, 20)]);
  assert.deepEqual(z.ans0, [10, 0, 20]);
  assert.deepEqual(z.ansMean, [10, 5, 10]);
  // outside the 30 s window the old sample stops counting
  const far = mod.mapRingPoints([at(1000, 10), at(1040, 20)]);
  assert.deepEqual(far.ansMean, [10, 20]);
});

test("the system block maps cpu/mem/disk/net with gaps preserved", () => {
  const s = mod.mapRingPoints([
    ringPoint({
      cpu: { load1: 1.5, load5: 1.25, load15: 1.0, cores_pct: [10, null, 30], temp_c: 55 },
      mem: { total_gib: 63.5, used_gib: 10.25, avail_gib: 50.5, swap_used_gib: 0, hugepages_mib: 2048 },
    }),
    ringPoint({ ts: 1001, cpu: { load1: null, load5: null, load15: null, cores_pct: [], temp_c: null }, mem: { total_gib: 63.5, used_gib: null, avail_gib: null, swap_used_gib: 0, hugepages_mib: null } }),
  ]);
  // gaps are neither zero nor part of the divisor
  assert.deepEqual(s.cpuAvg, [20, null]);
  assert.deepEqual(s.load1, [1.5, null]);
  assert.deepEqual(s.load5, [1.25, null]);
  assert.deepEqual(s.load15, [1.0, null]);
  assert.deepEqual(s.cpuTemp, [55, null]);
  // MiB -> GiB for hugepages; null stays a gap
  assert.deepEqual(s.hugeGiB, [2, null]);
  assert.deepEqual(s.memUsed, [10.25, null]);
  assert.deepEqual(s.memAvail, [50.5, null]);
  assert.deepEqual(s.dRead, [1.5, 1.5]);
  assert.deepEqual(s.dWrite, [2.5, 2.5]);
  assert.deepEqual(s.dIo, [3.5, 3.5]);
  assert.deepEqual(s.netRx, [4.5, 4.5]);
  assert.deepEqual(s.netTx, [5.5, 5.5]);
});

test("the per-GPU columns are keyed by host idx, ascending, gap-aligned", () => {
  const s = mod.mapRingPoints([
    // point 1 reports both cards out of order; card 0 has no counters
    ringPoint({
      gpus: [
        gpu(1, { util_pct: 50, temp_c: 60, pcie_rx_mib_s: 1, pcie_tx_mib_s: 2 }),
        gpu(0, { util_pct: 40, temp_c: 50 }),
      ],
    }),
    // point 2 reports only card 1: card 0's column keeps its slot as a gap
    ringPoint({ ts: 1001, gpus: [gpu(1, { util_pct: 55, temp_c: 61, pcie_rx_mib_s: null, pcie_tx_mib_s: null })] }),
  ]);
  assert.deepEqual(s.gpus.map((c) => c.idx), [0, 1], "columns ascending by host idx");
  const [c0, c1] = s.gpus;
  assert.deepEqual(c0.util, [40, null]);
  assert.deepEqual(c0.temp, [50, null]);
  // no counters on either point -> gap, never zero traffic
  assert.deepEqual(c0.pcie, [null, null]);
  assert.deepEqual(c1.util, [50, 55]);
  assert.deepEqual(c1.temp, [60, 61]);
  // rx present, tx null: the sum is the rx alone
  assert.deepEqual(c1.pcie, [3, null]);
});

test("ringFetchWidth carries the viewport lead and the mean lookback", () => {
  assert.equal(mod.LEAD_SEC, 6);
  assert.equal(mod.MEAN_LOOKBACK_SEC, 30);
  assert.equal(mod.ringFetchWidth(60), 96);
  assert.equal(mod.ringFetchWidth(300), 336);
  assert.equal(mod.ringFetchWidth(900), 936);
});

// --------------------------------------------------------------- fetcher

test("the fetcher loads immediately and keeps the loop on the interval", async () => {
  const calls = [];
  const seen = [];
  const mt = manualTimers();
  const f = mod.createRingFetcher(
    {
      load: async (w) => {
        calls.push(w);
        return [ringPoint()];
      },
      onSeries: (x) => seen.push(x),
      timers: mt.timers,
    },
    60,
    1000,
  );
  await flush();
  assert.equal(calls.length, 1, "the first fetch runs at once");
  assert.equal(calls[0], mod.ringFetchWidth(60));
  assert.equal(seen.length, 1);
  assert.equal(seen[0].times.length, 1);
  assert.equal(mt.size(), 1, "the next tick is scheduled only after settling");
  await mt.fire();
  assert.equal(calls.length, 2, "the loop refetches on the interval");
  f.stop();
});

test("a window change refetches immediately and drops the stale answer", async () => {
  const loads = [];
  const seen = [];
  const mt = manualTimers();
  const f = mod.createRingFetcher(
    {
      load: (w, signal) => {
        const d = deferred();
        loads.push({ w, signal, ...d });
        return d.promise;
      },
      onSeries: (x) => seen.push(x),
      timers: mt.timers,
    },
    60,
    1000,
  );
  await flush();
  assert.equal(loads.length, 1);
  // the window changes while the first fetch is in flight
  f.setWindowSec(300);
  await flush();
  assert.equal(loads.length, 2, "the refetch starts at once, not at the tick");
  assert.equal(loads[1].w, mod.ringFetchWidth(300));
  assert.ok(loads[0].signal.aborted, "the in-flight fetch is aborted");
  // the stale answer lands late: dropped, the charts keep the old series
  loads[0].resolve([ringPoint()]);
  await flush();
  assert.equal(seen.length, 0, "a superseded answer never reaches the charts");
  // the fresh answer lands
  loads[1].resolve([ringPoint({ ts: 2000 })]);
  await flush();
  assert.equal(seen.length, 1);
  assert.deepEqual(seen[0].times, [2000]);
  f.stop();
});

test("setWindowSec with an unchanged width is a no-op", async () => {
  const mt = manualTimers();
  let calls = 0;
  const f = mod.createRingFetcher(
    {
      load: async () => {
        calls += 1;
        return [ringPoint()];
      },
      onSeries: () => {},
      timers: mt.timers,
    },
    60,
    1000,
  );
  await flush();
  f.setWindowSec(60); // same window: the same slice, nothing to refetch
  await flush();
  assert.equal(calls, 1);
  f.stop();
});

test("a failed fetch keeps the last good series and the loop retries", async () => {
  const mt = manualTimers();
  const seen = [];
  let fail = false;
  const f = mod.createRingFetcher(
    {
      load: async () => {
        if (fail) throw new Error("ring down");
        return [ringPoint()];
      },
      onSeries: (x) => seen.push(x),
      timers: mt.timers,
    },
    60,
    1000,
  );
  await flush();
  assert.equal(seen.length, 1);
  fail = true;
  await mt.fire();
  assert.equal(seen.length, 1, "the last good series stay on screen");
  assert.equal(mt.size(), 1, "the loop keeps retrying");
  fail = false;
  await mt.fire();
  assert.equal(seen.length, 2, "the recovery replaces the frozen series");
  f.stop();
});

test("refresh() refetches at once (the SSE-reconnect trigger)", async () => {
  const mt = manualTimers();
  let calls = 0;
  const f = mod.createRingFetcher(
    {
      load: async () => {
        calls += 1;
        return [ringPoint()];
      },
      onSeries: () => {},
      timers: mt.timers,
    },
    60,
    1000,
  );
  await flush();
  assert.equal(calls, 1);
  f.refresh();
  await flush();
  assert.equal(calls, 2, "the reconnect refetch does not wait for the tick");
  f.stop();
});

test("stop() halts the loop and aborts the in-flight fetch", async () => {
  const d = deferred();
  const mt = manualTimers();
  let calls = 0;
  let captured = null;
  const f = mod.createRingFetcher(
    {
      load: (w, signal) => {
        calls += 1;
        captured = signal;
        return d.promise;
      },
      onSeries: () => {},
      timers: mt.timers,
    },
    60,
    1000,
  );
  await flush();
  f.stop();
  assert.ok(captured.aborted, "the in-flight fetch is aborted on unmount");
  d.resolve([ringPoint()]);
  await flush();
  assert.equal(mt.size(), 0, "no tick is scheduled after stop");
  await flush();
  assert.equal(calls, 1, "no further fetch happens");
});

// ------------------------------------------------------- production loader

test("the production loader asks /api/history for the fetch width", async () => {
  const urls = [];
  const realFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    urls.push(url);
    return {
      ok: true,
      status: 200,
      text: async () => JSON.stringify({ points: [ringPoint()] }),
    };
  };
  try {
    const points = await mod.loadRingHistory(96, null);
    assert.equal(urls[0], "/api/history?window_s=96");
    assert.equal(Array.isArray(points), true);
    assert.equal(points.length, 1);
    // a malformed body is a failure like any other: the caller keeps the
    // last good series instead of blanking the charts
    globalThis.fetch = async () => ({
      ok: true,
      status: 200,
      text: async () => "{}",
    });
    await assert.rejects(() => mod.loadRingHistory(96, null));
  } finally {
    globalThis.fetch = realFetch;
  }
});
