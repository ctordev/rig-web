// The engine-activity derivation shared by the Dashboard and the Strata tab
// (audit round 1, finding 14): the two views used to compute the tracked
// request, the effective states, the counters and the idle flag independently,
// so a chip could disagree between tabs. One hook derives them once; the
// views compose the result however their cards need it. The shared chart
// series specs live here too — the same answer/prefill/PCIe lines appear on
// both tabs (precedent: TaskChips.tsx exports the component and its hook).

import {
  effRequestState,
  liveActive,
  type MonitorLive,
  type MonitorRequest,
  type MonitorSnapshot,
  type MonitorWork,
  type StateSnapshot,
} from "../api";
import { t } from "../i18n";
import { C, FILL } from "../palette";
import { useThinkHold } from "./TaskChips";
import { newestAdmitted, pickThinkingRequest } from "./thinking";
import type { SeriesSpec } from "./Chart";

// The shared chart series specs are builder FUNCTIONS, not module-level
// constants: the labels resolve through t() at call time, so a language
// switch hands the views fresh (localized) arrays — the old captured
// constants went stale and the legends kept the previous language.

// answer speed with the averaged line the bouncing per-request rate is read
// against: the trailing 30 s mean of the plotted series, in the same tok/s
export function answerSpec(): SeriesSpec[] {
  return [
    { label: t("chart.answer"), color: C.green, fill: FILL.green },
    { label: t("chart.meanTok"), color: C.amber },
  ];
}

export function prefillSpec(): SeriesSpec[] {
  return [
    { label: t("chart.prefill"), color: C.cyan, fill: FILL.cyan },
  ];
}

// PCIe link traffic (all engine GPUs summed) with the averaged line, like the
// answer chart's: a trailing 30 s mean, solid amber so it reads as the same
// quantity averaged. A card without NVML counters keeps nulls — a gap, not
// zero traffic
export function pcieAvgSpec(): SeriesSpec[] {
  return [
    { label: t("chart.pcieIo"), color: C.cyan, fill: FILL.cyan },
    { label: t("chart.meanMib"), color: C.amber },
  ];
}

export interface EngineActivity {
  /** engine.up — the CONFIRMED state; a known=false poll is not "up" */
  engineUp: boolean;
  /** engine.known: false when a poll timed out / got a bad response —
   *  "stopped" and "unknown" are different states */
  known: boolean | undefined;
  monitor: MonitorSnapshot | null;
  work: MonitorWork;
  /** live (queued/reading/decoding) requests */
  reqs: MonitorRequest[];
  /** the /metrics `live` block: the phase of the newest admitted request */
  liveOp: MonitorLive | null;
  opActive: boolean;
  /** the live request with the largest admitted_at — the one `live` tracks */
  newest: MonitorRequest | null;
  trackedId: string | null;
  trackedSlot: number | null;
  /** one effective state per live request (rules: effRequestState, api.ts) */
  eff: (r: MonitorRequest) => string;
  phaseThinking: boolean;
  /** the concrete request in the reasoning phase (never the tracked row by
   *  virtue of the global live phase alone) */
  thinkingReq: MonitorRequest | null;
  thinkingId: string | null;
  thinkingSlot: number | null;
  /** the single Thinking-lamp state both tabs render (hold included) */
  thinkingShown: boolean;
  /** the 2 s hold: { shown, slot } */
  thinkHold: { shown: boolean; slot: number | null };
  reading: number;
  generating: number;
  /** phase OR a request state of "thinking" (the fallback word) */
  thinkingNow: boolean;
  queued: number;
  /** work.active, falling back to the live-request count */
  inflight: number;
  /** slots_effective → engine.parallel → the slots telemetry carries */
  slotCount: number;
  /** a one-slot engine cannot parallelise */
  solo: boolean;
  /** requests that finished with an error in the last 120 s */
  errors120: number;
  /** «stopped» is not «idle», and a dead monitor is not «idle» either */
  idle: boolean;
}

export function useEngineActivity(snapshot: StateSnapshot | null): EngineActivity {
  const engine = snapshot?.strata?.engine;
  const engineUp = engine?.up ?? false;
  const monitor = snapshot?.strata?.monitor ?? null;
  const work = monitor?.work ?? {};
  const reqs = work.requests ?? [];
  const liveOp = monitor?.live ?? null;
  const opActive = liveActive(liveOp);
  // newestAdmitted's contract is a non-empty input (reduce without a seed
  // throws on an empty list), so the empty case stays explicit
  const newest = reqs.length > 0 ? newestAdmitted(reqs) : null;
  const trackedId = newest?.id ?? null;
  const trackedSlot = newest?.slot ?? null;
  const eff = (r: MonitorRequest): string => effRequestState(r, trackedId, liveOp);
  const phaseThinking = (liveOp?.phase ?? "") === "thinking";
  // the concrete thinking request and its slot: a global phase must not be
  // pinned on whichever row happens to be tracked
  const thinkingReq = pickThinkingRequest(reqs, newest, liveOp);
  const thinkingId = thinkingReq?.id ?? null;
  const thinkingSlot = thinkingReq?.slot ?? null;
  /* the reasoning phase can be shorter than the monitor's 1 Hz sampling, so
     a sample that does catch it renders a flash no human sees: the hold keeps
     the chip lit for two seconds after the last thinking sample */
  const thinkHold = useThinkHold(thinkingReq != null, thinkingSlot);
  // the one value both tabs use for the lamp (and the row highlight)
  const thinkingShown = thinkHold.shown;
  const reading = reqs.filter((r) => eff(r) === "reading").length;
  const generating = reqs.filter((r) => {
    const s = eff(r);
    return s === "decoding" || s === "generating";
  }).length;
  // reasoning shows up as the engine's phase, not its state; the concrete
  // request is picked above (a request state of "thinking" or the solo
  // live phase), never the tracked row by default
  const thinkingNow = thinkingReq != null;
  const queued = work.queued ?? 0;
  const inflight = work.active ?? reqs.length;
  // last-resort fallback is the number of slots telemetry actually carries,
  // never a hardcoded 16
  const slotCount = work.slots_effective ?? engine?.parallel ?? (work.slots?.length ?? 0);
  const solo = slotCount <= 1;
  const errors120 = (monitor?.recent ?? []).filter(
    (r) => r.finish === "error" && (snapshot?.ts ?? 0) - (r.time ?? 0) < 120,
  ).length;
  // with the engine down the Idle chip stays dark; with the monitor silent
  // every counter is empty (the Strata tab shows its monitor-unavailable
  // notice)
  const idle = engineUp && monitor != null && !opActive && reqs.length === 0 && queued === 0;

  return {
    engineUp,
    known: engine?.known,
    monitor,
    work,
    reqs,
    liveOp,
    opActive,
    newest,
    trackedId,
    trackedSlot,
    eff,
    phaseThinking,
    thinkingReq,
    thinkingId,
    thinkingSlot,
    thinkingShown,
    thinkHold,
    reading,
    generating,
    thinkingNow,
    queued,
    inflight,
    slotCount,
    solo,
    errors120,
    idle,
  };
}
