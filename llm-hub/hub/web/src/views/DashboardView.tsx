// The dashboard view (vanilla dashboard.html + the pageDashboard controller):
// gateway cards, the MERGED model cards — each carries its stats AND its own
// generation-speed chart (owner decision 2026-12-30: «карточки объединить с
// графиками») — the chart-window chip group and the SSE pill. Live updates:
// `point` patches the card numbers and appends chart samples, `status`
// refetches the snapshot, every (re)open re-seeds the history (B.17). No
// model is dropped from the charts by any cap (owner bug report 2026-12-30):
// every inventory model renders its own card + chart. The card order is
// transition-driven (owner directive 2026-12-31, the «плашки скачут» fix:
// ring-buffer ordering — promotions only, never a per-tick re-sort; see
// cardOrder.ts), the chart hue stays keyed to the PRE-SORT inventory
// position so a moving card keeps its colour, and the model metrics render
// as one compact ledger line (owner report 2026-12-31, the rig-web
// tok-hints look in plain markup).
//
// The polling reads are PUBLIC reads (owner directive 2026-12-31,
// AUTH-CLIENT): they pass skipAuthGate and fail silently into the inline
// ConnBanner — no toast per poll, no ejection to /login; the SSE reconnect
// cadence stays as it is, silent.
//
// The model-card chart carries a SECOND series (owner directive
// 2026-12-31, the gray rig line): the rig-side answer rate from the
// optional rig_tok_s point field, drawn in var(--dim) AS RECEIVED — the
// join and the expiry are server-side decisions, the chart applies no
// client-side smoothing; an absent field is a gap, never a zero segment.

import { useCallback, useEffect, useRef, useState } from "react";
import { getStatus, getHistory } from "../api/client";
import { publicPollDecision } from "../api/pollState";
import type { Point, StatusResponse } from "../api/types";
import { fmtInt, fmtNum, statusText, sseStateText } from "../format";
import { appendSample, applyPointToStatus, buildModelSeries, modelCardSpecs, modelCardValues, modelStatusKind, type ModelStatusKind, type Sample } from "../logic";
import { applyCardOrderPoint, cardOrderSeedTs, initCardOrder, orderModelsByCardOrder, type CardOrderState } from "../cardOrder";
import { connect, type SseState } from "../sse";
import { Chart } from "../components/Chart";
import { ConnBanner } from "../components/ConnBanner";
import { Hint } from "../components/Hint";
import { TopBar } from "../components/TopBar";

/** the canonical series palette (tokens.css): the card charts cycle through
 *  it exactly like the vanilla palette slots (seriesIndex) */
const PALETTE = ["var(--blue)", "var(--cyan)", "var(--violet)", "var(--pink)"];

// the chart-window choices — the same three windows the vanilla dashboard
// offered (1/5/15 минут), now rendered as a chip button group (the rig-web
// window control look, owner decision 2026-12-30)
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

/** the full Russian label of each model status kind (owner directive
 *  2026-12-31: the three-state wording — «недоступен» / «доступен (не
 *  активен) — модель простаивает» / «доступен (активен) — модель
 *  используется» — plus the retained degraded state). The glyph renders no
 *  text of its own: the label rides in title + aria-label, so nothing is
 *  lost when the pictogram is all that renders. */
const STATUS_LABEL_RU: Record<ModelStatusKind, string> = {
  unavailable: "Недоступен",
  idle: "Доступен (не активен) — модель простаивает",
  active: "Доступен (активен) — модель используется",
  degraded: "Деградация — отвечает с ошибками",
};

/** the compact status pictogram of a model card head (owner directive
 *  2026-12-31: the text pill clipped on narrow cards): a 16 px currentColor
 *  inline SVG per kind — crossed circle (unavailable), hollow circle (idle),
 *  filled circle (active), warning triangle (degraded) — with the full label
 *  in title + aria-label. */
function ModelStatusGlyph({ kind }: { kind: ModelStatusKind }) {
  const label = STATUS_LABEL_RU[kind];
  return (
    <span className={"status-glyph status-glyph-" + kind} title={label} role="img" aria-label={label}>
      {kind === "unavailable" && (
        <svg viewBox="0 0 16 16" aria-hidden="true" focusable="false">
          <circle cx="8" cy="8" r="6.2" fill="none" stroke="currentColor" strokeWidth="1.6" />
          <path d="M3.6 3.6 L12.4 12.4" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" />
        </svg>
      )}
      {kind === "idle" && (
        <svg viewBox="0 0 16 16" aria-hidden="true" focusable="false">
          <circle cx="8" cy="8" r="5.4" fill="none" stroke="currentColor" strokeWidth="1.6" />
        </svg>
      )}
      {kind === "active" && (
        <svg viewBox="0 0 16 16" aria-hidden="true" focusable="false">
          <circle cx="8" cy="8" r="5.4" fill="currentColor" />
        </svg>
      )}
      {kind === "degraded" && (
        <svg viewBox="0 0 16 16" aria-hidden="true" focusable="false">
          <path d="M8 1.9 L14.7 13.7 H1.3 Z" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinejoin="round" />
          <path d="M8 6.3 V9.4" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
          <circle cx="8" cy="11.6" r="0.95" fill="currentColor" />
        </svg>
      )}
    </span>
  );
}

export function DashboardView() {
  const [status, setStatus] = useState<StatusResponse | null>(null);
  // owner decision 2026-12-31: the default chart window is 1 MINUTE (the
  // WINDOWS chip group below keeps all three choices)
  const [winS, setWinS] = useState(60);
  const [sseState, setSseState] = useState<SseState>("connecting");
  // the chart rings live in refs (mutable, trimmed on append); `rev` bumps
  // so the render reads the fresh buffers
  const seriesRef = useRef(new Map<string, Sample[]>());
  const [, setRev] = useState(0);
  const winRef = useRef(winS);
  winRef.current = winS;

  const bump = useCallback(() => setRev((r) => r + 1), []);

  // the quiet connection banner of the public polls (AUTH-CLIENT): a failed
  // status/history read switches it on, the first success switches it off —
  // the polls never toast and never fire the central auth gate (the reads
  // pass skipAuthGate; the decision is pinned by api/pollState.ts)
  const [connDown, setConnDown] = useState(false);
  const applyPoll = useCallback((err: unknown) => {
    setConnDown(publicPollDecision(err).banner);
  }, []);

  // the explicit model-card order (owner directive 2026-12-31): seeded once
  // when the first snapshot lands, then mutated ONLY by activation
  // transitions — repeated points with unchanged activity keep the SAME
  // order (the «не перемешивать» pin), the cards never jump on a data tick
  const [cardOrder, setCardOrder] = useState<CardOrderState | null>(null);

  const seedHistory = useCallback(() => {
    getHistory(winRef.current, { skipAuthGate: true })
      .then((points) => {
        const series = buildModelSeries(points);
        for (const [id, samples] of series) seriesRef.current.set(id, samples);
        applyPoll(null);
        bump();
      })
      .catch((err) => applyPoll(err));
  }, [bump, applyPoll]);

  const refreshStatus = useCallback(() => {
    getStatus({ skipAuthGate: true })
      .then((st) => {
        setStatus(st);
        // ONE initial arrangement per page load; later refreshes never
        // re-sort — they only patch the numbers (the order state survives)
        setCardOrder((s) => s ?? initCardOrder(st.models, cardOrderSeedTs(st.server_time)));
        applyPoll(null);
      })
      .catch((err) => applyPoll(err));
  }, [applyPoll]);

  const applyPoint = useCallback(
    (pt: Point) => {
      setStatus((st) => (st ? applyPointToStatus(st, pt) : st));
      // the transition-driven order: points carry the only clock the
      // reducer sees (the integer unix ts of the wire); a point without an
      // activation transition returns the identical order
      setCardOrder((s) => (s ? applyCardOrderPoint(s, pt.models ?? [], pt.ts) : s));
      const edge = pt.ts;
      for (const m of pt.models ?? []) {
        // every model gets its ring — no cap, no silent drop (the merged
        // cards render one chart per inventory model). The optional
        // rig_tok_s rides into the ring next to the hub rate: undefined
        // stays undefined (the chart draws a gap, never a zero)
        let arr = seriesRef.current.get(m.id);
        if (!arr) {
          arr = [];
          seriesRef.current.set(m.id, arr);
        }
        appendSample(arr, pt.ts, m.tok_s_agg, m.rig_tok_s, edge, winRef.current);
      }
      bump();
    },
    [bump],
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

  function onWindowChange(value: number) {
    setWinS(value);
    winRef.current = value;
    seedHistory(); // the vanilla change handler re-seeds every chart
  }

  const gateways = status?.gateways ?? [];
  const models = status?.models ?? [];
  // the chart hue follows the PRE-SORT inventory order (keyed by model id),
  // so a card keeps its colour when the card order moves it
  const colorById = new Map<string, string>();
  models.forEach((m, i) => colorById.set(m.id, PALETTE[i % PALETTE.length]));
  const orderedModels = orderModelsByCardOrder(models, cardOrder);

  return (
    <>
      <TopBar page="/dashboard" />
      <main className="main">
        <ConnBanner visible={connDown} />
        <div className="page-head">
          <h1>Дашборд</h1>
          <div className="controls">
            <span className="controls-label">
              Окно графиков
              <Hint text="Длина окна графиков и серверной истории: чем больше окно, тем длиннее хвост данных на карточках моделей." />
            </span>
            <div className="chip-group" role="group" aria-label="Окно графиков">
              {WINDOWS.map((w) => (
                <button
                  key={w.value}
                  type="button"
                  className={"chip" + (winS === w.value ? " chip-active" : "")}
                  aria-pressed={winS === w.value}
                  onClick={() => onWindowChange(w.value)}
                >
                  {w.label}
                </button>
              ))}
            </div>
            <span
              className={"pill" + (sseState === "live" ? " live" : sseState === "closed" || sseState === "reconnecting" ? " broken" : "")}
            >
              {sseStateText(sseState)}
            </span>
            <Hint text="Состояние потока событий хаба: пока соединение живо, карточки и графики обновляются автоматически." />
          </div>
        </div>

        <section>
          <h2>
            Шлюзы
            <Hint text="Карточки шлюзов: статус, ток/с, TTFT (задержка до первого токена, мс) и число запросов в работе; значки — платный, внешний, исчерпанный бюджет, устаревший список моделей." />
          </h2>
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
          <h2>
            Модели
            <Hint text="Карточки моделей: статус — компактная пиктограмма у названия (недоступен, простаивает, используется или деградация; полная подпись открывается при наведении), ток/с (агрегат), запросы в работе, активные сессии — и график скорости генерации за выбранное окно: цветная линия — хаб, серая линия — скорость рига (через rig-web API); пропуск серой линии означает, что данные рига недоступны. Активные карточки — наверху; список не обрезается." />
          </h2>
          <div className="cards">
            {orderedModels.map((m) => {
              const arr = seriesRef.current.get(m.id) ?? [];
              const color = colorById.get(m.id) ?? PALETTE[0];
              return (
                <div className="card" key={m.id}>
                  <div className="block-head">
                    <span className="block-title">{m.id}</span>
                    {/* the status pictogram instead of the text pill (owner
                        directive 2026-12-31): the pill clipped on narrow
                        cards — the glyph is 16 px and never overflows */}
                    <ModelStatusGlyph kind={modelStatusKind(m)} />
                  </div>
                  <div className="block-sub">шлюз: {m.gateway || "—"}</div>
                  {/* the compact ledger line (owner report 2026-12-31, the
                      rig-web dashboard tok-hints recipe in plain markup —
                      llm-hub has no data-tip hover bubbles): the numbers on
                      ONE line, the metric words in the named series hues */}
                  <div className="tok-line">
                    <span className="tok tok-cyan">ток/с</span>{" "}
                    {fmtNum(m.tok_s_agg, 1)} ·{" "}
                    <span className="tok tok-amber">в работе</span>{" "}
                    {fmtInt(m.inflight)} ·{" "}
                    <span className="tok tok-violet">сессии</span>{" "}
                    {fmtInt(m.active_sessions)}
                  </div>
                  {/* the chart area is always rendered (fill reserves the
                      16:9 box): no layout jump when the first samples arrive.
                      Two series (owner directive 2026-12-31): the hub rate
                      in the card hue + the rig rate in gray (var(--dim));
                      an absent rig value is a null gap, never a zero */}
                  <div
                    className="model-chart"
                    role="img"
                    aria-label={"График скорости генерации модели " + m.id + " и скорость рига"}
                  >
                    <Chart
                      fill
                      times={arr.map((s) => s.t)}
                      values={modelCardValues(arr)}
                      specs={modelCardSpecs(m.id, color)}
                      windowSec={winS}
                      yMinFixed={0}
                      fmt={(v) => fmtNum(v, 1)}
                      emptyHint="Нет данных"
                    />
                  </div>
                </div>
              );
            })}
          </div>
          {status !== null && models.length === 0 && <p className="empty">Нет данных</p>}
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
