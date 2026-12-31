// Pure view logic: the transformations the views apply to API payloads and
// form state, extracted so the node:test suite exercises the real code
// (no DOM, no network). Every function here mirrors a vanilla app.js
// behaviour one-to-one (plan §12.1 parity).

import type {
  AliasConfig,
  GatewayStatus,
  ModelStatus,
  Point,
  RelayStatusInfo,
  StatusEvent,
  StatusResponse,
} from "./api/types";
// type-only import: the SeriesSpec shape lives with the chart layers, but
// logic.ts stays DOM-free (esbuild erases the import, the node tests never
// load the component tree)
import type { SeriesSpec } from "./components/chart/types";
import { fmtNum, fmtTime } from "./format";

/** "a, b ,, c" -> ["a", "b", "c"] (the vanilla csvToList) */
export function csvToList(s: string | null | undefined): string[] {
  const out: string[] = [];
  String(s ?? "")
    .split(",")
    .forEach((part) => {
      const v = part.trim();
      if (v) out.push(v);
    });
  return out;
}

/** "" -> null, "abc" -> null, "12.5" -> 12.5 (the vanilla numOrNull) */
export function numOrNull(raw: string | null | undefined): number | null {
  const v = String(raw ?? "").trim();
  if (v === "") return null;
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}

/** the stats chart window: span = max(60, lastT - firstT + 10) seconds */
export function computeStatsSpan(firstT: number, lastT: number): number {
  return Math.max(60, lastT - firstT + 10);
}

/** one chart sample */
export interface Sample {
  t: number;
  /** the hub-side rate (tok_s_agg) — always present */
  v: number;
  /** the rig-side rate (the optional PointModel.rig_tok_s field, owner
   *  directive 2026-12-31): undefined when the point did not carry it —
   *  the chart draws a gap there, NEVER a zero segment. The value is drawn
   *  AS RECEIVED: the join and the expiry are server-side decisions, the
   *  web applies no smoothing and no hold-last of its own. */
  rig?: number;
}

/** append one point with the ring rules: the wire ts is integer unix
 *  seconds while the hub publishes live points every 500 ms (the named
 *  constant livePublishInterval in internal/usage/ring.go), so two
 *  publishes inside one wall-clock second share the same ts. A t equal to
 *  the last sample's t therefore REPLACES its value (last-write-wins, the
 *  t is kept) — the chart stays in step with the card numbers instead of
 *  dropping every same-second publish; an older t is dropped (out of
 *  order), a newer one appends. The replacement is total: a same-ts publish
 *  without rig_tok_s clears the rig value too (the newest publish of that
 *  second wins for both numbers, so an expired rig field never survives as
 *  a stale dot). `rig` keeps the optional-field rule: undefined stores no
 *  key at all (never 0). The ring is trimmed to the window plus a margin
 *  (edge - windowS*2 - 30 s), always keeping at least two samples.
 *  `edge` is the viewport frontier (data seconds); mutates and returns
 *  `arr`. */
export function appendSample(
  arr: Sample[],
  t: number,
  v: number,
  rig: number | undefined,
  edge: number,
  windowS: number,
): Sample[] {
  const last = arr.length ? arr[arr.length - 1] : null;
  if (last) {
    if (t < last.t) return arr; // out of order: dropped
    if (t === last.t) {
      last.v = v; // same second: last-write-wins, the kept t stays
      if (rig === undefined) delete last.rig;
      else last.rig = rig;
      return arr;
    }
  }
  const sample: Sample = { t, v };
  if (rig !== undefined) sample.rig = rig;
  arr.push(sample);
  const cut = edge - windowS * 2 - 30;
  while (arr.length > 2 && arr[0].t < cut) arr.shift();
  return arr;
}

/** history seed -> per-model sample lists (the dashboard seedHistory) */
export function buildModelSeries(points: Point[] | null | undefined): Map<string, Sample[]> {
  const series = new Map<string, Sample[]>();
  for (const p of points ?? []) {
    for (const m of p.models ?? []) {
      let arr = series.get(m.id);
      if (!arr) {
        arr = [];
        series.set(m.id, arr);
      }
      const sample: Sample = { t: p.ts, v: m.tok_s_agg };
      if (m.rig_tok_s !== undefined) sample.rig = m.rig_tok_s;
      arr.push(sample);
    }
  }
  return series;
}

// ------------------------------------------------- the model-card chart series
// owner directive 2026-12-31 (the second chart line on the model cards):
// every card chart carries a SECOND series — the rig-side rate from the
// optional rig_tok_s point field, in the gray --dim hue. The wiring lives
// here (not in the view) so the node:test suite exercises the real code.

/** the rig line hue: the EXISTING web-common --dim token (owner default
 *  decision 2026-12-31 — no new token in the shared foundation; the light
 *  theme variant rides along automatically through the var()) */
export const RIG_SERIES_COLOR = "var(--dim)";

/** the values arrays of one model-card chart, aligned with the sample
 *  times: [hub rate, rig rate]. An absent rig value maps to null — the
 *  chart's real gap (the overlay splits the line at every null slot),
 *  never a zero segment. */
export function modelCardValues(samples: Sample[]): (number | null)[][] {
  return [samples.map((s) => s.v), samples.map((s) => s.rig ?? null)];
}

/** the series specs of one model-card chart: the hub rate in the card's
 *  palette hue (with the area fill, as before) + the rig rate as a plain
 *  gray line (no fill — the comparison line stays visually lighter than
 *  the card's own series). Two entries = two series = two legend chips. */
export function modelCardSpecs(modelId: string, color: string): SeriesSpec[] {
  return [
    { label: modelId, color: color, fill: color },
    { label: "риг", color: RIG_SERIES_COLOR },
  ];
}

/** the INITIAL model-card arrangement (owner request 2026-12-31: «активные
 *  карточки должны подниматься наверх списка»): tier 0 = currently active
 *  (inflight or active sessions), then the status rank among the inactive
 *  (up, degraded, everything else); within a tier the inventory order is
 *  preserved (Array.prototype.sort is stable). Returns a NEW array — the
 *  input is never mutated. NOTE (owner directive 2026-12-31, the card-order
 *  batch): the dashboard no longer re-sorts per tick — this arrangement
 *  seeds the order ONCE (initCardOrder in cardOrder.ts) and the live order
 *  mutates only on activation transitions (hysteresis + promotion). */
export function orderModelCards(models: ModelStatus[]): ModelStatus[] {
  const tier = (m: ModelStatus): number => {
    if (m.inflight > 0 || m.active_sessions > 0) return 0; // the active tier
    if (m.status === "up") return 1;
    if (m.status === "degraded") return 2;
    return 3;
  };
  return [...models].sort((a, b) => tier(a) - tier(b));
}

/** the four display states of the model-card status pictogram (owner
 *  directive 2026-12-31: the text pills «недоступен»/«работает» clipped on
 *  narrow cards — the owner's three-state wording replaces them: «недоступен»
 *  / «доступен (не активен) — модель простаивает» / «доступен (активен) —
 *  модель используется», plus the retained degraded state). Precedence
 *  mirrors the old text-pill mapping exactly: degraded first (the old
 *  badge-warn), then unavailable for every status the old code rendered as
 *  an error (down, misconfigured — anything not up), then active when the
 *  model carries work (inflight or active sessions — the same test
 *  orderModelCards tiers on), else idle. Pure: the input is never mutated. */
export type ModelStatusKind = "unavailable" | "idle" | "active" | "degraded";

export function modelStatusKind(m: ModelStatus): ModelStatusKind {
  if (m.status === "degraded") return "degraded";
  if (m.status !== "up") return "unavailable";
  if (m.inflight > 0 || m.active_sessions > 0) return "active";
  return "idle";
}

/** the gateway editor's request body (the vanilla readForm): the optional
 *  knobs are omitted when empty, the integer knobs are rounded. When
 *  `editing` is set the id is dropped (the PUT path value wins). The
 *  hidden_models list is preserved verbatim when set — the PUT replaces
 *  the whole gateway object, so a modal edit must not drop the hidden
 *  list the «Скрытые модели» section maintains (the modal shows no
 *  control for it; the section is the only editor); the state_url /
 *  state_ca_file pair follows the same carry-through rule (owner
 *  decision 2026-12-30: config-file-only fields, the modal has no
 *  editor for them, clearing requires a config edit). */
export interface GatewayFormValues {
  id: string;
  name: string;
  kind: string;
  baseUrl: string;
  keyFile: string;
  paid: boolean;
  external: boolean;
  enabled: boolean;
  allowModelStart: boolean;
  timeout: string;
  connectTimeout: string;
  maxInflight: string;
  weight: string;
  allowClasses: string;
  hiddenModels: string[];
  /** the state_url/state_ca_file pair carried through the modal edit
   *  verbatim (no visible editor — the modal mirrors the stored config;
   *  owner decision 2026-12-30) */
  stateUrl: string;
  stateCaFile: string;
}

export function buildGatewayBody(f: GatewayFormValues, editing: string | null): Record<string, unknown> {
  const body: Record<string, unknown> = {
    id: f.id.trim(),
    name: f.name.trim(),
    kind: f.kind,
    base_url: f.baseUrl.trim(),
    paid: f.paid,
    external: f.external,
    enabled: f.enabled,
    allow_model_start: f.allowModelStart,
  };
  if (editing) delete body.id;
  const keyFile = f.keyFile.trim();
  if (keyFile) body.api_key_file = keyFile;
  const timeout = numOrNull(f.timeout);
  if (timeout !== null) body.timeout_s = timeout;
  const connTimeout = numOrNull(f.connectTimeout);
  if (connTimeout !== null) body.connect_timeout_s = connTimeout;
  const maxInflight = numOrNull(f.maxInflight);
  if (maxInflight !== null) body.max_inflight = Math.round(maxInflight);
  const weight = numOrNull(f.weight);
  if (weight !== null) body.weight = Math.round(weight);
  const classes = csvToList(f.allowClasses);
  if (classes.length) body.allow_classes = classes;
  const hidden = (f.hiddenModels ?? []).map((s) => s.trim()).filter((s) => s.length > 0);
  if (hidden.length) body.hidden_models = hidden;
  // the state pair rides through a modal edit verbatim (the PUT replaces
  // the whole object): the modal shows no editor for it, so a dropped
  // field would silently wipe the stored rig state endpoint on every
  // save (owner decision 2026-12-30: config-file-only fields)
  if (f.stateUrl) body.state_url = f.stateUrl;
  if (f.stateCaFile) body.state_ca_file = f.stateCaFile;
  return body;
}

/** the alias modal's form state: the graphical chain builder keeps the
 *  chain as an ordered array — the wire format verbatim (owner decision
 *  2026-12-30) */
export interface AliasFormValues {
  id: string;
  strategy: string;
  /** the chain entries in priority order (top = first tried) */
  chain: string[];
  affinity: string;
  ttlIdle: string;
  ttlMax: string;
  primary: string;
}

/** the alias modal's request body (POST create / PUT update): the chain is
 *  the ordered []string of «шлюз/модель» elements the backend expects
 *  (§5.2, checkAliasChains) — the builder changes the input, never the
 *  encoding. Returns null when the chain is empty (the client-side
 *  validation; the backend rejects it too). When `editing` is set the id
 *  is dropped (the PUT path value wins). */
export function buildAliasBody(f: AliasFormValues, editing: string | null): Record<string, unknown> | null {
  const chain = f.chain.map((s) => s.trim()).filter((s) => s.length > 0);
  if (chain.length === 0) return null;
  const body: Record<string, unknown> = {
    strategy: f.strategy,
    chain,
    session: {
      affinity: f.affinity,
      ttl_idle_s: numOrNull(f.ttlIdle) || 0,
      ttl_max_s: numOrNull(f.ttlMax) || 0,
    },
  };
  if (!editing) body.id = f.id.trim();
  if (f.primary) body.primary_gateway = f.primary;
  return body;
}

/** the wire alias object prefilled into the modal form (the edit path):
 *  the stored chain keeps its order verbatim — including dangling entries
 *  the inventory no longer knows (the builder renders those warn-muted) */
export function aliasToForm(a: AliasConfig): AliasFormValues {
  return {
    id: a.id || "",
    strategy: a.strategy || "priority",
    chain: [...(a.chain || [])],
    affinity: a.session?.affinity || "auto",
    ttlIdle:
      a.session?.ttl_idle_s !== undefined && a.session?.ttl_idle_s !== null
        ? String(a.session.ttl_idle_s)
        : "",
    ttlMax:
      a.session?.ttl_max_s !== undefined && a.session?.ttl_max_s !== null
        ? String(a.session.ttl_max_s)
        : "",
    primary: a.primary_gateway || "",
  };
}

/** one gateway group of the chain builder's selectable inventory */
export interface ChainGroup {
  gateway: string;
  /** the qualified «шлюз/модель» entries, sorted */
  entries: string[];
}

/** the chain builder's selectable inventory: the models the hub knows
 *  (the /api/status rows the SPA already loads) that belong to an ENABLED
 *  gateway, qualified «шлюз/модель». Groups follow the gateway list order;
 *  entries sort inside a group for a stable list. Models of disabled
 *  gateways are excluded — stored chains keep referencing them (the builder
 *  renders those entries as dangling), but they are not offered for new
 *  picks. */
export function buildChainGroups(
  gateways: Array<{ id: string; enabled?: boolean }>,
  models: Array<{ id: string; gateway?: string }>,
): ChainGroup[] {
  const enabled = new Set<string>();
  for (const g of gateways) if (g.enabled !== false) enabled.add(g.id);
  const byGw = new Map<string, Set<string>>();
  for (const m of models) {
    const gw = m.gateway || "";
    if (!gw || !enabled.has(gw)) continue;
    // the status rows carry the qualified variant in id; fall back to the
    // gateway + bare id join when a payload ever splits them
    const entry = m.id.includes("/") ? m.id : gw + "/" + m.id;
    let set = byGw.get(gw);
    if (!set) {
      set = new Set();
      byGw.set(gw, set);
    }
    set.add(entry);
  }
  const out: ChainGroup[] = [];
  for (const g of gateways) {
    if (g.enabled === false) continue;
    const entries = byGw.get(g.id);
    if (!entries || entries.size === 0) continue;
    out.push({ gateway: g.id, entries: [...entries].sort() });
  }
  return out;
}

/** the gateway flag list of the state table («платный, внешний, …») */
export function gatewayFlags(g: {
  paid?: boolean;
  external?: boolean;
  discovery_stale?: boolean;
  budget?: { exhausted: boolean } | null;
}): string[] {
  const flags: string[] = [];
  if (g.paid) flags.push("платный");
  if (g.external) flags.push("внешний");
  if (g.discovery_stale) flags.push("модели устарели");
  if (g.budget && g.budget.exhausted) flags.push("бюджет исчерпан");
  return flags;
}

/** split one prices-map key into its (gateway, model) pair (owner
 *  decision 2026-12-30: prices are set per model of each gateway): the
 *  qualified «шлюз/модель» form splits at the FIRST "/" — the chain
 *  element convention (the router's splitVariant); a bare key carries an
 *  empty gateway, the default that applies to every gateway without its
 *  own price. */
export function splitPriceKey(key: string): { gateway: string; model: string } {
  const i = key.indexOf("/");
  if (i < 0) return { gateway: "", model: key };
  return { gateway: key.slice(0, i), model: key.slice(i + 1) };
}

/** the prices-map key of one editor row: qualified «шлюз/модель» when a
 *  gateway is selected, the bare model (the default for all gateways)
 *  when the gateway selector is empty. Both forms serialize into the
 *  same flat string → {…} map the API carries. */
export function joinPriceKey(gateway: string, model: string): string {
  const g = gateway.trim();
  const m = model.trim();
  return g ? g + "/" + m : m;
}

/** normalize one hidden_models list: trim, drop the empty entries,
 *  deduplicate and sort — the stable form the comparison and the save
 *  payload run on. */
export function normalizeHidden(list: string[] | null | undefined): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const h of list ?? []) {
    const v = h.trim();
    if (!v || seen.has(v)) continue;
    seen.add(v);
    out.push(v);
  }
  return out.sort();
}

/** the stored hidden_models entries of one gateway qualified to
 *  «шлюз/модель» form (a bare entry belongs to its own gateway),
 *  deduplicated and sorted — the stable identity every checkbox of the
 *  hidden-models control edits. */
export function qualifyHidden(gwId: string, list: string[] | null | undefined): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const h of list ?? []) {
    const v = h.trim();
    if (!v) continue;
    const q = v.includes("/") ? v : gwId + "/" + v;
    if (seen.has(q)) continue;
    seen.add(q);
    out.push(q);
  }
  return out.sort();
}

/** one row of the hidden-models control */
export interface HiddenEntry {
  /** the qualified «шлюз/модель» id */
  entry: string;
  /** false = a stored hidden entry the current inventory no longer lists */
  inCatalog: boolean;
}

/** one gateway group of the hidden-models control */
export interface HiddenGroup {
  gateway: string;
  entries: HiddenEntry[];
}

/** the hidden-models control rows (owner decision 2026-12-30): the
 *  current inventory of every gateway — the chain builder's groups —
 *  plus the stored hidden entries the inventory no longer lists, so
 *  saving never silently drops them. Groups follow the gateway list
 *  order; a group without entries is omitted. */
export function hiddenModelRows(
  gateways: Array<{ id: string; hidden_models?: string[] }>,
  groups: ChainGroup[],
): HiddenGroup[] {
  const byGw = new Map<string, ChainGroup>();
  for (const g of groups) byGw.set(g.gateway, g);
  const out: HiddenGroup[] = [];
  for (const gw of gateways) {
    const entries: HiddenEntry[] = [];
    const seen = new Set<string>();
    const group = byGw.get(gw.id);
    if (group) {
      for (const e of group.entries) {
        entries.push({ entry: e, inCatalog: true });
        seen.add(e);
      }
    }
    for (const q of qualifyHidden(gw.id, gw.hidden_models)) {
      if (seen.has(q)) continue; // the inventory row already carries it
      entries.push({ entry: q, inCatalog: false });
      seen.add(q);
    }
    if (entries.length > 0) out.push({ gateway: gw.id, entries });
  }
  return out;
}

/** fold one SSE point into the status snapshot (the dashboard's live card
 *  patches between /api/status refreshes — the vanilla applyPoint): only the
 *  fields the point carries for that entity are patched (tok_s, ttft_ms,
 *  inflight for gateways; tok_s_agg, inflight, active_sessions for models);
 *  everything else keeps its previous value. Returns a NEW snapshot. */
export function applyPointToStatus(st: StatusResponse, pt: Point): StatusResponse {
  const gwPatch = new Map<string, Partial<GatewayStatus>>();
  for (const g of pt.gateways ?? []) {
    // the point carries the live gateway deltas (the wire shape has no
    // inflight for gateways — the vanilla defensive check never fires)
    gwPatch.set(g.id, { tok_s: g.tok_s, ttft_ms: g.ttft_ms });
  }
  const mdPatch = new Map<string, Partial<ModelStatus>>();
  for (const m of pt.models ?? []) {
    mdPatch.set(m.id, { tok_s_agg: m.tok_s_agg, inflight: m.inflight, active_sessions: m.active_sessions });
  }
  return {
    ...st,
    gateways: st.gateways.map((g) => {
      const d = gwPatch.get(g.id);
      return d ? { ...g, ...dropUndefined(d) } : g;
    }),
    models: st.models.map((m) => {
      const d = mdPatch.get(m.id);
      return d ? { ...m, ...dropUndefined(d) } : m;
    }),
  };
}

function dropUndefined<T extends object>(o: T): T {
  const out: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(o)) if (v !== undefined) out[k] = v;
  return out as T;
}

/** fold one SSE status event — a health transition (plan §8.3) — into the
 *  status snapshot (the state view's live status column between the slow
 *  refreshes: the point patches carry numbers only, the status events carry
 *  the up/degraded/down transitions the tables show — N129). The event names
 *  one entity by id (a gateway id when kind is "gateway", the qualified
 *  «шлюз/модель» id when kind is "model") and patches that entity's
 *  `status` field only; an event whose kind/target the snapshot does not
 *  know is a no-op (the next slow refresh corrects). Everything else keeps
 *  its previous value. Returns a NEW snapshot — the input is never
 *  mutated. */
export function applyStatusEventToStatus(st: StatusResponse, ev: StatusEvent): StatusResponse {
  const target = ev.target ?? "";
  if (!target) return st;
  let changed = false;
  const gateways = st.gateways.map((g) => {
    if (ev.kind === "gateway" && g.id === target && g.status !== ev.status) {
      changed = true;
      return { ...g, status: ev.status };
    }
    return g;
  });
  const models = st.models.map((m) => {
    if (ev.kind === "model" && m.id === target && m.status !== ev.status) {
      changed = true;
      return { ...m, status: ev.status };
    }
    return m;
  });
  return changed ? { ...st, gateways, models } : st;
}

/** the «ретранслятор: …» status line (the vanilla remoteSection) */
export function relayStatusLine(r: RelayStatusInfo): string {
  let text = "ретранслятор: " + (r.enabled ? (r.connected ? "подключён" : "не подключён") : "выключен");
  if (r.since && r.connected) text += ", с " + fmtTime(r.since);
  if (r.url_masked) text += " (" + r.url_masked + ")";
  if (r.last_error) text += " — последняя ошибка: " + r.last_error;
  return text;
}

/** the QR failure texts (the vanilla QR_ERROR_RU map + fallback) */
const QR_ERROR_RU: Record<string, string> = {
  payload_too_large: "Данные слишком велики для QR-кода (максимум 271 байт)",
  no_canvas_context: "Canvas недоступен в этом браузере",
  no_monitor_token: "Токен монитора не настроен",
};

export function qrErrorText(err: unknown): string {
  const e = err as { code?: string; message?: string } | null | undefined;
  const code = e?.code ?? (typeof err === "string" ? err : undefined);
  if (code && QR_ERROR_RU[code]) return QR_ERROR_RU[code];
  return "Не удалось построить QR: " + (e?.message || String(err ?? ""));
}

/** the gateway test toast texts (the vanilla testGateway) */
export function gatewayTestText(id: string, r: { ok?: boolean; latency_ms?: number; error?: string } | null): string {
  if (r && r.ok) return "Шлюз " + id + ": ответ за " + fmtNum(r.latency_ms ?? null, 0) + " мс";
  return "Шлюз " + id + ": " + (r?.error || "ошибка проверки");
}
