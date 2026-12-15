// Strata: a read-only mirror of the engine's /v1/telemetry snapshot — instance, model,
// queue, rates (with live history), slot grid with conversation-cache
// occupancy, engine-side GPUs, layer topology and recent requests. Every
// number refreshes with the SSE stream; the monitor snapshot itself is
// refreshed by a background thread at 1 Hz. The engine's activity event log
// used to render here and was removed: a table of seq/outcome rows told the
// operator nothing the progress card does not, and it ate a full-width card.

import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import {
  fmtClock,
  fmtContext,
  fmtNum,
  fmtUptime,
  effRequestState,
  liveActive,
  monitorUrl,
  speedHist,
  type MonitorLive,
  type MonitorRequest,
  type MonitorSlot,
  type MonitorWork,
  type StateSnapshot,
} from "../api";
import { Chart, Sparkline, type SeriesSpec } from "../components/Chart";
import { CtxBar } from "../components/CtxBar";
import { Badge, Card, Disclosure, EmptyState, Stats, type BadgeTone } from "../components/ui";
import { C, FILL } from "../palette";


const ANSWER_SPEC: SeriesSpec[] = [
  { label: "answer, tok/s", color: C.green, fill: FILL.green },
  // the averaged line the bouncing per-request rate is read against: the
  // trailing 30 s mean of the plotted series, in the same tok/s
  { label: "среднее, tok/s", color: C.amber },
];
const PREFILL_LIVE_SPEC: SeriesSpec[] = [{ label: "prefill, tok/s", color: C.cyan, fill: FILL.cyan }];
const ACTIVE_SPEC: SeriesSpec[] = [{ label: "активных запросов", color: C.amber, fill: FILL.amber }];
// host-wide PCIe link traffic (all GPUs summed) as a single aggregate
// line: the rx+tx sum — the load of the link, the way %io on the disk card
// is the load of the disk. The separate rx/tx numbers are deliberately not
// shown; a host whose cards do not report the NVML counters keeps nulls — a
// gap, not zero traffic
const PCIE_SPEC: SeriesSpec[] = [
  { label: "pcie io, МиБ/с", color: C.cyan, fill: FILL.cyan },
  // the averaged line, like the answer chart's: a trailing 30 s mean of the
  // plotted series, solid amber so it reads as the same quantity averaged
  { label: "среднее, МиБ/с", color: C.amber },
];

// the live-requests table caps its rows; the badge above still counts every
// request, so the cap must say so instead of silently dropping the tail
const LIVE_REQ_ROWS = 8;

/**
 * Seconds a live request has been running, from the engine's own admission stamp
 * (epoch seconds) against the snapshot clock — the timing of a request the
 * engine has not started counting tokens for yet.
 */
function elapsedSince(stamp: number | null | undefined, now: number): number | null {
  if (stamp == null || !Number.isFinite(stamp)) return null;
  const s = now - stamp;
  return s >= 0 && s < 86400 ? s : null;
}

// finish reason → badge label/tone, matching the engine web app's Monitor tab
const FINISH: Record<string, { label: string; tone: BadgeTone }> = {
  stop: { label: "Done", tone: "ok" },
  length: { label: "Max tokens", tone: "info" },
  cancel: { label: "Stopped", tone: "warn" },
  disconnect: { label: "Closed", tone: "warn" },
  error: { label: "Error", tone: "err" },
  timeout: { label: "Timeout", tone: "warn" },
};

// the engine's own state words arrive lowercase; the UI's status labels are
// capitalised («Done», «Thinking», «Stopped»), so every state word the view
// prints takes the same shape — otherwise the same word shows up in two
// cases side by side (the «Thinking» chip above a «thinking» badge)
const cap = (s?: string | null): string => (s ? s.charAt(0).toUpperCase() + s.slice(1) : "");

// one tone per effective request state, shared by the progress rows and the
// live-request table so the badge text and its colour cannot disagree
function taskTone(state: string): BadgeTone {
  if (state === "generating" || state === "decoding") return "ok";
  if (state === "reading" || state === "thinking") return "info";
  return "dim";
}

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

export function Strata({
  snapshot,
  points,
}: {
  snapshot: StateSnapshot | null;
  points: StateSnapshot[];
}) {
  // live history of rates / active slots for the chart (500 ms ticks),
  // shared with the dashboard's copy (speedHist in api.ts): the zero-filled
  // series — engine state known (loaded or stopped) means nothing generates,
  // so idle and model-load stretches read a flat zero; only an unproven
  // engine state stays a gap.
  const hist = useMemo(() => speedHist(points), [points]);
  // the PCIe charts exist only where a card has a throughput source (NVML
  // on NVIDIA, RSMI on AMD); elsewhere they are hidden, not drawn empty
  const pcieOk = (snapshot?.gpus ?? []).some((g) => g.pcie_counters === true);

  // per-slot decode speed history (60 s) from the SSE points; the monitor
  // cache behind it refreshes every 1 s, so the grid steps at that rate
  const slotHist = useMemo(() => {
    if (points.length === 0) return { times: [] as number[], series: [] as number[][] };
    const t0 = points[points.length - 1].ts - 60;
    let i = points.length - 1;
    while (i >= 0 && points[i].ts >= t0) i--;
    const win = points.slice(i + 1);
    const times = win.map((p) => p.ts);
    // columns are keyed by the slot's own number, not its list position: a
    // sparse numbering (1-based, gaps) must keep its column instead of
    // silently vanishing past the dense count — the grid reads the same
    // number, and the window max (not the last frame's length) keeps a
    // column alive after its slot drops out of the current snapshot
    let maxSlot = -1;
    for (const p of win) {
      (p.strata?.monitor?.work?.slots ?? []).forEach((s, idx) => {
        const k = typeof s.slot === "number" ? s.slot : idx;
        if (k > maxSlot) maxSlot = k;
      });
    }
    const n = maxSlot + 1;
    // zero vs gap, same rule as the «Скорость» charts (api.ts speedHist): a
    // verifiably UP engine that reports no slot rate this tick (idle, or a
    // telemetry poll gone stale mid-load) is truly not generating, so the
    // line sits at the floor through the load instead of tearing. When the
    // engine is DOWN or its state is unproven (poll timed out, may be
    // mid-generation) the tick is a gap — an empty stretch beats a fake zero
    const series: (number | null)[][] = Array.from({ length: n }, () => []);
    for (const p of win) {
      const zeroFill = p.strata?.engine?.up === true;
      const bySlot = new Map<number, number>();
      (p.strata?.monitor?.work?.slots ?? []).forEach((s, idx) => {
        const k = typeof s.slot === "number" ? s.slot : idx;
        if (s.tok_s != null) bySlot.set(k, s.tok_s);
      });
      for (let c = 0; c < n; c++) {
        const v = bySlot.get(c);
        series[c].push(v != null ? v : zeroFill ? 0 : null);
      }
    }
    return { times, series };
  }, [points]);

  /* live-task wrapping state: the progress card lists every live request in
     lines of at most four; a full line stretches to the card width, a trailing
     partial line keeps its natural column width instead (the tail items get an
     inline flex-grow: 0 — pure CSS cannot say "do not stretch when the line
     above is full"). The hooks stay above the early returns below so the hook
     order never changes with the snapshot state. */
  const listRef = useRef<HTMLDivElement | null>(null);
  const [listW, setListW] = useState(0);
  // the list element exists only while the engine is up, the monitor answered
  // and at least one request is live — the effect re-attaches when that flips
  const listMounted =
    (snapshot?.strata?.monitor?.work?.requests ?? []).length > 0 &&
    !!snapshot?.strata?.engine?.up &&
    !!snapshot?.strata?.monitor;
  useLayoutEffect(() => {
    const el = listRef.current;
    if (!el) return;
    setListW(el.clientWidth);
    const ro = new ResizeObserver(() => setListW(el.clientWidth));
    ro.observe(el);
    return () => ro.disconnect();
  }, [listMounted]);

  /* the engine's reasoning phase can be shorter than the monitor's 1 Hz
     sampling (measured on the rig: thinking lasted ~1.1 s between reading and
     answering), so a sample that does catch it renders a flash no human sees.
     The Thinking chip holds the state for two seconds after the last thinking
     sample — the hook sits here, above the early returns, reading the raw
     snapshot so the hook order never changes. */
  const phaseThinking = (snapshot?.strata?.monitor?.live?.phase ?? "") === "thinking";
  /* the /metrics `live` block carries the phase of the newest admitted request
     only — the engine merges live_reqs[-1] into it (server.py metrics()), and
     no endpoint exposes the phase of the other streams (slots and telemetry
     carry the coarse reading/decoding state). So the chip can name the one
     stream it actually tracks: the
     live request with the largest admitted_at is the one the live block
     describes, and its slot is what the chip shows next to «Thinking». */
  const reqsNow = snapshot?.strata?.monitor?.work?.requests ?? [];
  const newestReq =
    reqsNow.length > 0
      ? reqsNow.reduce((best, r) => ((r.admitted_at ?? 0) > (best.admitted_at ?? -1) ? r : best))
      : null;
  const trackedSlot = newestReq?.slot ?? null;
  const trackedId = newestReq?.id ?? null;
  const [thinkSeenAt, setThinkSeenAt] = useState(0);
  const [thinkSlot, setThinkSlot] = useState<number | null>(null);
  useEffect(() => {
    if (phaseThinking) {
      setThinkSeenAt(Date.now());
      setThinkSlot(trackedSlot);
    }
  }, [phaseThinking, trackedSlot]);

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
    const unknown = engine?.known === false;
    return (
      <div className="strata">
        <Card title="Состояние инстанса">
          <EmptyState
            title={unknown ? "Состояние движка неизвестно" : "Движок остановлен"}
            hint={unknown
              ? "Strata не ответила на опрос (таймаут или некорректный ответ) — это не подтверждённая остановка. Повтор через несколько секунд; запуск и остановка моделей заблокированы, пока состояние неизвестно."
              : "Strata не отвечает — запустите модель на вкладке «Модели». Метрики системы на вкладке «Дашборд» продолжают собираться."}
          />
          <Stats
            items={[
              { label: "state", value: engine?.state ?? (unknown ? "unknown" : "stopped") },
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
            hint="движок не отдал /v1/telemetry (загружается или не отвечает на запросы). Данные обновятся, как только монитор восстановится."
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
  const slots: MonitorSlot[] = work.slots ?? [];
  const liveReqs = work.requests ?? [];

  // last-resort fallback is the number of slots telemetry actually carries,
  // never a hardcoded 16
  const slotCount = work.slots_effective ?? engine.parallel ?? slots.length;
  // A model that declares no slots runs one request at a time and holds no slot
  // grid, so the «Слоты» card is an empty frame and «Живые запросы» repeats the
  // progress card line for line; both are dropped there. The engine's own live
  // answer (work.slots_effective) keeps the grid when the declared parallel is
  // unknown (0) while the engine did start slots: some engines report no
  // parallel in /v1/models, and the config fallback can miss a starter form it
  // does not parse — telemetry names the slots it actually runs.
  const soloEngine = slotCount <= 1;
  // columns of the speed card's mini grid: answer + prefill always, the
  // active-request line only when the engine can parallelise, PCIe when the
  // cards report throughput
  const speedCols = 2 + (soloEngine ? 0 : 1) + (pcieOk ? 1 : 0);
  const byIndex = new Map<number, MonitorSlot>();
  slots.forEach((s, i) => {
    const key = typeof s.slot === "number" ? s.slot : i;
    byIndex.set(key, s);
  });
  const cells: MonitorSlot[] = [];
  // the grid spans the slots' own numbering, not 0..slotCount-1: slotHist
  // keys its columns by the slot number and its comment allows sparse
  // 1-based numbering with gaps — building from zero would show a phantom
  // slot #0 and hide the real last one. An empty snapshot keeps the dense
  // 0-based fallback (there is nothing to key by)
  const keys = [...byIndex.keys()];
  const lo = keys.length > 0 ? Math.min(...keys) : 0;
  const hi = keys.length > 0 ? Math.max(...keys, lo + slotCount - 1) : slotCount - 1;
  for (let i = lo; i <= hi; i++) cells.push(byIndex.get(i) ?? { slot: i, state: "idle" });

  const activeCount = cells.filter((c) => c.state && c.state !== "idle").length;
  // a lone request runs on the engine's solo GEN path and holds no slot, so
  // the slot grid stays empty while work.active counts it
  const workActive = work.active ?? activeCount;
  const soloCount = work.outside_slots ?? null;
  // current-task state for the progress card: live requests by phase, the queue
  // depth, and an error in the last two minutes of finished requests. A
  // slot-less (parallel=0) model names its phase once for the whole engine, in
  // the /metrics `live` block, so requests with no slot read it from there
  const liveOp: MonitorLive | null = monitor.live ?? null;
  const opActive = liveActive(liveOp);
  /* one effective state per live request, read by the chips and the rows
     alike — the rules live in effRequestState (api.ts) and are shared with
     the dashboard's speed block, whose hand-copied version had drifted
     from this one (no queued guard, live state lent to every slot-less row) */
  const effState = (r: MonitorRequest): string => effRequestState(r, trackedId, liveOp);
  const readingReqs = liveReqs.filter((r) => effState(r) === "reading");
  // reasoning shows up as the engine's phase, not its state: live.state stays
  // "generating" while live.phase reads "thinking" (measured on the rig with a
  // step-by-step prompt; the reply also carried reasoning_content). A request
  // state of "thinking" is kept as a fallback in case a path ever reports it.
  const thinkingReqs = liveReqs.filter((r) => r.state === "thinking" || effState(r) === "thinking");
  const thinkingNow = thinkingReqs.length > 0 || (liveOp?.phase ?? "") === "thinking";
  // the 2 s hold from the hook above: without it a ~1 s phase caught by one
  // 1 Hz sample lights the chip for a single render no human can see
  const thinkingShown = thinkingNow || Date.now() - thinkSeenAt < 2000;
  const decodingReqs = liveReqs.filter((r) => {
    const s = effState(r);
    return s === "decoding" || s === "generating";
  });
  const errRecent = recent.filter((r) => r.finish === "error" && snapshot.ts - (r.time ?? 0) < 120).length;
  const idleNow = !opActive && liveReqs.length === 0 && (work.queued ?? 0) === 0;
  const uptime = fmtUptime(inst.boot_time ?? null, snapshot.ts);
  const heldKnown = slots
    .map((c) => c.held_tokens)
    .filter((v): v is number => v != null);
  // A slot that did not report its cache makes the total unknown; summing
  // only the known ones would present a partial number as the whole.
  const cacheTokens = slots.length > 0 && heldKnown.length === slots.length
    ? heldKnown.reduce((s, v) => s + v, 0)
    : null;

  // rows across: items fit while k*natural + (k-1)*gap <= width, gap 18 px,
  // natural = max(330 px floor, 25% - 13.5 px) — the same numbers as the CSS
  const LIST_GAP = 18;
  const perLine =
    listW > 0
      ? Math.max(1, Math.min(4, Math.floor((listW + LIST_GAP) / (Math.max(330, listW / 4 - 13.5) + LIST_GAP))))
      : 1;
  // the width one item takes in a full line (the row stretches to the card, so
  // this is what the rows above actually show); the trailing partial line gets
  // exactly this width, not its narrower natural basis — otherwise its items
  // read as a different size than the columns above
  const colW = perLine > 0 ? (listW - (perLine - 1) * LIST_GAP) / perLine : 0;
  // index where the trailing partial line starts, -1 when every line is full
  // (an empty list never reaches the partial case: 0 > perLine is false)
  const tailFrom =
    liveReqs.length > perLine && liveReqs.length % perLine !== 0
      ? Math.floor(liveReqs.length / perLine) * perLine
      : -1;

  return (
    <div className="strata">
      <div className="strata-grid">
        <div className="strata-col">
        {/* one card of general facts: what is running (the model) and the
            instance that runs it — the two were the same block of information */}
        <Card
          title="Инстанс · модель"
          badge={
            <>
              {model.loaded == null ? (
                <Badge tone="dim">неизвестно</Badge>
              ) : model.loaded ? (
                <Badge tone="ok">загружена</Badge>
              ) : (
                <Badge tone="warn">модель не загружена</Badge>
              )}
              <a className="btn btn-sm" href={monitorUrl(engine?.port)} target="_blank" rel="noreferrer">
                Стандартный монитор ↗
              </a>
            </>
          }
        >
          {/* two rows: what runs, and what it has done — one row of 13 fields
              read as a wall of numbers */}
          <Stats
            items={[
              { label: "id модели", value: model.id ?? engine.model_id ?? "—" },
              { label: "контекст", value: fmtContext(model.context ?? engine.context) },
              { label: "слоты", value: `${num(work.slots_effective ?? engine.parallel)} / ${num(work.slots_requested ?? engine.parallel)}` },
              { label: "групп", value: num(work.groups) },
              { label: "аптайм", value: uptime },
            ]}
          />
          <Stats
            items={[
              { label: "запросов с загрузки", value: fmtTok(totals.requests) },
              { label: "prompt токенов", value: fmtTok(totals.prompt_tokens) },
              { label: "output токенов", value: fmtTok(totals.output_tokens) },
              { label: "boot time", value: fmtClock(inst.boot_time ?? null) },
              { label: "источник", value: monitor.source ?? "—" },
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
                {devices.map((d, i) => (
                  <tr key={`${d.index ?? "dev"}-${i}`}>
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

        </div>
        <div className="strata-col strata-col-right">
        <Card
          className="speed-card"
          title="Скорость"
          badge={
            <Badge tone={activeCount > 0 ? "ok" : "dim"}>
              output всего: {fmtTok(rates.output_tokens_server_counter)}
            </Badge>
          }
        >
          {/* an idle engine reports null rates (no measurement window between
              requests): that is «нет данных», not a measured 0 tok/s */}
          <Stats
            items={[
              { label: "answer, tok/s", value: num(rates.answer_tok_s, 1) },
              { label: "prefill, tok/s", value: num(rates.prefill_tok_s, 1) },
              { label: "окно замера", value: rates.answer_window_s != null ? `${num(rates.answer_window_s, 1)} с` : "—" },
            ]}
          />
          {/* how full the model's context window is: the busiest slot in
              multi mode, the engine's live operation when nothing sits in a
              slot (a solo request or a slot-less model) */}
          <CtxBar snapshot={snapshot} />
          {/* no titles above the charts: the legends carry the same text
              plus the live value, a title would only repeat it. A one-slot
              engine cannot parallelise, so its active-request line would
              sit at 0/1 forever — the chart is hidden there */}
          <div
            className={`speed-mini-grid${speedCols === 4 ? "" : speedCols === 3 ? " speed-mini-grid-3" : " speed-mini-grid-2"}`}
          >
            <div className="speed-mini">
              <Chart times={hist.times} values={[hist.ans0, hist.ansMean]} specs={ANSWER_SPEC} height={80} fill windowSec={60} fmt={(v) => num(v, 1)} yMinFixed={0} />
            </div>
            <div className="speed-mini">
              <Chart times={hist.times} values={[hist.pre0]} specs={PREFILL_LIVE_SPEC} height={80} fill windowSec={60} fmt={(v) => num(v, 0)} yMinFixed={0} />
            </div>
            {!soloEngine && (
              <div className="speed-mini">
                <Chart times={hist.times} values={[hist.act0]} specs={ACTIVE_SPEC} height={80} fill windowSec={60} fmt={(v) => num(v, 0)} yMinFixed={0} />
              </div>
            )}
            {pcieOk && (
              <div className="speed-mini">
                <Chart times={hist.times} values={[hist.pcieTotal, hist.pcieMean]} specs={PCIE_SPEC} height={80} fill windowSec={60} fmt={(v) => num(v, 0)} yMinFixed={0} />
              </div>
            )}
          </div>
        </Card>

        <Card
          wide
          className="progress-card"
          title="Прогресс текущей задачи"
          badge={<Badge tone={liveReqs.length > 0 ? "ok" : "dim"}>{liveReqs.length > 0 ? `${liveReqs.length} в работе` : "простой"}</Badge>}
        >
          <div className="task-chips">
            <span className={`state-chip idle${idleNow ? " on" : ""}`}><i />Idle</span>
            <span className={`state-chip queued${(work.queued ?? 0) > 0 ? " on" : ""}`}>
              <i />Queued{(work.queued ?? 0) > 0 ? ` ×${work.queued}` : ""}
            </span>
            <span className={`state-chip reading${readingReqs.length > 0 ? " on" : ""}`}>
              <i />Reading{readingReqs.length > 1 ? ` ×${readingReqs.length}` : ""}
            </span>
            <span className={`state-chip thinking${thinkingShown ? " on" : ""}`}>
              <i />Thinking{thinkingShown && thinkSlot != null ? ` · S${thinkSlot}` : ""}
            </span>
            <span className={`state-chip generating${decodingReqs.length > 0 ? " on" : ""}`}>
              <i />Generating{decodingReqs.length > 1 ? ` ×${decodingReqs.length}` : ""}
            </span>
            <span className={`state-chip error${errRecent > 0 ? " on" : ""}`}><i />Error</span>
          </div>
          {/* live requests wrap into lines of at most four; a trailing partial
              line keeps its natural column width instead of stretching across
              the card (flex-grow: 0 from the tailFrom computation above) */}
          {liveReqs.length === 0 ? (
            /* the idle state is drawn as a row of the same shape as a live one,
               so the card does not change height when a request starts */
            <div className="task-list">
              <div className="task-row task-row-idle">
                <Badge tone="dim">Idle</Badge>
                <div className="task-body">
                  {/* no text: the dim badge and the Idle chip already carry the
                      state, and Russian words next to the English badges were
                      the language mix the user saw */}
                  <div className="task-line" />
                  <div className="progress task-progress">
                    <i style={{ width: "0%" }} />
                  </div>
                </div>
              </div>
            </div>
          ) : (
            <div className="task-list" ref={listRef}>
              {/* every live request gets a row — the badge counts them all, so
                  the list must too (a cap once showed 8 of 17) */}
              {liveReqs.map((r, i) => {
                // a request on a slot carries its own counters; a slot-less
                // (parallel=0) request has none in telemetry, and the engine
                // reports its progress in the /metrics `live` block instead —
                // but that block follows the tracked request only, so it is
                // not lent to other slot-less (queued) rows
                const isTracked = trackedId != null && r.id === trackedId;
                // queued never borrows the live block's counters either: when
                // every visible request waits, the tracked row is a queued
                // one, and the live block still describes an older request
                const lv = isTracked && r.slot == null && r.state !== "queued" ? liveOp : null;
                /* the tracked row says «thinking» while the Thinking chip is
                   lit — the chip holds the phase for 2 s after the last
                   sample (the phase is shorter than the 1 Hz monitor), and a
                   badge reverting to «generating» while the chip still reads
                   Thinking is the contradiction the user saw; a queued row
                   never takes it — it waits, no matter what the chip holds */
                const state = isTracked && thinkingShown && effState(r) !== "queued" ? "thinking" : effState(r);
                const total = r.prompt_tokens ?? lv?.prompt_total ?? lv?.prompt_tokens ?? null;
                const read = r.prompt_read ?? lv?.prompt_read ?? null;
                const gen = r.generated ?? lv?.generated ?? null;
                const max = lv?.max_tokens ?? null;
                const rate =
                  r.slot != null
                    ? slots.find((s) => s.request_id === r.id && s.slot === r.slot)?.tok_s ?? null
                    : lv?.tok_s ?? null;
                // unknown counters stay unknown: no 0/0 and no invented 0 %
                const readPct = total != null && total > 0 && read != null
                  ? Math.min(100, Math.round((read / total) * 100))
                  : null;
                const genPct = max != null && max > 0 && gen != null
                  ? Math.min(100, Math.round((gen / max) * 100))
                  : null;
                const waited =
                  state === "queued"
                    ? elapsedSince(r.queued_at, snapshot.ts)
                    : state === "reading" || state === "admitted"
                      ? elapsedSince(r.admitted_at, snapshot.ts)
                      : null;
                const nums =
                  state === "reading" && total != null && total > 0 && read != null && readPct != null
                    ? `${fmtTok(read)} / ${fmtTok(total)} токенов · ${readPct} %`
                    : gen != null && gen > 0
                      ? `${fmtTok(gen)} токенов${max ? ` / ${fmtTok(max)}` : ""}${rate != null ? ` · ${num(rate, 1)} t/s` : ""}`
                      : (total != null && total > 0) || waited != null
                        ? `${total != null && total > 0 ? `${fmtTok(total)} prompt${waited != null ? " · " : ""}` : ""}${waited != null ? `${num(waited, 1)} с` : ""}`
                        : null;
                const bar =
                  state === "reading" && readPct != null
                    ? readPct
                    : genPct != null && (state === "generating" || state === "thinking")
                      ? genPct
                      : null;
                return (
                  <div
                    key={`${r.id ?? "req"}-${i}`}
                    className="task-row"
                    style={tailFrom >= 0 && i >= tailFrom ? { flex: `0 0 ${colW}px` } : undefined}
                  >
                    <Badge tone={taskTone(state)}>{cap(state)}</Badge>
                    <div className="task-body">
                      <div className="task-line">
                        {/* the coloured badge is the status; a Russian phrase
                            next to it was the same information in a second
                            language and flickered between the two */}
                        {nums !== null && <span className="mono task-nums">{nums}</span>}
                      </div>
                      {/* the track is always there: a row whose bar appears
                          mid-flight would otherwise grow the card. The fill
                          appears only when a real percentage is known. */}
                      <div className="progress task-progress">
                        {bar != null && <i style={{ width: `${bar}%` }} />}
                      </div>
                    </div>
                    {r.slot != null && <span className="mono task-route">S{r.slot}</span>}
                  </div>
                );
              })}
            </div>
          )}
        </Card>
        </div>

        {/* a slot-less model has no grid to show, and its single request already
            fills the progress card, so both cards draw only for a slotted engine */}
        {!soloEngine && (
        <Card
          wide
          title={`Слоты (занято ${activeCount} из ${slotCount})`}
          badge={
            <>
              {soloCount != null && soloCount > 0 && (
                <Badge tone="info">solo: {num(soloCount)} вне слотов</Badge>
              )}
              <span className="legend-chip">
                <i style={{ background: "var(--dim)" }} />Idle
              </span>
              <span className="legend-chip">
                <i style={{ background: "var(--slot-read)" }} />Reading
              </span>
              <span className="legend-chip">
                <i style={{ background: "var(--green)" }} />Decoding
              </span>
              <span className="legend-chip">
                <i style={{ background: "var(--violet)" }} />кэш {fmtTok(cacheTokens)} tok
              </span>
            </>
          }
        >
          <div className="slots-grid">
            {cells.map((c, i) => {
              const state = c.state ?? "idle";
              const active = state !== "idle";
              const held = c.held_tokens ?? null;
              const slotNum = typeof c.slot === "number" ? c.slot : i;
              return (
                <div key={`${slotNum}-${i}`} className={`slot-cell ${slotStateClass(state)}`}>
                  <div className="slot-head">
                    <span className="slot-num">#{typeof c.slot === "number" ? c.slot : i}</span>
                    <span className="slot-grp">G{c.group ?? "–"}</span>
                    <span className="slot-state">{cap(state)}</span>
                  </div>
                  {active ? (
                    <div className="slot-body">
                      <div className="slot-line">
                        <span className="slot-k">held</span>
                        <span className="slot-v mono">{held != null ? `${fmtTok(held)} tok` : "—"}</span>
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
                          <span className="slot-v mono slot-req" data-tip={c.request_id}>{c.request_id}</span>
                        </div>
                      )}
                    </div>
                  ) : (
                    <div className="slot-body slot-body-idle">
                      {held != null && held > 0 ? <>кэш<br />{fmtTok(held)} tok</> : "ожидание"}
                    </div>
                  )}
                  {/* per-slot speed history lives inside the slot's plate now */}
                  <div className="slot-spark">
                    <Sparkline
                      times={slotHist.times}
                      values={[slotHist.series[slotNum] ?? []]}
                      color={C.green}
                      fill={FILL.green}
                      height={26}
                      windowSec={60}
                    />
                  </div>
                </div>
              );
            })}
          </div>
          <div className="hint">
            кэш — токены диалога, удержанные слотом между запросами (prompt cache);
            одиночный запрос без параллельных движок ведёт solo-путём (GEN) и слот не занимает —
            его скорость видна в карточках «Скорость»
          </div>
          <div className="hint">
            кривые в плашках — послестопная скорость слота, tok/s · история 60 с ·
            монитор обновляется раз в 1 с · пропуски показаний рисуются разрывом
            {soloCount != null && soloCount > 0 && " · сейчас solo-запрос вне слотов — кривые пустуют"}
          </div>
        </Card>
        )}

        {!soloEngine && (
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
                {liveReqs.slice(0, LIVE_REQ_ROWS).map((r, i) => {
                  const route = r.replica != null || r.slot != null
                    ? `${r.replica != null ? `R${r.replica}/` : ""}S${r.slot ?? "--"}`
                    : "solo";
                  // the slot path reports its own counters; the slot-less path
                  // reports them in the /metrics `live` block — which follows
                  // the tracked request only, never other slot-less rows nor
                  // a queued one that happens to be tracked
                  const lv = trackedId != null && r.id === trackedId && r.slot == null && r.state !== "queued" ? liveOp : null;
                  const rate =
                    r.slot != null
                      ? slots.find((s) => s.request_id === r.id && s.slot === r.slot)?.tok_s ?? null
                      : lv?.tok_s ?? null;
                  const out = r.generated ?? lv?.generated ?? null;
                  // the badge text and tone both come from the same effective
                  // state (queued guard + tracked live phase), not from two
                  // different sources
                  const eff = effState(r);
                  const promptLabel =
                    eff === "reading" && (r.prompt_read ?? lv?.prompt_read) != null
                      ? `${num(r.prompt_read ?? lv?.prompt_read)}/${num(r.prompt_tokens ?? lv?.prompt_total)}`
                      : fmtTok(r.prompt_tokens ?? lv?.prompt_total);
                  return (
                    <tr key={`${r.id ?? "req"}-${i}`}>
                      <td className="mono">{r.id}</td>
                      <td className={`mono ${taskTone(eff) === "ok" ? "tone-ok" : taskTone(eff) === "info" ? "tone-warn" : ""}`}>
                        {cap(eff)}
                      </td>
                      <td className="mono">
                        {route}
                        {r.group != null ? ` · G${r.group}` : ""}
                      </td>
                      <td className="num">{promptLabel}</td>
                      <td className="num" data-tip={lv && opActive ? "счётчик из /metrics live (у соло-пути своих полей в телеметрии нет)" : undefined}>
                        {fmtTok(out)}
                      </td>
                      <td className="num">{rate != null ? num(rate, 1) : "—"}</td>
                      <td className="num">{r.first_engine_token_s != null ? `${num(r.first_engine_token_s, 2)} с` : "—"}</td>
                    </tr>
                  );
                })}
                {liveReqs.length > LIVE_REQ_ROWS && (
                  <tr>
                    <td colSpan={7} className="muted">
                      показано {LIVE_REQ_ROWS} из {liveReqs.length} — остальные скрыты
                    </td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
          <div className="hint">
            live-запросы движка (панель REQUESTS монитора); state — из телеметрии, a out и t/s соло-пути —
            из `/metrics live`, где движок ведёт эти счётчики
          </div>
        </Card>
        )}

        <Card wide title="Последние запросы" badge={<Badge tone="dim">{recent.length} в кольце</Badge>}>
          <Disclosure summary={`последние ${recent.length}`}>
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>время</th>
                    <th>id</th>
                    <th>статус</th>
                    <th className="num">длит.</th>
                    <th className="num">prompt</th>
                    <th className="num">кэш-повтор</th>
                    <th className="num">output</th>
                    <th className="num">prefill, t/s</th>
                    <th className="num">decode, t/s</th>
                    <th className="num">1-й токен</th>
                  </tr>
                </thead>
                <tbody>
                  {recent.length === 0 && (
                    <tr><td colSpan={10} className="muted">запросов ещё не было</td></tr>
                  )}
                  {recent.slice(0, 10).map((r, i) => {
                    // clamp: an engine anomaly (reused > prompt_tokens) would
                  // otherwise print «120 %» as if it were a real cache share
                  const reuse = r.prompt_tokens != null && r.prompt_tokens > 0 && r.reused != null
                    ? Math.max(0, Math.min(100, (r.reused / r.prompt_tokens) * 100))
                    : null;
                    // the engine web app's numbers: fresh tokens over the prefill
                    // window; decode over the decode window (the engine's own
                    // decode_tok_s is output_tokens/(decode_ms/1000) too). An
                    // unknown reused count makes fresh unknown, not full.
                    const fresh = r.prompt_tokens != null && r.reused != null
                    ? Math.max(0, r.prompt_tokens - r.reused)
                    : null;
                    const prefillRate = fresh != null && fresh > 0 && r.prompt_ms ? fresh / (r.prompt_ms / 1000) : null;
                    const decodeRate = r.output_tokens != null && r.decode_ms ? r.output_tokens / (r.decode_ms / 1000) : null;
                    const fin = FINISH[r.finish ?? ""];
                    return (
                      <tr key={`${r.id ?? r.time ?? "recent"}-${i}`}>
                        <td className="mono">{fmtClock(r.time ?? null)}</td>
                        <td className="mono">{r.id}</td>
                        <td>
                          {fin ? <Badge tone={fin.tone}>{fin.label}</Badge>
                               : <Badge tone="dim">{r.finish ?? "—"}</Badge>}
                        </td>
                        <td className="num">{num(r.duration_s, 1)} с</td>
                        <td className="num">{fmtTok(r.prompt_tokens)}</td>
                        <td className="num">{reuse != null ? `${num(reuse, 0)} %` : "—"}</td>
                        <td className="num">{fmtTok(r.output_tokens)}</td>
                        <td className="num" data-tip={r.prompt_ms != null ? `${num(r.prompt_ms, 0)} мс` : undefined}>
                          {prefillRate != null ? num(prefillRate, 0) : "—"}
                        </td>
                        <td className="num" data-tip={r.decode_ms != null ? `${num(r.decode_ms, 0)} мс` : undefined}>
                          {decodeRate != null ? num(decodeRate, 1) : "—"}
                        </td>
                        <td className="num">{num(r.first_engine_token_s, 2)} с</td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          </Disclosure>
          {recent.length > 10 && (
            <div className="hint">показаны последние 10 из {recent.length} в кольце</div>
          )}
          <div className="hint">кэш-повтор — доля prompt-токенов, переиспользованных из prompt cache</div>
        </Card>
      </div>
    </div>
  );
}
