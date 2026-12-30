// Models: compact starter list on the left; on the right the live engine log
// (stdout of the Strata process) — always for the model the engine runs now
// (or is currently loading), independent of clicks in the list. While a model
// loads (40–120 s on the real rig) the row shows a time-based progress
// indicator; readiness is detected by polling /api/state until
// engine.model_id matches the started model.

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ApiError,
  errorText,
  fetchModels,
  fetchState,
  fmtContext,
  startModel,
  stopModel,
  storageGet,
  storageRemove,
  storageSet,
  usePoll,
  useSSE,
  type ModelItem,
  type ModelsResponse,
  type StateSnapshot,
} from "../api";
import { Badge, Card, EmptyState } from "../components/ui";
import { LogView } from "../components/LogView";
import { ModelSettingsPanel } from "../components/ModelSettings";
import { useGuardedFetch } from "../components/useGuardedFetch";
import { getTheme } from "../theme";
import { t, tPlural, useLang } from "../i18n";
import {
  DEFAULT_PENDING_TIMEOUT_MS,
  pendingExpired,
  serverLoadingElapsedMs,
} from "./modelsLogic";

interface PendingStart {
  id: string;
  startedAt: number;
}

const LOAD_ESTIMATE_SEC = 90; // typical load time, for the progress bar

// a start in flight survives tab switches and page reloads: the pending state
// lives in localStorage, so coming back to the tab keeps showing the loading
// row and keeps the log on the model that is loading
const PENDING_KEY = "rigweb.pendingStart";
// hard staleness bound for a stored entry: anything older is dropped on
// load without a word (the soft timeout below reports instead)
const PENDING_MAX_AGE_MS = 30 * 60 * 1000;
// fallback for backends that do not publish engine.loading.ttl_sec. The
// server guard (engine.loading) is the primary truth: while it is active the
// local timer neither expires nor unlocks Start. A real load takes 40–120 s,
// so 5 min covers the slowest rig; the server TTL overrides it when present.
const PENDING_TIMEOUT_MS = DEFAULT_PENDING_TIMEOUT_MS;

function loadPending(): PendingStart | null {
  try {
    const p = JSON.parse(storageGet(PENDING_KEY) || "null");
    if (p && typeof p.id === "string" && typeof p.startedAt === "number" &&
        Date.now() - p.startedAt < PENDING_MAX_AGE_MS) {
      return p;
    }
  } catch {
    /* corrupted entry — treat as nothing pending */
  }
  return null;
}

// speed chip coloring: red at ≤20 tok/s, green at ≥120 tok/s, the hue ramps
// through amber/yellow between them (no muddy RGB lerp)
const SPEED_RED = 20;
const SPEED_GREEN = 120;

function speedColor(tps: number): string {
  const t = Math.min(1, Math.max(0, (tps - SPEED_RED) / (SPEED_GREEN - SPEED_RED)));
  const h = Math.round(t * 120);
  // the pill sits on var(--bg-soft): bright high-lightness hues pop on the
  // near-black dark pill but wash out on the light theme's pale one, so the
  // light theme trades lightness for contrast (same red->green hue family)
  return getTheme() === "light" ? `hsl(${h}, 70%, 30%)` : `hsl(${h}, 80%, 62%)`;
}

function errText(e: unknown): string {
  if (e instanceof ApiError) {
    if (e.status === 409) {
      // the backend names the real conflict (which model is loading, whose
      // stop is in flight, «already running»); the generic line only stands
      // in when the body carried no detail (errorText then falls back to
      // «HTTP 409»)
      const detail = errorText(e);
      return detail && detail !== `HTTP ${e.status}`
        ? t("models.conflict", { detail })
        : t("models.conflictGeneric");
    }
    if (e.status === 404) return t("models.notFound");
  }
  return errorText(e);
}

function groupLabel(family: string): string {
  return family.charAt(0).toUpperCase() + family.slice(1);
}

// the grouping key for a model without a family: a stable internal token,
// never a display word — the old code grouped under a Russian literal, which
// broke the group title once the UI changed language. Only the display is
// translated (groupTitle below).
const OTHER_FAMILY = "__other";

/** the group heading: the internal «other» token resolves through the
 *  dictionary, a real family id keeps its own capitalisation */
function groupTitle(family: string): string {
  return family === OTHER_FAMILY ? t("models.groupOther") : groupLabel(family);
}

// a gear for the per-model settings form (GPU roles, context, slots…)
const GEAR_ICON = (
  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
    <circle cx="12" cy="12" r="3" />
    <path d="M19.4 15a1.7 1.7 0 0 0 .3 1.9l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.9-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1-1.5 1.7 1.7 0 0 0-1.9.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.9 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.5-1 1.7 1.7 0 0 0-.3-1.9l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.9.3 1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.9-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.9 1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1z" />
  </svg>
);

export function Models({ snapshot }: { snapshot: StateSnapshot | null }) {
  // language subscription: every label below resolves t() at render time
  useLang();
  const [models, setModels] = useState<ModelsResponse | null>(null);
  const [listError, setListError] = useState<string | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [settingsId, setSettingsId] = useState<string | null>(null);
  const [pending, setPending] = useState<PendingStart | null>(loadPending);
  const [now, setNow] = useState(() => Date.now());
  const pendingRef = useRef<PendingStart | null>(null);
  pendingRef.current = pending;
  /* the daemon's own load guard — the server-side truth about what is
     loading: it survives the cancel button (which clears only the tab-local
     wait) and shows in a tab that never saw the start. The id is a separate
     primitive so the tick effect does not re-run on every snapshot */
  const serverLoading = snapshot?.strata?.engine?.loading ?? null;
  const serverLoadingId = serverLoading?.model_id ?? null;
  // delayed /api/models refresh past the backend's ~3 s list cache
  const reloadDelay = useRef(0);
  useEffect(() => () => window.clearTimeout(reloadDelay.current), []);

  // fetchModels with abort + sequence: a slow older answer must not replace
  // a newer list (and must not touch state after unmount) — the shared guard
  // in abortPrevious mode: a reload after an action supersedes the one in
  // flight and cancels it
  const { load: reload } = useGuardedFetch((signal, isCurrent) => {
    return fetchModels({ signal })
      .then((m) => {
        if (!isCurrent()) return;
        setModels(m);
        setListError(null);
      })
      .catch((e) => {
        if (!isCurrent()) return;
        setListError(errText(e));
      });
  }, { abortPrevious: true });

  // rough journal-derived figures per model: the rolling speed window (last
  // 1000 uses) with its size; the cost lives in the Stats tab. The backend
  // rides the same speeds on /api/models itself; a backend without the field
  // leaves the map empty and the chips silent — degradation without an error
  const usage = useMemo(() => {
    const next: Record<string, { tps: number; tps_stream: number; requests: number; solo: number; multi: number }> = {};
    for (const sp of models?.speeds ?? []) {
      const key = sp.model_raw ?? sp.model;
      next[key] = { tps: sp.tps, tps_stream: sp.tps_stream, requests: sp.requests, solo: sp.solo_requests, multi: sp.multi_requests };
    }
    return next;
  }, [models]);

  // the model list doubles as the periodic speed refresh: reload() runs on
  // mount and every 30 s after the previous answer settled, so the chips
  // never age past ~30 s without a second request. Actions and the SSE
  // "models" event still reload on demand through the same guard
  usePoll(() => reload(), 30000);

  // backend announces model-list changes over SSE ("models" event)
  const modelsEv = useSSE<ModelsResponse>("/api/events", { event: "models" });
  // points.length freezes once the ring is full; frameSeq counts every
  // models event, so a change after the buffer filled still reloads
  const evSeq = modelsEv.frameSeq;
  useEffect(() => {
    if (evSeq > 0) reload();
  }, [evSeq, reload]);

  // tick the elapsed-time indicator while a model loads — the local wait or
  // the server-side guard alike (a cancelled or second-tab load still ticks)
  useEffect(() => {
    if (!pending && !serverLoadingId) return;
    setNow(Date.now());
    const tid = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(tid);
  }, [pending, serverLoadingId]);

  const finishPending = useCallback(
    (id: string) => {
      if (pendingRef.current?.id !== id) return;
      storageRemove(PENDING_KEY);
      setPending(null);
      setNotice(t("models.loadedReady", { id }));
      reload();
      // /api/models is cached ~3 s on the backend: the first reload can
      // still name the previous model as current, so refresh again past the
      // cache window (the SSE snapshot has already flipped by then)
      window.clearTimeout(reloadDelay.current);
      reloadDelay.current = window.setTimeout(() => reload(), 4000);
    },
    [reload],
  );

  // give up on a start the engine never reported: unlock the buttons with a
  // visible warning instead of holding them for PENDING_MAX_AGE_MS. Only
  // reached when the server guard is not active (pendingExpired).
  const expirePending = useCallback((id: string) => {
    const current = pendingRef.current;
    if (current?.id !== id) return;
    // report the actual wait, not the timeout that happened to be in force:
    // a server guard may have kept the load alive well past the local TTL
    const waitedMs = Math.max(0, Date.now() - current.startedAt);
    storageRemove(PENDING_KEY);
    setPending(null);
    const secs = Math.max(1, Math.round(waitedMs / 1000));
    const waited = secs >= 60 && secs % 60 === 0
      ? `${secs / 60} ${t("unit.min")}`
      : `${secs} ${t("unit.s")}`;
    setActionError(t("models.timeout", { id, waited }));
  }, []);

  // manual unlock: forget the pending start; the starter on the rig keeps
  // running either way — the button only stops this tab from waiting
  const cancelPending = useCallback(() => {
    if (pendingRef.current == null) return;
    storageRemove(PENDING_KEY);
    setPending(null);
    setNotice(t("models.waitCancelled"));
  }, []);

  // poll /api/state while a start is in flight (contract: readiness via
  // engine.model_id)
  usePoll(async (signal, isCurrent) => {
    if (!pending) return;
    // the freshest guard wins; the SSE snapshot is only a fallback when the
    // direct poll failed (it may be stale, but it still knows about a load
    // the server is actively guarding)
    let loading = serverLoading;
    try {
      const st = await fetchState({ signal });
      if (!isCurrent()) return;
      const eng = st.strata?.engine;
      loading = eng?.loading ?? null;
      if (eng?.up && eng.model_id === pending.id) {
        finishPending(pending.id);
        return;
      }
    } catch {
      /* not ready yet — keep polling */
    }
    if (!isCurrent()) return;
    // The server guard is authoritative: pendingExpired() is false while it
    // protects this model, so no false error and no Start unlock. Without a
    // guard, engine.loading.ttl_sec (or the legacy 5-minute fallback) bounds
    // the local wait.
    if (pendingExpired(pending, loading, Date.now(), PENDING_TIMEOUT_MS)) {
      expirePending(pending.id);
    }
  }, 2000, { enabled: pending != null });

  // the live SSE snapshot can reveal readiness even faster
  useEffect(() => {
    const eng = snapshot?.strata?.engine;
    if (pending && eng?.up && eng.model_id === pending.id) finishPending(pending.id);
  }, [snapshot, pending, finishPending]);

  const onStart = async (m: ModelItem) => {
    setActionError(null);
    setNotice(null);
    try {
      await startModel(m.id);
      const p = { id: m.id, startedAt: Date.now() };
      storageSet(PENDING_KEY, JSON.stringify(p));
      setPending(p);
    } catch (e) {
      setActionError(errText(e));
    }
  };

  const onStop = async (m: ModelItem) => {
    setActionError(null);
    setNotice(null);
    try {
      await stopModel(m.id);
      storageRemove(PENDING_KEY);
      setPending(null);
      setNotice(t("models.stopped", { id: m.id }));
      reload();
    } catch (e) {
      setActionError(errText(e));
    }
  };

  // the SSE engine snapshot is the live truth; /api/models.current is always
  // a string and reads "" (not null) when the engine is down or in fake mode
  // — an empty string means "no current model" here
  const engineUp = snapshot?.strata?.engine?.up ?? false;
  const engineKnown = snapshot?.strata?.engine?.known;
  const currentId = (engineUp && snapshot?.strata?.engine?.model_id) || models?.current || null;

  // the engine serves a model whose starter is not in the list (deleted from
  // the rig): start/stop over the API would 404 for it, so the UI says so
  // instead of silently dropping the current id. Suppressed while the list
  // is degraded (models.error): the directory was NOT read, so «the starter
  // is missing from it» cannot be claimed
  const orphanCurrent =
    currentId != null && models != null && models.error == null
    && !models.items.some((m) => m.id === currentId);

  // usage by journal model id: the journal records what the engine reports as
  // its model_id; the list ids (m.name) match it in practice, with a suffix
  // fallback for renamed starters. The fallback only on a UNIQUE match:
  // «qwen4-35b» and «big-qwen4-35b» both end with the first name, and the
  // first key found would attribute one model's ledger to the other
  const usageFor = (m: ModelItem) => {
    const direct = usage[m.name] ?? usage[m.id];
    if (direct !== undefined) return direct;
    const suffix = Object.entries(usage).filter(
      ([k]) => m.name && k.endsWith(m.name),
    );
    return suffix.length === 1 ? suffix[0][1] : undefined;
  };

  // the log always shows the engine's model — or the one being started, so
  // the load progress is visible there too; clicks in the list do not move
  // it. The daemon's guard comes first (server-side truth), then this tab's
  // optimistic pending, then what the engine serves
  const logModelId = serverLoadingId ?? pending?.id ?? currentId ?? null;

  // family groups over the backend order (slots asc, ties by context asc):
  // the Map seats each family at its first occurrence, so a family never
  // fragments even when its models interleave with others in the sort
  const groups = useMemo(() => {
    const map = new Map<string, ModelItem[]>();
    for (const m of models?.items ?? []) {
      const f = m.family || OTHER_FAMILY;
      const arr = map.get(f);
      if (arr) arr.push(m);
      else map.set(f, [m]);
    }
    return Array.from(map, ([family, items]) => ({ family, items }));
  }, [models]);

  return (
    <div className="models">
      {(actionError || listError) && (
        <div className="alert alert-err">
          {actionError ?? listError}
          {actionError && listError ? ` · ${t("models.listLabel")}: ${listError}` : ""}
        </div>
      )}
      {notice && <div className="alert alert-ok">{notice}</div>}

      {orphanCurrent && (
        <div className="alert alert-err">
          {t("models.orphanCurrent", { id: currentId })}
        </div>
      )}

      <div className="models-split">
        <Card
          title={t("models.title")}
          badge={
            snapshot == null ? (
              <Badge tone="dim">{t("status.connecting")}</Badge>
            ) : serverLoading && !engineUp ? (
              /* the engine is down and the daemon is booting a model: the
                 badge names what is loading */
              <Badge tone="warn">{t("models.loadingBadge", { id: serverLoading.model_id })}</Badge>
            ) : engineKnown === false ? (
              <Badge tone="warn">{t("status.engineNoResponse")}</Badge>
            ) : engineUp ? (
              <Badge tone="accent">{currentId ?? "—"}</Badge>
            ) : (
              <Badge tone="warn">{t("status.engineStopped")}</Badge>
            )
          }
        >
          {!models && !listError && <div className="muted">{t("models.listLoading")}</div>}
          {/* three distinct states of the list, each with its own text:
              (a) the request itself never answered (listError), (b) the
              backend answered 200 but could not read the starter directory
              (the `error` marker; the reason rides in as-is, english),
              (c) the directory was read and genuinely holds no starters */}
          {!models && listError && (
            <EmptyState
              title={t("models.listUnavailable")}
              hint={t("models.listUnavailableHint")}
            />
          )}
          {models?.error != null && (
            <EmptyState
              title={t("models.listNotRead")}
              hint={
                <>
                  {t("models.backendErrPrefix")} <span className="mono">{models.error}</span>{" "}
                  {t("models.backendErrSuffix")}
                </>
              }
            />
          )}
          {models && models.error == null && models.items.length === 0 && (
            <EmptyState title={t("models.listEmpty")} hint={t("models.listEmptyHint")} />
          )}
          {models && models.items.length > 0 && (
            <div className="model-list">
              {groups.map((g) => (
                <div key={g.family} className="model-group">
                  <div className="group-head">
                    <span className="group-title">{groupTitle(g.family)}</span>
                    <span className="group-count">{g.items.length}</span>
                  </div>
                  {g.items.map((m) => {
                    const isCurrent = currentId === m.id;
                    const isPending = pending?.id === m.id;
                    /* the row is loading if this tab waits for it (pending)
                       or the daemon guards it (serverLoading) — after the
                       cancel button only the latter remains, and the row must
                       not drop its timer and Stop button */
                    const isServerLoading = serverLoading?.model_id === m.id;
                    const isLoading = isPending || isServerLoading;
                    // the server guard is measured on the server's clock: the SSE
                    // frame carries snapshot.ts, so a skewed browser clock
                    // cannot inflate/deflate the elapsed time. The local
                    // pending timer is only the pre-guard/optimistic fallback.
                    const elapsedMs = isServerLoading && serverLoading
                      ? serverLoadingElapsedMs(serverLoading, snapshot?.ts, Date.now())
                      : isPending
                        ? now - pending.startedAt
                        : 0;
                    const elapsed = Math.max(0, Math.round(elapsedMs / 1000));
                    const pct = isLoading ? Math.min(96, Math.round((elapsed / LOAD_ESTIMATE_SEC) * 100)) : 0;
                    const overloaded = isLoading && elapsed > 240;
                    const u = usageFor(m);
                    // a model that runs one stream at a time has no path to
                    // speak of: every use is the single-stream path, so the
                    // GEN pill carries no separate path label — just the window.
                    const multiStream = (m.parallel ?? 0) > 1;
                    return (
                      <div
                        key={m.id}
                        className="model-row"
                        data-tip={`${m.starter} · ${m.config}`}
                      >
                        <span className={`model-dot${isLoading ? " warn" : isCurrent || m.running ? " ok" : ""}`} />
                        <div className="model-main">
                          <span className="model-id mono">{m.name}</span>
                          <div className="model-sub">
                            {isLoading ? (
                              <span className={`load-text${overloaded ? " warn" : ""}`}>
                                {elapsed} {t("unit.s")}{overloaded ? ` (${t("models.overloaded")})` : ""}
                              </span>
                            ) : (
                              <span className="model-meta mono">
                                {fmtContext(m.context)}
                                {m.parallel > 0 && ` · ${tPlural("models.slotsMeta", m.parallel, { n: m.parallel })}`}
                              </span>
                            )}
                            {!isLoading && u && (u.tps > 0 || u.tps_stream > 0) && (
                              <>
                                {u.tps_stream > 0 && (
                                  <span
                                    className="model-usage mono"
                                    data-tip={multiStream
                                      ? t("models.tipGenStream", { n: u.solo })
                                      : t("models.tipWindow", { n: u.solo })}
                                    style={{ color: speedColor(u.tps_stream), borderColor: speedColor(u.tps_stream) }}
                                  >
                                    {u.tps_stream.toFixed(0)} t/s
                                  </span>
                                )}
                                {u.tps > 0 && (
                                  <span
                                    className="model-usage mono"
                                    data-tip={t("models.tipMt", { n: u.multi })}
                                    style={{ color: speedColor(u.tps), borderColor: speedColor(u.tps) }}
                                  >
                                    {u.tps.toFixed(0)} t/s
                                  </span>
                                )}
                              </>
                            )}
                          </div>
                        </div>
                        <button
                          type="button"
                          className="btn btn-sm btn-icon"
                          data-tip={t("models.settingsTip")}
                          aria-label={t("models.settingsAria", { id: m.id })}
                          onClick={() => setSettingsId(m.id)}
                        >
                          {GEAR_ICON}
                        </button>
                        {isCurrent || m.running ? (
                          /* never disabled by a pending start: stopping the
                             running model while another loads is the way out
                             of a stuck wait */
                          <button
                            type="button"
                            className="btn btn-sm btn-danger"
                            onClick={() => void onStop(m)}
                          >
                            {t("models.stop")}
                          </button>
                        ) : isLoading ? (
                          <>
                            {isPending && (
                              <button
                                type="button"
                                className="btn btn-sm"
                                data-tip={t("models.cancelTip")}
                                onClick={cancelPending}
                              >
                                {t("models.cancel")}
                              </button>
                            )}
                            {/* the backend allows stop while loading (the
                                built-in rigstop stops whatever answers on the
                                engine port) — the only way to interrupt a
                                stuck load. Driven by the server-side guard
                                too, so it survives the cancel button and shows
                                in a second tab. */}
                            <button
                              type="button"
                              className="btn btn-sm btn-danger"
                              data-tip={t("models.stopLoadingTip")}
                              onClick={() => void onStop(m)}
                            >
                              {t("models.stop")}
                            </button>
                          </>
                        ) : (
                          <button
                            type="button"
                            className="btn btn-sm btn-primary"
                            disabled={pending !== null || serverLoadingId != null}
                            onClick={() => void onStart(m)}
                          >
                            {t("models.start")}
                          </button>
                        )}
                        {isLoading && (
                          <div className="progress model-progress">
                            <i style={{ width: `${pct}%` }} />
                          </div>
                        )}
                      </div>
                    );
                  })}
                </div>
              ))}
            </div>
          )}
        </Card>

        <Card
          title={t("models.logTitle")}
          badge={logModelId ? <Badge tone="info">{logModelId}</Badge> : undefined}
          className="log-card"
        >
          {/* the lamp reads "engine process running" while the starter behind
              the log is alive: this tab's pending start, the daemon's load
              guard (a load started in another tab streams its log here too),
              or the running engine */}
          <LogView modelId={logModelId} running={pending !== null || serverLoadingId != null || engineUp} />
        </Card>
      </div>

      {settingsId && (
        <ModelSettingsPanel
          modelId={settingsId}
          onClose={() => setSettingsId(null)}
          onSaved={(id) => {
            setNotice(t("models.settingsSaved", { id }));
            reload();
          }}
        />
      )}
    </div>
  );
}
