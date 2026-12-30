// Strata: a read-only mirror of the engine's /v1/telemetry snapshot — instance, model,
// queue, rates (with live history), slot grid with conversation-cache
// occupancy, engine-side GPUs, layer topology and recent requests. Every
// number refreshes with the SSE stream; the monitor snapshot refreshes at 1 Hz.
// The speed CHARTS are the exception (charts-unification C1): they read the
// server ring through useRingHistory — one slice for every device.

import { useLayoutEffect, useMemo, useRef, useState } from "react";
import {
  fmtClock,
  fmtContext,
  fmtCount,
  fmtNum,
  fmtUptime,
  monitorUrl,
  type HistoryPoint,
  type MonitorRequest,
  type MonitorSlot,
  type MonitorWork,
  type StateSnapshot,
} from "../api";
import { Chart, Sparkline, type SeriesSpec } from "../components/Chart";
import { CtxBar } from "../components/CtxBar";
import {
  answerSpec,
  pcieAvgSpec,
  prefillSpec,
  useEngineActivity,
} from "../components/engineActivity";
import { useRingHistory } from "../hooks/useRingHistory";
import { TaskChips } from "../components/TaskChips";
import { Badge, Card, Disclosure, EmptyState, Stats, type BadgeTone } from "../components/ui";
import { t, useLang } from "../i18n";
import { C, FILL } from "../palette";
import { cacheTokensOf, MAX_SLOT_INDEX, slotColumn } from "./strataUtils";


// the answer/prefill/PCIe series specs are shared with the Dashboard tab
// (engineActivity.ts, resolved through t() at call time); only the
// active-request line is Strata's own
function activeSpec(): SeriesSpec[] {
  return [{ label: t("strata.lgActive"), color: C.amber, fill: FILL.amber }];
}

// the live-requests table caps its rows; the badge above still counts every
// request, so the cap must say so instead of silently dropping the tail
const LIVE_REQ_ROWS = 8;

// the speed charts' viewport window (s): the ring fetch follows it
const SPEED_WINDOW_SEC = 60;

/**
 * Seconds a live request has been running, from the engine's own admission
 * stamp (epoch seconds) against the snapshot clock.
 */
function elapsedSince(stamp: number | null | undefined, now: number): number | null {
  if (stamp == null || !Number.isFinite(stamp)) return null;
  const s = now - stamp;
  return s >= 0 && s < 86400 ? s : null;
}

/**
 * The tok/s the telemetry slot row reports for one request: the slot matched
 * by request id + slot number, null when no such row carries a rate. Shared
 * by the live-request rows and the recent-request table.
 */
function tokFor(r: MonitorRequest, slots: MonitorSlot[]): number | null {
  return slots.find((s) => s.request_id === r.id && s.slot === r.slot)?.tok_s ?? null;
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
// capitalised, so every state word takes the same shape — otherwise the same
// word shows up in two cases side by side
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

// bytes → GiB with a fixed decimal count (no format.ts equivalent: the other
// formatters take the value already scaled)
function gib(bytes: number | null | undefined, digits = 1): string {
  if (bytes === null || bytes === undefined) return "—";
  return (bytes / 2 ** 30).toFixed(digits);
}

export function Strata({
  snapshot,
  points,
}: {
  snapshot: StateSnapshot | null;
  points: HistoryPoint[];
}) {
  // language subscription: every label below resolves t() at render time
  // (before the early returns below, so the hook order never changes)
  useLang();
  // the speed charts read the SERVER ring through the shared hook (the
  // charts-unification C1): one slice for every device, fetched at 1 Hz and
  // re-fetched on window change and SSE reconnect. The zero-vs-gap semantics
  // ride with the projection: a verifiably UP engine with no rate is a real
  // idle zero; an unproven state stays a gap
  const ring = useRingHistory(SPEED_WINDOW_SEC);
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
    // sparse numbering (1-based, gaps) must keep its column, and the window
    // max (not the last frame's length) keeps a column alive after its slot
    // drops out of the current snapshot
    let maxSlot = -1;
    for (const p of win) {
      (p.strata?.monitor?.work?.slots ?? []).forEach((s, idx) => {
        const k = slotColumn(s.slot, idx);
        if (k != null && k > maxSlot) maxSlot = k;
      });
    }
    // a window without a single slot: empty times, so every Sparkline below
    // gets arrays of the same (zero) length instead of a mismatched pair
    if (maxSlot < 0) return { times: [] as number[], series: [] as number[][] };
    const n = maxSlot + 1;
    // zero vs gap, the same rule as the speed charts (useRingHistory's
    // mapRingPoints): a verifiably UP engine reporting no slot rate is truly
    // not generating →
    // the line sits at the floor; DOWN or unproven state → a gap (an empty
    // stretch beats a fake zero)
    const series: (number | null)[][] = Array.from({ length: n }, () => []);
    for (const p of win) {
      const zeroFill = p.strata?.engine?.up === true && p.strata?.monitor != null;
      const bySlot = new Map<number, number>();
      (p.strata?.monitor?.work?.slots ?? []).forEach((s, idx) => {
        const k = slotColumn(s.slot, idx);
        if (k != null && s.tok_s != null) bySlot.set(k, s.tok_s);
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
     partial line keeps its natural width. The hooks stay above the early
     returns so the hook order never changes. */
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

  /* the engine-activity derivation (tracked request, effective states, the
     counters, the idle flag, the 2 s Thinking hold) is shared with the
     Dashboard tab — one hook, so a chip can never disagree between the two
     views */
  const act = useEngineActivity(snapshot);

  if (!snapshot) {
    return (
      <Card title={t("nav.strata")}>
        <div className="muted">{t("strata.waiting")}</div>
      </Card>
    );
  }

  const engine = snapshot.strata?.engine;
  const monitor = snapshot.strata?.monitor ?? null;

  if (!engine?.up) {
    const unknown = engine?.known === false;
    return (
      <div className="strata">
        <Card title={t("strata.instanceState")}>
          <EmptyState
            title={unknown ? t("strata.engineUnknownTitle") : t("strata.engineDownTitle")}
            hint={unknown
              ? t("strata.engineUnknownHint")
              : t("strata.engineDownHint")}
          />
          <Stats
            items={[
              { label: "state", value: engine?.state ?? (unknown ? "unknown" : "stopped") },
              { label: t("strata.statModel"), value: engine?.model_id ?? "—" },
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
          title={t("strata.instanceState")}
          badge={
            <Badge tone="warn">
              {t("status.engineModel", { model: engine.model_id ?? "—" })}
            </Badge>
          }
        >
          <EmptyState
            title={t("strata.monitorDownTitle")}
            hint={t("strata.monitorDownHint")}
          />
          <Stats
            items={[
              { label: "model_id", value: engine.model_id ?? "—" },
              { label: "state", value: engine.state },
              { label: t("ctx.label"), value: fmtContext(engine.context) },
              { label: t("strata.statSlots"), value: fmtNum(engine.parallel, 0) },
            ]}
          />
        </Card>
      </div>
    );
  }

  const inst = monitor.instance ?? {};
  const model = monitor.model ?? {};
  const work: MonitorWork = act.work;
  const rates = monitor.rates ?? {};
  const topo = monitor.topology ?? null;
  const devices = monitor.devices ?? [];
  const recent = monitor.recent ?? [];
  const totals = monitor.totals ?? {};
  const slots: MonitorSlot[] = work.slots ?? [];
  const liveReqs = act.reqs;

  // A model that declares no slots runs one request at a time: the slots
  // card and the live-requests card become duplicates and are dropped. The
  // engine's own live answer (work.slots_effective) keeps the grid when the
  // declared parallel is unknown — telemetry names the slots it actually runs
  const slotCount = act.slotCount;
  const soloEngine = act.solo;
  // columns of the speed card's mini grid: answer + prefill always, the
  // active-request line only when the engine can parallelise, PCIe when reported
  const speedCols = 2 + (soloEngine ? 0 : 1) + (pcieOk ? 1 : 0);
  const byIndex = new Map<number, MonitorSlot>();
  slots.forEach((s, i) => {
    const key = slotColumn(s.slot, i);
    if (key != null) byIndex.set(key, s);
  });
  const cells: MonitorSlot[] = [];
  // the grid spans the slots' own numbering, not 0..slotCount-1: slotHist keys
  // its columns by the slot number and allows sparse 1-based numbering —
  // building from zero would show a phantom slot #0. Both ends are bounded:
  // a malformed huge slot number must not allocate an unbounded grid.
  const keys = [...byIndex.keys()];
  const lo = keys.length > 0 ? Math.min(...keys) : 0;
  const wanted = Number.isFinite(slotCount) ? Math.trunc(slotCount) : 0;
  const gridCount = Math.min(Math.max(0, wanted), MAX_SLOT_INDEX + 1);
  const hi = keys.length > 0
    ? Math.min(Math.max(...keys, lo + gridCount - 1), MAX_SLOT_INDEX)
    : gridCount - 1;
  for (let i = lo; i <= hi; i++) cells.push(byIndex.get(i) ?? { slot: i, state: "idle" });

  const activeCount = cells.filter((c) => c.state && c.state !== "idle").length;
  // a lone request runs on the engine's solo GEN path and holds no slot, so
  // the slot grid stays empty while work.active counts it
  const workActive = work.active ?? activeCount;
  const soloCount = work.outside_slots ?? null;
  // current-task state for the progress card: the shared hook derives the
  // live requests by phase, the queue depth and the errors of the last two
  // minutes. A slot-less model names its phase in the /metrics `live` block
  const liveOp = act.liveOp;
  const opActive = act.opActive;
  const trackedId = act.trackedId;
  /* one effective state per live request — the rules live in effRequestState
     (api.ts), through the shared hook */
  const effState = act.eff;
  // the one Thinking state shared with the Dashboard: the concrete request
  // and the 2 s hold from the shared hook
  const thinkingShown = act.thinkingShown;
  const thinkingId = act.thinkingId;
  const uptime = fmtUptime(inst.boot_time ?? null, snapshot.ts);
  // a slot that did not report its cache makes the total unknown: the
  // all-or-nothing sum rule lives in cacheTokensOf
  const cacheTokens = cacheTokensOf(slots);

  // rows across: items fit while k*natural + (k-1)*gap <= width, gap 18 px,
  // natural = max(330 px floor, 25% - 13.5 px) — the same numbers as the CSS
  const LIST_GAP = 18;
  const perLine =
    listW > 0
      ? Math.max(1, Math.min(4, Math.floor((listW + LIST_GAP) / (Math.max(330, listW / 4 - 13.5) + LIST_GAP))))
      : 1;
  // the width one item takes in a full line; the trailing partial line gets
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
            instance that runs it */}
        <Card
          title={t("strata.cardInstance")}
          badge={
            <>
              {model.loaded == null ? (
                <Badge tone="dim">{t("strata.badgeUnknown")}</Badge>
              ) : model.loaded ? (
                <Badge tone="ok">{t("strata.badgeLoaded")}</Badge>
              ) : (
                <Badge tone="warn">{t("strata.badgeNotLoaded")}</Badge>
              )}
              <a className="btn btn-sm" href={monitorUrl(engine?.port)} target="_blank" rel="noreferrer">
                {t("strata.stdMonitor")} ↗
              </a>
            </>
          }
        >
          {/* two rows: what runs, and what it has done */}
          <Stats
            items={[
              { label: t("strata.statIdModel"), value: model.id ?? engine.model_id ?? "—" },
              { label: t("ctx.label"), value: fmtContext(model.context ?? engine.context) },
              { label: t("strata.statSlots"), value: `${fmtNum(work.slots_effective ?? engine.parallel, 0)} / ${fmtNum(work.slots_requested ?? engine.parallel, 0)}` },
              { label: t("strata.statGroups"), value: fmtNum(work.groups, 0) },
              { label: t("strata.statUptime"), value: uptime },
            ]}
          />
          <Stats
            items={[
              { label: t("strata.statRequestsSince"), value: fmtCount(totals.requests) },
              { label: t("strata.statPromptToks"), value: fmtCount(totals.prompt_tokens) },
              { label: t("strata.statOutputToks"), value: fmtCount(totals.output_tokens) },
              { label: "boot time", value: fmtClock(inst.boot_time ?? null) },
              { label: t("strata.statSource"), value: monitor.source ?? "—" },
            ]}
          />
        </Card>

        <Card title={t("strata.cardQueue")} badge={<Badge tone={(work.queued ?? 0) > 0 ? "warn" : "dim"}>{t("strata.badgeInQueue", { n: fmtNum(work.queued ?? 0, 0) })}</Badge>}>
          <Stats
            items={[
              { label: "queued", value: fmtNum(work.queued, 0) },
              { label: "waiting", value: fmtNum(work.waiting, 0) },
              { label: "active", value: fmtNum(workActive, 0) },
              { label: t("strata.qOccupied"), value: fmtNum(work.occupied_slots ?? activeCount, 0) },
              { label: t("strata.qOutside"), value: fmtNum(work.outside_slots, 0) },
              { label: t("strata.qOldest"), value: work.oldest_queue_s != null ? `${fmtNum(work.oldest_queue_s, 1)} ${t("unit.s")}` : "—" },
              { label: "admission rejected", value: fmtNum(work.admission_rejected, 0) },
              { label: "queue timeouts", value: fmtNum(work.queue_timeouts, 0) },
              { label: "client disconnect cancels", value: fmtNum(work.client_disconnect_cancels, 0) },
            ]}
          />
        </Card>

        <Card
          wide
          title={t("strata.cardDevices")}
          badge={topo ? <Badge tone="dim">{topo.mode ?? "—"}</Badge> : undefined}
        >
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>GPU</th>
                  <th>{t("strata.colMem")}</th>
                  <th className="num">util</th>
                  <th className="num">{t("strata.colTemp")}</th>
                  <th className="num">{t("strata.colPower")}</th>
                  <th>PCIe</th>
                </tr>
              </thead>
              <tbody>
                {devices.length === 0 && (
                  <tr><td colSpan={6} className="muted">{t("strata.noDevices")}</td></tr>
                )}
                {devices.map((d, i) => (
                  <tr key={`${d.index ?? "dev"}-${i}`}>
                    <td className="mono">#{d.index} · {d.name}</td>
                    <td className="mono">{gib(d.mem_used)} / {gib(d.mem_total, 0)} {t("unit.gib")}</td>
                    <td className="num">{fmtNum(d.util, 0)} %</td>
                    <td className="num">{fmtNum(d.temp, 0)} °C</td>
                    <td className="num">{fmtNum(d.power, 0)} / {fmtNum(d.power_limit, 0)} {t("unit.w")}</td>
                    <td className="mono">
                      gen{d.pcie_gen ?? "?"}×{d.pcie_width ?? "?"}
                      {d.pcie_gen_max != null && (d.pcie_gen_max !== d.pcie_gen || d.pcie_width_max !== d.pcie_width)
                        ? ` ${t("strata.pcieMax", { gen: d.pcie_gen_max ?? "?", width: d.pcie_width_max ?? "?" })}`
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
                t("strata.topoStage", { stage: s.stage ?? "—", from: s.layer_start ?? "—", to: s.layer_end ?? "—", gpu: s.device_index ?? "—" }),
              ).join(" · ")}
              {" · "}{t("strata.topoSource", { source: topo.source ?? "—" })}
            </div>
          )}
        </Card>

        </div>
        <div className="strata-col strata-col-right">
        <Card
          className="speed-card"
          title={t("strata.cardSpeed")}
          badge={
            <Badge tone={activeCount > 0 ? "ok" : "dim"}>
              {t("strata.badgeOutput", { value: fmtCount(rates.output_tokens_server_counter) })}
            </Badge>
          }
        >
          {/* an idle engine reports null rates (no measurement window between
              requests): that is "no data", not a measured 0 tok/s */}
          <Stats
            items={[
              { label: "answer, tok/s", value: fmtNum(rates.answer_tok_s, 1) },
              { label: "prefill, tok/s", value: fmtNum(rates.prefill_tok_s, 1) },
              { label: t("strata.statWindow"), value: rates.answer_window_s != null ? `${fmtNum(rates.answer_window_s, 1)} ${t("unit.s")}` : "—" },
            ]}
          />
          {/* how full the context window is: the busiest slot in multi mode,
              the live operation when nothing sits in a slot */}
          <CtxBar snapshot={snapshot} />
          {/* no titles above the charts: the legends carry the same text plus
              the live value. The active-request chart hides on a one-slot engine */}
          <div
            className={`speed-mini-grid${speedCols === 4 ? "" : speedCols === 3 ? " speed-mini-grid-3" : " speed-mini-grid-2"}`}
          >
            <div className="speed-mini">
              <Chart times={ring.times} values={[ring.ans0, ring.ansMean]} specs={answerSpec()} height={80} fill windowSec={SPEED_WINDOW_SEC} fmt={(v) => fmtNum(v, 1)} yMinFixed={0} />
            </div>
            <div className="speed-mini">
              <Chart times={ring.times} values={[ring.pre0]} specs={prefillSpec()} height={80} fill windowSec={SPEED_WINDOW_SEC} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
            </div>
            {!soloEngine && (
              <div className="speed-mini">
                <Chart times={ring.times} values={[ring.act0]} specs={activeSpec()} height={80} fill windowSec={SPEED_WINDOW_SEC} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
              </div>
            )}
            {pcieOk && (
              <div className="speed-mini">
                <Chart times={ring.times} values={[ring.pcieTotal, ring.pcieMean]} specs={pcieAvgSpec()} height={80} fill windowSec={SPEED_WINDOW_SEC} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
              </div>
            )}
          </div>
        </Card>

        <Card
          wide
          className="progress-card"
          title={t("strata.cardProgress")}
          badge={<Badge tone={liveReqs.length > 0 ? "ok" : "dim"}>{liveReqs.length > 0 ? t("strata.badgeInWork", { n: liveReqs.length }) : t("strata.idleSimple")}</Badge>}
        >
          <TaskChips
            idle={act.idle}
            queued={work.queued ?? 0}
            reading={act.reading}
            generating={act.generating}
            thinking={thinkingShown}
            thinkSlot={act.thinkHold.slot}
            error={act.errors120}
          />
          {/* live requests wrap into lines of at most four; a trailing partial
              line keeps its natural column width (flex-grow: 0 from tailFrom) */}
          {liveReqs.length === 0 ? (
            /* the idle state is drawn as a row of the same shape as a live one,
               so the card does not change height when a request starts */
            <div className="task-list">
              <div className="task-row task-row-idle">
                <Badge tone="dim">Idle</Badge>
                <div className="task-body">
                  {/* no text: the dim badge and the Idle chip carry the state */}
                  <div className="task-line" />
                  <div className="progress task-progress">
                    <i style={{ width: "0%" }} />
                  </div>
                </div>
              </div>
            </div>
          ) : (
            <div className="task-list" ref={listRef}>
              {/* every live request gets a row — the badge counts them all */}
              {liveReqs.map((r, i) => {
                // a request on a slot carries its own counters; a slot-less
                // request's progress is in the /metrics `live` block — but that
                // block follows the tracked request only
                const isTracked = trackedId != null && r.id === trackedId;
                // queued never borrows the live block's counters either: when
                // every visible request waits, the live block is stale
                const lv = isTracked && r.slot == null && r.state !== "queued" ? liveOp : null;
                /* only the concrete thinking request wears the state; the tracked
                   row is not a stand-in for a global phase */
                const isThinking = thinkingId != null && r.id === thinkingId && thinkingShown;
                const state = isThinking ? "thinking" : effState(r);
                const total = r.prompt_tokens ?? lv?.prompt_total ?? lv?.prompt_tokens ?? null;
                const read = r.prompt_read ?? lv?.prompt_read ?? null;
                const gen = r.generated ?? lv?.generated ?? null;
                const max = lv?.max_tokens ?? null;
                const rate =
                  r.slot != null ? tokFor(r, slots) : lv?.tok_s ?? null;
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
                    ? t("strata.numsRead", { read: fmtCount(read), total: fmtCount(total), pct: readPct })
                    : gen != null && gen > 0
                      ? `${t("strata.numsGen", { n: fmtCount(gen) })}${max ? ` / ${fmtCount(max)}` : ""}${rate != null ? ` · ${fmtNum(rate, 1)} t/s` : ""}`
                      : (total != null && total > 0) || waited != null
                        ? `${total != null && total > 0 ? `${fmtCount(total)} prompt${waited != null ? " · " : ""}` : ""}${waited != null ? `${fmtNum(waited, 1)} ${t("unit.s")}` : ""}`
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
                        {/* the coloured badge is the status — no extra text */}
                        {nums !== null && <span className="mono task-nums">{nums}</span>}
                      </div>
                      {/* the track is always there: a row whose bar appears
                          mid-flight would grow the card */}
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
          title={t("strata.slotsTitle", { busy: activeCount, total: slotCount })}
          badge={
            <>
              {soloCount != null && soloCount > 0 && (
                <Badge tone="info">{t("strata.soloBadge", { n: fmtNum(soloCount, 0) })}</Badge>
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
                <i style={{ background: "var(--violet)" }} />{t("strata.lgCache", { n: fmtCount(cacheTokens) })}
              </span>
            </>
          }
        >
          <div className="slots-grid">
            {cells.map((c, i) => {
              const state = c.state ?? "idle";
              const active = state !== "idle";
              const held = c.held_tokens ?? null;
              const slotNum = slotColumn(c.slot, i) ?? i;
              // the grid can span slot numbers the history never saw
              // (slots_effective beyond the arrived slots, sparse numbering):
              // a missing column becomes a null line of the SAME length —
              // uPlot aligns series by index, a short array shifts samples
              const spark = slotHist.series[slotNum]
                ?? new Array<number | null>(slotHist.times.length).fill(null);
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
                        <span className="slot-v mono">{held != null ? `${fmtCount(held)} tok` : "—"}</span>
                      </div>
                      <div className="slot-line">
                        <span className="slot-k">tok/s</span>
                        <span className="slot-v mono">{c.tok_s != null ? fmtNum(c.tok_s, 1) : "—"}</span>
                      </div>
                      {c.prompt_tokens != null && (
                        <div className="slot-line">
                          <span className="slot-k">prompt</span>
                          <span className="slot-v mono">{fmtCount(c.prompt_tokens)} tok</span>
                        </div>
                      )}
                      {c.generated != null && (
                        <div className="slot-line">
                          <span className="slot-k">gen</span>
                          <span className="slot-v mono">{fmtCount(c.generated)} tok</span>
                        </div>
                      )}
                      {c.elapsed_s != null && (
                        <div className="slot-line">
                          <span className="slot-k">{t("strata.kTime")}</span>
                          <span className="slot-v mono">{fmtNum(c.elapsed_s, 1)} {t("unit.s")}</span>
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
                      {held != null && held > 0 ? <>{t("strata.kCache")}<br />{fmtCount(held)} tok</> : t("strata.idleWait")}
                    </div>
                  )}
                  {/* per-slot speed history lives inside the slot's plate now */}
                  <div className="slot-spark">
                    <Sparkline
                      times={slotHist.times}
                      values={[spark]}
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
            {t("strata.hintCache")}
          </div>
          <div className="hint">
            {t("strata.hintCurves")}
            {soloCount != null && soloCount > 0 && ` · ${t("strata.hintSoloSuffix")}`}
          </div>
        </Card>
        )}

        {!soloEngine && (
        <Card
          wide
          title={t("strata.cardLive")}
          badge={<Badge tone={liveReqs.length > 0 ? "ok" : "dim"}>{t("strata.badgeInWork", { n: liveReqs.length })}</Badge>}
        >
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>id</th>
                  <th>state</th>
                  <th>{t("strata.colRoute")}</th>
                  <th className="num">prompt</th>
                  <th className="num">out</th>
                  <th className="num">t/s</th>
                  <th className="num">{t("strata.colFirst")}</th>
                </tr>
              </thead>
              <tbody>
                {liveReqs.length === 0 && (
                  <tr><td colSpan={7} className="muted">{t("strata.liveEmpty")}</td></tr>
                )}
                {liveReqs.slice(0, LIVE_REQ_ROWS).map((r, i) => {
                  const route = r.replica != null || r.slot != null
                    ? `${r.replica != null ? `R${r.replica}/` : ""}S${r.slot ?? "--"}`
                    : "solo";
                  // the slot path reports its own counters; the slot-less path
                  // reports them in the /metrics `live` block — tracked request
                  // only, never other slot-less rows nor a queued one
                  const lv = trackedId != null && r.id === trackedId && r.slot == null && r.state !== "queued" ? liveOp : null;
                  const rate =
                    r.slot != null ? tokFor(r, slots) : lv?.tok_s ?? null;
                  const out = r.generated ?? lv?.generated ?? null;
                  // the badge text and tone both come from the same effective
                  // state, not from two different sources; the concrete
                  // thinking request overrides its own row only
                  const eff = thinkingId != null && r.id === thinkingId && thinkingShown
                    ? "thinking"
                    : effState(r);
                  const promptLabel =
                    eff === "reading" && (r.prompt_read ?? lv?.prompt_read) != null
                      ? `${fmtNum(r.prompt_read ?? lv?.prompt_read, 0)}/${fmtNum(r.prompt_tokens ?? lv?.prompt_total, 0)}`
                      : fmtCount(r.prompt_tokens ?? lv?.prompt_total);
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
                      <td className="num" data-tip={lv && opActive ? t("strata.outTip") : undefined}>
                        {fmtCount(out)}
                      </td>
                      <td className="num">{rate != null ? fmtNum(rate, 1) : "—"}</td>
                      <td className="num">{r.first_engine_token_s != null ? `${fmtNum(r.first_engine_token_s, 2)} ${t("unit.s")}` : "—"}</td>
                    </tr>
                  );
                })}
                {liveReqs.length > LIVE_REQ_ROWS && (
                  <tr>
                    <td colSpan={7} className="muted">
                      {t("strata.liveShown", { shown: LIVE_REQ_ROWS, total: liveReqs.length })}
                    </td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
          <div className="hint">
            {t("strata.liveHint")}
          </div>
        </Card>
        )}

        <Card wide title={t("strata.cardRecent")} badge={<Badge tone="dim">{t("strata.badgeInRing", { n: recent.length })}</Badge>}>
          <Disclosure summary={t("strata.recentSummary", { n: recent.length })}>
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>{t("strata.colTime")}</th>
                    <th>id</th>
                    <th>{t("strata.colStatus")}</th>
                    <th className="num">{t("strata.colDur")}</th>
                    <th className="num">prompt</th>
                    <th className="num">{t("strata.colReuse")}</th>
                    <th className="num">output</th>
                    <th className="num">prefill, t/s</th>
                    <th className="num">decode, t/s</th>
                    <th className="num">{t("strata.colFirst")}</th>
                  </tr>
                </thead>
                <tbody>
                  {recent.length === 0 && (
                    <tr><td colSpan={10} className="muted">{t("strata.recentEmpty")}</td></tr>
                  )}
                  {recent.slice(0, 10).map((r, i) => {
                    // clamp: an engine anomaly (reused > prompt_tokens) would
                  // otherwise print «120 %» as if it were a real cache share
                  const reuse = r.prompt_tokens != null && r.prompt_tokens > 0 && r.reused != null
                    ? Math.max(0, Math.min(100, (r.reused / r.prompt_tokens) * 100))
                    : null;
                    // the engine web app's numbers: fresh tokens over the
                    // prefill window; decode over the decode window. An unknown
                    // reused count makes fresh unknown, not full.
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
                        <td className="num">{r.duration_s != null ? `${fmtNum(r.duration_s, 1)} ${t("unit.s")}` : "—"}</td>
                        <td className="num">{fmtCount(r.prompt_tokens)}</td>
                        <td className="num">{reuse != null ? `${fmtNum(reuse, 0)} %` : "—"}</td>
                        <td className="num">{fmtCount(r.output_tokens)}</td>
                        <td className="num" data-tip={r.prompt_ms != null ? `${fmtNum(r.prompt_ms, 0)} ${t("unit.ms")}` : undefined}>
                          {prefillRate != null ? fmtNum(prefillRate, 0) : "—"}
                        </td>
                        <td className="num" data-tip={r.decode_ms != null ? `${fmtNum(r.decode_ms, 0)} ${t("unit.ms")}` : undefined}>
                          {decodeRate != null ? fmtNum(decodeRate, 1) : "—"}
                        </td>
                        <td className="num">{r.first_engine_token_s != null ? `${fmtNum(r.first_engine_token_s, 2)} ${t("unit.s")}` : "—"}</td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          </Disclosure>
          {recent.length > 10 && (
            <div className="hint">{t("strata.recentShown", { n: recent.length })}</div>
          )}
          <div className="hint">{t("strata.reuseHint")}</div>
        </Card>
      </div>
    </div>
  );
}
