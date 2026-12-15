// Typed REST client + SSE hook for the rig-web backend.
// Contract source of truth: TASK.md («Контракт API»).

import { useEffect, useRef, useState } from "react";
import { SseChannel, subscribeSse } from "./sse";

export { SseChannel, subscribeSse };
export type { SseStatus, SseSubscriber } from "./sse";

// ---------------------------------------------------------------------------
// /api/state  (same body arrives in SSE event "snapshot", 2 Hz / 500 ms)
// ---------------------------------------------------------------------------

export interface CpuState {
  load1: number;
  load5: number;
  load15: number;
  /** per-core utilisation in %, one entry per logical core */
  cores_pct: number[];
  /** CPU package temperature in °C (k10temp Tctl / coretemp Package), null when the host has no sensor */
  temp_c?: number | null;
}

export interface GpuState {
  idx: number;
  name: string;
  /** null when the card has no such sensor (nvidia-smi "[N/A]" / missing sysfs) */
  util_pct: number | null;
  mem_used_mib: number | null;
  mem_total_mib: number | null;
  temp_c: number | null;
  power_w: number | null;
  power_limit: number | null;
  /** PCIe link throughput: NVML counters on NVIDIA, RSMI on AMD.
   *  Null when the driver does not report the counters. */
  pcie_rx_mib_s?: number | null;
  pcie_tx_mib_s?: number | null;
  /** false when the card has no PCIe throughput source at all (the UI hides
   *  the PCIe charts for it instead of drawing an empty one) */
  pcie_counters?: boolean;
  /** PCIe link state (read from AMD's sysfs; NVIDIA reports it in the
   *  engine's device table): current generation and lane count, plus the
   *  maximum the slot offers */
  pcie_gen?: number | null;
  pcie_width?: number | null;
  pcie_gen_max?: number | null;
  pcie_width_max?: number | null;
}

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
    pcieMean: trailingMean(times, pcieTotal, 30),
  };
}

export interface MemState {
  total_gib: number;
  used_gib: number;
  avail_gib: number;
  swap_used_gib: number;
  /** null when the host/collector cannot report hugepages (not zero) */
  hugepages_mib: number | null;
}

export interface DiskTopProc {
  pid: number;
  cmd: string;
  read_mib_s: number;
  write_mib_s: number;
}

export interface DiskFs {
  mount: string;
  device: string;
  fstype: string;
  total_gib: number;
  used_gib: number;
  free_gib: number;
  pct: number;
}

export interface DiskState {
  read_mib_s: number;
  write_mib_s: number;
  /** i/o busy percent */
  io_pct: number;
  /** top readers/writers — during model load this is the strata process */
  top: DiskTopProc[];
  /** real filesystems with capacity and free space (tmpfs/snaps filtered) */
  fs: DiskFs[];
}

export interface NetState {
  rx_mib_s: number;
  tx_mib_s: number;
}

export interface EngineState {
  up: boolean;
  /** false when a timeout/bad response makes up/down unknowable (K1) */
  known?: boolean;
  /** "ok" | "down" | "timeout" | "bad_response" | "stale" | "error" (K1) */
  reason?: string;
  /** model id currently served by the engine, "" when nothing is loaded */
  model_id: string;
  state: string;
  context: number | null;
  parallel: number | null;
  /** engine HTTP port: the port rig-web polls the engine on — its built-in
   *  web app (chat + the standard Monitor tab) is served there too
   *  (RIG_WEB_ENGINE_PORT, 8080 by default) */
  port?: number | null;
}

// monitor — snapshot of `GET /v1/telemetry` (sanitized telemetry v1),
// or null when the engine does not answer. Typed defensively: every field
// may be missing or null.
export interface MonitorSlot {
  slot?: number | null;
  group?: number | null;
  replica?: number | null;
  request_id?: string | null;
  /** "idle" | "reading" | "decoding" (defensively: any string) */
  state?: string | null;
  held_tokens?: number | null;
  prompt_tokens?: number | null;
  prompt_read?: number | null;
  generated?: number | null;
  elapsed_s?: number | null;
  tok_s?: number | null;
}

export interface MonitorWork {
  slots_requested?: number | null;
  slots_effective?: number | null;
  active?: number | null;
  queued?: number | null;
  waiting?: number | null;
  outside_slots?: number | null;
  groups?: number | null;
  occupied_slots?: number | null;
  max_queue?: number | null;
  admission_limit?: number | null;
  admission_reserved?: number | null;
  admission_rejected?: number | null;
  oldest_queue_s?: number | null;
  queue_timeout_s?: number | null;
  queue_timeouts?: number | null;
  client_disconnect_cancels?: number | null;
  slots?: MonitorSlot[];
  /** live (queued/reading/decoding) requests, the TUI's REQUESTS panel */
  requests?: MonitorRequest[];
}

export interface MonitorRequest {
  id?: string | null;
  /** "queued" | "reading" | "decoding" (defensively: any string) */
  state?: string | null;
  slot?: number | null;
  group?: number | null;
  replica?: number | null;
  prompt_tokens?: number | null;
  prompt_read?: number | null;
  generated?: number | null;
  first_engine_token_s?: number | null;
  queued_at?: number | null;
  admitted_at?: number | null;
}

export interface MonitorInstance {
  id?: string | null;
  /** epoch seconds */
  boot_time?: number | null;
  server?: string | null;
  /** "ready" | "draining" | null */
  state?: string | null;
}

export interface MonitorModel {
  id?: string | null;
  loaded?: boolean | null;
  context?: number | null;
}

export interface MonitorRates {
  answer_tok_s?: number | null;
  answer_window_s?: number | null;
  prefill_tok_s?: number | null;
  output_tokens_server_counter?: number | null;
}

/** Engine-side per-GPU telemetry (from the engine, not nvidia-smi). */
export interface MonitorDevice {
  index?: number | null;
  name?: string | null;
  mem_used?: number | null;
  mem_total?: number | null;
  util?: number | null;
  temp?: number | null;
  power?: number | null;
  power_limit?: number | null;
  pcie_gen?: number | null;
  pcie_gen_max?: number | null;
  pcie_width?: number | null;
  pcie_width_max?: number | null;
}

export interface MonitorTopologyStage {
  stage?: number | null;
  layer_start?: number | null;
  layer_end?: number | null;
  engine_ordinal?: number | null;
  device_index?: number | null;
}

export interface MonitorTopology {
  mode?: string | null;
  configured_split?: string | null;
  selected_devices?: number[] | null;
  resolved?: boolean | null;
  stages?: MonitorTopologyStage[] | null;
  source?: string | null;
}

/** One finished request from the engine's recent-requests ring. */
export interface MonitorRecentRequest {
  id?: string | null;
  time?: number | null;
  duration_s?: number | null;
  finish?: string | null;
  prompt_tokens?: number | null;
  reused?: number | null;
  output_tokens?: number | null;
  prompt_ms?: number | null;
  decode_ms?: number | null;
  first_engine_token_s?: number | null;
}

export interface MonitorTotals {
  since?: number | null;
  requests?: number | null;
  prompt_tokens?: number | null;
  output_tokens?: number | null;
}

export interface MonitorActivityEvent {
  seq?: number | null;
  at?: number | null;
  request_id?: string | null;
  event?: string | null;
  outcome?: string | null;
}

export interface MonitorActivity {
  available?: boolean | null;
  last_seq?: number | null;
  events?: MonitorActivityEvent[] | null;
}

/**
 * The engine's `/metrics` → `live` block, published by the backend as
 * `monitor.live`: the current operation's phase and counters. This is what
 * Strata's own monitor reads, and the only per-request progress a slot-less
 * (parallel=0) model reports — its `/v1/telemetry` request sits in state
 * «admitted» with no counters at all.
 */
export interface MonitorLive {
  /** "idle" | "reading" | "generating" (defensively: any string) */
  state?: string | null;
  /** the engine's own words for the phase, shown as-is while generating */
  phase?: string | null;
  queued?: number | null;
  running?: number | null;
  prompt_tokens?: number | null;
  /** prompt tokens read so far — the prefill progress numerator */
  prompt_read?: number | null;
  prompt_total?: number | null;
  /** tokens generated so far — the generation progress numerator */
  generated?: number | null;
  max_tokens?: number | null;
  elapsed_s?: number | null;
  /** live generation speed */
  tok_s?: number | null;
  tok_s_mean?: number | null;
  /** live prefill speed */
  prefill_tok_s_mean?: number | null;
  reused?: number | null;
  /** the /metrics sample time, epoch seconds */
  ts?: number | null;
}

export interface MonitorSnapshot {
  schema_version?: number;
  source?: string | null;
  sampled_at?: number | null;
  instance?: MonitorInstance | null;
  model?: MonitorModel | null;
  work?: MonitorWork | null;
  live?: MonitorLive | null;
  rates?: MonitorRates | null;
  topology?: MonitorTopology | null;
  devices?: MonitorDevice[] | null;
  /** The engine's device indices (host idx), carried in the compact SSE
   *  history so the pcie series keeps its meaning across the history/live
   *  boundary; live frames lack it and fall through to topology */
  engine_devs?: number[] | null;
  ram?: { used?: number | null; total?: number | null } | null;
  recent?: MonitorRecentRequest[] | null;
  totals?: MonitorTotals | null;
  activity?: MonitorActivity | null;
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

export interface StrataState {
  engine: EngineState;
  monitor: MonitorSnapshot | null;
}

export interface ProcInfo {
  pid: number;
  name: string;
  cpu_pct: number;
  mem_pct: number;
  rss_mib: number;
  /** full command line (server-side, only for the listed rows) */
  cmd: string;
}

export interface StateSnapshot {
  /** epoch seconds */
  ts: number;
  cpu: CpuState;
  gpus: GpuState[];
  mem: MemState;
  disk: DiskState;
  net: NetState;
  /** top processes by CPU and memory (the «Процессы» block sorts/filters);
   *  always present after CORE-5/COL-5 fallback shaping */
  procs: { top: ProcInfo[]; total: number };
  strata: StrataState;
  /** ComfyUI run progress riding the snapshot (WS-fed, comfy.py): the
   *  ComfyUI tab's progress bar and chart update at the same 0.5 s as the
   *  rest of the dashboard instead of a slow status poll. Always present as
   *  a block; `progress` may be absent from older backends. */
  comfy: { progress?: ComfyProgress };
}

/** The monitor as the compact server history carries it (events.py
 *  _compact): the chart fields only — the two rates, the active count and
 *  slot rows reduced to slot/state/tok_s, plus the engine-device set the
 *  pcie series needs to keep its meaning across the history/live boundary.
 *  No instance/model/requests/recent/totals/devices/topology/live: those
 *  read from `latest` (a full StateSnapshot), never from a history point.
 *  Structurally assignable to MonitorSnapshot, so the shared readers
 *  (engineDeviceIndices) accept both shapes. */
export interface HistoryMonitor {
  sampled_at?: number | null;
  engine_devs?: number[] | null;
  rates?: Pick<MonitorRates, "answer_tok_s" | "prefill_tok_s"> | null;
  work?: {
    active?: number | null;
    slots?: Pick<MonitorSlot, "slot" | "state" | "tok_s">[];
  } | null;
}

/** One point of the server-side chart history (`GET /api/history`): the
 *  compact projection _compact() makes of a snapshot. The useSSE ring
 *  buffer mixes these with the full live frames, so it is typed by this
 *  narrower shape — reading a field the projection does not carry (disk
 *  top procs, monitor tables, engine port) through it is a type error
 *  instead of a silent undefined at runtime. `latest` stays a full
 *  StateSnapshot: history records never become the live readout. */
export interface HistoryPoint {
  /** epoch seconds */
  ts: number;
  cpu: CpuState;
  gpus: GpuState[];
  mem: MemState;
  /** the projection always carries an empty `top` list; the rates and the
   *  filesystem table ride as in a full snapshot */
  disk: DiskState;
  net: NetState;
  procs: { top: ProcInfo[]; total: number };
  strata: {
    /** the projection carries no engine port */
    engine: Omit<EngineState, "port">;
    monitor: HistoryMonitor | null;
  };
  comfy: { progress?: ComfyProgress };
}

// ---------------------------------------------------------------------------
// /api/models
// ---------------------------------------------------------------------------

export interface ModelItem {
  id: string;
  name: string;
  /** model family (first token of the id): qwen4 / hy4 / swift / qwen3.8 */
  family?: string;
  starter: string;
  config: string;
  context: number;
  parallel: number;
  running: boolean;
}

export interface ModelsResponse {
  /** currently served model id, "" when the engine has none */
  current: string;
  items: ModelItem[];
}

/** URL of the engine's built-in web app with the Monitor tab open: the
 *  engine serves its chat+monitor app on its own HTTP port (per starter),
 *  and the #monitor hash opens the standard Monitor tab directly. The app
 *  lives on the same host as rig-web (the rig), so the browser's own
 *  hostname is the host. */
export function monitorUrl(port: number | null | undefined): string {
  const p = port && port > 0 ? port : 8080;
  // same scheme as the page itself: an https-served rig-web must not send the
  // browser to a plain-http engine (mixed content is blocked)
  return `${window.location.protocol}//${window.location.hostname}:${p}/#monitor`;
}

export interface StartStopResponse {
  ok: boolean;
  fake?: boolean;
}

/** GET /api/models/{id}/log — delta tail of the engine log */
export interface ModelLogChunk {
  /** resolved log file on the rig, null when no log exists yet */
  path: string | null;
  size: number;
  /** pass back as `offset` to receive only the new bytes */
  offset: number;
  text: string;
  running: boolean;
}

// ---------------------------------------------------------------------------
// REST calls
// ---------------------------------------------------------------------------

export interface RequestOptions {
  /** caller-owned cancellation (unmount, a superseded poll); combined with the deadline */
  signal?: AbortSignal | null;
  /** hard deadline in ms, counted up to the end of the body read (default 8000) */
  timeoutMs?: number;
}

export interface UsePollOptions {
  /** false pauses the loop (and aborts an in-flight request) */
  enabled?: boolean;
  /** run immediately on mount/enable; false waits one interval (default true) */
  immediate?: boolean;
}

/**
 * Polling loop with the three guards every view needs:
 *
 * - in-flight guard: the next tick is scheduled only after the previous task
 *   settled, so a slow backend cannot pile up requests;
 * - AbortController: aborted on unmount, option change, or a superseding run;
 * - sequence: `isCurrent()` is false after that same supersede/unmount, so a
 *   late response can be dropped instead of overwriting fresh state.
 *
 * The task receives `(signal, isCurrent)`; pass `signal` to the fetch helper
 * and check `isCurrent()` after every await before touching React state.
 * Errors are deliberately swallowed here — the task owns its error UI.
 */
export function usePoll(
  task: (signal: AbortSignal, isCurrent: () => boolean) => void | Promise<unknown>,
  ms: number,
  opts: UsePollOptions = {},
): void {
  const taskRef = useRef(task);
  taskRef.current = task;
  const { enabled = true, immediate = true } = opts;

  useEffect(() => {
    if (!enabled) return;

    let disposed = false;
    let timer: number | undefined;
    let seq = 0;
    let active: AbortController | null = null;
    const delay = Number.isFinite(ms) ? Math.max(50, ms) : 1000;

    function run(): void {
      timer = undefined;
      if (disposed) return;
      const current = ++seq;
      active?.abort();
      const ctl = new AbortController();
      active = ctl;
      const isCurrent = () => !disposed && seq === current && !ctl.signal.aborted;

      void (async () => {
        try {
          await taskRef.current(ctl.signal, isCurrent);
        } catch {
          /* the task renders its own error state */
        }
        if (disposed || seq !== current) return;
        if (active === ctl) active = null;
        timer = window.setTimeout(run, delay);
      })();
    }

    if (immediate) run();
    else timer = window.setTimeout(run, delay);

    return () => {
      disposed = true;
      seq += 1;
      if (timer !== undefined) {
        window.clearTimeout(timer);
        timer = undefined;
      }
      active?.abort();
      active = null;
    };
  }, [enabled, immediate, ms]);
}

export interface TimeoutSignal {
  signal: AbortSignal;
  /** drop the timer and the parent listener; call once the response is parsed */
  cancel: () => void;
}

/**
 * `AbortController` + `setTimeout` instead of `AbortSignal.timeout` (not in
 * every browser we target), merged with an optional caller signal.
 *
 * A polling view can keep its own controller and pass `signal` to any of the
 * `fetch*` helpers below: cancelling it aborts the request, the deadline still
 * bounds it either way. Every REST call in this module is wrapped this way, so
 * a hung backend cannot accumulate requests forever.
 */
export function withTimeout(signal?: AbortSignal | null, timeoutMs = 8000): TimeoutSignal {
  const ctl = new AbortController();
  let timer: number | undefined;
  const onParentAbort = () => ctl.abort();
  const cancel = () => {
    if (timer !== undefined) {
      window.clearTimeout(timer);
      timer = undefined;
    }
    signal?.removeEventListener("abort", onParentAbort);
  };
  if (signal) {
    if (signal.aborted) ctl.abort();
    else signal.addEventListener("abort", onParentAbort, { once: true });
  }
  if (timeoutMs > 0 && Number.isFinite(timeoutMs) && !ctl.signal.aborted) {
    timer = window.setTimeout(() => ctl.abort(), timeoutMs);
  }
  return { signal: ctl.signal, cancel };
}

export class ApiError extends Error {
  /** HTTP status, 0 when the request never produced a response (network/timeout/abort) */
  readonly status: number;
  constructor(status: number, message: string) {
    super(message);
    this.name = "ApiError";
    this.status = status;
  }
}

/** FastAPI `detail` is a string, an array of validation items (422) or an object. */
function detailText(value: unknown): string {
  if (typeof value === "string") return value.trim();
  if (Array.isArray(value)) {
    return value
      .map(itemText)
      .filter((s) => s.length > 0)
      .join("; ");
  }
  if (value !== null && typeof value === "object") {
    const rec = value as Record<string, unknown>;
    for (const key of ["detail", "msg", "message", "error"]) {
      const text = detailText(rec[key]);
      if (text) return text;
    }
  }
  return "";
}

/** one entry of a FastAPI 422 `detail` array: `{loc: [...], msg: "..."}` */
function itemText(item: unknown): string {
  if (typeof item === "string") return item;
  if (item !== null && typeof item === "object") {
    const rec = item as Record<string, unknown>;
    const msg = detailText(rec.msg ?? rec.message ?? rec.error);
    if (!msg) return "";
    const loc = Array.isArray(rec.loc)
      ? rec.loc.filter((part) => typeof part === "string" || typeof part === "number").join(".")
      : "";
    return loc ? `${loc}: ${msg}` : msg;
  }
  return "";
}

/** Human-readable message for any thrown value: ApiError, Error, a raw
 *  FastAPI `{detail: ...}` body, a string, or a validation-item array. */
export function errorText(e: unknown): string {
  if (e instanceof ApiError) {
    return e.message.trim() || `HTTP ${e.status}`;
  }
  if (e instanceof Error) {
    return e.message.trim() || e.name;
  }
  if (typeof e === "string") {
    return e.trim() || "неизвестная ошибка";
  }
  const detail = detailText(e);
  if (detail) return detail;
  if (e !== null && e !== undefined) {
    try {
      const json = JSON.stringify(e);
      if (json && json !== "{}") return json;
    } catch {
      /* circular / non-serialisable — fall through */
    }
  }
  return "неизвестная ошибка";
}

async function errorDetail(res: Response): Promise<string> {
  const fallback = `HTTP ${res.status}`;
  let text: string;
  try {
    text = await res.text();
  } catch {
    return fallback;
  }
  const body = text.trim();
  if (body === "") return fallback;
  try {
    const parsed: unknown = JSON.parse(body);
    const detail = detailText(parsed);
    if (detail) return detail;
  } catch {
    /* plain-text error body — show it as is */
  }
  return body.length > 500 ? `${body.slice(0, 500)}…` : body;
}

async function jsonOrThrow<T>(res: Response): Promise<T> {
  if (!res.ok) throw new ApiError(res.status, await errorDetail(res));
  const text = await res.text();
  const body = text.trim();
  if (res.status === 204 || body === "") {
    // every endpoint of this API answers with a body; a silent empty one is
    // a proxy or gateway failure, and handing `null` to a caller typed as T
    // turns it into a TypeError far from the cause
    throw new ApiError(res.status, `пустой ответ сервера (${res.status})`);
  }
  try {
    return JSON.parse(body) as T;
  } catch {
    throw new ApiError(res.status, `некорректный JSON в ответе (${res.status})`);
  }
}

async function request<T>(url: string, init: RequestInit = {}, opts: RequestOptions = {}): Promise<T> {
  const { signal = null, timeoutMs = 8000 } = opts;
  const guard = withTimeout(signal, timeoutMs);
  try {
    const res = await fetch(url, { ...init, signal: guard.signal });
    return await jsonOrThrow<T>(res);
  } catch (err) {
    if (err instanceof ApiError) throw err;
    if (signal?.aborted) throw new ApiError(0, "запрос отменён");
    if (guard.signal.aborted) throw new ApiError(0, `нет ответа за ${Math.round(timeoutMs / 1000)} с`);
    throw new ApiError(0, err instanceof Error ? err.message : "сетевая ошибка");
  } finally {
    guard.cancel();
  }
}

/**
 * One in-flight request per key: a second click on Start/Stop joins the first
 * promise instead of racing it (the loser would get 409 even though the action
 * succeeded). The key includes the method and the body where it matters.
 *
 * The shared promise carries NO caller signal: the first caller unmounting or
 * aborting must not reject it for the joiners waiting on the same promise —
 * the server-side action runs to completion regardless, and aborting only
 * stops this one client from waiting. Every caller applies its own
 * signal/deadline on top (withCallerDeadline), so cancelling one consumer
 * leaves the others alone.
 */
const inflightMutations = new Map<string, Promise<unknown>>();

function dedupe<T>(key: string, url: string, init: RequestInit, opts?: RequestOptions): Promise<T> {
  let shared = inflightMutations.get(key) as Promise<T> | undefined;
  if (!shared) {
    // the shared request keeps request()'s own default deadline; it is
    // caller-independent on purpose (see above)
    shared = request<T>(url, init);
    const tracked = shared;
    inflightMutations.set(key, tracked);
    // the cleanup copy must swallow the rejection itself: joiners get the
    // error from `tracked`, this chain only drops the map entry
    void tracked
      .finally(() => {
        if (inflightMutations.get(key) === tracked) inflightMutations.delete(key);
      })
      .catch(() => undefined);
  }
  return withCallerDeadline(shared, opts);
}

/** The caller's own cancellation/deadline on top of a shared promise: an
 *  abort rejects THIS caller's wait (with the same messages request() would
 *  produce) and never touches the shared request the joiners wait on. */
function withCallerDeadline<T>(p: Promise<T>, opts?: RequestOptions): Promise<T> {
  const { signal = null, timeoutMs = 8000 } = opts ?? {};
  const guard = withTimeout(signal, timeoutMs);
  if (guard.signal.aborted) {
    guard.cancel();
    return Promise.reject(new ApiError(0, "запрос отменён"));
  }
  const stopped = new Promise<never>((_, reject) => {
    guard.signal.addEventListener("abort", () => {
      reject(new ApiError(
        0,
        signal?.aborted ? "запрос отменён" : `нет ответа за ${Math.round(timeoutMs / 1000)} с`,
      ));
    }, { once: true });
  });
  // race() attaches handlers to both inputs, so a `stopped` rejection that
  // loses the race stays handled
  return Promise.race([p, stopped]).finally(() => guard.cancel());
}

export function fetchState(opts?: RequestOptions): Promise<StateSnapshot> {
  return request<StateSnapshot>("/api/state", {}, opts);
}

export function fetchModels(opts?: RequestOptions): Promise<ModelsResponse> {
  return request<ModelsResponse>("/api/models", {}, opts);
}

export function startModel(id: string, opts?: RequestOptions): Promise<StartStopResponse> {
  const url = `/api/models/${encodeURIComponent(id)}/start`;
  return dedupe<StartStopResponse>(`POST ${url}`, url, { method: "POST" }, opts);
}

export function stopModel(id: string, opts?: RequestOptions): Promise<StartStopResponse> {
  const url = `/api/models/${encodeURIComponent(id)}/stop`;
  return dedupe<StartStopResponse>(`POST ${url}`, url, { method: "POST" }, opts);
}

export type PowerAction = "reboot" | "shutdown";

export interface PowerResponse {
  ok: boolean;
  action?: string;
  /** seconds until the command fires (TASK.md contract): the answer leaves
   *  before the network goes down, so the client can say «через ~N с» */
  delay_s?: number;
  error?: string;
}

/** POST /api/power — the caller owns the two-click confirmation. */
export function powerAction(
  action: PowerAction,
  opts?: RequestOptions,
): Promise<PowerResponse> {
  return request<PowerResponse>(
    "/api/power",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ action }),
    },
    opts,
  );
}

/** offset=-1 asks for the last chunk; afterwards pass the previous `offset`. */
export function fetchModelLog(id: string, offset: number, opts?: RequestOptions): Promise<ModelLogChunk> {
  return request<ModelLogChunk>(`/api/models/${encodeURIComponent(id)}/log?offset=${offset}`, {}, opts);
}

// ---------------------------------------------------------------------------
// /api/term/sessions  (web-terminal registry, server/term.py)
// ---------------------------------------------------------------------------

/** one rig-side terminal session; the registry lists only live ones */
export type TermSessionInfo = { id: number; alive: boolean };

export function fetchTermSessions(opts?: RequestOptions): Promise<{ sessions: TermSessionInfo[] }> {
  return request<{ sessions: TermSessionInfo[] }>("/api/term/sessions", {}, opts);
}

/** a new session on the rig; the UI attaches to it over /ws/term?sid=<id> */
export function createTermSession(opts?: RequestOptions): Promise<{ ok: boolean; id: number }> {
  return dedupe<{ ok: boolean; id: number }>(
    "POST /api/term/sessions",
    "/api/term/sessions",
    { method: "POST" },
    opts,
  );
}

/** end a session: its shell and job tree die, attached windows detach */
export function killTermSession(id: number, opts?: RequestOptions): Promise<{ ok: boolean }> {
  return request<{ ok: boolean }>(`/api/term/sessions/${id}/kill`, { method: "POST" }, opts);
}

/** kill a session (a hung process) and start a replacement; answers the new id */
export function restartTermSession(
  id: number,
  opts?: RequestOptions,
): Promise<{ ok: boolean; killed: number; id: number }> {
  return request<{ ok: boolean; killed: number; id: number }>(
    `/api/term/sessions/${id}/restart`,
    { method: "POST" },
    opts,
  );
}

// ---------------------------------------------------------------------------
// /api/models/<id>/settings  (form over the run config's starter knobs)
// ---------------------------------------------------------------------------

export type ModelGpuRole = "main" | "helper" | "off";

export type ModelGpu = { index: number; name: string; role: ModelGpuRole };

export type ModelSettings = {
  ok: boolean;
  id: string;
  starter: string;
  config: string;
  family: string;
  context: number;
  parallel: number;
  prefill: number;
  vram_reserve_mib: number;
  gpus: ModelGpu[];
};

export function fetchModelSettings(id: string, opts?: RequestOptions): Promise<ModelSettings> {
  return request<ModelSettings>(`/api/models/${encodeURIComponent(id)}/settings`, {}, opts);
}

export type ModelSettingsPatch = {
  /** an emptied form field is left out of the patch (the server keeps the
   *  knob it has): Number("") is 0, and 0 is a legal value with another
   *  meaning («умолчание движка»), so it must never stand in for «пусто» */
  context?: number;
  parallel?: number;
  prefill?: number;
  vram_reserve_mib?: number;
  gpus: { index: number; role: ModelGpuRole }[];
};

/** the server rewrites only these knobs of the run config and keeps a .bak */
export function saveModelSettings(id: string, patch: ModelSettingsPatch, opts?: RequestOptions): Promise<{ ok: boolean; id: string }> {
  return request<{ ok: boolean; id: string }>(`/api/models/${encodeURIComponent(id)}/settings`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(patch),
  }, opts);
}

// ---------------------------------------------------------------------------
// /api/comfy/*  (the image daemon: status poll + controls)
// ---------------------------------------------------------------------------

export type ComfyDeviceMetric = {
  name: string;
  type: string;
  /** device index in the daemon's own list */
  index?: number | null;
  /** host (nvidia-smi) index, matched by name when the daemon runs unpinned */
  host_idx?: number | null;
  vram_total_gib: number | null;
  vram_free_gib: number | null;
  /** torch's allocation on the card (system_stats torch_vram_*) */
  torch_total_gib?: number | null;
  torch_free_gib?: number | null;
};

/** a prompt as summarized from /queue: files and sampler knobs, no workflow */
export type ComfyPromptSummary = {
  id: string;
  number?: number;
  primary: string;
  loras: string[];
  files: string[];
  nodes?: number;
  steps: number | null;
  cfg: number | null;
  sampler: string | null;
  seed: number | null;
  width: number | null;
  height: number | null;
  /** first time rig-web saw the prompt running (epoch sec) */
  started_at?: number | null;
  elapsed_sec?: number | null;
};

/** The run's status word as ComfyUI's history reports it: the known ones are
 *  success / error / interrupted / running / pending, but the daemon may grow
 *  new ones — a union closed with `string` collapses to `string` anyway, and
 *  the UI prints an unknown word as-is (RUN_LABEL falls through to it) */
export type ComfyRunStatus = string;

/** one run from /history (or the queue) for the tab's table */
export type ComfyRun = {
  id: string;
  at: number | null;
  ms: number | null;
  /** seconds per sampler step (ms / steps), when both are known */
  sec_per_step?: number | null;
  status: ComfyRunStatus;
  error?: string;
  model: string;
  loras?: string[];
  steps?: number | null;
  size?: [number | null, number | null] | null;
  cached?: number;
  outputs?: number;
};

export type ComfyPackage = { name: string; installed: string; required: string };

export type ComfyProgress = {
  /** idle | running | error | interrupted — from ComfyUI's WS events */
  state: string;
  prompt_id: string | null;
  node: string | null;
  value: number;
  max: number;
  pct: number | null;
  updated: number;
  /** class_type of the node the run is on (UNETLoader, KSampler, …): the
   *  stage label; null while unknown or idle */
  node_class?: string | null;
  /** mirror link state: "up" | "down" (older servers omit it) */
  link?: string | null;
};

/** one stage's timing estimate from the run log (model, class, measured
 *  runs, mean and last duration); the averages persist in the journal,
 *  keyed per model — a different model loads and samples differently */
export type ComfyStageTime = {
  model: string;
  stage: string;
  runs: number;
  avg_sec: number;
  last_sec: number | null;
};

export type ComfyStatus = {
  installed: boolean;
  active: boolean;
  /** systemd ActiveState/SubState */
  state?: string;
  sub_state?: string;
  /** epoch seconds when the unit entered its active state */
  since?: number | null;
  uptime_sec?: number | null;
  restarts?: number;
  pid?: number | null;
  rss_mib?: number | null;
  cpu_pct?: number | null;
  threads?: number | null;
  unit_result?: string;
  /** the unit's --cuda-device list ([] = every visible card) */
  devices_cfg: number[];
  default_device: number | null;
  version?: string;
  python?: string;
  torch?: string;
  os?: string;
  embedded_python?: boolean | null;
  deploy_environment?: string;
  argv?: string[];
  frontend?: { installed: string; required: string };
  templates?: { installed: string; required: string };
  packages?: ComfyPackage[];
  ram_total_gib?: number | null;
  ram_free_gib?: number | null;
  devices: ComfyDeviceMetric[];
  queue_running: number;
  queue_pending: number;
  /** the current run's step progress (WS-fed, see comfy.progress_loop) */
  progress?: ComfyProgress;
  /** per-stage timing estimates from the run log (the journal-backed
   *  averages), slowest first; refreshed by the status poll */
  stage_times?: ComfyStageTime[];
  /** the model the daemon ran last (the stage window focuses on it);
   *  null when rig-web has not seen a run yet */
  current_model?: string | null;
  queue_remaining?: number | null;
  running?: ComfyPromptSummary[];
  pending?: ComfyPromptSummary[];
  runs?: ComfyRun[];
  history?: {
    total: number;
    ok: number;
    err: number;
    avg_ms: number | null;
    /** average seconds per sampler step over runs with a known step count */
    sec_per_step: number | null;
    last_ms: number | null;
    last_at: number | null;
    cached_avg: number | null;
  };
  inventory?: {
    folders: { key: string; files: number }[];
    files: number;
    nodes: number | null;
    extensions: number | null;
    embeddings: number | null;
  };
  port?: number;
};

export function fetchComfyStatus(opts?: RequestOptions): Promise<ComfyStatus> {
  return request<ComfyStatus>("/api/comfy/status", {}, opts);
}

export function comfyAction(
  action: "start" | "stop" | "restart",
  opts?: RequestOptions,
): Promise<{ ok: boolean; state: string }> {
  return request<{ ok: boolean; state: string }>("/api/comfy/action", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action }),
  }, opts);
}

/** rewrite the unit's --cuda-device list (and the default card) and restart */
export function comfySetDevices(
  devices: number[],
  def: number | null,
  opts?: RequestOptions,
): Promise<{ ok: boolean; devices: number[]; default: number | null }> {
  return request<{ ok: boolean; devices: number[]; default: number | null }>("/api/comfy/device", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ devices, default: def }),
  }, opts);
}

// --------------------------------------------------------------- VPN (WireGuard)

export type VpnStatus = {
  /** a wg-quick config exists for the interface: the button's precondition */
  configured: boolean;
  iface: string;
  up: boolean;
  /** seconds since the freshest peer handshake; null = never or down */
  handshake_age_s: number | null;
  rx_mib: number | null;
  tx_mib: number | null;
  endpoint: string | null;
};

/** WireGuard channel state; the backend caches it a few seconds */
export function fetchVpnStatus(opts?: RequestOptions): Promise<VpnStatus> {
  return request<VpnStatus>("/api/vpn/status", {}, opts);
}

/** wg-quick up/down on the rig; two-click armed in the UI */
export function vpnAction(up: boolean): Promise<{ ok: boolean; status: VpnStatus }> {
  return request<{ ok: boolean; status: VpnStatus }>("/api/vpn/action", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ up }),
  });
}

/** wipe the per-stage timing windows (one model, or all when omitted) */
export function comfyResetStages(
  model: string | null,
  opts?: RequestOptions,
): Promise<{ ok: boolean; removed: number }> {
  return request<{ ok: boolean; removed: number }>("/api/comfy/stages/reset", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ model }),
  }, opts);
}

// ---------------------------------------------------------------------------
// /api/stats  (usage & cost journal, server/collectors/usage.py)
// ---------------------------------------------------------------------------

export type StatsWindow = "day" | "week" | "month" | "all" | "custom";

/** explicit period for window=custom, epoch seconds, [from, to) */
export interface StatsRange {
  from: number;
  to: number;
}

/** one time bucket (hour for «day»/custom<=2 d, day for the longer windows) */
export interface StatsBucket {
  /** bucket start, epoch seconds (local-time aligned) */
  t: number;
  requests: number;
  prompt: number;
  /** prompt tokens not served from the cache: prompt − reused */
  fresh: number;
  reused: number;
  output: number;
  gpu_wh: number;
  cpu_wh: number;
  /** seconds the collectors actually measured in this bucket (0 = no data) */
  measured_sec: number;
  api_cost_usd: number;
  /** what the cache hits saved in this bucket */
  saved_usd: number;
}

export interface StatsModel {
  /** display name ("—" for an unnamed model) */
  model: string;
  /** raw journal key; pass this back to resetStats, may be "" */
  model_raw: string;
  requests: number;
  prompt: number;
  fresh: number;
  reused: number;
  output: number;
  decode_ms: number;
  last_ts: number;
  api_cost_usd: number;
  saved_usd: number;
  /** false when the model has no starter on the rig anymore — the journal
   *  outlives the config; absent when the backend is older */
  active?: boolean;
}

export interface StatsSpeed {
  model: string;
  /** raw journal key (backend adds it alongside model_raw for by_model) */
  model_raw?: string;
  /** total throughput over the slot path's window — the model's last 1000
   *  slot-path uses, on their own (not a cut of a shared pool) */
  tps: number;
  /** a single stream's speed over the GEN path's own window — the model's
   *  last 1000 GEN uses */
  tps_stream: number;
  /** uses inside both path windows (GEN + slot) */
  requests: number;
  /** GEN window size — uses of the single-stream path (≤ 1000) */
  solo_requests: number;
  /** slot window size — uses of the multi-stream path (≤ 1000) */
  multi_requests: number;
  /** false when the model has no starter on the rig anymore */
  active?: boolean;
}

export interface Prices {
  label: string;
  /** $ per 1M fresh prompt tokens */
  price_in_usd: number;
  /** $ per 1M reused (cache-hit) prompt tokens */
  price_cached_usd: number;
  /** $ per 1M output tokens */
  price_out_usd: number;
  usd_rub: number;
  /** ₽ per kWh */
  tariff_rub_kwh: number;
}

export interface StatsResponse {
  window: StatsWindow;
  bucket_sec: number;
  from: number;
  to: number;
  first_ts: number | null;
  totals: {
    requests: number;
    prompt_tokens: number;
    fresh: number;
    reused: number;
    output_tokens: number;
    prompt_ms: number;
    decode_ms: number;
    api_cost_usd: number;
    api_cost_rub: number;
    cache_saved_usd: number;
    energy_wh: { gpu: number; cpu: number };
    /** seconds the collectors actually measured in the window */
    measured_sec: number;
    energy_rub: number;
  };
  buckets: StatsBucket[];
  by_model: StatsModel[];
  /** rolling speed windows (last 1000 uses per model), window-independent */
  speeds?: StatsSpeed[];
  prices: Prices;
}

export function fetchStats(
  window: StatsWindow,
  range?: StatsRange | null,
  opts?: RequestOptions,
): Promise<StatsResponse> {
  const params = new URLSearchParams();
  const custom =
    window === "custom" &&
    !!range &&
    Number.isFinite(range.from) &&
    Number.isFinite(range.to) &&
    range.to > range.from;
  // the backend silently falls back to `week` for custom without from/to,
  // while the UI would keep showing «custom» over week data — ask for `week`
  // explicitly instead
  params.set("window", custom ? "custom" : window === "custom" ? "week" : window);
  if (custom && range) {
    params.set("from", String(Math.round(range.from)));
    params.set("to", String(Math.round(range.to)));
  }
  return request<StatsResponse>(`/api/stats?${params.toString()}`, {}, opts);
}

export function savePrices(patch: Partial<Prices>, opts?: RequestOptions): Promise<Prices> {
  const body = JSON.stringify(patch);
  const url = "/api/stats/prices";
  return dedupe<Prices>(`PUT ${url} ${body}`, url, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body,
  }, opts);
}

export function resetStats(
  modelRaw?: string,
  opts?: RequestOptions,
): Promise<{
  ok: boolean;
  model: string | null;
  deleted: { requests: number; energy_rows: number };
}> {
  const url = "/api/stats/reset";
  // K3: undefined = full reset; "" = reset only the unnamed model. Passing
  // StatsModel.model_raw preserves that distinction (the display name is
  // "—" for the same row and must not be used as the key). A non-string
  // (an old backend without model_raw) must never fall through to the
  // full-reset body: refuse it here.
  if (modelRaw !== undefined && typeof modelRaw !== "string") {
    return Promise.reject(
      new ApiError(0, "сервер не отдал ключ модели; обновите страницу"));
  }
  const body = JSON.stringify(modelRaw === undefined ? {} : { model: modelRaw });
  return dedupe<{ ok: boolean; model: string | null; deleted: { requests: number; energy_rows: number } }>(
    `POST ${url} ${modelRaw === undefined ? "<all>" : modelRaw}`,
    url,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body,
    },
    opts,
  );
}

// ---------------------------------------------------------------------------
// SSE transport: one EventSource per URL, shared by every hook instance
// ---------------------------------------------------------------------------

export interface UseSSEOptions {
  /** named SSE event to listen for (default: plain "message" events) */
  event?: string;
  /** how many recent points to keep (default 1800 = 15 min at 2 Hz) */
  bufferSize?: number;
  /** base reconnect delay in ms, exponential backoff up to 10 s (default 1000) */
  reconnectMs?: number;
  /** one-shot URL returning {points: T[]}: server-side chart history that
   *  pre-fills the buffer, so a freshly opened page starts with full graphs.
   *  Re-fetched on every (re)connect: a backend/proxy restart leaves a hole in
   *  the ring buffer that only the server-side history can fill. */
  historyUrl?: string;
}

export interface UseSSEResult<T, L = T> {
  /** recent points, oldest first. The ring buffer mixes the compact
   *  server-history points with the full live frames, so it is typed by the
   *  narrower `T` (HistoryPoint on the snapshot stream) */
  points: T[];
  /** most recent point, null before the first one arrives. Live frames
   *  only: `L` (StateSnapshot on the snapshot stream) stays the full shape */
  latest: L | null;
  connected: boolean;
  lastError: string | null;
}

/** epoch seconds of a buffered point; 0 when the payload carries no `ts` */
function pointTs(point: unknown): number {
  if (point === null || typeof point !== "object") return 0;
  const ts = (point as { ts?: unknown }).ts;
  return typeof ts === "number" && Number.isFinite(ts) ? ts : 0;
}

/**
 * EventSource with manual reconnect (exponential backoff) and a ring buffer of
 * the most recent parsed points. The socket is shared: all hooks pointed at the
 * same URL subscribe to a single connection and filter by event name.
 */
/** snapshot stream: `points` carry the compact history shape, `latest` the
 *  full StateSnapshot (live frames only) */
export function useSSE(url: string, options?: UseSSEOptions): UseSSEResult<HistoryPoint, StateSnapshot>;
/** non-snapshot payloads (e.g. the `models` event) carry no `ts` */
export function useSSE<T>(url: string, options?: UseSSEOptions): UseSSEResult<T>;
export function useSSE<T, L = T>(url: string, options: UseSSEOptions = {}): UseSSEResult<T, L> {
  const { event, bufferSize = 1800, reconnectMs = 1000, historyUrl } = options;
  const [points, setPoints] = useState<T[]>([]);
  const [live, setLive] = useState<L | null>(null);
  const [connected, setConnected] = useState(false);
  const [lastError, setLastError] = useState<string | null>(null);
  const bufRef = useRef<T[]>([]);
  const keyRef = useRef<string>("");

  useEffect(() => {
    // another URL or event type → the old buffer means nothing
    const key = `${event ?? ""}\u0000${url}`;
    if (keyRef.current !== key) {
      const first = keyRef.current === "";
      keyRef.current = key;
      if (!first) {
        bufRef.current = [];
        setPoints([]);
        setLive(null);
      }
    }

    let disposed = false;
    let seedCtl: AbortController | null = null;

    const trim = (buf: T[]): T[] => {
      if (buf.length > bufferSize) buf.splice(0, buf.length - bufferSize);
      return buf;
    };

    const push = (data: T) => {
      if (disposed) return;
      const buf = trim(bufRef.current.concat([data]));
      bufRef.current = buf;
      setPoints(buf);
      // a live frame is the full snapshot, `L` on the snapshot stream; the
      // buffer only ever promises the narrower `T`, hence the cast
      setLive(data as unknown as L);
    };

    // seed the buffer from the server-side history; merged by ts so points
    // that already arrived over SSE are not duplicated. `latest` stays driven
    // by live frames only — history records are a chart-only projection and
    // may lack full-state fields.
    const merge = (history: T[]) => {
      // Chronological merge, not a concatenation: after a reconnect the
      // server ring is FRESHER than the buffer (which only holds what
      // arrived before the disconnect), and windowed() scans from the
      // newest point backwards — a mis-ordered buffer would hide the
      // freshly fetched history until live frames refilled the window.
      // The buffer wins ts ties: live frames carry the full state, history
      // records are a compact projection. Records without a ts (none
      // should exist) stay at the head as the anomaly they are.
      const byTs = new Map<number, T>();
      const loose: T[] = [];
      for (const p of bufRef.current) {
        const ts = pointTs(p);
        if (ts > 0) byTs.set(ts, p);
        else loose.push(p);
      }
      let added = 0;
      for (const p of history) {
        const ts = pointTs(p);
        if (ts <= 0 || byTs.has(ts)) continue;
        byTs.set(ts, p);
        added++;
      }
      if (added === 0) return;
      const buf = trim(
        loose.concat([...byTs.entries()].sort((a, b) => a[0] - b[0]).map((e) => e[1])),
      );
      bufRef.current = buf;
      if (!disposed) setPoints(buf);
    };

    const seed = () => {
      if (!historyUrl || disposed) return;
      seedCtl?.abort();
      const ctl = new AbortController();
      seedCtl = ctl;
      const timer = window.setTimeout(() => ctl.abort(), 8000);
      fetch(historyUrl, { signal: ctl.signal })
        .then((r) => (r.ok ? (r.json() as Promise<{ points?: T[] }>) : null))
        .then((d) => {
          if (disposed || ctl.signal.aborted || !d || !Array.isArray(d.points)) return;
          merge(d.points);
        })
        .catch(() => {
          /* no history (or old server) — charts fill from the live stream */
        })
        .finally(() => window.clearTimeout(timer));
    };

    const { stop, connected: alreadyConnected } = subscribeSse(url, {
      event,
      reconnectMs,
      onFrame: (data) => push(data as T),
      // Seed on every (re)connect: a backend/proxy restart leaves a hole only
      // the server-side history can fill. merge() dedupes by ts, so this is
      // safe even when an already-connected channel also seeds below.
      onOpen: () => seed(),
      onStatus: (status) => {
        if (disposed) return;
        setConnected(status.connected);
        setLastError(status.lastError);
      },
    });

    // The onOpen callback only fires for a socket that opens AFTER this
    // subscriber joined. If the shared channel was already live, seed now —
    // and do not also seed unconditionally, which fetched /api/history twice
    // on the first mount.
    if (alreadyConnected) seed();

    return () => {
      disposed = true;
      seedCtl?.abort();
      seedCtl = null;
      stop();
    };
  }, [url, event, bufferSize, reconnectMs, historyUrl]);

  return {
    points,
    latest: live,
    connected,
    lastError,
  };
}

// ---------------------------------------------------------------------------
// formatting helpers shared by the views
// ---------------------------------------------------------------------------

export function fmtNum(v: number | null | undefined, digits = 1): string {
  // Infinity.toFixed prints «Infinity» on the screen: non-finite is «no data»
  if (v === null || v === undefined || !Number.isFinite(v)) return "—";
  return v.toFixed(digits);
}

export function fmtContext(ctx: number | null | undefined): string {
  if (!ctx) return "—";
  // binary units: a «256k» model means 256×1024 tokens, so the divisor is
  // 1024 — the decimal one printed 262144 as «262K» and contradicted the
  // model's own name
  if (ctx >= 1_048_576) return `${(ctx / 1_048_576).toFixed(ctx % 1_048_576 === 0 ? 0 : 1)}M`;
  if (ctx >= 1024) return `${Math.round(ctx / 1024)}K`;
  return String(ctx);
}

/** duration in seconds: "3 д 4 ч", "2 ч 5 мин", "7 мин", "42 с" */
export function fmtDuration(sec: number | null | undefined): string {
  if (sec === null || sec === undefined || !Number.isFinite(sec)) return "—";
  const s = Math.max(0, Math.round(sec));
  const d = Math.floor(s / 86400);
  const h = Math.floor((s % 86400) / 3600);
  const m = Math.floor((s % 3600) / 60);
  if (d > 0) return `${d} д ${h} ч`;
  if (h > 0) return `${h} ч ${m} мин`;
  if (m > 0) return `${m} мин`;
  return `${s} с`;
}

export function fmtUptime(bootTime: number | null | undefined, nowSec: number): string {
  if (!bootTime || !Number.isFinite(nowSec)) return "—";
  return fmtDuration(nowSec - bootTime);
}

/** The newest sample only, and only when it is a real number: a trailing
 *  null means «no reading now», not «show the last value we ever saw». */
export function lastValue(
  values: ArrayLike<number | null | undefined> | null | undefined,
): number | null {
  if (!values || values.length === 0) return null;
  const v = values[values.length - 1];
  return typeof v === "number" && Number.isFinite(v) ? v : null;
}

export function fmtClock(epochSec: number | null | undefined): string {
  if (!epochSec) return "—";
  return new Date(epochSec * 1000).toLocaleTimeString("ru-RU");
}

/** money: $100+ rounds, $1+ two decimals, cents four */
export function fmtUsd(v: number | undefined): string {
  if (v === undefined || !Number.isFinite(v)) return "—";
  return `$${v >= 100 ? v.toFixed(0) : v >= 1 ? v.toFixed(2) : v.toFixed(4)}`;
}

// ---------------------------------------------------------------------------
// storage
// localStorage is not always usable: private windows and blocked site data
// throw from the getter, an exhausted quota throws from setItem. An unguarded
// throw inside a useState initialiser unmounts the whole tree, so every
// access goes through these three.
export function storageGet(key: string): string | null {
  try {
    return window.localStorage.getItem(key);
  } catch {
    return null;
  }
}

export function storageSet(key: string, value: string): void {
  try {
    window.localStorage.setItem(key, value);
  } catch {
    /* storage full or read-only — the choice just does not persist */
  }
}

export function storageRemove(key: string): void {
  try {
    window.localStorage.removeItem(key);
  } catch {
    /* nothing stored or storage read-only */
  }
}
