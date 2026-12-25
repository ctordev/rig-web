// Contract types of the rig-web backend API: pure types, no imports, no React.
// The barrel api.ts re-exports everything.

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
  /** false when a timeout/bad response makes up/down unknowable */
  known?: boolean;
  /** "ok" | "down" | "timeout" | "bad_response" | "stale" | "error" */
  reason?: string;
  /** model id currently served by the engine, "" when nothing is loaded */
  model_id: string;
  state: string;
  context: number | null;
  parallel: number | null;
  /** engine HTTP port rig-web polls on (RIG_WEB_ENGINE_PORT, 8080 by
   *  default); the engine's own web app is served there too */
  port?: number | null;
  /** the load in flight: model + start time (epoch s), null when none.
   *  Server-side truth for the pending row — it survives the tab's cancel
   *  button. `ttl_sec` is the guard's own TTL (absent on older backends). */
  loading?: { model_id: string; since: number; ttl_sec?: number | null } | null;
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
 * The engine's `/metrics` → `live` block, published as `monitor.live`. The
 * only per-request progress a slot-less (parallel=0) model reports — its
 * `/v1/telemetry` request sits in «admitted» with no counters.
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
  /** build identifier (RIG_WEB_BUILD: «dev», a short git SHA on deploys —
   *  TASK.md). The UI does not read it yet; declared for contract
   *  completeness so a consumer can start without a type change */
  build?: string;
  cpu: CpuState;
  gpus: GpuState[];
  mem: MemState;
  disk: DiskState;
  net: NetState;
  /** top processes by CPU and memory (the processes block sorts/filters);
   *  always present — the backend shapes fallbacks server-side */
  procs: { top: ProcInfo[]; total: number };
  strata: StrataState;
  /** ComfyUI run progress riding the snapshot (WS-fed), so the tab updates
   *  at the same 0.5 s as the rest; the block is always present, `progress`
   *  may be absent from older backends. */
  comfy: { progress?: ComfyProgress };
}

/** The monitor as the compact server history carries it (events.py
 *  _compact): chart fields only — rates, active count, slot rows reduced to
 *  slot/state/tok_s, plus the engine-device set for the pcie series. The
 *  rest reads from `latest`; structurally assignable to MonitorSnapshot. */
export interface HistoryMonitor {
  sampled_at?: number | null;
  engine_devs?: number[] | null;
  rates?: Pick<MonitorRates, "answer_tok_s" | "prefill_tok_s"> | null;
  work?: {
    active?: number | null;
    slots?: Pick<MonitorSlot, "slot" | "state" | "tok_s">[];
  } | null;
}

/** One point of the chart history (`GET /api/history`): the compact
 *  projection of a snapshot. Typed narrowly so reading a field the
 *  projection lacks is a type error, not a silent undefined; history records
 *  never become the live readout (`latest` is a full StateSnapshot). */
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
  /** rolling speed windows (last 1000 uses per model), same shape as the
   *  /api/stats speeds. Optional: an older backend omits it and the speed
   *  chips stay empty */
  speeds?: StatsSpeed[];
  /** degradation marker: present ONLY when the backend could not read the
   *  starter directory (200 + empty items + the reason string, english);
   *  a successful body carries no such field — its presence is what tells
   *  «the list could not be read» from «the catalog is empty». The SSE
   *  `models` event always carries the successful shape */
  error?: string;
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
  /** log file identity ("dev:ino"); echo it back on the next poll — the
   *  server compares it with the current file and serves the tail when the
   *  file was replaced (log rotation, model restart). Absent when no log
   *  file exists */
  ident?: string;
  /** content generation token; echo it back on the next poll. Unlike ident
   *  it changes when the same file is truncated and regrown, so the server
   *  can reject an offset that now points into different content. Absent on
   *  older backends — keep the previous ident-only behaviour then. */
  token?: string;
}

export type PowerAction = "reboot" | "shutdown";

export interface PowerResponse {
  ok: boolean;
  action?: string;
  /** seconds until the command fires: the answer leaves before the network
   *  goes down, so the client can count the delay down for the user */
  delay_s?: number;
  error?: string;
}

// ---------------------------------------------------------------------------
// /api/term/sessions  (web-terminal registry, server/term.py)
// ---------------------------------------------------------------------------

/** one rig-side terminal session; the registry lists only live ones */
export type TermSessionInfo = { id: number; alive: boolean };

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

export type ModelSettingsPatch = {
  /** an emptied form field is left out of the patch (the server keeps the
   *  knob it has): Number("") is 0, and 0 is a legal value with another
   *  meaning (the engine default), so it must never stand in for an empty
   *  field */
  context?: number;
  parallel?: number;
  prefill?: number;
  vram_reserve_mib?: number;
  gpus: { index: number; role: ModelGpuRole }[];
};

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

/** The run's status word (success / error / interrupted / running / pending),
 *  but the daemon may grow new ones — the UI prints an unknown word as-is. */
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
  /** epoch seconds of the last /ws status frame; optional like `link`
   *  (older servers may omit it). The UI does not read it yet */
  status_updated?: number;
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

// ---------------------------------------------------------------------------
// /api/settings  (the RIG_WEB_* section editor, server/settings_api.py)
// ---------------------------------------------------------------------------

/** the value type of one settings row (the contract fixes these four) */
export type SettingsType = "str" | "int" | "float" | "enum";

/** where the displayed value comes from; priority saved > env > default */
export type SettingsSource = "saved" | "env" | "default";

/** when a saved value takes effect: immediately, at the next service start,
 *  or never — static rows are always editable=false */
export type SettingsApply = "runtime" | "restart" | "static";

/** one settings row of GET /api/settings. `value`/`default` are always
 *  strings (as displayed), even for int/float rows. */
export interface SettingsItem {
  key: string;
  /** category id: engine | paths | timing | usage | features | security | meta */
  category: string;
  type: SettingsType;
  value: string;
  default: string;
  source: SettingsSource;
  editable: boolean;
  apply: SettingsApply;
  /** the enum choices (null for every other type) */
  choices: string[] | null;
  /** inclusive bounds (null when the rule carries none) */
  min: number | null;
  max: number | null;
  /** English reason; non-empty exactly when editable=false */
  locked_reason: string | null;
}

export interface SettingsResponse {
  items: SettingsItem[];
}

/** PUT /api/settings success body: the runtime keys applied in-process and
 *  the saved keys waiting for the next service start */
export interface SettingsSaveResponse {
  ok: boolean;
  applied: string[];
  restart_required: string[];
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
  /** UTC offset of the rig's local zone in seconds (the zone the buckets are
   *  aligned in). Optional: older backends omit it and the UI falls back to
   *  the browser's zone. */
  server_tz_offset_sec?: number | null;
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
