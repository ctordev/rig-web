// The stats view (vanilla stats.html + the pageStats controller): the window
// select, the totals/external metric blocks, the three series charts (a span
// derived from the data — computeStatsSpan), the three breakdown tables and
// the toolcall section.

import { useCallback, useEffect, useState } from "react";
import { getStats, getToolcalls, isUnauthorizedError } from "../api/client";
import type { StatsResponse, ToolcallsResponse } from "../api/types";
import { fmtInt, fmtNum } from "../format";
import { computeStatsSpan } from "../logic";
import { linkProps } from "../router";
import { Chart } from "../components/Chart";
import { Hint } from "../components/Hint";
import { TopBar } from "../components/TopBar";
import { toastErr } from "../components/Toasts";

const WINDOWS: Array<{ value: string; label: string }> = [
  { value: "today", label: "Сегодня" },
  { value: "yesterday", label: "Вчера" },
  { value: "week", label: "Неделя" },
  { value: "month", label: "Месяц" },
  { value: "all", label: "Всё время" },
];

/** the three chart series of the vanilla ensureCharts (palette slots 0/1/2) */
const CHART_SPECS = [
  { key: "requests", title: "Запросы", label: "запросы", color: "var(--blue)" },
  { key: "tok_s", title: "Скорость, ток/с", label: "ток/с", color: "var(--cyan)" },
  { key: "ttft_ms", title: "TTFT, мс", label: "TTFT, мс", color: "var(--violet)" },
] as const;

export function StatsView() {
  const [win, setWin] = useState("today");
  const [stats, setStats] = useState<StatsResponse | null>(null);
  const [tools, setTools] = useState<ToolcallsResponse | null>(null);
  // the toolcall stats are admin-scoped while the stats page itself is
  // public: an anonymous visitor gets a section hint instead of the table
  // (and instead of being ejected to /login by the central auth gate)
  const [toolsDenied, setToolsDenied] = useState(false);

  const load = useCallback((window_: string) => {
    getStats(window_)
      .then(setStats)
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
    // skipAuthGate: this read is optional on a public page — a 401 must
    // not fire the central gate (that would replace the page with /login
    // behind a false «session expired» banner); the section degrades
    // silently below instead
    getToolcalls(window_, { skipAuthGate: true })
      .then((r) => {
        setTools(r);
        setToolsDenied(false);
      })
      .catch((err) => {
        if (isUnauthorizedError(err)) {
          setToolsDenied(true); // no toast: the section renders the hint
          return;
        }
        toastErr(err);
      });
  }, []);

  useEffect(() => {
    load(win);
  }, [win, load]);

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
        <div className="page-head">
          <h1>Статистика</h1>
          <div className="controls">
            <label htmlFor="stats-window">
              Окно
              <Hint text="Период агрегации статистики: сегодня, вчера, неделя, месяц или всё время; таблицы и графики пересчитываются под него." />
            </label>
            <select
              id="stats-window"
              value={win}
              onChange={(ev) => setWin(ev.target.value)}
            >
              {WINDOWS.map((w) => (
                <option key={w.value} value={w.value}>
                  {w.label}
                </option>
              ))}
            </select>
          </div>
        </div>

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
