// Pure view logic: the transformations the views apply to API payloads and
// form state, extracted so the node:test suite exercises the real code
// (no DOM, no network). Every function here mirrors a vanilla app.js
// behaviour one-to-one (plan §12.1 parity).

import type { GatewayStatus, ModelStatus, Point, RelayStatusInfo, StatusResponse } from "./api/types";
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
  v: number;
}

/** append one point with the vanilla ring rules (charts.js appendPoint):
 *  points arrive in order — a t that does not advance is dropped; the ring
 *  is trimmed to the window plus a margin (edge - windowS*2 - 30 s), always
 *  keeping at least two samples. `edge` is the viewport frontier (data
 *  seconds); mutates and returns `arr`. */
export function appendSample(arr: Sample[], t: number, v: number, edge: number, windowS: number): Sample[] {
  const last = arr.length ? arr[arr.length - 1] : null;
  if (last && t <= last.t) return arr; // points arrive in order
  arr.push({ t, v });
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
      arr.push({ t: p.ts, v: m.tok_s_agg });
    }
  }
  return series;
}

/** the gateway editor's request body (the vanilla readForm): the optional
 *  knobs are omitted when empty, the integer knobs are rounded. When
 *  `editing` is set the id is dropped (the PUT path value wins). */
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
  return body;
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
