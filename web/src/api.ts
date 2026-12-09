// Typed REST client + SSE hook for the rig-web backend.
// Contract source of truth: TASK.md («Контракт API»).

import { useEffect, useRef, useState } from "react";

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
}

export interface MemState {
  total_gib: number;
  used_gib: number;
  avail_gib: number;
  swap_used_gib: number;
  hugepages_mib: number;
}

export interface DiskTopProc {
  pid: number;
  cmd: string;
  read_mib_s: number;
  write_mib_s: number;
}

export interface DiskState {
  read_mib_s: number;
  write_mib_s: number;
  /** i/o busy percent */
  io_pct: number;
  /** top readers/writers — during model load this is the strata process */
  top: DiskTopProc[];
}

export interface NetState {
  rx_mib_s: number;
  tx_mib_s: number;
}

export interface EngineState {
  up: boolean;
  /** model id currently served by the engine, null when nothing is loaded */
  model_id: string | null;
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

export interface StrataState {
  engine: EngineState;
  monitor: MonitorSnapshot | null;
}

export interface StateSnapshot {
  /** epoch seconds */
  ts: number;
  cpu: CpuState;
  gpus: GpuState[];
  mem: MemState;
  disk: DiskState;
  net: NetState;
  strata: StrataState;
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
  current: string | null;
  items: ModelItem[];
}

/** URL of the engine's built-in web app with the Monitor tab open: the
 *  engine serves its chat+monitor app on its own HTTP port (per starter),
 *  and the #monitor hash opens the standard Monitor tab directly. The app
 *  lives on the same host as rig-web (the rig), so the browser's own
 *  hostname is the host. */
export function monitorUrl(port: number | null | undefined): string {
  const p = port && port > 0 ? port : 8080;
  return `http://${window.location.hostname}:${p}/#monitor`;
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

async function jsonOrThrow<T>(res: Response): Promise<T> {
  if (!res.ok) {
    let detail = "";
    try {
      const body = (await res.json()) as { detail?: string; message?: string; error?: string };
      detail = body.detail ?? body.message ?? body.error ?? "";
    } catch {
      /* body is not JSON — ignore */
    }
    throw new ApiError(res.status, detail || `HTTP ${res.status}`);
  }
  return (await res.json()) as T;
}

export class ApiError extends Error {
  readonly status: number;
  constructor(status: number, message: string) {
    super(message);
    this.name = "ApiError";
    this.status = status;
  }
}

export function fetchState(): Promise<StateSnapshot> {
  return fetch("/api/state").then((r) => jsonOrThrow<StateSnapshot>(r));
}

export function fetchModels(): Promise<ModelsResponse> {
  return fetch("/api/models").then((r) => jsonOrThrow<ModelsResponse>(r));
}

export function startModel(id: string): Promise<StartStopResponse> {
  return fetch(`/api/models/${encodeURIComponent(id)}/start`, { method: "POST" }).then((r) =>
    jsonOrThrow<StartStopResponse>(r),
  );
}

export function stopModel(id: string): Promise<StartStopResponse> {
  return fetch(`/api/models/${encodeURIComponent(id)}/stop`, { method: "POST" }).then((r) =>
    jsonOrThrow<StartStopResponse>(r),
  );
}

/** offset=-1 asks for the last chunk; afterwards pass the previous `offset`. */
export function fetchModelLog(id: string, offset: number): Promise<ModelLogChunk> {
  return fetch(`/api/models/${encodeURIComponent(id)}/log?offset=${offset}`).then((r) =>
    jsonOrThrow<ModelLogChunk>(r),
  );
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
  model: string;
  requests: number;
  prompt: number;
  fresh: number;
  reused: number;
  output: number;
  decode_ms: number;
  last_ts: number;
  api_cost_usd: number;
  saved_usd: number;
}

export interface StatsSpeed {
  model: string;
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

export function fetchStats(window: StatsWindow, range?: StatsRange | null): Promise<StatsResponse> {
  const url =
    window === "custom" && range
      ? `/api/stats?window=custom&from=${Math.round(range.from)}&to=${Math.round(range.to)}`
      : `/api/stats?window=${window}`;
  return fetch(url).then((r) => jsonOrThrow<StatsResponse>(r));
}

export function savePrices(patch: Partial<Prices>): Promise<Prices> {
  return fetch("/api/stats/prices", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(patch),
  }).then((r) => jsonOrThrow<Prices>(r));
}

export function resetStats(model?: string): Promise<{
  ok: boolean;
  model: string | null;
  deleted: { requests: number; energy_rows: number };
}> {
  return fetch("/api/stats/reset", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(model ? { model } : {}),
  }).then((r) =>
    jsonOrThrow<{ ok: boolean; model: string | null; deleted: { requests: number; energy_rows: number } }>(r),
  );
}

// ---------------------------------------------------------------------------
// SSE hook
// ---------------------------------------------------------------------------

export interface UseSSEOptions {
  /** named SSE event to listen for (default: plain "message" events) */
  event?: string;
  /** how many recent points to keep (default 1800 = 15 min at 2 Hz) */
  bufferSize?: number;
  /** base reconnect delay in ms, exponential backoff up to 10 s (default 1000) */
  reconnectMs?: number;
  /** one-shot URL returning {points: T[]}: server-side chart history that
   *  pre-fills the buffer, so a freshly opened page starts with full graphs */
  historyUrl?: string;
}

export interface UseSSEResult<T> {
  /** recent points, oldest first */
  points: T[];
  /** most recent point, null before the first one arrives */
  latest: T | null;
  connected: boolean;
  lastError: string | null;
}

/**
 * EventSource with manual reconnect (exponential backoff) and a ring buffer of
 * the most recent parsed points. Reconnects automatically after a drop.
 */
export function useSSE<T>(url: string, options: UseSSEOptions = {}): UseSSEResult<T> {
  const { event, bufferSize = 1800, reconnectMs = 1000, historyUrl } = options;
  const [points, setPoints] = useState<T[]>([]);
  const [live, setLive] = useState<T | null>(null);
  const [connected, setConnected] = useState(false);
  const [lastError, setLastError] = useState<string | null>(null);
  const bufRef = useRef<T[]>([]);

  useEffect(() => {
    let es: EventSource | null = null;
    let timer: number | undefined;
    let retry = 0;
    let disposed = false;

    const tsOf = (p: T): number => (p as unknown as { ts?: number }).ts ?? 0;

    // seed the buffer from the server-side history (if configured); merged by
    // ts so points that already arrived over SSE during the fetch are not
    // duplicated. `latest` stays driven by live frames only — history records
    // are a chart-only projection and may lack full-state fields.
    if (historyUrl) {
      fetch(historyUrl)
        .then((r) => (r.ok ? r.json() : null))
        .then((d: { points?: T[] } | null) => {
          if (disposed || !d || !Array.isArray(d.points) || d.points.length === 0) return;
          const seen = new Set(bufRef.current.map(tsOf));
          const seeded = d.points.filter((p) => !seen.has(tsOf(p)));
          const buf = seeded.concat(bufRef.current);
          if (buf.length > bufferSize) buf.splice(0, buf.length - bufferSize);
          bufRef.current = buf;
          setPoints(buf);
        })
        .catch(() => {
          /* no history (or old server) — charts fill from the live stream */
        });
    }

    const connect = () => {
      if (disposed) return;
      es = new EventSource(url);

      const handle = (e: MessageEvent<string>) => {
        try {
          const data = JSON.parse(e.data) as T;
          const buf = bufRef.current.concat([data]);
          if (buf.length > bufferSize) buf.splice(0, buf.length - bufferSize);
          bufRef.current = buf;
          setPoints(buf);
          setLive(data);
        } catch {
          /* malformed frame — skip */
        }
      };

      if (event) es.addEventListener(event, handle as EventListener);
      else es.onmessage = handle;

      es.onopen = () => {
        retry = 0;
        setConnected(true);
        setLastError(null);
      };

      es.onerror = () => {
        setConnected(false);
        es?.close();
        es = null;
        if (disposed) return;
        const delay = Math.min(reconnectMs * 2 ** retry, 10_000);
        retry += 1;
        setLastError(`соединение потеряно, переподключение через ${Math.round(delay / 1000)} с`);
        timer = window.setTimeout(connect, delay);
      };
    };

    connect();
    return () => {
      disposed = true;
      if (timer !== undefined) window.clearTimeout(timer);
      es?.close();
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
  if (v === null || v === undefined || Number.isNaN(v)) return "—";
  return v.toFixed(digits);
}

export function fmtBytesMib(mib: number | null | undefined): string {
  if (mib === null || mib === undefined || Number.isNaN(mib)) return "—";
  if (mib >= 1024) return `${(mib / 1024).toFixed(1)} GiB`;
  return `${mib.toFixed(0)} MiB`;
}

export function fmtContext(ctx: number | null | undefined): string {
  if (!ctx) return "—";
  if (ctx >= 1_000_000) return `${(ctx / 1_000_000).toFixed(ctx % 1_000_000 === 0 ? 0 : 1)}M`;
  if (ctx >= 1000) return `${Math.round(ctx / 1000)}K`;
  return String(ctx);
}

export function fmtUptime(bootTime: number | null | undefined, nowSec: number): string {
  if (!bootTime) return "—";
  const s = Math.max(0, Math.round(nowSec - bootTime));
  const d = Math.floor(s / 86400);
  const h = Math.floor((s % 86400) / 3600);
  const m = Math.floor((s % 3600) / 60);
  if (d > 0) return `${d} д ${h} ч`;
  if (h > 0) return `${h} ч ${m} мин`;
  if (m > 0) return `${m} мин`;
  return `${s} с`;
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
