// Ring-buffer insertion for the SSE hook. Kept free of React so the
// monotonicity rules can be tested in node.

/** epoch seconds of a buffered point; 0 when the payload carries no `ts` */
export function pointTs(point: unknown): number {
  if (point === null || typeof point !== "object") return 0;
  const ts = (point as { ts?: unknown }).ts;
  return typeof ts === "number" && Number.isFinite(ts) ? ts : 0;
}

export interface InsertResult<T> {
  buf: T[];
  /** true when the frame is the newest one and should drive `latest` */
  newest: boolean;
}

/** A backward clock step larger than this is a timeline reset, not jitter. */
const CLOCK_RESET_SEC = 60;

/**
 * Insert a live frame into the chronological ring buffer.
 *
 * - a frame whose ts is already buffered replaces that point (the server
 *   resends the last snapshot as the first frame of every subscription);
 * - a slightly older frame is inserted at its sorted position and does not
 *   drive `latest` — the buffer stays monotonic, so chart x never steps back;
 * - a large backward step is a clock reset: points from the old (future)
 *   timeline are dropped and the new timeline starts here, otherwise the
 *   chart would freeze until the clock caught up;
 * - ts-less frames (the `models` event) append untouched.
 */
export function insertPoint<T>(buf: readonly T[], data: T, capacity: number): InsertResult<T> {
  const cap = Math.max(1, Math.floor(capacity) || 1);
  const trim = (arr: T[]): T[] => {
    if (arr.length > cap) arr.splice(0, arr.length - cap);
    return arr;
  };
  const ts = pointTs(data);
  if (ts <= 0) return { buf: trim(buf.concat([data])), newest: true };

  const lastTs = buf.length > 0 ? pointTs(buf[buf.length - 1]) : 0;
  const at = buf.findIndex((p) => pointTs(p) === ts);
  if (at >= 0) {
    const next = buf.slice();
    next[at] = data;
    return { buf: next, newest: lastTs <= 0 || ts >= lastTs };
  }

  if (lastTs > 0 && ts < lastTs) {
    if (lastTs - ts > CLOCK_RESET_SEC) {
      const kept = buf.filter((p) => pointTs(p) <= ts);
      return { buf: trim(kept.concat([data])), newest: true };
    }
    const next = buf.slice();
    let i = next.findIndex((p) => pointTs(p) > ts);
    if (i < 0) i = next.length;
    next.splice(i, 0, data);
    return { buf: trim(next), newest: false };
  }

  return { buf: trim(buf.concat([data])), newest: true };
}