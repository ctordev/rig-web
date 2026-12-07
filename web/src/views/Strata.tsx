// Strata: a read-only mirror of monitor.sh telemetry — instance, model,
// queue, rates (with live history), slot grid with conversation-cache
// occupancy, engine-side GPUs, layer topology, recent requests and the
// activity event log. Every number refreshes with the SSE stream; the
// monitor snapshot itself is refreshed by a background thread at 1 Hz.

import { useMemo } from "react";
import {
  fmtClock,
  fmtContext,
  fmtNum,
  fmtUptime,
  type MonitorSlot,
  type MonitorWork,
  type StateSnapshot,
} from "../api";
import { Chart, Sparkline, type SeriesSpec } from "../components/Chart";
import { Badge, Card, EmptyState, Stats, type BadgeTone } from "../components/ui";
import { C, FILL } from "../palette";

const DECODE_SPEC: SeriesSpec[] = [{ label: "decode, tok/s", color: C.green, fill: FILL.green }];
const PREFILL_SPEC: SeriesSpec[] = [{ label: "prefill, tok/s", color: C.cyan, fill: FILL.cyan }];
const TTFT_SPEC: SeriesSpec[] = [{ label: "TTFT, с", color: C.amber }];

const ANSWER_SPEC: SeriesSpec[] = [{ label: "answer, tok/s", color: C.green, fill: FILL.green }];
const PREFILL_LIVE_SPEC: SeriesSpec[] = [{ label: "prefill, tok/s", color: C.cyan, fill: FILL.cyan }];
const ACTIVE_SPEC: SeriesSpec[] = [{ label: "активных запросов", color: C.amber, fill: FILL.amber }];

function slotStateClass(state: string | null | undefined): string {
  switch (state) {
    case "idle":
      return "slot-idle";
    case "reading":
      return "slot-reading";
    case "decoding":
      return "slot-decoding";
    default:
      return state ? "slot-other" : "slot-idle";
  }
}

function stateTone(state: string | null | undefined): BadgeTone {
  if (state === "ready") return "ok";
  if (state === "draining") return "warn";
  return "dim";
}

function num(v: number | null | undefined, digits = 0): string {
  return fmtNum(v ?? null, digits);
}

function fmtTok(v: number | null | undefined): string {
  if (v === null || v === undefined) return "—";
  return v.toLocaleString("ru-RU");
}

function gib(bytes: number | null | undefined, digits = 1): string {
  if (bytes === null || bytes === undefined) return "—";
  return (bytes / 2 ** 30).toFixed(digits);
}

function lastFinite(arr: (number | null)[]): number | null {
  for (let i = arr.length - 1; i >= 0; i--) {
    const v = arr[i];
    if (v !== null && v !== undefined && !Number.isNaN(v)) return v;
  }
  return null;
}

export function Strata({
  snapshot,
  points,
}: {
  snapshot: StateSnapshot | null;
  points: StateSnapshot[];
}) {
  // live history of rates / active slots for the chart (500 ms ticks)
  const recentSrc = snapshot?.strata?.monitor?.recent ?? [];
  const hist = useMemo(() => {
    const times: number[] = [];
    const ans: (number | null)[] = [];
    const pre: (number | null)[] = [];
    const act: (number | null)[] = [];
    for (const p of points) {
      times.push(p.ts);
      const r = p.strata?.monitor?.rates ?? null;
      ans.push(r?.answer_tok_s ?? null);
      pre.push(r?.prefill_tok_s ?? null);
      act.push(p.strata?.monitor?.work?.active ?? null);
    }
    return {
      times,
      ans,
      pre,
      act,
      // charts plot 0 where the monitor has no rate, so an idle period reads
      // as a line at the bottom instead of an empty graph; stats/badge keep
      // the nulls ("движок простаивает")
      ans0: ans.map((v) => v ?? 0),
      pre0: pre.map((v) => v ?? 0),
      act0: act.map((v) => v ?? 0),
    };
  }, [points]);

  // per-request speeds from the finished-requests ring; the ring is in
  // completion order, the charts need chronological order (a long request
  // finishes after shorter ones that started later)
  const reqHist = useMemo(() => {
    const rows = [...recentSrc].sort((a, b) => (a.time ?? 0) - (b.time ?? 0));
    const times: number[] = [];
    const dec: (number | null)[] = [];
    const pre: (number | null)[] = [];
    const ttft: (number | null)[] = [];
    for (const r of rows) {
      if (r.time == null) continue;
      times.push(r.time);
      dec.push(r.decode_ms ? ((r.output_tokens ?? 0) / r.decode_ms) * 1000 : null);
      // prefill counts only the tokens the engine actually processed: the
      // reused ones come from the prompt cache and were never re-read
      const fresh = (r.prompt_tokens ?? 0) - (r.reused ?? 0);
      pre.push(r.prompt_ms && fresh > 0 ? (fresh / r.prompt_ms) * 1000 : null);
      ttft.push(r.first_engine_token_s ?? null);
    }
    return { times, dec, pre, ttft };
  }, [recentSrc]);

  // per-slot decode speed history (60 s) from the SSE points; the monitor
  // cache behind it refreshes every 1 s, so the grid steps at that rate
  const slotHist = useMemo(() => {
    if (points.length === 0) return { times: [] as number[], series: [] as (number | null)[][] };
    const t0 = points[points.length - 1].ts - 60;
    let i = points.length - 1;
    while (i >= 0 && points[i].ts >= t0) i--;
    const win = points.slice(i + 1);
    const times = win.map((p) => p.ts);
    const last = win[win.length - 1];
    const n =
      last?.strata?.monitor?.work?.slots?.length ??
      last?.strata?.engine?.parallel ??
      0;
    const series: (number | null)[][] = Array.from({ length: n }, () => []);
    for (const p of win) {
      const bySlot = new Map<number, number>();
      (p.strata?.monitor?.work?.slots ?? []).forEach((s, idx) => {
        const k = typeof s.slot === "number" ? s.slot : idx;
        if (s.tok_s != null) bySlot.set(k, s.tok_s);
      });
      for (let c = 0; c < n; c++) series[c].push(bySlot.get(c) ?? null);
    }
    return { times, series };
  }, [points]);

  if (!snapshot) {
    return (
      <Card title="Strata">
        <div className="muted">ожидание данных…</div>
      </Card>
    );
  }

  const engine = snapshot.strata?.engine;
  const monitor = snapshot.strata?.monitor ?? null;

  if (!engine?.up) {
    return (
      <div className="strata">
        <Card title="Состояние инстанса">
          <EmptyState
            title="Движок остановлен"
            hint="Strata не отвечает — запустите модель на вкладке «Модели». Метрики системы на вкладке «Дашборд» продолжают собираться."
          />
          <Stats
            items={[
              { label: "state", value: engine?.state ?? "stopped" },
              { label: "модель", value: engine?.model_id ?? "—" },
            ]}
          />
        </Card>
      </div>
    );
  }

  if (!monitor) {
    return (
      <div className="strata">
        <Card
          title="Состояние инстанса"
          badge={
            <Badge tone="warn">
              движок: {engine.model_id ?? "—"}
            </Badge>
          }
        >
          <EmptyState
            title="Монитор недоступен, движок не отвечает"
            hint="monitor.sh не смог получить телеметрию (движок загружается или не отвечает на запросы). Данные обновятся, как только монитор восстановится."
          />
          <Stats
            items={[
              { label: "model_id", value: engine.model_id ?? "—" },
              { label: "state", value: engine.state },
              { label: "контекст", value: fmtContext(engine.context) },
              { label: "слоты", value: num(engine.parallel) },
            ]}
          />
        </Card>
      </div>
    );
  }

  const inst = monitor.instance ?? {};
  const model = monitor.model ?? {};
  const work: MonitorWork = monitor.work ?? {};
  const rates = monitor.rates ?? {};
  const topo = monitor.topology ?? null;
  const devices = monitor.devices ?? [];
  const recent = monitor.recent ?? [];
  const totals = monitor.totals ?? {};
  const activity = monitor.activity ?? null;
  const slots: MonitorSlot[] = work.slots ?? [];
  const liveReqs = work.requests ?? [];

  const slotCount = work.slots_effective ?? engine.parallel ?? 16;
  const byIndex = new Map<number, MonitorSlot>();
  slots.forEach((s, i) => {
    const key = typeof s.slot === "number" ? s.slot : i;
    byIndex.set(key, s);
  });
  const cells: MonitorSlot[] = [];
  for (let i = 0; i < slotCount; i++) cells.push(byIndex.get(i) ?? { slot: i, state: "idle" });

  const activeCount = cells.filter((c) => c.state && c.state !== "idle").length;
  // a lone request runs on the engine's solo GEN path and holds no slot, so
  // the slot grid stays empty while work.active counts it
  const workActive = work.active ?? activeCount;
  const soloCount = work.outside_slots ?? 0;
  const uptime = fmtUptime(inst.boot_time ?? null, snapshot.ts);
  // how old the monitor snapshot is, in seconds — ticks with every SSE frame
  const freshS = Math.max(0, snapshot.ts - (monitor.sampled_at ?? snapshot.ts));
  const cacheTokens = slots.reduce((s, c) => s + (c.held_tokens ?? 0), 0);
  const evRows = (activity?.events ?? []).slice(-12).reverse();

  return (
    <div className="strata">
      <div className="strata-grid">
        <Card
          title="Инстанс"
          badge={<Badge tone={stateTone(inst.state)}>{inst.state ?? "—"}</Badge>}
        >
          <Stats
            items={[
              { label: "server", value: inst.server ?? "—" },
              { label: "boot time", value: fmtClock(inst.boot_time ?? null) },
              { label: "аптайм", value: uptime },
              { label: "id", value: inst.id ?? "—" },
              { label: "источник", value: monitor.source ?? "—" },
              {
                label: "свежесть монитора",
                value: `${num(freshS, 1)} с назад`,
                tone: freshS < 10 ? "ok" : "warn",
              },
            ]}
          />
        </Card>

        <Card
          title="Модель"
          badge={model.loaded === false ? <Badge tone="warn">не загружена</Badge> : <Badge tone="ok">загружена</Badge>}
        >
          <Stats
            items={[
              { label: "id", value: model.id ?? engine.model_id ?? "—" },
              { label: "контекст", value: fmtContext(model.context ?? engine.context) },
              { label: "слоты", value: `${num(work.slots_effective ?? engine.parallel)} / ${num(work.slots_requested ?? engine.parallel)}` },
              { label: "групп", value: num(work.groups) },
              { label: "запросов с загрузки", value: fmtTok(totals.requests) },
              { label: "prompt токенов", value: fmtTok(totals.prompt_tokens) },
              { label: "output токенов", value: fmtTok(totals.output_tokens) },
            ]}
          />
        </Card>

        <Card title="Очередь" badge={<Badge tone={(work.queued ?? 0) > 0 ? "warn" : "dim"}>{num(work.queued ?? 0)} в очереди</Badge>}>
          <Stats
            items={[
              { label: "queued", value: num(work.queued) },
              { label: "waiting", value: num(work.waiting) },
              { label: "active", value: num(workActive) },
              { label: "занятых слотов", value: num(work.occupied_slots ?? activeCount) },
              { label: "вне слотов", value: num(work.outside_slots) },
              { label: "старейшее в очереди", value: work.oldest_queue_s != null ? `${num(work.oldest_queue_s, 1)} с` : "—" },
              { label: "admission rejected", value: num(work.admission_rejected) },
              { label: "queue timeouts", value: num(work.queue_timeouts) },
              { label: "client disconnect cancels", value: num(work.client_disconnect_cancels) },
            ]}
          />
        </Card>

        <Card
          title="Скорость"
          badge={
            <Badge tone={activeCount > 0 ? "ok" : "dim"}>
              output всего: {fmtTok(rates.output_tokens_server_counter)}
            </Badge>
          }
        >
          <Stats
            items={[
              { label: "answer, tok/s", value: num(rates.answer_tok_s, 1) },
              { label: "prefill, tok/s", value: num(rates.prefill_tok_s, 1) },
              { label: "окно замера", value: rates.answer_window_s != null ? `${num(rates.answer_window_s, 1)} с` : "—" },
            ]}
          />
          <div className="speed-mini-grid">
            <div className="speed-mini">
              <div className="speed-mini-title">answer, tok/s</div>
              <Chart times={hist.times} values={[hist.ans0]} specs={ANSWER_SPEC} height={80} windowSec={60} fmt={(v) => num(v, 1)} />
            </div>
            <div className="speed-mini">
              <div className="speed-mini-title">prefill, tok/s</div>
              <Chart times={hist.times} values={[hist.pre0]} specs={PREFILL_LIVE_SPEC} height={80} windowSec={60} fmt={(v) => num(v, 0)} />
            </div>
            <div className="speed-mini">
              <div className="speed-mini-title">активных запросов</div>
              <Chart times={hist.times} values={[hist.act0]} specs={ACTIVE_SPEC} height={80} windowSec={60} fmt={(v) => num(v, 0)} yMinFixed={0} />
            </div>
          </div>
          <div className="hint">история за 1 мин · шаг потока 500 мс, монитор обновляется раз в 1 с</div>
        </Card>

        <Card
          wide
          title="Скорости по запросам и слотам"
          badge={<Badge tone="dim">{recent.length} запросов в кольце</Badge>}
        >
          <div className="speed-mini-grid">
            <div className="speed-mini">
              <div className="speed-mini-title">decode, tok/s</div>
              <Chart times={reqHist.times} values={[reqHist.dec]} specs={DECODE_SPEC} height={80} windowSec={60} fmt={(v) => num(v, 1)} />
            </div>
            <div className="speed-mini">
              <div className="speed-mini-title">prefill, tok/s (новые токены)</div>
              <Chart times={reqHist.times} values={[reqHist.pre]} specs={PREFILL_SPEC} height={80} windowSec={60} fmt={(v) => num(v, 0)} />
            </div>
            <div className="speed-mini">
              <div className="speed-mini-title">TTFT, с</div>
              <Chart times={reqHist.times} values={[reqHist.ttft]} specs={TTFT_SPEC} height={80} windowSec={60} fmt={(v) => num(v, 2)} />
            </div>
          </div>
          <div className="hint">
            по завершённым запросам из кольца recent, окно 1 мин; prefill — только токены вне prompt cache
          </div>
          <div className="speeds-grid">
            {Array.from({ length: slotCount }, (_, c) => {
              const cur = lastFinite(slotHist.series[c] ?? []);
              return (
                <div key={c} className={`speed-cell${cur == null ? " speed-cell-idle" : ""}`}>
                  <div className="speed-head">
                    <span className="mono">#{c}</span>
                    <span className="mono speed-val">{cur != null ? num(cur, 1) : "—"}</span>
                  </div>
                  <Sparkline times={slotHist.times} values={[slotHist.series[c] ?? []]} color={C.green} fill={FILL.green} height={26} windowSec={60} />
                </div>
              );
            })}
          </div>
          <div className="hint">
            послестопная скорость, tok/s · история 60 с · монитор обновляется раз в 1 с
            {soloCount > 0 && " · сейчас solo-запрос вне слотов — ячейки выше пустуют"}
          </div>
        </Card>

        <Card
          wide
          title={`Слоты (занято ${activeCount} из ${slotCount})`}
          badge={
            <>
              {soloCount > 0 && (
                <Badge tone="info">solo: {num(soloCount)} вне слотов</Badge>
              )}
              <span className="legend-chip">
                <i style={{ background: "#7c8698" }} />idle
              </span>
              <span className="legend-chip">
                <i style={{ background: "#5b9dff" }} />reading
              </span>
              <span className="legend-chip">
                <i style={{ background: "#34d399" }} />decoding
              </span>
              <span className="legend-chip">
                <i style={{ background: "#a78bfa" }} />кэш {fmtTok(cacheTokens)} tok
              </span>
            </>
          }
        >
          <div className="slots-grid">
            {cells.map((c, i) => {
              const state = c.state ?? "idle";
              const active = state !== "idle";
              const held = c.held_tokens ?? 0;
              return (
                <div key={typeof c.slot === "number" ? c.slot : i} className={`slot-cell ${slotStateClass(state)}`}>
                  <div className="slot-head">
                    <span className="slot-num">#{typeof c.slot === "number" ? c.slot : i}</span>
                    <span className="slot-grp">G{c.group ?? "–"}</span>
                    <span className="slot-state">{state}</span>
                  </div>
                  {active ? (
                    <div className="slot-body">
                      <div className="slot-line">
                        <span className="slot-k">held</span>
                        <span className="slot-v mono">{fmtTok(held)} tok</span>
                      </div>
                      <div className="slot-line">
                        <span className="slot-k">tok/s</span>
                        <span className="slot-v mono">{c.tok_s != null ? num(c.tok_s, 1) : "—"}</span>
                      </div>
                      {c.prompt_tokens != null && (
                        <div className="slot-line">
                          <span className="slot-k">prompt</span>
                          <span className="slot-v mono">{fmtTok(c.prompt_tokens)} tok</span>
                        </div>
                      )}
                      {c.generated != null && (
                        <div className="slot-line">
                          <span className="slot-k">gen</span>
                          <span className="slot-v mono">{fmtTok(c.generated)} tok</span>
                        </div>
                      )}
                      {c.elapsed_s != null && (
                        <div className="slot-line">
                          <span className="slot-k">время</span>
                          <span className="slot-v mono">{num(c.elapsed_s, 1)} с</span>
                        </div>
                      )}
                      {c.request_id && (
                        <div className="slot-line">
                          <span className="slot-k">req</span>
                          <span className="slot-v mono slot-req" title={c.request_id}>{c.request_id}</span>
                        </div>
                      )}
                    </div>
                  ) : (
                    <div className="slot-body slot-body-idle">
                      {held > 0 ? <>кэш<br />{fmtTok(held)} tok</> : "ожидание"}
                    </div>
                  )}
                </div>
              );
            })}
          </div>
          <div className="hint">
            кэш — токены диалога, удержанные слотом между запросами (prompt cache);
            одиночный запрос без параллельных движок ведёт solo-путём (GEN) и слот не занимает —
            его скорость видна в карточках «Скорость»
          </div>
        </Card>

        <Card
          wide
          title="Живые запросы"
          badge={<Badge tone={liveReqs.length > 0 ? "ok" : "dim"}>{liveReqs.length} в работе</Badge>}
        >
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>id</th>
                  <th>state</th>
                  <th>маршрут</th>
                  <th className="num">prompt</th>
                  <th className="num">out</th>
                  <th className="num">t/s</th>
                  <th className="num">1-й токен</th>
                </tr>
              </thead>
              <tbody>
                {liveReqs.length === 0 && (
                  <tr><td colSpan={7} className="muted">нет активных запросов — движок простаивает</td></tr>
                )}
                {liveReqs.slice(0, 8).map((r) => {
                  const route = r.replica != null || r.slot != null
                    ? `${r.replica != null ? `R${r.replica}/` : ""}S${r.slot ?? "--"}`
                    : "solo";
                  const rate =
                    r.slot != null
                      ? slots.find((s) => s.request_id === r.id && s.slot === r.slot)?.tok_s ?? null
                      : null;
                  const promptLabel =
                    r.state === "reading" && r.prompt_read != null
                      ? `${num(r.prompt_read)}/${num(r.prompt_tokens)}`
                      : fmtTok(r.prompt_tokens);
                  return (
                    <tr key={r.id ?? ""}>
                      <td className="mono">{r.id}</td>
                      <td className={`mono ${r.state === "decoding" ? "tone-ok" : r.state === "reading" ? "tone-warn" : ""}`}>
                        {r.state}
                      </td>
                      <td className="mono">
                        {route}
                        {r.group != null ? ` · G${r.group}` : ""}
                      </td>
                      <td className="num">{promptLabel}</td>
                      <td className="num">{fmtTok(r.generated)}</td>
                      <td className="num">{rate != null ? num(rate, 1) : "—"}</td>
                      <td className="num">{r.first_engine_token_s != null ? `${num(r.first_engine_token_s, 2)} с` : "—"}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          <div className="hint">
            live-запросы движка (панель REQUESTS монитора); solo-запрос идёт без слота — маршрут «solo»
          </div>
        </Card>

        <Card
          wide
          title="Устройства движка"
          badge={topo ? <Badge tone="dim">{topo.mode ?? "—"}</Badge> : undefined}
        >
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>GPU</th>
                  <th>память</th>
                  <th className="num">util</th>
                  <th className="num">темп.</th>
                  <th className="num">мощн.</th>
                  <th>PCIe</th>
                </tr>
              </thead>
              <tbody>
                {devices.length === 0 && (
                  <tr><td colSpan={6} className="muted">нет данных об устройствах</td></tr>
                )}
                {devices.map((d) => (
                  <tr key={d.index}>
                    <td className="mono">#{d.index} · {d.name}</td>
                    <td className="mono">{gib(d.mem_used)} / {gib(d.mem_total, 0)} ГиБ</td>
                    <td className="num">{num(d.util)} %</td>
                    <td className="num">{num(d.temp)} °C</td>
                    <td className="num">{num(d.power, 0)} / {num(d.power_limit, 0)} Вт</td>
                    <td className="mono">
                      gen{d.pcie_gen ?? "?"}×{d.pcie_width ?? "?"}
                      {d.pcie_gen_max != null && (d.pcie_gen_max !== d.pcie_gen || d.pcie_width_max !== d.pcie_width)
                        ? ` (макс gen${d.pcie_gen_max}×${d.pcie_width_max})`
                        : ""}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {topo && (topo.stages ?? []).length > 0 && (
            <div className="hint topo-line">
              {(topo.stages ?? []).map((s) =>
                `stage ${s.stage}: слои ${s.layer_start}–${s.layer_end} → GPU ${s.device_index}`,
              ).join(" · ")}
              {" · источник: "}{topo.source ?? "—"}
            </div>
          )}
        </Card>

        <Card wide title="Последние запросы" badge={<Badge tone="dim">{recent.length} в кольце</Badge>}>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>время</th>
                  <th>id</th>
                  <th className="num">длит.</th>
                  <th>finish</th>
                  <th className="num">prompt</th>
                  <th className="num">кэш-повтор</th>
                  <th className="num">output</th>
                  <th className="num">prefill</th>
                  <th className="num">decode</th>
                  <th className="num">1-й токен</th>
                </tr>
              </thead>
              <tbody>
                {recent.length === 0 && (
                  <tr><td colSpan={10} className="muted">запросов ещё не было</td></tr>
                )}
                {recent.slice(0, 10).map((r) => {
                  const reuse = r.prompt_tokens ? ((r.reused ?? 0) / r.prompt_tokens) * 100 : null;
                  return (
                    <tr key={r.id ?? r.time}>
                      <td className="mono">{fmtClock(r.time ?? null)}</td>
                      <td className="mono">{r.id}</td>
                      <td className="num">{num(r.duration_s, 1)} с</td>
                      <td className="mono">{r.finish ?? "—"}</td>
                      <td className="num">{fmtTok(r.prompt_tokens)}</td>
                      <td className="num">{reuse != null ? `${num(reuse, 0)} %` : "—"}</td>
                      <td className="num">{fmtTok(r.output_tokens)}</td>
                      <td className="num">{num(r.prompt_ms, 0)} мс</td>
                      <td className="num">{num(r.decode_ms, 0)} мс</td>
                      <td className="num">{num(r.first_engine_token_s, 2)} с</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          <div className="hint">кэш-повтор — доля prompt-токенов, переиспользованных из prompt cache</div>
        </Card>

        <Card
          wide
          title="События движка"
          badge={
            activity?.available === false
              ? <Badge tone="warn">недоступны</Badge>
              : <Badge tone="dim">seq {activity?.last_seq ?? "—"}</Badge>
          }
        >
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th className="num">seq</th>
                  <th>время</th>
                  <th>request</th>
                  <th>событие</th>
                  <th>outcome</th>
                </tr>
              </thead>
              <tbody>
                {evRows.length === 0 && (
                  <tr><td colSpan={5} className="muted">событий нет</td></tr>
                )}
                {evRows.map((e) => (
                  <tr key={e.seq}>
                    <td className="num mono">{e.seq}</td>
                    <td className="mono">{fmtClock(e.at ?? null)}</td>
                    <td className="mono">{e.request_id ?? "—"}</td>
                    <td className="mono">{e.event}</td>
                    <td className="mono">{e.outcome ?? "—"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </Card>
      </div>
      <div className="hint">
        источник: monitor.sh --once --json (снимок обновляется фоновым потоком раз в 1 с); снимок от {fmtClock(monitor.sampled_at ?? null)}
      </div>
    </div>
  );
}
