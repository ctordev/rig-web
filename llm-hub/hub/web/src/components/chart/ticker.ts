// ------------------------------------------------------------- ticker
// (plan §12.2 «Viewport clock» + «Ticker».) Data arrives from the ring
// sampler every ~2 s; pinning the x-window to the newest sample makes every
// chart jump (the sample ts trails its arrival, so "max = newest" steps BACK
// at each tick). Instead the viewport advances on wall-clock time and data
// renders with a deliberate delay (VIEW_DELAY): the newest point enters the
// right edge smoothly, never a snap to a ts. A shared rAF loop drives all
// charts on the page; each throttles itself to STEP_MS (~10 Hz).
export const STEP_MS = 100;
export const VIEW_DELAY = 1.2; // render delay, s (>= 2 tick intervals)
export const SNAP_AHEAD = 5; // gap longer than this (hidden tab): snap, not fast-forward

const ticker = new Set<(now: number) => void>();
let tickerRaf = 0;
function tickAll(now: number) {
  ticker.forEach((fn) => fn(now));
  tickerRaf = ticker.size ? requestAnimationFrame(tickAll) : 0;
}
export function subscribeTick(fn: (now: number) => void): () => void {
  ticker.add(fn);
  if (!tickerRaf) tickerRaf = requestAnimationFrame(tickAll);
  return () => {
    ticker.delete(fn);
    if (ticker.size === 0 && tickerRaf !== 0) {
      cancelAnimationFrame(tickerRaf);
      tickerRaf = 0;
    }
  };
}

/**
 * Advance a viewport edge toward `frontier` (data time, s) on wall clock:
 * re-anchor when the frontier steps BACK (hub restart, replaced buffer),
 * snap on the first sync or a gap longer than SNAP_AHEAD (hidden tab), and
 * otherwise move at most 0.5 s per call (MAX_STEP_S), never past the
 * frontier. `s.at` is the last advance stamp (ms, same clock as `now`).
 * Returns true when the edge moved — false when it is parked at the
 * frontier, so a stalled stream does not repaint every step (plan §12.2:
 * «When there is no new data, the edge parks at the frontier and frames
 * are not drawn»).
 */
export function stepEdge(
  s: { edge: number; at: number },
  frontier: number,
  now: number,
): boolean {
  if (s.edge === 0) {
    s.edge = frontier; // first sync
    s.at = now;
    return true;
  }
  if (frontier < s.edge - SNAP_AHEAD) {
    s.edge = frontier; // clock step backwards: re-anchor
    s.at = now;
    return true;
  }
  if (frontier - s.edge > SNAP_AHEAD) {
    s.edge = frontier; // long data gap (hidden tab): snap, not crawl
    s.at = now;
    return true;
  }
  if (s.at === 0) s.at = now;
  const dt = Math.min((now - s.at) / 1000, 0.5);
  s.at = now;
  if (s.edge >= frontier) return false; // parked at the frontier
  s.edge = Math.min(s.edge + dt, frontier);
  return true;
}
