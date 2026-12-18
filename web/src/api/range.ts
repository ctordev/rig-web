// Pure custom-range normalisation for the Stats tab. Kept free of React and
// the network so the clamp/swap/validity rules can be tested in node.

export interface StatsRangeLike {
  from: number;
  to: number;
}

/**
 * Clamp an already-computed [from, to) range to `now`, keeping it non-empty.
 * Used for ranges restored from storage (they may predate a clock change)
 * and as a last guard before the request goes out.
 */
export function clampStatsRange(
  from: number,
  to: number,
  nowSec: number,
): StatsRangeLike {
  const now = Math.floor(Number.isFinite(nowSec) ? nowSec : Date.now() / 1000);
  let f = Number.isFinite(from) ? Math.min(Math.floor(from), now) : now - 7 * 86400;
  let t = Number.isFinite(to) ? Math.min(Math.floor(to), now) : now;
  if (t <= f) {
    f = Math.max(0, now - 1);
    t = now;
    if (t <= f) {
      f = Math.max(0, now - 86400);
      t = now > f ? now : f + 1;
    }
  }
  return { from: f, to: t };
}

/**
 * Turn the two `<input type="date">` values into a valid [from, to) range.
 *
 * Both ends are clamped to `now` first (a future day must not push the range
 * past the data), then swapped when the user picked them backwards. The «to»
 * day is inclusive, so the range ends at the start of the next day, but never
 * past `now`. A range that collapses to a single instant (both dates in the
 * future, or the same moment) falls back to a non-empty one-second window
 * ending now: the backend would silently answer `week` for `to <= from`, and
 * week data must never be presented as a custom range.
 */
export function normalizeCustomRange(
  from: number | null | undefined,
  to: number | null | undefined,
  nowSec: number,
): StatsRangeLike {
  const now = Math.floor(Number.isFinite(nowSec) ? nowSec : Date.now() / 1000);
  let f = from != null && Number.isFinite(from) ? Math.floor(from) : now - 7 * 86400;
  let t = to != null && Number.isFinite(to) ? Math.floor(to) : now;
  f = Math.min(f, now);
  t = Math.min(t, now);
  if (t < f) {
    const swap = f;
    f = t;
    t = swap;
  }
  let end = Math.min(t + 86400, now);
  if (end <= f) {
    // both ends clamped onto now: keep a valid, non-empty range
    f = Math.max(0, now - 1);
    end = now;
    if (end <= f) {
      f = Math.max(0, now - 86400);
      end = now > f ? now : f + 1;
    }
  }
  return { from: f, to: end };
}