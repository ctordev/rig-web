// ------------------------------------------------------------- ticker
// Data arrives every 500 ms, and pinning the x-window to the newest sample
// makes every chart jump twice a second (the sample ts trails its arrival
// by the poll + network latency, so "max = newest" steps BACK at each
// tick). Instead the viewport advances purely on wall-clock time and data
// is rendered with a deliberate delay: the freshest ~1.2 s of samples stay
// out of frame (they are still in memory), so the newest point enters the
// right edge smoothly and the window NEVER snaps to a sample timestamp.
// A shared rAF loop drives all charts; each chart throttles itself to
// STEP_MS (0.4 px per step at a 60 s window).
export const STEP_MS = 100;
export const VIEW_DELAY = 1.2;          // render delay, s (>= 2 tick intervals)
export const SNAP_AHEAD = 5;            // tab was hidden long: snap, not fast-forward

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
