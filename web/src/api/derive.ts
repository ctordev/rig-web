// Pure derivations over the contract types: the shared readers the views use
// to turn snapshots into chart series and display values. Type-only import
// from ./types; no React, no network.

import type {
  GpuState,
  HistoryPoint,
  MonitorLive,
  MonitorRequest,
  MonitorSnapshot,
  StateSnapshot,
} from "./types";

/** The GPUs the engine actually uses, as a set of host idx: topology's
 *  selected devices → layer stages → the engine's device list; null when the
 *  monitor carries none (the caller then falls back to the whole host). The
 *  PCIe chart sums over this set: a second GPU carries traffic that is not
 *  the model's. Module-internal: only speedHist below reads it. */
function engineDeviceIndices(
  monitor: MonitorSnapshot | null | undefined,
): Set<number> | null {
  // the compact history carries the set per point (events.py _compact):
  // without it the pcie series would switch meaning mid-chart
  const carried = monitor?.engine_devs ?? null;
  if (carried && carried.length > 0) return new Set(carried);
  const topo = monitor?.topology ?? null;
  const sel = topo?.selected_devices ?? null;
  if (sel && sel.length > 0) return new Set(sel);
  const stages = topo?.stages ?? null;
  if (stages && stages.length > 0) {
    const idx = stages
      .map((s) => s.device_index)
      .filter((v): v is number => v != null);
    if (idx.length > 0) return new Set(idx);
  }
  const devs = monitor?.devices ?? null;
  if (devs && devs.length > 0) {
    const idx = devs.map((d) => d.index).filter((v): v is number => v != null);
    if (idx.length > 0) return new Set(idx);
  }
  return null;
}

/** Summed PCIe link throughput across the host's GPUs (or `used` when a
 *  device set is given); null when no card reported the counters — a missing
 *  reading is a gap, not zero traffic. A card whose NVML handle failed is
 *  silently absent: one card under-reported beats a blank chart. */
export function pcieSum(
  gpus: GpuState[] | null | undefined,
  used?: Set<number> | null,
): { rx: number | null; tx: number | null } {
  if (!gpus || gpus.length === 0) return { rx: null, tx: null };
  let rx: number | null = null;
  let tx: number | null = null;
  for (const g of gpus) {
    if (used && !used.has(g.idx)) continue;
    if (g.pcie_rx_mib_s != null) rx = (rx ?? 0) + g.pcie_rx_mib_s;
    if (g.pcie_tx_mib_s != null) tx = (tx ?? 0) + g.pcie_tx_mib_s;
  }
  return { rx, tx };
}

/** Trailing mean of a series over `sec` seconds of sample time (not a fixed
 *  sample count: it survives a stalled feed). O(n) via a sliding sum; nulls
 *  do not count toward the mean. */
export function trailingMean(
  times: number[],
  vals: (number | null)[],
  sec: number,
): (number | null)[] {
  const out: (number | null)[] = [];
  let sum = 0;
  let cnt = 0;
  let j = 0;
  for (let i = 0; i < vals.length; i++) {
    const v = vals[i];
    if (v != null && Number.isFinite(v)) {
      sum += v;
      cnt++;
    }
    const t0 = times[i] - sec;
    while (j < i && times[j] < t0) {
      const w = vals[j];
      if (w != null && Number.isFinite(w)) {
        sum -= w;
        cnt--;
      }
      j++;
    }
    out.push(cnt > 0 ? sum / cnt : null);
  }
  return out;
}

/** Rate / active-request / PCIe history for the speed blocks. Chart
 *  semantics: a point where the engine is verifiably UP zero-fills (`ans0`,
 *  `pre0`, `act0`) — an idle or mid-load engine is genuinely generating
 *  nothing, so the line sits at the bottom rather than tearing. A point where
 *  the engine is DOWN or unproven stays a gap — nothing was measured. The
 *  means skip gaps and blank at once when the engine stops. */
export function speedHist(points: HistoryPoint[]) {
  const times: number[] = [];
  const ans: (number | null)[] = [];
  const pre: (number | null)[] = [];
  const act: (number | null)[] = [];
  const ans0: (number | null)[] = [];
  const pre0: (number | null)[] = [];
  const act0: (number | null)[] = [];
  const pcieTotal: (number | null)[] = [];
  for (const p of points) {
    times.push(p.ts);
    const mon = p.strata?.monitor ?? null;
    const r = mon?.rates ?? null;
    const a = r?.answer_tok_s ?? null;
    const pr = r?.prefill_tok_s ?? null;
    const ac = mon?.work?.active ?? null;
    ans.push(a);
    pre.push(pr);
    act.push(ac);
    // zero only when the monitor is present AND the engine is verifiably up:
    // then a missing rate is a real idle tick. monitor=null (even with
    // engine.up) is unproven — nothing was measured — and stays a gap, as
    // does an engine that is down
    const up = p.strata?.engine?.up === true;
    const measured = up && mon != null;
    ans0.push(measured ? a ?? 0 : null);
    pre0.push(measured ? pr ?? 0 : null);
    act0.push(measured ? ac ?? 0 : null);
    // PCIe over the engine's GPUs only: a second card carries traffic that
    // is not the model's. No monitor → chart stays EMPTY (a whole-host
    // fallback would draw traffic of a model that is not loaded).
    const pc = pcieSum(p.gpus, engineDeviceIndices(mon));
    const pcie = pc.rx == null && pc.tx == null ? null : (pc.rx ?? 0) + (pc.tx ?? 0);
    pcieTotal.push(mon ? pcie : null);
  }
  return {
    times,
    ans,
    pre,
    act,
    ans0,
    // the mean of the PLOTTED series: idle (zero-filled) periods drag it
    // down; a gap blanks it at once — no line over unmeasured time
    ansMean: trailingMean(times, ans0, 30).map((m, i) => (ans0[i] == null ? null : m)),
    pre0,
    act0,
    // rx+tx sum: the one number the PCI chart shows (both null = gap)
    pcieTotal,
    // same blanking rule as ansMean
    pcieMean: trailingMean(times, pcieTotal, 30).map((m, i) => (pcieTotal[i] == null ? null : m)),
  };
}

/** An active operation: the engine is reading a prompt or answering. */
export function liveActive(live: MonitorLive | null | undefined): boolean {
  const s = live?.state;
  return !!s && s !== "idle" && s !== "unloaded";
}

/** One effective state per live request. Three sources disagree: the
 *  telemetry state, the /metrics `live` block (tracks the newest admitted
 *  request only; its `phase` is the engine's own word — «thinking» while
 *  `state` stays «generating») and the row's own slot. Rules: a queued
 *  request keeps its own state; the live block's phase/state are lent only
 *  to the tracked row, and only while it runs. */
export function effRequestState(
  r: MonitorRequest,
  trackedId: string | null | undefined,
  liveOp: MonitorLive | null | undefined,
): string {
  if (r.state === "queued") return "queued";
  if (trackedId != null && r.id === trackedId) {
    // The live block's phase is global and names no request: it must not
    // turn the tracked row into «thinking». The concrete thinking request is
    // picked separately (components/thinking.ts); here only the slot-less
    // live state is lent to the tracked row.
    if (r.slot == null && liveActive(liveOp)) return liveOp?.state ?? r.state ?? "";
  }
  return r.state ?? "";
}

/** The context fill of the engine: multi mode has no single answer — every
 *  live request holds its own conversation, so the bar reads the slots and
 *  takes the fullest request's tokens (prompt + generated). Nothing in a
 *  slot (solo path, slot-less model) falls back to `live`. The denominator
 *  is the engine's `max_context`. */
export function ctxFill(snapshot: StateSnapshot | null | undefined): { used: number | null; max: number | null } {
  const strata = snapshot?.strata;
  const mon = strata?.monitor ?? null;
  const max = mon?.model?.context ?? strata?.engine?.context ?? null;
  let used: number | null = null;
  for (const s of mon?.work?.slots ?? []) {
    const st = s.state;
    if (st == null || st === "idle" || st === "unloaded") continue;
    const p = s.prompt_tokens ?? s.prompt_read ?? null;
    if (p == null) continue;
    const v = p + (s.generated ?? 0);
    used = used == null ? v : Math.max(used, v);
  }
  if (used == null && liveActive(mon?.live)) {
    const live = mon?.live;
    const p = live?.prompt_tokens ?? live?.prompt_read ?? null;
    if (p != null) used = p + (live?.generated ?? 0);
  }
  return { used, max };
}
