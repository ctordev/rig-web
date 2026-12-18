// Pure pending-start timeout logic for the Models tab. The server's
// engine.loading guard is the primary truth; the local timer is only a
// fallback for backends that do not publish it.

export const DEFAULT_PENDING_TIMEOUT_MS = 5 * 60 * 1000;

export interface LoadingGuard {
  model_id?: string | null;
  since?: number | null;
  /** the guard's own TTL in seconds; absent on older backends */
  ttl_sec?: number | null;
}

export interface PendingLike {
  id: string;
  startedAt: number;
}

/** The server guard's TTL in ms, or the legacy 5-minute fallback. */
export function loadingTtlMs(
  loading: LoadingGuard | null | undefined,
  fallbackMs: number = DEFAULT_PENDING_TIMEOUT_MS,
): number {
  const ttl = loading?.ttl_sec;
  return typeof ttl === "number" && Number.isFinite(ttl) && ttl > 0
    ? ttl * 1000
    : fallbackMs;
}

/** Server clock (ms) from the SSE frame; local clock only when no frame has
 *  arrived yet. The browser and the rig may disagree, so elapsed time of a
 *  server guard must be measured against the frame's own timestamp. */
export function serverNowMs(
  snapshotTs: number | null | undefined,
  localNowMs: number,
): number {
  return typeof snapshotTs === "number" && Number.isFinite(snapshotTs) && snapshotTs > 0
    ? snapshotTs * 1000
    : localNowMs;
}

/** Elapsed ms of the server guard on the server's clock (0 when unknown). */
export function serverLoadingElapsedMs(
  loading: LoadingGuard | null | undefined,
  snapshotTs: number | null | undefined,
  localNowMs: number,
): number {
  const since = loading?.since;
  if (typeof since !== "number" || !Number.isFinite(since)) return 0;
  return Math.max(0, serverNowMs(snapshotTs, localNowMs) - since * 1000);
}

/** True while the backend actively guards this model's load. */
export function serverGuardsPending(
  loading: LoadingGuard | null | undefined,
  pendingId: string,
): boolean {
  return loading != null && loading.model_id === pendingId;
}

/**
 * Whether the local pending wait may be declared failed.
 *
 * Never while the server guard is active: the backend owns the load and its
 * TTL, and a local timer must not unlock Start or paint a false error over a
 * load the server still protects. Without a guard, the server-provided TTL
 * (or the legacy fallback) is the local bound.
 */
export function pendingExpired(
  pending: PendingLike,
  loading: LoadingGuard | null | undefined,
  nowMs: number,
  fallbackMs: number = DEFAULT_PENDING_TIMEOUT_MS,
): boolean {
  if (serverGuardsPending(loading, pending.id)) return false;
  return nowMs - pending.startedAt > loadingTtlMs(loading, fallbackMs);
}