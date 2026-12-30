// The dashboard view (vanilla dashboard.html + the pageDashboard controller):
// gateway and model cards, the per-model speed charts (plan §12.2 pipeline,
// cap 8 blocks), the chart-window select and the SSE pill. Live updates:
// `point` patches the card numbers and appends chart samples, `status`
// refetches the snapshot, every (re)open re-seeds the history (B.17).

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ApiError, getStatus, getHistory } from "../api/client";
import type { Point, StatusResponse } from "../api/types";
import { fmtInt, fmtNum, statusText, sseStateText } from "../format";
import { appendSample, applyPointToStatus, buildModelSeries, type Sample } from "../logic";
import { connect, type SseState } from "../sse";
import { Chart } from "../components/Chart";
import { TopBar } from "../components/TopBar";
import { toastErr } from "../components/Toasts";

/** the canonical series palette (tokens.css): the chart slots cycle through
 *  it exactly like the vanilla palette slots (seriesIndex) */
const PALETTE = ["var(--blue)", "var(--cyan)", "var(--violet)", "var(--pink)"];

/** the vanilla CHART_CAP: at most eight model charts on the page */
const CHART_CAP = 8;

const WINDOWS: Array<{ value: number; label: string }> = [
  { value: 60, label: "1 мин" },
  { value: 300, label: "5 мин" },
  { value: 900, label: "15 мин" },
];

function statusBadgeClass(s: string): string {
  if (s === "up") return "badge badge-ok";
  if (s === "degraded") return "badge badge-warn";
  return "badge badge-err"; // down + misconfigured read as errors (vanilla)
}

export function DashboardView() {
  const [status, setStatus] = useState<StatusResponse | null>(null);
  const [winS, setWinS] = useState(300);
  const [sseState, setSseState] = useState<SseState>("connecting");
  // the chart rings live in refs (mutable, trimmed on append); `rev` bumps
  // so the render reads the fresh buffers
  const seriesRef = useRef(new Map<string, Sample[]>());
  const orderRef = useRef<string[]>([]);
  const [rev, setRev] = useState(0);
  const winRef = useRef(winS);
  winRef.current = winS;

  const bump = useCallback(() => setRev((r) => r + 1), []);

  /** reserve a chart slot for a model id (the vanilla ensureChart + cap) */
  const ensureSlot = useCallback((id: string): boolean => {
    if (seriesRef.current.has(id)) return true;
    if (orderRef.current.length >= CHART_CAP) return false;
    orderRef.current.push(id);
    seriesRef.current.set(id, []);
    return true;
  }, []);

  const seedHistory = useCallback(() => {
    getHistory(winRef.current)
      .then((points) => {
        const series = buildModelSeries(points);
        for (const [id, samples] of series) {
          ensureSlot(id);
          seriesRef.current.set(id, samples);
        }
        bump();
      })
      .catch((err) => {
        if (!(err instanceof ApiError) || err.status !== 401) toastErr(err);
      });
  }, [bump, ensureSlot]);

  const refreshStatus = useCallback(() => {
    getStatus()
      .then(setStatus)
      .catch((err) => {
        if (!(err instanceof ApiError) || err.status !== 401) toastErr(err);
      });
  }, []);

  const applyPoint = useCallback(
    (pt: Point) => {
      setStatus((st) => (st ? applyPointToStatus(st, pt) : st));
      const edge = pt.ts;
      for (const m of pt.models ?? []) {
        if (!ensureSlot(m.id)) continue;
        const arr = seriesRef.current.get(m.id);
        if (arr) appendSample(arr, pt.ts, m.tok_s_agg, edge, winRef.current);
      }
      bump();
    },
    [bump, ensureSlot],
  );

  // the event stream: one connection for the page lifetime (the vanilla
  // pageDashboard wiring); the handlers read refs, so it never re-subscribes
  useEffect(() => {
    const conn = connect("/api/events", {
      onState: setSseState,
      onOpen: seedHistory, // B.17: re-seed from the history on every (re)connect
      onEvent: (name, data) => {
        if (name === "point") applyPoint(data as Point);
        else if (name === "status") refreshStatus();
      },
    });
    return () => conn.close();
  }, [applyPoint, refreshStatus, seedHistory]);

  // first paint: the snapshot (the charts seed via the SSE onOpen)
  useEffect(() => {
    refreshStatus();
  }, [refreshStatus]);

  function onWindowChange(value: string) {
    const next = parseInt(value, 10) || 300;
    setWinS(next);
    winRef.current = next;
    seedHistory(); // the vanilla change handler re-seeds every chart
  }

  // chart buffers: recomputed only when a ring bumps (the 10 Hz ticker runs
  // inside Chart, not here)
  const chartBlocks = useMemo(() => {
    void rev;
    return orderRef.current.map((id, i) => {
      const arr = seriesRef.current.get(id) ?? [];
      const color = PALETTE[i % PALETTE.length];
      return {
        id,
        color,
        times: arr.map((s) => s.t),
        values: [arr.map((s) => s.v)] as (number | null)[][],
      };
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [rev]);

  const gateways = status?.gateways ?? [];
  const models = status?.models ?? [];

  return (
    <>
      <TopBar page="/dashboard" />
      <main className="main">
        <div className="page-head">
          <h1>Дашборд</h1>
          <div className="controls">
            <label htmlFor="win">Окно графиков</label>
            <select id="win" value={winS} onChange={(ev) => onWindowChange(ev.target.value)}>
              {WINDOWS.map((w) => (
                <option key={w.value} value={w.value}>
                  {w.label}
                </option>
              ))}
            </select>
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
          <div className="cards">
            {gateways.map((g) => (
              <div className="card" key={g.id}>
                <div className="block-head">
                  <span className="block-title">{g.name || g.id}</span>
                  <span className={statusBadgeClass(g.status)}>{statusText(g.status)}</span>
                </div>
                <div className="block-sub">
                  {g.id} · {g.kind}
                </div>
                <div className="metrics">
                  <div className="metric">
                    <div className="k">ток/с</div>
                    <div className="v">{fmtNum(g.tok_s, 1)}</div>
                  </div>
                  <div className="metric">
                    <div className="k">TTFT, мс</div>
                    <div className="v">{fmtNum(g.ttft_ms, 0)}</div>
                  </div>
                  <div className="metric">
                    <div className="k">в работе</div>
                    <div className="v">{fmtInt(g.inflight)}</div>
                  </div>
                </div>
                <div className="badges">
                  {g.paid && <span className="badge badge-warn">платный</span>}
                  {g.external && <span className="badge badge-violet">внешний</span>}
                  {g.budget?.exhausted && <span className="badge badge-err">бюджет исчерпан</span>}
                  {g.discovery_stale && <span className="badge badge-dim">модели устарели</span>}
                </div>
                {g.budget && <BudgetLine budget={g.budget} />}
              </div>
            ))}
          </div>
          {status !== null && gateways.length === 0 && <p className="empty">Нет данных</p>}
        </section>

        <section>
          <h2>Модели</h2>
          <div className="cards">
            {models.map((m) => (
              <div className="card" key={m.id}>
                <div className="block-head">
                  <span className="block-title">{m.id}</span>
                  <span className={statusBadgeClass(m.status)}>{statusText(m.status)}</span>
                </div>
                <div className="block-sub">шлюз: {m.gateway || "—"}</div>
                <div className="metrics">
                  <div className="metric">
                    <div className="k">ток/с</div>
                    <div className="v">{fmtNum(m.tok_s_agg, 1)}</div>
                  </div>
                  <div className="metric">
                    <div className="k">в работе</div>
                    <div className="v">{fmtInt(m.inflight)}</div>
                  </div>
                  <div className="metric">
                    <div className="k">сессии</div>
                    <div className="v">{fmtInt(m.active_sessions)}</div>
                  </div>
                </div>
              </div>
            ))}
          </div>
          {status !== null && models.length === 0 && <p className="empty">Нет данных</p>}
        </section>

        <section>
          <h2>Скорость генерации по моделям (токенов/с)</h2>
          <div className="chart-grid">
            {chartBlocks.map((b) => (
              <div className="chart-block" key={b.id}>
                <h3>{b.id}</h3>
                <Chart
                  fill
                  times={b.times}
                  values={b.values}
                  specs={[{ label: b.id, color: b.color, fill: b.color }]}
                  windowSec={winS}
                  yMinFixed={0}
                  fmt={(v) => fmtNum(v, 1)}
                  emptyHint="Нет данных"
                />
              </div>
            ))}
          </div>
          {chartBlocks.length === 0 && <p className="empty">Нет данных</p>}
        </section>
      </main>
    </>
  );
}

function BudgetLine({ budget }: { budget: NonNullable<StatusResponse["gateways"][number]["budget"]> }) {
  const parts: string[] = [];
  if (budget.daily_tokens_limit > 0) {
    parts.push(`${fmtInt(budget.daily_tokens_used)} / ${fmtInt(budget.daily_tokens_limit)} ток/день`);
  }
  if (budget.monthly_cost_limit_usd > 0) {
    parts.push(
      `$${fmtNum(budget.monthly_cost_used_usd, 2)} / $${fmtNum(budget.monthly_cost_limit_usd, 2)} / мес`,
    );
  }
  if (parts.length === 0) return null;
  return <div className="block-sub">{parts.join(" · ")}</div>;
}
