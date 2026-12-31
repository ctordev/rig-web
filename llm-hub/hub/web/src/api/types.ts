// Wire types of the llm-hub API (plan §10.4, §12.1): the shapes the views
// consume, captured from the baseline payload survey. Field names are the
// JSON names verbatim — the client never renames anything.

// ---------------------------------------------------------------- status

export type HubStatus = "up" | "degraded" | "down" | "misconfigured" | string;

export interface BudgetStatus {
  scope: string;
  daily_tokens_used: number;
  daily_tokens_limit: number;
  monthly_cost_used_usd: number;
  monthly_cost_limit_usd: number;
  exhausted: boolean;
}

export interface GatewayStatus {
  id: string;
  name: string;
  kind: string;
  status: HubStatus;
  inflight: number;
  tok_s: number;
  ttft_ms: number;
  paid: boolean;
  external: boolean;
  discovery_stale: boolean;
  budget: BudgetStatus | null;
}

export interface ModelStatus {
  id: string;
  gateway: string;
  status: HubStatus;
  inflight: number;
  active_sessions: number;
  tok_s_agg: number;
}

export interface RouteInfo {
  alias: string;
  gateway: string;
  model: string;
  reason: string;
}

export interface SwitchInfo {
  ts: string;
  alias: string;
  from: string;
  to: string;
  reason: string;
}

export interface RuntimeInfo {
  goroutines: number;
  heap_bytes: number;
  gc_pause_ms_avg: number;
  hub_overhead_ms_p50: number;
  hub_overhead_ms_p99: number;
}

export interface RelayLink {
  enabled: boolean;
  connected: boolean;
}

export interface StatusResponse {
  server_time: string;
  gateways: GatewayStatus[];
  models: ModelStatus[];
  routes: RouteInfo[];
  switches: SwitchInfo[];
  runtime: RuntimeInfo;
  relay: RelayLink;
  /** the subproject version stamp (VERSION-CORE batch, owner directive
   *  2026-12-31 — «введи версионирование ... чтобы было понятно какая
   *  версия раскатана»): the public header badge renders nothing when it
   *  is absent (an older build), so the field stays optional */
  version?: string;
  /** the build commit, omitempty on the wire: the badge appends it in
   *  parentheses only when present */
  commit?: string;
}

// ------------------------------------------------------------- SSE / history

/** one ring sample: unix seconds + per-model and per-gateway deltas */
export interface PointModel {
  id: string;
  inflight: number;
  active_sessions: number;
  tok_s_agg: number;
  /** the rig-side answer rate of the loaded model (owner directive
   *  2026-12-31: the gray second line on the model cards). Additive and
   *  optional on the wire (Go side: `rig_tok_s *float64, omitempty`) —
   *  absent when the rig has no matching loaded model or its fetch is
   *  stale; the card chart draws a gap where it is absent, never a zero.
   *  Already smoothed server-side (the rig publishes a 1 s mean, the hub
   *  EWMA-filters it): the web draws it AS RECEIVED, no extra smoothing. */
  rig_tok_s?: number;
}

export interface PointGateway {
  id: string;
  tok_s: number;
  ttft_ms: number;
  req_min: number;
  err_min: number;
}

export interface Point {
  ts: number;
  models: PointModel[];
  gateways: PointGateway[] | null;
}

export interface StatusEvent {
  ts: number;
  kind: string;
  target: string;
  status: string;
}

export interface ToolCallEvent {
  ts: number;
  gateway: string;
  model: string;
  alias: string;
  agent_class: string;
  tool: string;
  blocked: boolean;
  reason: string;
}

// ---------------------------------------------------------------- stats

/** the query shape shared by the stats endpoints (plan §9.3): a named
 *  window, explicit RFC3339 bounds, or both — the backend applies from/to
 *  AFTER the named window, bounds half-open [from, to) */
export interface StatsQueryParams {
  /** named window: today|yesterday|week|month|all (absent = today) */
  window?: string;
  /** RFC3339 lower bound (inclusive), local zone offset */
  from?: string;
  /** RFC3339 upper bound (EXCLUSIVE), local zone offset */
  to?: string;
}

export interface StatsWindow {
  name: string;
  from: string;
  to: string;
}

export interface StatsTotals {
  requests: number;
  errors: number;
  failovers: number;
  prompt_tokens: number;
  completion_tokens: number;
  cost_usd: number;
}

export interface ExternalStats {
  requests: number;
  tokens: number;
  cost_usd: number;
  share_pct: number;
}

export interface GatewayStat {
  gateway: string;
  requests: number;
  errors: number;
  tokens: number;
  tok_s_avg: number;
  ttft_ms_avg: number;
  cost_usd: number;
  external: boolean;
  paid: boolean;
}

export interface ModelStat {
  model: string;
  requests: number;
  errors: number;
  tokens: number;
  tok_s_avg: number;
  ttft_ms_avg: number;
  cost_usd: number;
}

export interface ClassStat {
  agent_class: string;
  requests: number;
  tokens: number;
  tok_s_avg: number;
  cost_usd: number;
}

export interface SeriesPoint {
  /** RFC3339 on the wire (B.11); the charts consume unix seconds */
  ts: string;
  requests: number;
  tok_s: number;
  ttft_ms: number;
}

export interface StatsResponse {
  window: StatsWindow;
  totals: StatsTotals;
  external: ExternalStats;
  by_gateway: GatewayStat[];
  by_model: ModelStat[];
  by_class: ClassStat[];
  series: SeriesPoint[];
}

export interface ToolcallTotals {
  calls: number;
  blocked: number;
}

export interface ToolCount {
  tool: string;
  calls: number;
  blocked: number;
}

export interface ToolBlock {
  tool: string;
  count: number;
  rule: string;
  reason: string;
}

export interface ToolcallsResponse {
  totals: ToolcallTotals;
  by_tool: ToolCount[];
  top: ToolCount[];
  blocks: ToolBlock[];
}

// --------------------------------------------------------------- settings

export interface GatewayConfig {
  id: string;
  name: string;
  kind: string;
  base_url: string;
  /** the optional rig state endpoint pair (owner decision 2026-12-30):
   *  state_url is the rig-web /api/state URL feeding the active-only
   *  model inventory, state_ca_file the CA PEM verifying it. Both are
   *  config-file-only fields — carried through gateway edits verbatim
   *  (the PUT replaces the whole object); clearing them requires a
   *  config edit. */
  state_url?: string;
  state_ca_file?: string;
  api_key_file?: string;
  api_key_masked?: string;
  paid: boolean;
  external: boolean;
  enabled: boolean;
  allow_model_start: boolean;
  timeout_s?: number;
  connect_timeout_s?: number;
  max_inflight?: number;
  weight?: number;
  allow_classes?: string[];
  /** the models to hide from the listings (owner decision 2026-12-30):
   *  bare model ids or qualified «шлюз/модель» ids; a hidden model keeps
   *  routing when requested by its exact id */
  hidden_models?: string[];
}

export interface AliasConfig {
  id: string;
  strategy: string;
  chain: string[];
  primary_gateway?: string;
  session: {
    affinity: string;
    ttl_idle_s: number;
    ttl_max_s: number;
  };
}

export interface HealthSettings {
  probes_enabled: boolean;
  probe_interval_s?: number;
  probe_max_tokens?: number;
  probe_daily_token_cap?: number;
  fail_threshold?: number;
  recover_threshold?: number;
  retry_statuses?: number[];
  models_refresh_s?: number;
  degraded_error_rate_pct?: number;
  degraded_window_s?: number;
}

export interface LimitsSettings {
  max_body_bytes?: number;
  read_header_timeout_s?: number;
  idle_timeout_s?: number;
  stream_max_duration_s?: number;
  stream_max_bytes?: number;
  sse_clients_max?: number;
  auth_throttle?: {
    attempts_per_minute?: number;
    retry_after_s?: number;
  };
}

export interface SettingsResponse {
  health: HealthSettings;
  limits: LimitsSettings;
}

export interface ModelPrices {
  in_per_m: number;
  out_per_m: number;
  cache_per_m: number;
}

export type PricesMap = Record<string, ModelPrices>;

export interface SessionInfo {
  key: string;
  alias?: string;
  gateway?: string;
  model?: string;
  agent_class?: string;
  requests: number;
  tokens: number;
  last_ts: string;
}

export interface RoutingResponse {
  resolvers: string[];
  class_default_alias: Record<string, string>;
  agent_registry: Record<string, string>;
}

export interface RoutingToken {
  id: string;
  class: string;
  token_masked?: string;
}

export interface PolicyBudget {
  scope: string;
  daily_tokens: number;
  monthly_cost_usd: number;
}

export interface PolicyResponse {
  external_enabled: boolean;
  on_exhausted: string;
  budgets: PolicyBudget[];
  allow_classes: Record<string, string[]>;
}

export interface ToolPolicyRule {
  scope: string;
  tools: string[];
  action: string;
}

export interface ToolPolicy {
  mode: string;
  on_blocked: string;
  unknown_tool: string;
  limits: {
    per_request?: number;
    per_session_hour?: number;
    repeat_streak?: number;
  };
  rules: ToolPolicyRule[];
}

export interface RelayStatusInfo {
  enabled: boolean;
  connected: boolean;
  since: string | null;
  url_masked: string;
  last_error?: string;
}

// --------------------------------------------------------------- QR / login

/** GET /api/qr/lan payload (plan §11.5): JSON -> byte-mode QR */
export interface QrLanPayload {
  v: number;
  server: string;
  token: string;
}

/** GET /api/qr/relay payload */
export interface QrRelayPayload {
  v: number;
  relay: string;
  token: string;
  header: string;
}

export interface GatewayTestResult {
  ok: boolean;
  latency_ms?: number;
  error?: string;
}
