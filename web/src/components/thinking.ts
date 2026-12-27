// The one request that is actually in the reasoning phase, and its slot.
// Pure logic so the engine-activity hook and the views cannot disagree about
// who is thinking.

// liveActive comes from the shared derivation module (api/derive.ts, type-only
// imports — the module stays pure); a private copy here could drift from the
// definition the engine-activity hook uses.
import { liveActive } from "../api/derive";
import type { MonitorLive, MonitorRequest } from "../api/types";

/** The request with the largest admitted_at — the one the /metrics `live`
 *  block tracks. Contract: NON-EMPTY input only (reduce without a seed
 *  throws on an empty list). */
export function newestAdmitted(reqs: MonitorRequest[]): MonitorRequest {
  return reqs.reduce((best, r) =>
    (r.admitted_at ?? 0) > (best.admitted_at ?? -1) ? r : best);
}

/**
 * Pick the concrete request the Thinking chip belongs to.
 *
 * 1. A request whose own telemetry state is «thinking» wins; the newest such
 *    request is the one the engine is working on now.
 * 2. The /metrics `live` phase is global and names no request. It is only
 *    used for the slot-less solo path, where telemetry carries no per-request
 *    phase at all and the live block is the sole signal — and only when the
 *    tracked request is the single active one, so the global phase is never
 *    pinned on an arbitrary tracked row.
 *
 * Returns null when no request can be named: the chip must not light on a
 * global phase alone.
 */
export function pickThinkingRequest(
  reqs: MonitorRequest[],
  tracked: MonitorRequest | null | undefined,
  liveOp: MonitorLive | null | undefined,
): MonitorRequest | null {
  const explicit = reqs.filter((r) => (r.state ?? "") === "thinking");
  if (explicit.length > 0) return newestAdmitted(explicit);

  if ((liveOp?.phase ?? "") !== "thinking") return null;
  if (!tracked || (tracked.state ?? "") === "queued") return null;
  if (!liveActive(liveOp)) return null;
  // A slotted request reports its own state; the live phase must not be
  // attributed to it. Only the solo path has no state of its own.
  if (tracked.slot != null) return null;
  const active = reqs.filter((r) => (r.state ?? "") !== "queued");
  if (active.length > 1) return null;
  return tracked;
}