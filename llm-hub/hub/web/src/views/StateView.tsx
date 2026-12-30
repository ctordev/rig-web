// The state view (vanilla state.html + the pageState controller): the four
// live tables (gateways, models, routes, switches) plus the server runtime
// metrics. Both stream events trigger a DEBOUNCED (250 ms) refetch of
// /api/status — the vanilla refresh() timer.

import { useCallback, useEffect, useRef, useState } from "react";
import { ApiError, getStatus } from "../api/client";
import type { StatusResponse } from "../api/types";
import { fmtBytes, fmtInt, fmtNum, fmtTime, statusText, sseStateText } from "../format";
import { gatewayFlags } from "../logic";
import { connect, type SseState } from "../sse";
import { TopBar } from "../components/TopBar";
import { toastErr } from "../components/Toasts";

const REFRESH_DEBOUNCE_MS = 250;

function statusBadgeClass(s: string): string {
  if (s === "up") return "badge badge-ok";
  if (s === "degraded") return "badge badge-warn";
  return "badge badge-err";
}

export function StateView() {
  const [status, setStatus] = useState<StatusResponse | null>(null);
  const [sseState, setSseState] = useState<SseState>("connecting");
  const refreshTimer = useRef(0);

  const fetchStatus = useCallback(() => {
    getStatus()
      .then(setStatus)
      .catch((err) => {
        if (!(err instanceof ApiError) || err.status !== 401) toastErr(err);
      });
  }, []);

  // the vanilla debounce: every event resets the 250 ms timer
  const refresh = useCallback(() => {
    window.clearTimeout(refreshTimer.current);
    refreshTimer.current = window.setTimeout(fetchStatus, REFRESH_DEBOUNCE_MS);
  }, [fetchStatus]);

  useEffect(() => {
    const conn = connect("/api/events", {
      onState: setSseState,
      onEvent: (name) => {
        if (name === "status" || name === "point") refresh();
      },
    });
    fetchStatus();
    return () => {
      conn.close();
      window.clearTimeout(refreshTimer.current);
    };
  }, [refresh, fetchStatus]);

  const gateways = status?.gateways ?? [];
  const models = status?.models ?? [];
  const routes = status?.routes ?? [];
  const switches = status?.switches ?? [];
  const rt = status?.runtime;

  return (
    <>
      <TopBar page="/state" />
      <main className="main">
        <div className="page-head">
          <h1>Состояние</h1>
          <div className="controls">
            <span
              className={"pill" + (sseState === "live" ? " live" : sseState === "closed" || sseState === "reconnecting" ? " broken" : "")}
              title="Состояние потока событий"
            >
              {sseStateText(sseState)}
            </span>
          </div>
        </div>

        <section>
          <h2>Шлюзы</h2>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Идентификатор</th>
                  <th>Название</th>
                  <th>Тип</th>
                  <th>Статус</th>
                  <th className="num">В работе</th>
                  <th className="num">Ток/с</th>
                  <th className="num">TTFT, мс</th>
                  <th>Признаки</th>
                </tr>
              </thead>
              <tbody>
                {gateways.map((g) => (
                  <tr key={g.id}>
                    <td>{g.id}</td>
                    <td>{g.name}</td>
                    <td>{g.kind}</td>
                    <td>
                      <span className={statusBadgeClass(g.status)}>{statusText(g.status)}</span>
                    </td>
                    <td className="num">{fmtInt(g.inflight)}</td>
                    <td className="num">{fmtNum(g.tok_s, 1)}</td>
                    <td className="num">{fmtNum(g.ttft_ms, 0)}</td>
                    <td>{gatewayFlags(g).join(", ") || "—"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {status !== null && gateways.length === 0 && <p className="empty">Нет данных</p>}
        </section>

        <section>
          <h2>Модели</h2>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Идентификатор</th>
                  <th>Шлюз</th>
                  <th>Статус</th>
                  <th className="num">В работе</th>
                  <th className="num">Активные сессии</th>
                  <th className="num">Ток/с (агрегат)</th>
                </tr>
              </thead>
              <tbody>
                {models.map((m) => (
                  <tr key={m.id}>
                    <td>{m.id}</td>
                    <td>{m.gateway}</td>
                    <td>
                      <span className={statusBadgeClass(m.status)}>{statusText(m.status)}</span>
                    </td>
                    <td className="num">{fmtInt(m.inflight)}</td>
                    <td className="num">{fmtInt(m.active_sessions)}</td>
                    <td className="num">{fmtNum(m.tok_s_agg, 1)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {status !== null && models.length === 0 && <p className="empty">Нет данных</p>}
        </section>

        <section>
          <h2>Маршруты</h2>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Псевдоним</th>
                  <th>Шлюз</th>
                  <th>Модель</th>
                  <th>Причина</th>
                </tr>
              </thead>
              <tbody>
                {routes.map((r, i) => (
                  <tr key={i}>
                    <td>{r.alias}</td>
                    <td>{r.gateway}</td>
                    <td>{r.model}</td>
                    <td>{r.reason || "—"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {status !== null && routes.length === 0 && <p className="empty">Нет данных</p>}
        </section>

        <section>
          <h2>Переключения маршрутов</h2>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Время</th>
                  <th>Псевдоним</th>
                  <th>Откуда</th>
                  <th>Куда</th>
                  <th>Причина</th>
                </tr>
              </thead>
              <tbody>
                {switches.map((s, i) => (
                  <tr key={i}>
                    <td>{fmtTime(s.ts)}</td>
                    <td>{s.alias}</td>
                    <td>{s.from}</td>
                    <td>{s.to}</td>
                    <td>{s.reason || "—"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {status !== null && switches.length === 0 && <p className="empty">Нет данных</p>}
        </section>

        <section>
          <h2>Сервер</h2>
          <div className="cards">
            <div className="metric">
              <div className="k">горутины</div>
              <div className="v">{fmtInt(rt?.goroutines)}</div>
            </div>
            <div className="metric">
              <div className="k">куча</div>
              <div className="v">{fmtBytes(rt?.heap_bytes)}</div>
            </div>
            <div className="metric">
              <div className="k">пауза GC, мс (сред.)</div>
              <div className="v">{fmtNum(rt?.gc_pause_ms_avg, 2)}</div>
            </div>
            <div className="metric">
              <div className="k">оверхед хаба, мс p50</div>
              <div className="v">{fmtNum(rt?.hub_overhead_ms_p50, 2)}</div>
            </div>
            <div className="metric">
              <div className="k">оверхед хаба, мс p99</div>
              <div className="v">{fmtNum(rt?.hub_overhead_ms_p99, 2)}</div>
            </div>
          </div>
        </section>
      </main>
    </>
  );
}
