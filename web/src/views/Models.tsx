// Models: list of run-*.sh starters with start/stop buttons. While a model
// loads (40–120 s on the real rig) the row shows a time-based progress
// indicator; readiness is detected by polling /api/state until
// engine.model_id matches the started model.

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ApiError,
  fetchModels,
  fetchState,
  fmtContext,
  startModel,
  stopModel,
  useSSE,
  type ModelItem,
  type ModelsResponse,
  type StateSnapshot,
} from "../api";
import { Badge, Card, EmptyState } from "../components/ui";

interface PendingStart {
  id: string;
  startedAt: number;
}

const LOAD_ESTIMATE_SEC = 90; // typical load time, for the progress bar

function errText(e: unknown): string {
  if (e instanceof ApiError) {
    if (e.status === 409) return "конфликт: модель уже запущена или не запущена";
    if (e.status === 404) return "модель не найдена на риге";
    return e.message;
  }
  return e instanceof Error ? e.message : String(e);
}

function groupLabel(family: string): string {
  return family.charAt(0).toUpperCase() + family.slice(1);
}

export function Models({ snapshot }: { snapshot: StateSnapshot | null }) {
  const [models, setModels] = useState<ModelsResponse | null>(null);
  const [listError, setListError] = useState<string | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [pending, setPending] = useState<PendingStart | null>(null);
  const [now, setNow] = useState(() => Date.now());
  const pendingRef = useRef<PendingStart | null>(null);
  pendingRef.current = pending;

  const reload = useCallback(() => {
    fetchModels()
      .then((m) => {
        setModels(m);
        setListError(null);
      })
      .catch((e) => setListError(errText(e)));
  }, []);

  useEffect(() => {
    reload();
  }, [reload]);

  // backend announces model-list changes over SSE ("models" event)
  const modelsEv = useSSE<ModelsResponse>("/api/events", { event: "models" });
  const evCount = modelsEv.points.length;
  useEffect(() => {
    if (evCount > 0) reload();
  }, [evCount, reload]);

  // tick the elapsed-time indicator while a model loads
  useEffect(() => {
    if (!pending) return;
    setNow(Date.now());
    const t = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(t);
  }, [pending]);

  const finishPending = useCallback(
    (id: string) => {
      if (pendingRef.current?.id !== id) return;
      setPending(null);
      setNotice(`модель «${id}» загружена и готова`);
      reload();
    },
    [reload],
  );

  // poll /api/state while a start is in flight (contract: readiness via engine.model_id)
  useEffect(() => {
    if (!pending) return;
    let stop = false;
    const poll = async () => {
      try {
        const st = await fetchState();
        if (stop) return;
        const eng = st.strata?.engine;
        if (eng?.up && eng.model_id === pending.id) finishPending(pending.id);
      } catch {
        /* not ready yet — keep polling */
      }
    };
    poll();
    const t = window.setInterval(poll, 2000);
    return () => {
      stop = true;
      window.clearInterval(t);
    };
  }, [pending, finishPending]);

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
      setPending({ id: m.id, startedAt: Date.now() });
    } catch (e) {
      setActionError(errText(e));
    }
  };

  const onStop = async (m: ModelItem) => {
    setActionError(null);
    setNotice(null);
    try {
      await stopModel(m.id);
      setNotice(`модель «${m.id}» остановлена`);
      reload();
    } catch (e) {
      setActionError(errText(e));
    }
  };

  const currentId = models?.current ?? snapshot?.strata?.engine?.model_id ?? null;
  const engineUp = snapshot?.strata?.engine?.up ?? false;

  // family groups, keeping the backend order (family, then context desc)
  const groups = useMemo(() => {
    const map = new Map<string, ModelItem[]>();
    for (const m of models?.items ?? []) {
      const f = m.family || "другое";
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
          {actionError && listError ? ` · список: ${listError}` : ""}
        </div>
      )}
      {notice && <div className="alert alert-ok">{notice}</div>}

      <Card
        title="Модели"
        badge={
          engineUp ? (
            <Badge tone="ok">движок: {snapshot?.strata?.engine?.model_id ?? currentId ?? "—"}</Badge>
          ) : (
            <Badge tone="warn">движок остановлен</Badge>
          )
        }
      >
        {!models && !listError && <div className="muted">загрузка списка…</div>}
        {models && models.items.length === 0 && (
          <EmptyState title="Список моделей пуст" hint="backend не нашёл стартеры run-*.sh" />
        )}
        {models && models.items.length > 0 && (
          <div className="table-wrap">
            <table className="table models-table">
              <thead>
                <tr>
                  <th>модель</th>
                  <th>контекст</th>
                  <th>слоты</th>
                  <th>статус</th>
                  <th className="actions-col">действие</th>
                </tr>
              </thead>
              {groups.map((g) => (
                <tbody key={g.family}>
                  <tr className="group-row">
                    <td colSpan={5}>
                      <span className="group-title">{groupLabel(g.family)}</span>
                      <span className="group-count">{g.items.length}</span>
                    </td>
                  </tr>
                  {g.items.map((m) => {
                    const isCurrent = currentId === m.id;
                    const isPending = pending?.id === m.id;
                    const elapsed = isPending ? Math.max(0, Math.round((now - pending.startedAt) / 1000)) : 0;
                    const pct = isPending ? Math.min(96, Math.round((elapsed / LOAD_ESTIMATE_SEC) * 100)) : 0;
                    const overloaded = elapsed > 240;
                    return (
                      <tr key={m.id} className={isCurrent ? "row-current" : ""}>
                        <td>
                          <div className="model-name">
                            {m.name}
                            {isCurrent && <Badge tone="accent">текущая</Badge>}
                          </div>
                          <div className="model-sub mono">
                            {m.starter} · {m.config}
                          </div>
                          {isPending && (
                            <div className="load-progress">
                              <div className="progress">
                                <i style={{ width: `${pct}%` }} />
                              </div>
                              <div className={`load-text${overloaded ? " warn" : ""}`}>
                                загружается… {elapsed} с
                                {overloaded ? " (затянулось — см. лог на риге)" : ""}
                              </div>
                            </div>
                          )}
                        </td>
                        <td className="mono">{fmtContext(m.context)}</td>
                        <td className="mono">{m.parallel}</td>
                        <td>
                          {isPending ? (
                            <Badge tone="warn">загружается</Badge>
                          ) : isCurrent || m.running ? (
                            <Badge tone="ok">loaded</Badge>
                          ) : (
                            <Badge tone="dim">stopped</Badge>
                          )}
                        </td>
                        <td className="actions-col">
                          {isCurrent || m.running ? (
                            <button
                              type="button"
                              className="btn btn-danger"
                              disabled={pending !== null}
                              onClick={() => onStop(m)}
                            >
                              Остановить
                            </button>
                          ) : (
                            <button
                              type="button"
                              className="btn btn-primary"
                              disabled={pending !== null}
                              onClick={() => onStart(m)}
                            >
                              Запустить
                            </button>
                          )}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              ))}
            </table>
          </div>
        )}
        <div className="hint">
          на риге одновременно работает одна модель: запуск новой модели сам останавливает текущую
        </div>
      </Card>
    </div>
  );
}
