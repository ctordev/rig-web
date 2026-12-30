// Pure derivations over the contract types: the shared readers the views use
// to turn snapshots into chart series and display values. Type-only import
// from ./types; no React, no network.

import type { GpuState, MonitorLive, MonitorRequest, StateSnapshot } from "./types";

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
