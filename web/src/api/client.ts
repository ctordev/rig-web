// Typed REST client: withTimeout/ApiError/errorText, the request/dedupe
// machinery and every fetch*/action helper. Types come from ./types;
// no React here (the hooks live in ./hooks).

// leaf import: ../i18n reads only storage/format and the dictionaries, so
// there is no cycle back into the api barrel (the pattern theme.ts uses)
import { t } from "../i18n";
import { awaitLogin } from "./authFlow";
import { clampStatsRange } from "./range";
import type {
  ComfyStatus,
  HistoryPoint,
  ModelLogChunk,
  ModelSettings,
  ModelSettingsPatch,
  ModelsResponse,
  PowerAction,
  PowerResponse,
  Prices,
  SettingsResponse,
  SettingsSaveResponse,
  StartStopResponse,
  StateSnapshot,
  StatsRange,
  StatsResponse,
  StatsWindow,
  TermSessionInfo,
  VpnStatus,
} from "./types";

// ---------------------------------------------------------------------------
// REST calls
// ---------------------------------------------------------------------------

// exported because api/auth.ts names it (its typed helpers pass the same
// options through); the views still pass options structurally
export interface RequestOptions {
  /** caller-owned cancellation (unmount, a superseded poll); combined with the deadline */
  signal?: AbortSignal | null;
  /** hard deadline in ms, counted up to the end of the body read (default 8000) */
  timeoutMs?: number;
  /** central 401 handling: park the failed call on the login gate and retry
   *  it ONCE after a successful login (default true). The auth endpoints
   *  themselves exempt (authRetry: false): their 401 is the error signal
   *  the login flow shows, not a gate trigger — retrying them through the
   *  gate would park the gate on itself. */
  authRetry?: boolean;
}

interface TimeoutSignal {
  signal: AbortSignal;
  /** drop the timer and the parent listener; call once the response is parsed */
  cancel: () => void;
}

/**
 * `AbortController` + `setTimeout` instead of `AbortSignal.timeout` (not in
 * every browser we target), merged with an optional caller signal. Every
 * REST call here is wrapped this way: a hung backend cannot accumulate
 * requests, and a caller-owned `signal` still aborts them.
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
    return e.trim() || t("errors.unknown");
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
  return t("errors.unknown");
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
    // every endpoint answers with a body; a silent empty one is a proxy or
    // gateway failure — null would become a TypeError far from the cause
    throw new ApiError(res.status, t("errors.emptyResponse", { status: res.status }));
  }
  try {
    return JSON.parse(body) as T;
  } catch {
    throw new ApiError(res.status, t("errors.badJson", { status: res.status }));
  }
}

/** one attempt: fetch + JSON parse under the timeout guard (no retry logic
 *  here — the gate wrapper below owns the retry) */
async function attempt<T>(
  url: string,
  init: RequestInit,
  signal: AbortSignal | null,
  timeoutMs: number,
): Promise<T> {
  const guard = withTimeout(signal, timeoutMs);
  try {
    const res = await fetch(url, { ...init, signal: guard.signal });
    return await jsonOrThrow<T>(res);
  } catch (err) {
    if (err instanceof ApiError) throw err;
    if (signal?.aborted) throw new ApiError(0, t("errors.aborted"));
    if (guard.signal.aborted) throw new ApiError(0, t("errors.timeout", { seconds: Math.round(timeoutMs / 1000) }));
    throw new ApiError(0, err instanceof Error ? err.message : t("errors.network"));
  } finally {
    guard.cancel();
  }
}

async function request<T>(url: string, init: RequestInit = {}, opts: RequestOptions = {}): Promise<T> {
  const { signal = null, timeoutMs = 8000, authRetry = true } = opts;
  try {
    return await attempt<T>(url, init, signal, timeoutMs);
  } catch (err) {
    // Central 401 machinery: park the failed call on the login gate (every
    // in-flight 401 shares ONE modal via awaitLogin) and retry the request
    // ONCE after a successful login — the retry runs with authRetry off, so
    // a second 401 propagates instead of looping. Without an installed flow
    // (auth disabled, tests, pre-mount) awaitLogin resolves ok:false at
    // once and the 401 propagates untouched: the machinery stays inert.
    if (authRetry && err instanceof ApiError && err.status === 401) {
      const outcome = await awaitLogin();
      if (outcome.ok) return attempt<T>(url, init, signal, timeoutMs);
    }
    throw err;
  }
}

/** The shared request exported for api/auth.ts: same machinery (timeout
 *  guard, ApiError, the central 401 gate), the caller picks the options —
 *  authRetry: false exempts the auth-flow endpoints (their 401 is the error
 *  signal the login modal shows, not a gate trigger). */
export function apiRequest<T>(url: string, init: RequestInit = {}, opts: RequestOptions = {}): Promise<T> {
  return request<T>(url, init, opts);
}

/**
 * One in-flight request per key: a second click joins the first promise
 * instead of racing it (the loser would get 409). The shared promise carries
 * NO caller signal — the first caller unmounting must not reject it for the
 * joiners; each caller applies its own deadline on top (withCallerDeadline).
 * `defaultTimeoutMs` is the ENDPOINT's own deadline: the shared request gets
 * it (a 90 s stop must not die at 8 s) and it is the joiners' default when
 * they pass no timeoutMs of their own.
 */
const inflightMutations = new Map<string, Promise<unknown>>();

function dedupe<T>(
  key: string,
  url: string,
  init: RequestInit,
  opts?: RequestOptions,
  defaultTimeoutMs = 8000,
): Promise<T> {
  let shared = inflightMutations.get(key) as Promise<T> | undefined;
  if (!shared) {
    // the shared request carries the endpoint deadline, not the first
    // caller's (it is caller-independent on purpose, see above)
    shared = request<T>(url, init, { timeoutMs: defaultTimeoutMs });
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
  return withCallerDeadline(shared, opts, defaultTimeoutMs);
}

/** The caller's own cancellation/deadline on top of a shared promise: an
 *  abort rejects THIS caller's wait (with the same messages request() would
 *  produce) and never touches the shared request the joiners wait on. */
function withCallerDeadline<T>(
  p: Promise<T>,
  opts?: RequestOptions,
  defaultTimeoutMs = 8000,
): Promise<T> {
  const { signal = null } = opts ?? {};
  const timeoutMs = opts?.timeoutMs ?? defaultTimeoutMs;
  const guard = withTimeout(signal, timeoutMs);
  if (guard.signal.aborted) {
    guard.cancel();
    return Promise.reject(new ApiError(0, t("errors.aborted")));
  }
  const stopped = new Promise<never>((_, reject) => {
    guard.signal.addEventListener("abort", () => {
      reject(new ApiError(
        0,
        signal?.aborted ? t("errors.aborted") : t("errors.timeout", { seconds: Math.round(timeoutMs / 1000) }),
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

/** The GET /api/history body: the compact ring points (server/events.py
 *  _compact), ascending by ts. */
export interface HistoryRingResponse {
  points: HistoryPoint[];
}

/** GET /api/history — the server-side chart ring, the single source every
 *  device draws from (charts-unification C1, 2026-12-30). ``windowSec``:
 *  trailing slice in seconds anchored at the newest finite ts; omitted or
 *  non-positive keeps the whole ring (the route's own contract). */
export function fetchHistory(
  windowSec?: number | null,
  opts?: RequestOptions,
): Promise<HistoryRingResponse> {
  const params = new URLSearchParams();
  if (windowSec != null && Number.isFinite(windowSec) && windowSec > 0) {
    params.set("window_s", String(windowSec));
  }
  const qs = params.toString();
  return request<HistoryRingResponse>(`/api/history${qs ? `?${qs}` : ""}`, {}, opts);
}

export function fetchModels(opts?: RequestOptions): Promise<ModelsResponse> {
  return request<ModelsResponse>("/api/models", {}, opts);
}

/** URL of the engine's built-in web app with the Monitor tab open (#monitor
 *  hash). The app lives on the same host as rig-web, so the browser's own
 *  hostname is the host. */
export function monitorUrl(port: number | null | undefined): string {
  const p = port && port > 0 ? port : 8080;
  // Always http, even when the page itself is https: the engine listens on
  // plain http only. Top-level navigation from an https page to http is
  // allowed (mixed-content restrictions apply to subresource fetches, not
  // navigations); nothing fetches these ports from the page — all engine
  // data arrives same-origin through the backend.
  return `http://${window.location.hostname}:${p}/#monitor`;
}

export function startModel(id: string, opts?: RequestOptions): Promise<StartStopResponse> {
  const url = `/api/models/${encodeURIComponent(id)}/start`;
  return dedupe<StartStopResponse>(`POST ${url}`, url, { method: "POST" }, opts);
}

// the backend waits for the engine to answer the stop for up to
// RIG_WEB_STOP_TIMEOUT_SEC (90 s default, server/strata_ctl.py): the client
// deadline must outlive it, or the client's own timeout error reaches the
// user while the stop is still running
const STOP_TIMEOUT_MS = 120_000;

export function stopModel(id: string, opts?: RequestOptions): Promise<StartStopResponse> {
  const url = `/api/models/${encodeURIComponent(id)}/stop`;
  return dedupe<StartStopResponse>(`POST ${url}`, url, { method: "POST" }, opts, STOP_TIMEOUT_MS);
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

/** offset=-1 asks for the last chunk; afterwards pass the previous `offset`.
 *  `ident` (from a previous answer) is echoed back so the server detects a
 *  replaced log file per client; omit it to fall back to the server-side
 *  last-seen map. `token` is the content generation: echoing it catches a
 *  truncate+regrow of the same file that ident alone cannot see. */
export function fetchModelLog(
  id: string,
  offset: number,
  ident?: string,
  token?: string,
  opts?: RequestOptions,
): Promise<ModelLogChunk> {
  const q = ident ? `&ident=${encodeURIComponent(ident)}` : "";
  const t = token ? `&token=${encodeURIComponent(token)}` : "";
  return request<ModelLogChunk>(
    `/api/models/${encodeURIComponent(id)}/log?offset=${offset}${q}${t}`, {}, opts);
}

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

export function fetchModelSettings(id: string, opts?: RequestOptions): Promise<ModelSettings> {
  return request<ModelSettings>(`/api/models/${encodeURIComponent(id)}/settings`, {}, opts);
}

/** the server rewrites only these knobs of the run config and keeps a .bak */
export function saveModelSettings(id: string, patch: ModelSettingsPatch, opts?: RequestOptions): Promise<{ ok: boolean; id: string }> {
  return request<{ ok: boolean; id: string }>(`/api/models/${encodeURIComponent(id)}/settings`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(patch),
  }, opts);
}

export function fetchComfyStatus(opts?: RequestOptions): Promise<ComfyStatus> {
  return request<ComfyStatus>("/api/comfy/status", {}, opts);
}

export function comfyAction(
  action: "start" | "stop" | "restart",
  opts?: RequestOptions,
): Promise<{ ok: boolean; state: string }> {
  // systemctl runs the unit with a 30 s timeout server-side: the 8 s default
  // would abort a slow restart before the backend answers
  return request<{ ok: boolean; state: string }>("/api/comfy/action", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action }),
  }, { timeoutMs: 40_000, ...opts });
}

/** rewrite the unit's --cuda-device list (and the default card) and restart */
export function comfySetDevices(
  devices: number[],
  def: number | null,
  opts?: RequestOptions,
): Promise<{ ok: boolean; devices: number[]; default: number | null }> {
  // the backup copy runs up to 10 s and the unit restart up to 30 s
  // server-side: one deadline must cover both
  return request<{ ok: boolean; devices: number[]; default: number | null }>("/api/comfy/device", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ devices, default: def }),
  }, { timeoutMs: 60_000, ...opts });
}

/** WireGuard channel state; the backend caches it a few seconds */
export function fetchVpnStatus(opts?: RequestOptions): Promise<VpnStatus> {
  return request<VpnStatus>("/api/vpn/status", {}, opts);
}

/** wg-quick up/down on the rig; two-click armed in the UI */
export function vpnAction(up: boolean): Promise<{ ok: boolean; status: VpnStatus }> {
  // wg-quick runs with a 30 s timeout server-side (server/vpn.py): the 8 s
  // default would abort a slow toggle before the backend answers
  return request<{ ok: boolean; status: VpnStatus }>("/api/vpn/action", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ up }),
  }, { timeoutMs: 35_000 });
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

export function fetchStats(
  window: StatsWindow,
  range?: StatsRange | null,
  opts?: RequestOptions,
): Promise<StatsResponse> {
  const params = new URLSearchParams();
  const now = Math.floor(Date.now() / 1000);
  const clamped =
    window === "custom" && !!range && Number.isFinite(range.from) && Number.isFinite(range.to)
      ? clampStatsRange(range.from, range.to, now)
      : null;
  const custom = clamped != null && clamped.to > clamped.from;
  // the backend silently falls back to `week` for custom without from/to —
  // ask for `week` explicitly instead of showing «custom» over week data
  params.set("window", custom ? "custom" : window === "custom" ? "week" : window);
  if (custom && clamped) {
    params.set("from", String(clamped.from));
    params.set("to", String(clamped.to));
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
  // undefined = full reset; "" = reset only the unnamed model (the display
  // name is "—" for the same row — never use it as the key). A non-string
  // must never fall through to the full-reset body: refuse it here.
  if (modelRaw !== undefined && typeof modelRaw !== "string") {
    return Promise.reject(
      new ApiError(0, t("errors.modelKeyMissing")));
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
// settings section (GET/PUT /api/settings, server/settings_api.py)
// ---------------------------------------------------------------------------

/** The settings rows in the contract order. An older backend without the
 *  section answers 404; the caller degrades (the view shows a hint). */
export function fetchSettings(opts?: RequestOptions): Promise<SettingsResponse> {
  return request<SettingsResponse>("/api/settings", {}, opts);
}

/** Persist the changed values (a partial map of env name -> string). The
 *  server validates every key, saves them, applies the runtime ones and
 *  answers applied/restart_required; a 400 carries the English reason
 *  naming the problem key. Values stay strings — numbers go through
 *  String() at the call site, never as JSON numbers. */
export function saveSettings(
  values: Record<string, string>,
  opts?: RequestOptions,
): Promise<SettingsSaveResponse> {
  const body = JSON.stringify({ values });
  const url = "/api/settings";
  return dedupe<SettingsSaveResponse>(`PUT ${url} ${body}`, url, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body,
  }, opts);
}
