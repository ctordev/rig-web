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

/** The GPUs the engine actually uses, as a set of host idx: the topology's
 *  selected devices, falling back to the layer stages' device indices and
 *  then to the engine's own device list; null when the monitor carries none
 *  of them (the caller then falls back to the whole host). The PCIe chart
 *  sums over this set, not over every card in the box: a second GPU the
 *  engine does not run carries link traffic that is not the model's. */
export function engineDeviceIndices(
  monitor: MonitorSnapshot | null | undefined,
): Set<number> | null {
  // the compact history carries the set per point (events.py _compact):
  // without it the pcie series would mean «whole host» on history points
  // and «engine devices» on live ones, switching meaning mid-chart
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

/** Summed PCIe link throughput across the host's GPUs (or across `used`,
 *  when a device set is given); null when no card reported the counters in
 *  that snapshot — a missing collector reading is a gap, not zero traffic.
 *  A card whose NVML handle failed is silently absent from the sum: an
 *  under-report by one card is still a real reading of the link, and a
 *  blank chart for the whole host would be a worse lie than a slightly low
 *  number. */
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

/** Rate / active-request / PCIe history for the two «Скорость» blocks (the
 *  Strata tab and the dashboard): these were verbatim copies in both views,
 *  so every formula fix had to be made twice. Chart semantics: a point where
 *  the engine is verifiably UP zero-fills (`ans0`, `pre0`, `act0`) — a loaded
 *  engine that reports no rate this tick (idle, or mid-load with a stale
 *  telemetry poll) is genuinely generating nothing, so the line sits at the
 *  bottom rather than tearing. A point where the engine is DOWN or its state
 *  is unproven (the models poll timed out) stays a gap — the plot is empty,
 *  because nothing was measured and it might have been mid-generation. The
 *  means skip gaps (a missing reading is not zero traffic) and blank at once
 *  when the engine stops. */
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
    // the same zero-vs-gap rule as the Strata slot chart: an engine that is
    // verifiably UP (the /v1/models poll answered) but not reporting a rate
    // this tick is idle or mid-load — it is truly not generating, so the
    // line sits at zero. A tick with no monitor because the engine is down
    // or its state is unproven (the poll timed out, it may be mid-generation)
    // stays a gap: nothing measured anything, an empty chart beats a lie
    const up = p.strata?.engine?.up === true;
    ans0.push(mon ? a ?? 0 : up ? 0 : null);
    pre0.push(mon ? pr ?? 0 : up ? 0 : null);
    act0.push(mon ? ac ?? 0 : up ? 0 : null);
    // PCIe link traffic over the GPUs the engine runs (the «Устройства
    // движка» set): a second card the model does not use carries traffic
    // that is not the model's. With no monitor the engine is not running:
    // the chart stays EMPTY (the whole-host fallback would draw link
    // traffic of a model that is not loaded — exactly the report)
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
    // the mean of the PLOTTED series: idle periods (zero-filled) drag it
    // down — the average of what the chart shows, not of active samples.
    // A gap blanks it at once: a mean trailing a stopped engine would be a
    // line nothing measured
    ansMean: trailingMean(times, ans0, 30).map((m, i) => (ans0[i] == null ? null : m)),
    pre0,
    act0,
    // rx+tx sum: the one number the PCI chart shows (both null = gap)
    pcieTotal,
    // same blanking rule as ansMean: a gap (engine stopped, no monitor) blanks
    // the mean at once — a mean trailing a stopped engine would draw a line
    // over the empty chart from data measured before the stop
    pcieMean: trailingMean(times, pcieTotal, 30).map((m, i) => (pcieTotal[i] == null ? null : m)),
  };
}

/** An active operation: the engine is reading a prompt or answering. */
export function liveActive(live: MonitorLive | null | undefined): boolean {
  const s = live?.state;
  return !!s && s !== "idle" && s !== "unloaded";
}

/** One effective state per live request, shared by the Strata tab and the
 *  dashboard's speed block (they had hand-copied versions that drifted
 *  apart). Three sources disagree without it: the telemetry state, the
 *  /metrics `live` block — which tracks the newest admitted request only,
 *  and whose `phase` is the engine's own word for that stream («thinking»
 *  while `live.state` stays «generating») — and the row's own slot. Rules:
 *  a queued request keeps its own state (the live block follows a different
 *  request); the live block's phase and coarse state are lent only to the
 *  row being tracked, and only while it actually runs — telemetry keeps a
 *  slot-less request at «reading» for its whole life. */
export function effRequestState(
  r: MonitorRequest,
  trackedId: string | null | undefined,
  liveOp: MonitorLive | null | undefined,
): string {
  if (r.state === "queued") return "queued";
  if (trackedId != null && r.id === trackedId) {
    if ((liveOp?.phase ?? "") === "thinking") return "thinking";
    if (r.slot == null && liveActive(liveOp)) return liveOp?.state ?? r.state ?? "";
  }
  return r.state ?? "";
}

/** The context fill of the engine: how full its context window is, for the
 *  context bar. Multi mode has no single answer: every live request sits in
 *  its own slot and holds its own conversation, while Strata's own gauge
 *  (/metrics `live`) tracks the newest admitted request only — so the bar
 *  reads the slots and takes the fullest request's tokens (`prompt_tokens`
 *  plus what it has generated; while a slot is reading, `prompt_tokens` is
 *  the whole prompt, the same number Strata's Monitor shows). Nothing in a
 *  slot — a lone request on the solo path (telemetry keeps it at
 *  `outside_slots`) or a slot-less model — falls back to `live`. The
 *  denominator is the engine's `max_context`, which Strata divides by too. */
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
