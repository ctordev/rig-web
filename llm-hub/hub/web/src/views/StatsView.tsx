// The stats view (vanilla stats.html + the pageStats controller): the period
// chips + the manual date range (owner task 2026-12-31, rig-web look), the
// totals/external metric blocks, the three series charts (a span derived
// from the data — computeStatsSpan), the three breakdown tables and the
// toolcall section. Every section honors the same period: the named-window
// chips and the custom range go to both /api/stats and /api/toolcalls as
// one query (statsLogic.buildStatsParams); under a custom range the page
// states the REAL window the response covers (the Window envelope).
//
// The reads are PUBLIC reads (owner directive 2026-12-31, AUTH-CLIENT):
// they pass skipAuthGate and fail silently into the inline ConnBanner — no
// toast per load, no ejection to /login.

import { useCallback, useEffect, useRef, useState } from "react";
import { getStats, getToolcalls, isUnauthorizedError } from "../api/client";
import { publicPollDecision } from "../api/pollState";
import type { StatsResponse, ToolcallsResponse } from "../api/types";
import { fmtInt, fmtNum } from "../format";
import { computeStatsSpan } from "../logic";
import { linkProps } from "../router";
import { buildStatsParams, clampRange, describeWindowSpan, todayYmd, ymd } from "../statsLogic";
import { Chart } from "../components/Chart";
import { ConnBanner } from "../components/ConnBanner";
import { Hint } from "../components/Hint";
import { TopBar } from "../components/TopBar";

// the chip labels: the rig-web ru locale strings (Неделя/Месяц/Всё/
// Диапазон) + «Вчера» kept from the llm-hub controls (owner scope
// «контроль + ручной диапазон», not feature removal)
const WINDOWS: Array<{ value: string; label: string }> = [
  { value: "today", label: "День" },
  { value: "yesterday", label: "Вчера" },
  { value: "week", label: "Неделя" },
  { value: "month", label: "Месяц" },
  { value: "all", label: "Всё" },
];

/** the custom range as picked days (YYYY-MM-DD, browser-local zone) */
interface CustomRange {
  fromDay: string;
  toDay: string;
}

/** the three chart series of the vanilla ensureCharts (palette slots 0/1/2) */
const CHART_SPECS = [
  { key: "requests", title: "Запросы", label: "запросы", color: "var(--blue)" },
  { key: "tok_s", title: "Скорость, ток/с", label: "ток/с", color: "var(--cyan)" },
  { key: "ttft_ms", title: "TTFT, мс", label: "TTFT, мс", color: "var(--violet)" },
] as const;

export function StatsView() {
  // the default window stays «today» (the existing llm-hub behavior)
  const [win, setWin] = useState("today");
  // the applied custom range (null under any named window); the drafts are
  // the <input type="date"> values, kept in sync with the applied range
  const [range, setRange] = useState<CustomRange | null>(null);
  const [draftFrom, setDraftFrom] = useState(() => todayYmd());
  const [draftTo, setDraftTo] = useState(() => todayYmd());
  const [stats, setStats] = useState<StatsResponse | null>(null);
  const [tools, setTools] = useState<ToolcallsResponse | null>(null);
  // the toolcall stats are admin-scoped while the stats page itself is
  // public: an anonymous visitor gets a section hint instead of the table
  // (and instead of being ejected to /login by the central auth gate)
  const [toolsDenied, setToolsDenied] = useState(false);
  // a fast period switch can resolve an older fetch last: only the newest
  // request may touch the state (sequence guard, the rig-web pattern)
  const reqSeq = useRef(0);

  // the quiet connection banner of the public reads (AUTH-CLIENT): a failed
  // read switches it on, the first success switches it off — the reads never
  // toast and never fire the central auth gate (the decision is pinned by
  // api/pollState.ts)
  const [connDown, setConnDown] = useState(false);
  const applyPoll = useCallback((err: unknown) => {
    setConnDown(publicPollDecision(err).banner);
  }, []);

  const load = useCallback((winName: string, r: CustomRange | null) => {
    const seq = ++reqSeq.current;
    const params = buildStatsParams(winName, r?.fromDay ?? "", r?.toDay ?? "");
    // both reads are PUBLIC reads on a public page: they pass skipAuthGate
    // (a 401 must not fire the central gate — that would replace the page
    // with /login behind a false «session expired» banner) and fail
    // silently into the banner instead of toasting
    getStats(params, { skipAuthGate: true })
      .then((res) => {
        if (seq !== reqSeq.current) return;
        setStats(res);
        applyPoll(null);
      })
      .catch((err) => {
        if (seq === reqSeq.current) applyPoll(err);
      });
    // the toolcall read is an OPTIONAL admin section on a public page: its
    // 401 degrades to the section hint below (not the banner — the hub
    // answered, the connection is fine), any other failure joins the banner
    getToolcalls(params, { skipAuthGate: true })
      .then((r2) => {
        if (seq !== reqSeq.current) return;
        setTools(r2);
        setToolsDenied(false);
        applyPoll(null);
      })
      .catch((err) => {
        if (seq !== reqSeq.current) return;
        if (isUnauthorizedError(err)) {
          setToolsDenied(true); // no toast, no banner: the section renders the hint
          return;
        }
        applyPoll(err);
      });
  }, [applyPoll]);

  useEffect(() => {
    load(win, range);
  }, [win, range, load]);

  // ---------------------------------------------------------------- period

  // apply-on-change (the rig-web behavior): both ends are clamped to now,
  // swapped when backwards and the «to» day covers its whole day inside
  // clampRange; the inputs are rewritten to the normalized days. An
  // emptied/half-typed field keeps the draft as typed and fires nothing —
  // the previous range stays applied until both dates parse again.
  const applyRange = (fStr: string, tStr: string) => {
    setDraftFrom(fStr);
    setDraftTo(tStr);
    const r = clampRange(fStr, tStr, Math.floor(Date.now() / 1000));
    if (!r) return;
    const next: CustomRange = { fromDay: ymd(r.from), toDay: ymd(r.to - 1) };
    setDraftFrom(next.fromDay);
    setDraftTo(next.toDay);
    setRange(next);
    setWin("custom");
  };

  const selectWindow = (id: string) => {
    if (id === "custom") {
      // the range chip: re-apply the stored range, or seed it with the
      // default day («today» — the range never changes the data on open)
      if (range) applyRange(range.fromDay, range.toDay);
      else applyRange(todayYmd(), todayYmd());
      return;
    }
    setWin(id);
  };

  const today = todayYmd();
  // the REAL window the response covers under a custom range (the backend
  // clamps the bounds; the envelope never lies about them)
  const realSpan = win === "custom" && stats?.window
    ? describeWindowSpan(stats.window.from, stats.window.to)
    : "";

  // the series charts: unix seconds from the RFC3339 buckets, span from the
  // data (the vanilla renderStats chart section)
  const series = stats?.series ?? [];
  const chartData = CHART_SPECS.map((spec) => {
    const times: number[] = [];
    const values: (number | null)[] = [];
    let firstT = 0;
    let lastT = 0;
    series.forEach((p, i) => {
      const ts = Date.parse(p.ts) / 1000;
      if (i === 0) firstT = ts;
      lastT = ts;
      times.push(ts);
      const v = spec.key === "requests" ? p.requests : spec.key === "tok_s" ? p.tok_s : p.ttft_ms;
      values.push(Number.isFinite(v) ? v : null);
    });
    return { spec, times, values: [values], span: computeStatsSpan(firstT, lastT) };
  });
  const hasSeries = series.length > 0;

  const totals = stats?.totals;
  const ext = stats?.external;
  const toolTotals = tools?.totals;

  return (
    <>
      <TopBar page="/stats" />
      <main className="main">
        <ConnBanner visible={connDown} />
        <div className="page-head">
          <h1>Статистика</h1>
          <div className="controls">
            <span className="controls-label">
              Период
              <Hint text="Период агрегации статистики: день, вчера, неделя, месяц, всё время или свой диапазон; таблицы и графики пересчитываются под него." />
            </span>
            <div className="chip-group" role="group" aria-label="Период">
              {WINDOWS.map((w) => (
                <button
                  key={w.value}
                  type="button"
                  className={"chip" + (win === w.value ? " chip-active" : "")}
                  aria-pressed={win === w.value}
                  onClick={() => selectWindow(w.value)}
                >
                  {w.label}
                </button>
              ))}
              <button
                type="button"
                className={"chip" + (win === "custom" ? " chip-active" : "")}
                aria-pressed={win === "custom"}
                onClick={() => selectWindow("custom")}
              >
                Диапазон
              </button>
            </div>
            {win === "custom" && (
              <span className="range-edit">
                <input
                  type="date"
                  value={draftFrom}
                  max={today}
                  aria-label="Дата начала"
                  onChange={(ev) => applyRange(ev.target.value, draftTo)}
                />
                <span className="range-arrow">→</span>
                <input
                  type="date"
                  value={draftTo}
                  max={today}
                  aria-label="Дата окончания"
                  onChange={(ev) => applyRange(draftFrom, ev.target.value)}
                />
              </span>
            )}
          </div>
        </div>

        {realSpan !== "" && (
          <p className="muted period-note">
            Данные за период: {realSpan}
          </p>
        )}

        <section>
          <h2>
            Итоги
            <Hint text="Сводка за окно: запросы, ошибки, переключения (срабатывания резервирования), prompt- и completion-токены, стоимость по ценам из «Настроек»; внешние запросы/токены/стоимость — разрез по внешним шлюзам." />
          </h2>
          <div className="cards">
            <Metric k="запросы" v={fmtInt(totals?.requests)} />
            <Metric k="ошибки" v={fmtInt(totals?.errors)} />
            <Metric k="переключения" v={fmtInt(totals?.failovers)} />
            <Metric k="prompt-токены" v={fmtInt(totals?.prompt_tokens)} />
            <Metric k="completion-токены" v={fmtInt(totals?.completion_tokens)} />
            <Metric k="стоимость, $" v={fmtNum(totals?.cost_usd, 2)} />
          </div>
          {ext && ext.requests !== undefined && (
            <div className="cards">
              <Metric k="внешние запросы" v={fmtInt(ext.requests)} />
              <Metric k="внешние токены" v={fmtInt(ext.tokens)} />
              <Metric k="внешняя стоимость, $" v={fmtNum(ext.cost_usd, 2)} />
              <Metric k="доля внешних, %" v={fmtNum(ext.share_pct, 1)} />
            </div>
          )}
        </section>

        <section>
          <h2>
            Графики
            <Hint text="Три ряда за окно: число запросов, скорость генерации (ток/с) и TTFT (мс) по временным корзинам; ширина графика выводится из данных." />
          </h2>
          {hasSeries ? (
            <div className="chart-grid">
              {chartData.map(({ spec, times, values, span }) => (
                <div className="chart-block" key={spec.key}>
                  <h3>{spec.title}</h3>
                  <Chart
                    fill
                    times={times}
                    values={values}
                    specs={[{ label: spec.label, color: spec.color, fill: spec.color }]}
                    windowSec={span}
                    yMinFixed={0}
                    fmt={(v) => fmtNum(v, 1)}
                    emptyHint="Нет данных"
                  />
                </div>
              ))}
            </div>
          ) : (
            <p className="empty">Нет данных</p>
          )}
        </section>

        <section>
          <h2>
            По шлюзам
            <Hint text="Разрез за окно по каждому шлюзу: запросы, ошибки, токены, средняя скорость, средний TTFT, стоимость; «Признаки» — внешний/платный." />
          </h2>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Шлюз</th>
                  <th className="num">Запросы</th>
                  <th className="num">Ошибки</th>
                  <th className="num">Токены</th>
                  <th className="num">Ток/с (сред.)</th>
                  <th className="num">TTFT, мс (сред.)</th>
                  <th className="num">Стоимость, $</th>
                  <th>Признаки</th>
                </tr>
              </thead>
              <tbody>
                {(stats?.by_gateway ?? []).map((g) => {
                  const flags: string[] = [];
                  if (g.external) flags.push("внешний");
                  if (g.paid) flags.push("платный");
                  return (
                    <tr key={g.gateway}>
                      <td>{g.gateway}</td>
                      <td className="num">{fmtInt(g.requests)}</td>
                      <td className="num">{fmtInt(g.errors)}</td>
                      <td className="num">{fmtInt(g.tokens)}</td>
                      <td className="num">{fmtNum(g.tok_s_avg, 1)}</td>
                      <td className="num">{fmtNum(g.ttft_ms_avg, 0)}</td>
                      <td className="num">{fmtNum(g.cost_usd, 2)}</td>
                      <td>{flags.join(", ") || "—"}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          {stats !== null && (stats.by_gateway ?? []).length === 0 && (
            <p className="empty">Нет данных</p>
          )}
        </section>

        <section>
          <h2>
            По моделям
            <Hint text="Разрез за окно по каждой модели «шлюз/модель»: запросы, ошибки, токены, средняя скорость, средний TTFT, стоимость." />
          </h2>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Модель</th>
                  <th className="num">Запросы</th>
                  <th className="num">Ошибки</th>
                  <th className="num">Токены</th>
                  <th className="num">Ток/с (сред.)</th>
                  <th className="num">TTFT, мс (сред.)</th>
                  <th className="num">Стоимость, $</th>
                </tr>
              </thead>
              <tbody>
                {(stats?.by_model ?? []).map((m) => (
                  <tr key={m.model}>
                    <td>{m.model}</td>
                    <td className="num">{fmtInt(m.requests)}</td>
                    <td className="num">{fmtInt(m.errors)}</td>
                    <td className="num">{fmtInt(m.tokens)}</td>
                    <td className="num">{fmtNum(m.tok_s_avg, 1)}</td>
                    <td className="num">{fmtNum(m.ttft_ms_avg, 0)}</td>
                    <td className="num">{fmtNum(m.cost_usd, 2)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {stats !== null && (stats.by_model ?? []).length === 0 && (
            <p className="empty">Нет данных</p>
          )}
        </section>

        <section>
          <h2>
            По классам агентов
            <Hint text="Разрез за окно по классам агентов (определяются резолверами из «Маршрутизации»): запросы, токены, скорость, стоимость; «(без класса)» — запросы без определённого класса." />
          </h2>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Класс</th>
                  <th className="num">Запросы</th>
                  <th className="num">Токены</th>
                  <th className="num">Ток/с (сред.)</th>
                  <th className="num">Стоимость, $</th>
                </tr>
              </thead>
              <tbody>
                {(stats?.by_class ?? []).map((c, i) => (
                  <tr key={i}>
                    <td>{c.agent_class || "(без класса)"}</td>
                    <td className="num">{fmtInt(c.requests)}</td>
                    <td className="num">{fmtInt(c.tokens)}</td>
                    <td className="num">{fmtNum(c.tok_s_avg, 1)}</td>
                    <td className="num">{fmtNum(c.cost_usd, 2)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {stats !== null && (stats.by_class ?? []).length === 0 && (
            <p className="empty">Нет данных</p>
          )}
        </section>

        <section>
          <h2>
            Инструменты
            <Hint text="Вызовы инструментов из ответов моделей: всего вызовов и заблокировано правилами; таблицы — по инструментам, топ и блокировки (какое правило сработало и почему)." />
          </h2>
          {toolsDenied ? (
            <p className="empty">
              Статистика инструментов скрыта:{" "}
              <a {...linkProps("/login")}>войдите для подробностей</a>.
            </p>
          ) : (
            <>
              <div className="cards">
                <Metric k="вызовы" v={fmtInt(toolTotals?.calls)} />
                <Metric k="заблокировано" v={fmtInt(toolTotals?.blocked)} />
              </div>
              <h3>Вызовы по инструментам</h3>
              <ToolTable rows={tools?.by_tool ?? []} />
              <h3>Топ</h3>
              <ToolTable rows={tools?.top ?? []} />
              <h3>Блокировки</h3>
              <div className="table-wrap">
                <table className="table">
                  <thead>
                    <tr>
                      <th>Инструмент</th>
                      <th className="num">Количество</th>
                      <th>Правило</th>
                      <th>Причина</th>
                    </tr>
                  </thead>
                  <tbody>
                    {(tools?.blocks ?? []).map((b, i) => (
                      <tr key={i}>
                        <td>{b.tool}</td>
                        <td className="num">{fmtInt(b.count)}</td>
                        <td>{b.rule || "—"}</td>
                        <td>{b.reason || "—"}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              {tools !== null && (tools.blocks ?? []).length === 0 && (
                <p className="empty">Нет данных</p>
              )}
            </>
          )}
        </section>
      </main>
    </>
  );
}

function Metric({ k, v }: { k: string; v: string }) {
  return (
    <div className="metric">
      <div className="k">{k}</div>
      <div className="v">{v}</div>
    </div>
  );
}

function ToolTable({ rows }: { rows: Array<{ tool: string; calls: number; blocked: number }> }) {
  return (
    <>
      <div className="table-wrap">
        <table className="table">
          <thead>
            <tr>
              <th>Инструмент</th>
              <th className="num">Вызовы</th>
              <th className="num">Заблокировано</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((r, i) => (
              <tr key={i}>
                <td>{r.tool}</td>
                <td className="num">{fmtInt(r.calls)}</td>
                <td className="num">{fmtInt(r.blocked)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {rows.length === 0 && <p className="empty">Нет данных</p>}
    </>
  );
}
