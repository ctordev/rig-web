// Typed REST client for the llm-hub API (plan §10.2, §10.4). Every call
// carries the X-Hub-UI: 1 CSRF header (the cookie-mutation triple: header +
// same-site Origin — the browser sends Origin automatically for same-origin
// fetches) and same-origin credentials. Errors are the B.20 envelope
// {error, message} as a thrown ApiError with .status/.code. An auth-scope
// failure anywhere (isUnauthorizedError) routes to the login view (the
// vanilla behaviour: location.replace to the login page — here through the
// registered unauthorized handler), unless the request opted out with
// RequestOptions.skipAuthGate (optional admin-surface reads on public
// pages degrade silently instead of ejecting the visitor).

import type {
  AliasConfig,
  GatewayConfig,
  GatewayTestResult,
  PolicyResponse,
  Point,
  PricesMap,
  QrLanPayload,
  QrRelayPayload,
  RelayStatusInfo,
  RoutingResponse,
  RoutingToken,
  SessionInfo,
  SettingsResponse,
  StatsQueryParams,
  StatsResponse,
  StatusResponse,
  ToolPolicy,
  ToolcallsResponse,
} from "./types";

export interface RequestOptions {
  /** caller-owned cancellation (unmount, a superseded poll); combined with the deadline */
  signal?: AbortSignal | null;
  /** hard deadline in ms, counted up to the end of the body read (default 8000) */
  timeoutMs?: number;
  /** skip the central auth gate: optional admin-surface reads on public
   *  pages degrade silently instead of ejecting the visitor to /login (the
   *  view renders its own hint for the auth failure) */
  skipAuthGate?: boolean;
}

export class ApiError extends Error {
  /** HTTP status, 0 when the request never produced a response (network/timeout/abort) */
  readonly status: number;
  /** the B.20 envelope `error` code ("" when the body carried none) */
  readonly code: string;
  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.code = code;
  }
}

/** the app's reaction to an auth-scope failure: the router parks every view
 *  on /login. Installed by App at mount; unset in tests (the error just
 *  throws). */
let onUnauthorized: (() => void) | null = null;
export function setUnauthorizedHandler(fn: (() => void) | null) {
  onUnauthorized = fn;
}

/** the auth-scope failure (the §10.1 envelope): the web session is gone or
 *  rejected — the hub answers 401 unauthorized ("missing or wrong credential
 *  for this scope"), and a deployment behind a status-rewriting proxy can
 *  surface the same envelope as 400. Both mean one thing: park on the login
 *  view. Any other status (403 forbidden, 503, a 400 "invalid" payload) is
 *  NOT an auth failure and keeps its own error path. */
export function isUnauthorizedError(err: unknown): boolean {
  if (!(err instanceof ApiError)) return false;
  if (err.status === 401) return true;
  return err.status === 400 && err.code === "unauthorized";
}

interface TimeoutGuard {
  signal: AbortSignal;
  cancel: () => void;
}

/** AbortController + setTimeout merged with an optional caller signal: a
 *  hung hub cannot accumulate requests, and a caller-owned signal still
 *  aborts them. (AbortSignal.timeout is not in every browser we target.) */
function withTimeout(signal: AbortSignal | null | undefined, timeoutMs: number): TimeoutGuard {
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

/** the envelope {error, message} (B.20) or a plain-text body -> message */
async function errorDetail(res: Response): Promise<{ code: string; message: string }> {
  const fallback = `HTTP ${res.status}`;
  let text: string;
  try {
    text = await res.text();
  } catch {
    return { code: "", message: fallback };
  }
  const body = text.trim();
  if (body === "") return { code: "", message: fallback };
  try {
    const parsed: unknown = JSON.parse(body);
    if (parsed !== null && typeof parsed === "object") {
      const rec = parsed as Record<string, unknown>;
      const message = typeof rec.message === "string" ? rec.message.trim() : "";
      const code = typeof rec.error === "string" ? rec.error : "";
      if (message) return { code, message };
    }
  } catch {
    /* plain-text error body — show it as is */
  }
  return { code: "", message: body.length > 500 ? body.slice(0, 500) + "…" : body };
}

async function jsonOrThrow<T>(res: Response): Promise<T> {
  if (!res.ok) {
    const detail = await errorDetail(res);
    throw new ApiError(res.status, detail.code, detail.message);
  }
  if (res.status === 204) return null as T;
  const text = await res.text();
  const body = text.trim();
  if (body === "") return null as T;
  try {
    return JSON.parse(body) as T;
  } catch {
    throw new ApiError(res.status, "", `Некорректный JSON (HTTP ${res.status})`);
  }
}

/** one attempt: fetch + parse under the timeout guard */
async function attempt<T>(url: string, init: RequestInit, signal: AbortSignal | null, timeoutMs: number): Promise<T> {
  const guard = withTimeout(signal, timeoutMs);
  try {
    const res = await fetch(url, { ...init, signal: guard.signal });
    return await jsonOrThrow<T>(res);
  } catch (err) {
    if (err instanceof ApiError) throw err;
    if (signal?.aborted) throw new ApiError(0, "", "Запрос отменён");
    if (guard.signal.aborted)
      throw new ApiError(0, "", `Превышено время ожидания (${Math.round(timeoutMs / 1000)} с)`);
    throw new ApiError(0, "", err instanceof Error ? err.message : "Сетевая ошибка");
  } finally {
    guard.cancel();
  }
}

export async function request<T>(
  method: string,
  path: string,
  body?: unknown,
  opts: RequestOptions = {},
): Promise<T> {
  const { signal = null, timeoutMs = 8000, skipAuthGate = false } = opts;
  const headers: Record<string, string> = { "X-Hub-UI": "1" };
  const init: RequestInit = { method, headers, credentials: "same-origin" };
  if (body !== undefined && body !== null) {
    headers["Content-Type"] = "application/json";
    init.body = JSON.stringify(body);
  }
  try {
    return await attempt<T>(path, init, signal, timeoutMs);
  } catch (err) {
    // the central auth gate: park the app on the login view, then propagate
    // (the views swallow the auth errors — the navigation is the answer) —
    // unless the caller opted out: optional admin-surface reads on public
    // pages degrade silently instead of ejecting the visitor
    if (!skipAuthGate && isUnauthorizedError(err) && onUnauthorized) onUnauthorized();
    throw err;
  }
}

/** Human-readable message for any thrown value: ApiError carries «code:
 *  message» when the envelope had a code (the vanilla toastErr format). */
export function errorText(e: unknown): string {
  if (e instanceof ApiError) {
    const msg = e.message.trim() || `HTTP ${e.status}`;
    return e.code ? `${e.code}: ${msg}` : msg;
  }
  if (e instanceof Error) return e.message.trim() || e.name;
  if (typeof e === "string") return e.trim() || "Неизвестная ошибка";
  return String(e);
}

/** The known B.20 envelope codes with their human Russian message (owner
 *  directive 2026-12-31, AUTH-CLIENT): the raw «code: message» format leaks
 *  internal jargon to the visitor — the motivating example is the public
 *  dashboard toasting «auth_throttled: too many failed authentication
 *  attempts» while the throttle window was armed. Codes WITHOUT an entry
 *  here (method_not_allowed, not_found, …) stay on the generic fallback. */
const HUMAN_ERRORS: Record<string, string> = {
  unauthorized: "Сессия истекла, войдите заново",
  auth_throttled: "Слишком много попыток входа, подождите минуту",
  rate_limited: "Слишком много запросов, подождите",
  no_admin_token: "Админ-доступ не настроен",
};

/** Human-readable error for the USER-ACTION toast sites (Toasts.toastErr):
 *  the known envelope codes map to Russian sentences, everything else
 *  (unknown codes, code-less errors, plain Error/string values) falls back
 *  to errorText's raw form. errorText itself stays for the places that
 *  still need the raw shape (the settings modal error lines). */
export function humanError(e: unknown): string {
  if (e instanceof ApiError) {
    const known = e.code ? HUMAN_ERRORS[e.code] : undefined;
    if (known !== undefined) return known;
    // a 401 (or the 400 unauthorized envelope) without a mapped code still
    // means a lost session
    if (isUnauthorizedError(e)) return HUMAN_ERRORS["unauthorized"];
  }
  return errorText(e);
}

// ---------------------------------------------------------------------------
// typed helpers — one per endpoint of the frozen route tree (§10.4)
// ---------------------------------------------------------------------------

export function login(adminToken: string, opts?: RequestOptions): Promise<null> {
  return request<null>("POST", "/api/login", { admin_token: adminToken }, opts);
}

export function logout(opts?: RequestOptions): Promise<null> {
  return request<null>("POST", "/api/logout", undefined, opts);
}

export function getStatus(opts?: RequestOptions): Promise<StatusResponse> {
  return request<StatusResponse>("GET", "/api/status", undefined, opts);
}

export function getHistory(windowS: number, opts?: RequestOptions): Promise<Point[]> {
  return request<Point[]>("GET", `/api/history?window_s=${windowS}`, undefined, opts);
}

/** the shared window query string of the stats endpoints (§9.3): the named
 *  window and/or the explicit RFC3339 bounds (from/to apply after the named
 *  window); an empty query when nothing is set */
function statsQueryPath(query: StatsQueryParams): string {
  const q = new URLSearchParams();
  if (query.window) q.set("window", query.window);
  if (query.from) q.set("from", query.from);
  if (query.to) q.set("to", query.to);
  const s = q.toString();
  return s === "" ? "" : `?${s}`;
}

export function getStats(query: StatsQueryParams, opts?: RequestOptions): Promise<StatsResponse> {
  return request<StatsResponse>("GET", `/api/stats${statsQueryPath(query)}`, undefined, opts);
}

export function getToolcalls(query: StatsQueryParams, opts?: RequestOptions): Promise<ToolcallsResponse> {
  return request<ToolcallsResponse>("GET", `/api/toolcalls${statsQueryPath(query)}`, undefined, opts);
}

export function getGateways(opts?: RequestOptions): Promise<GatewayConfig[]> {
  return request<GatewayConfig[]>("GET", "/api/gateways", undefined, opts);
}

export function createGateway(body: GatewayConfig, opts?: RequestOptions): Promise<null> {
  return request<null>("POST", "/api/gateways", body, opts);
}

/** PUT carries the full form minus the id (the path value wins) */
export function updateGateway(id: string, body: Omit<GatewayConfig, "id">, opts?: RequestOptions): Promise<null> {
  return request<null>("PUT", `/api/gateways/${encodeURIComponent(id)}`, body, opts);
}

export function deleteGateway(id: string, opts?: RequestOptions): Promise<null> {
  return request<null>("DELETE", `/api/gateways/${encodeURIComponent(id)}`, undefined, opts);
}

export function testGateway(id: string, opts?: RequestOptions): Promise<GatewayTestResult> {
  return request<GatewayTestResult>("POST", `/api/gateways/${encodeURIComponent(id)}/test`, undefined, { timeoutMs: 30_000, ...opts });
}

export function getAliases(opts?: RequestOptions): Promise<AliasConfig[]> {
  return request<AliasConfig[]>("GET", "/api/aliases", undefined, opts);
}

export function createAlias(body: Record<string, unknown>, opts?: RequestOptions): Promise<null> {
  return request<null>("POST", "/api/aliases", body, opts);
}

/** PUT carries the alias object without id (the path value wins) */
export function updateAlias(id: string, body: Record<string, unknown>, opts?: RequestOptions): Promise<null> {
  return request<null>("PUT", `/api/aliases/${encodeURIComponent(id)}`, body, opts);
}

export function deleteAlias(id: string, opts?: RequestOptions): Promise<null> {
  return request<null>("DELETE", `/api/aliases/${encodeURIComponent(id)}`, undefined, opts);
}

export function getSettings(opts?: RequestOptions): Promise<SettingsResponse> {
  return request<SettingsResponse>("GET", "/api/settings", undefined, opts);
}

export function putSettings(body: Record<string, unknown>, opts?: RequestOptions): Promise<null> {
  return request<null>("PUT", "/api/settings", body, opts);
}

export function getPrices(opts?: RequestOptions): Promise<PricesMap> {
  return request<PricesMap>("GET", "/api/stats/prices", undefined, opts);
}

export function putPrices(map: PricesMap, opts?: RequestOptions): Promise<null> {
  return request<null>("PUT", "/api/stats/prices", map, opts);
}

export function getSessions(windowS = 600, opts?: RequestOptions): Promise<SessionInfo[]> {
  return request<SessionInfo[]>("GET", `/api/sessions?window_s=${windowS}`, undefined, opts);
}

export function dropSession(key: string, opts?: RequestOptions): Promise<null> {
  return request<null>("DELETE", `/api/sessions/${encodeURIComponent(key)}`, undefined, opts);
}

/** POST /api/sessions/revoke (§10.2): revoke every web session EXCEPT
 *  the caller's own — the admin kill switch for the no-expiry sessions
 *  (session_ttl_s = 0); rotating the admin token does not kill live
 *  sessions. The caller's cookie survives; answers 204. Distinct from
 *  dropSession (a router pin reset, a different concept). */
export function revokeOtherSessions(opts?: RequestOptions): Promise<null> {
  return request<null>("POST", "/api/sessions/revoke", undefined, opts);
}

export function getRouting(opts?: RequestOptions): Promise<RoutingResponse> {
  return request<RoutingResponse>("GET", "/api/routing", undefined, opts);
}

export function putRouting(body: RoutingResponse, opts?: RequestOptions): Promise<null> {
  return request<null>("PUT", "/api/routing", body, opts);
}

export function listRoutingTokens(opts?: RequestOptions): Promise<RoutingToken[]> {
  return request<RoutingToken[]>("GET", "/api/routing/tokens", undefined, opts);
}

export function createRoutingToken(body: { id: string; class: string; token_file: string }, opts?: RequestOptions): Promise<null> {
  return request<null>("POST", "/api/routing/tokens", body, opts);
}

export function deleteRoutingToken(id: string, opts?: RequestOptions): Promise<null> {
  return request<null>("DELETE", `/api/routing/tokens/${encodeURIComponent(id)}`, undefined, opts);
}

export function getPolicy(opts?: RequestOptions): Promise<PolicyResponse> {
  return request<PolicyResponse>("GET", "/api/policy", undefined, opts);
}

export function putPolicy(body: PolicyResponse, opts?: RequestOptions): Promise<null> {
  return request<null>("PUT", "/api/policy", body, opts);
}

export function getToolPolicy(opts?: RequestOptions): Promise<ToolPolicy> {
  return request<ToolPolicy>("GET", "/api/toolpolicy", undefined, opts);
}

export function putToolPolicy(body: Record<string, unknown>, opts?: RequestOptions): Promise<null> {
  return request<null>("PUT", "/api/toolpolicy", body, opts);
}

export function getRelayStatus(opts?: RequestOptions): Promise<RelayStatusInfo> {
  return request<RelayStatusInfo>("GET", "/api/relay/status", undefined, opts);
}

export function getQrRelay(opts?: RequestOptions): Promise<QrRelayPayload> {
  return request<QrRelayPayload>("GET", "/api/qr/relay", undefined, opts);
}

export function getQrLan(opts?: RequestOptions): Promise<QrLanPayload> {
  return request<QrLanPayload>("GET", "/api/qr/lan", undefined, opts);
}
