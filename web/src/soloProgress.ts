// Progress of slot-less (parallel=0) requests.
//
// A model with no declared parallel slots runs every request on the engine's
// singleton GEN path, and that path reports a single state: the request sits in
// `work.requests` with state «admitted», `slot: null`, `generated: null` and
// `prompt_read: null` from admission to finish, so the progress card would show
// one frozen state with «— токенов» forever. The one live signal is the engine's
// server-side output counter, `rates.output_tokens_server_counter`, which ticks
// during decoding (`totals.output_tokens` only moves when a request completes).
// So a solo request's own progress is that counter's delta: tokens produced
// since it first appeared in the live list, and their rate. Baselines are kept
// in a ref keyed by request id and dropped as soon as the request leaves the
// live list.

import { useRef } from "react";
import type { MonitorRequest } from "./api";

export interface SoloProgress {
  /** output tokens this request produced since it appeared */
  out: number;
  /** seconds since it appeared */
  elapsedS: number;
  /** tokens/s over that span; null until the span is long enough to mean anything */
  rate: number | null;
}

export function useSoloProgress(
  reqs: MonitorRequest[],
  /** the engine's live output counter: `rates.output_tokens_server_counter` */
  outputTotal: number,
  /** snapshot clock, epoch seconds */
  now: number,
): Map<string, SoloProgress> {
  const base = useRef(new Map<string, { t: number; out: number }>());
  const stamps = base.current;
  const prog = new Map<string, SoloProgress>();
  for (const r of reqs) {
    const id = r.id ?? "";
    if (!id) continue;
    let b = stamps.get(id);
    if (!b) {
      b = { t: now, out: outputTotal };
      stamps.set(id, b);
    }
    const tokens = Math.max(0, outputTotal - b.out);
    const dt = Math.max(0, now - b.t);
    prog.set(id, { out: tokens, elapsedS: dt, rate: dt > 0.75 && tokens > 0 ? tokens / dt : null });
  }
  for (const id of [...stamps.keys()]) if (!prog.has(id)) stamps.delete(id);
  return prog;
}

/**
 * Is a live request producing tokens right now? The slot path says so directly
 * (state «decoding»); the solo path only reveals it through its output delta.
 */
export function isGenerating(r: MonitorRequest, solo: Map<string, SoloProgress>): boolean {
  if (r.state === "decoding") return true;
  return r.slot == null && (solo.get(r.id ?? "")?.out ?? 0) > 0;
}
