// Client-side mirror of server/events.py::_compact for live SSE frames.
// The ring buffer keeps only the chart fields; `latest` stays the full
// StateSnapshot. Keeping the projection identical in meaning to the server
// history is what makes the history/live boundary seamless.

import type {
  HistoryMonitor,
  HistoryPoint,
  MonitorSnapshot,
  StateSnapshot,
} from "./types";

function intOrNull(value: unknown): number | null {
  // mirror server _safe_int: None/empty/bool are not device indices
  if (typeof value === "number") {
    return Number.isFinite(value) ? Math.trunc(value) : null;
  }
  if (typeof value === "string" && value.trim() !== "") {
    const n = Number(value);
    return Number.isFinite(n) ? Math.trunc(n) : null;
  }
  return null;
}

/** engine GPU indices, the client mirror of events.py::_compact (the same
 *  precedence: carried set → topology selection → stages → the monitor's
 *  device table); the resolved set rides into HistoryMonitor.engine_devs
 *  (projectMonitor below), which the ring-history consumer reads back
 *  (hooks/useRingHistory.ts engineDevsOf). */
function engineDeviceIndices(mon: MonitorSnapshot): number[] {
  const carried = mon.engine_devs;
  if (Array.isArray(carried) && carried.length > 0) {
    return carried.map(intOrNull).filter((v): v is number => v !== null);
  }
  const topo = mon.topology ?? null;
  const sel = topo?.selected_devices;
  if (Array.isArray(sel) && sel.length > 0) {
    return sel.map(intOrNull).filter((v): v is number => v !== null);
  }
  const stages = topo?.stages;
  if (Array.isArray(stages) && stages.length > 0) {
    const idx = stages
      .map((s) => intOrNull(s?.device_index))
      .filter((v): v is number => v !== null);
    if (idx.length > 0) return idx;
  }
  const devs = mon.devices;
  if (Array.isArray(devs) && devs.length > 0) {
    return devs.map((d) => intOrNull(d?.index)).filter((v): v is number => v !== null);
  }
  return [];
}

function projectMonitor(mon: MonitorSnapshot | null): HistoryMonitor | null {
  if (!mon) return null;
  const work = mon.work ?? {};
  const rates = mon.rates ?? {};
  const devs = engineDeviceIndices(mon);
  return {
    sampled_at: mon.sampled_at ?? null,
    engine_devs: devs.length > 0 ? devs : null,
    rates: {
      answer_tok_s: rates.answer_tok_s ?? null,
      prefill_tok_s: rates.prefill_tok_s ?? null,
    },
    work: {
      active: work.active ?? null,
      slots: (work.slots ?? []).map((s) => ({
        slot: s.slot ?? null,
        state: s.state ?? null,
        tok_s: s.tok_s ?? null,
      })),
    },
  };
}

/** Full live snapshot → the compact chart point stored in the SSE buffer. */
export function projectHistoryPoint(snap: StateSnapshot): HistoryPoint {
  const cpu = snap.cpu;
  const mem = snap.mem;
  const disk = snap.disk;
  const net = snap.net;
  const engine = snap.strata?.engine;
  return {
    ts: snap.ts,
    cpu: {
      load1: cpu?.load1 ?? 0,
      load5: cpu?.load5 ?? 0,
      load15: cpu?.load15 ?? 0,
      cores_pct: cpu?.cores_pct ?? [],
      temp_c: cpu?.temp_c ?? null,
    },
    gpus: (snap.gpus ?? []).map((g) => ({
      idx: g.idx ?? 0,
      name: g.name ?? "",
      util_pct: g.util_pct ?? null,
      mem_used_mib: g.mem_used_mib ?? null,
      mem_total_mib: g.mem_total_mib ?? null,
      temp_c: g.temp_c ?? null,
      power_w: g.power_w ?? null,
      power_limit: g.power_limit ?? null,
      pcie_rx_mib_s: g.pcie_rx_mib_s ?? null,
      pcie_tx_mib_s: g.pcie_tx_mib_s ?? null,
      pcie_counters: g.pcie_counters === true,
    })),
    mem: {
      total_gib: mem?.total_gib ?? 0,
      used_gib: mem?.used_gib ?? 0,
      avail_gib: mem?.avail_gib ?? 0,
      swap_used_gib: mem?.swap_used_gib ?? 0,
      hugepages_mib: mem?.hugepages_mib ?? null,
    },
    disk: {
      read_mib_s: disk?.read_mib_s ?? 0,
      write_mib_s: disk?.write_mib_s ?? 0,
      io_pct: disk?.io_pct ?? 0,
      // the history projection carries no process table; the UI reads it
      // from `latest` only
      top: [],
      fs: disk?.fs ?? [],
    },
    net: {
      rx_mib_s: net?.rx_mib_s ?? 0,
      tx_mib_s: net?.tx_mib_s ?? 0,
    },
    // the UI reads the live process table from `latest`, never from history
    procs: { top: [], total: snap.procs?.total ?? 0 },
    strata: {
      engine: {
        up: engine?.up === true,
        known: engine?.known,
        reason: engine?.reason,
        model_id: engine?.model_id ?? "",
        state: engine?.state ?? "",
        context: engine?.context ?? null,
        parallel: engine?.parallel ?? null,
      },
      monitor: projectMonitor(snap.strata?.monitor ?? null),
    },
    comfy: { progress: snap.comfy?.progress },
  };
}