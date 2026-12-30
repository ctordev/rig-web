// Ring-driven chart history — the web half of the charts-unification contract
// C1. Invariant: every chart series is drawn from the SERVER ring via
// GET /api/history — one slice for every device; the SSE stream feeds only
// the chips, the stale banner and the live-only readouts; the charts never
// read the SSE buffer.
//
// Cadence: one fetch every 1000 ms, immediately on window change and on SSE
// reconnect (the shared snapshot channel's onOpen — one extra listener on the
// socket the app already runs, never a second connection). On fetch failure
// the last good series stay on screen (the stale banner covers the UX) and
// the loop keeps retrying.
//
// The pure half (mapRingPoints, ringFetchWidth) and the fetcher factory are
// React-free so the node tests exercise the real mapping and the refetch
// rules; the hook at the bottom is thin wiring.

import { useEffect, useRef, useState } from "react";
import { fetchHistory } from "../api/client";
// direct module imports: the pure derivations without the api barrel's
// network layer around them
import { pcieSum, trailingMean } from "../api/derive";
import type { HistoryMonitor, HistoryPoint } from "../api/types";
import { subscribeSse } from "../sse";

/** fetch cadence (ms). The ring ticks at 2 Hz server-side, so every fetch
 *  lands one or two new points — the curves stay as dense as before. */
export const RING_FETCH_MS = 1000;

/** extra history kept to the LEFT of the chart window: the scrolling viewport
 *  edge runs ahead of the newest sample (ticker.ts crawls it toward
 *  newest − VIEW_DELAY), so a slice cut exactly at windowSec would leave a
 *  stuttering bare strip at the left edge — the Dashboard's old LEAD_SEC,
 *  moved into the fetch width where every chart benefits from it. */
export const LEAD_SEC = 6;

/** the 30 s trailing means are computed client-side from the fetched slice
 *  (the /api/history projection carries no means — only the kiosk projection
 *  does); asking for this much extra history left of the window keeps the
 *  mean exact across the whole viewport, the way the server's full-ring means
 *  are for the kiosk. */
export const MEAN_LOOKBACK_SEC = 30;

/** the fetch width for a chart window: window + viewport lead + mean lookback */
export function ringFetchWidth(windowSec: number): number {
  const w = Number.isFinite(windowSec) && windowSec > 0 ? windowSec : 0;
  return w + LEAD_SEC + MEAN_LOOKBACK_SEC;
}

/** per-card history columns, keyed by the card's host idx (a driver re-init
 *  reorders p.gpus between ticks; position-keyed history would slide between
 *  cards — the Dashboard's old column rule, kept) */
export interface RingGpuSeries {
  idx: number;
  util: (number | null)[];
  temp: (number | null)[];
  /** rx+tx sum of the card's link counters; null keeps the gap */
  pcie: (number | null)[];
}

/** Every series the unified charts draw, all aligned with `times` */
export interface RingSeries {
  /** epoch seconds, ascending (the server slice order) */
  times: number[];
  // --- speed block (Strata tab charts + the Dashboard's embedded charts) ---
  /** answer tok/s, zero-filled only where the engine is verifiably up */
  ans0: (number | null)[];
  /** 30 s trailing mean of ans0, blanked wherever ans0 is a gap */
  ansMean: (number | null)[];
  pre0: (number | null)[];
  act0: (number | null)[];
  /** rx+tx sum over the point's engine devices; gaps preserved */
  pcieTotal: (number | null)[];
  /** 30 s trailing mean of pcieTotal, blanked with it */
  pcieMean: (number | null)[];
  // --- system block (Dashboard) ---
  cpuAvg: (number | null)[];
  load1: (number | null)[];
  load5: (number | null)[];
  load15: (number | null)[];
  cpuTemp: (number | null)[];
  memUsed: (number | null)[];
  memAvail: (number | null)[];
  hugeGiB: (number | null)[];
  dRead: (number | null)[];
  dWrite: (number | null)[];
  dIo: (number | null)[];
  netRx: (number | null)[];
  netTx: (number | null)[];
  /** ascending by host idx; every column aligns with `times` */
  gpus: RingGpuSeries[];
}

/** the pre-first-fetch series: empty everywhere, so every chart shows its own
 *  no-data state until the first ring answer lands */
export const EMPTY_RING_SERIES: RingSeries = {
  times: [],
  ans0: [], ansMean: [], pre0: [], act0: [],
  pcieTotal: [], pcieMean: [],
  cpuAvg: [], load1: [], load5: [], load15: [], cpuTemp: [],
  memUsed: [], memAvail: [], hugeGiB: [],
  dRead: [], dWrite: [], dIo: [],
  netRx: [], netTx: [],
  gpus: [],
};

/** mean of the per-core readings; gaps (null/NaN) are neither zero nor part
 *  of the divisor — a broken sensor must not poison the mean (the Dashboard's
 *  local avg(), moved here with the charts it feeds) */
function avg(arr: readonly (number | null | undefined)[] | undefined): number | null {
  if (!arr || arr.length === 0) return null;
  let s = 0;
  let n = 0;
  for (const v of arr) {
    if (typeof v === "number" && Number.isFinite(v)) {
      s += v;
      n++;
    }
  }
  return n > 0 ? s / n : null;
}

/** The engine device set of a ring point, for the PCIe sum — the same
 *  precedence as the live chain (api/project.ts engineDeviceIndices, the
 *  client mirror of events.py _compact) reduced to the one link the compact
 *  projection carries: events.py _compact already resolved the topology chain
 *  (engine_devs → selected_devices → stages → devices) server-side when it
 *  stored the point, so a ring point without the set falls through to the
 *  whole host exactly like the chain's null terminus. The further links are
 *  unreachable data here (HistoryMonitor is the compact shape — they are not
 *  even type-visible). */
function engineDevsOf(mon: HistoryMonitor | null | undefined): Set<number> | null {
  const carried = mon?.engine_devs ?? null;
  if (carried && carried.length > 0) return new Set(carried);
  return null;
}

/** Map one ring slice (GET /api/history points, ascending by ts) onto every
 *  chart series the views draw. The semantics are the ones the old SSE-fed
 *  buffers had, point for point (this mapping is their single home now,
 *  pinned by tests/ring-history.test.mjs):
 *  - a point where the engine is verifiably UP zero-fills the rate series —
 *    an idle or mid-load engine is genuinely generating nothing, so the line
 *    sits at the bottom rather than tearing;
 *  - a point where the engine is DOWN or unproven (no monitor) stays a gap —
 *    nothing was measured;
 *  - null sensor values stay gaps everywhere else (hugepages, per-card
 *    counters, temperatures): never zero-filled;
 *  - the means are the 30 s trailing mean of the PLOTTED series, blanked
 *    wherever the plotted series is a gap. */
export function mapRingPoints(points: readonly HistoryPoint[]): RingSeries {
  const times: number[] = [];
  const ans0: (number | null)[] = [];
  const pre0: (number | null)[] = [];
  const act0: (number | null)[] = [];
  const pcieTotal: (number | null)[] = [];
  const cpuAvg: (number | null)[] = [];
  const load1: (number | null)[] = [];
  const load5: (number | null)[] = [];
  const load15: (number | null)[] = [];
  const cpuTemp: (number | null)[] = [];
  const memUsed: (number | null)[] = [];
  const memAvail: (number | null)[] = [];
  const hugeGiB: (number | null)[] = [];
  const dRead: (number | null)[] = [];
  const dWrite: (number | null)[] = [];
  const dIo: (number | null)[] = [];
  const netRx: (number | null)[] = [];
  const netTx: (number | null)[] = [];

  // columns are the union of the host idx seen in the slice, ascending: a
  // snapshot whose collector failed reports fewer GPUs, and uPlot aligns
  // series by index — a point without a card keeps its column as a gap
  const colSet = new Set<number>();
  for (const p of points) {
    for (const g of p.gpus ?? []) colSet.add(g.idx);
  }
  const cols = [...colSet].sort((a, b) => a - b);
  const gpuUtil = cols.map(() => [] as (number | null)[]);
  const gpuTemp = cols.map(() => [] as (number | null)[]);
  const gpuPcie = cols.map(() => [] as (number | null)[]);

  for (const p of points) {
    times.push(p.ts);
    const mon = p.strata?.monitor ?? null;
    const rates = mon?.rates ?? null;
    const a = rates?.answer_tok_s ?? null;
    const pre = rates?.prefill_tok_s ?? null;
    const act = mon?.work?.active ?? null;
    // zero only when the monitor is present AND the engine is verifiably up
    // (the zero-vs-gap rule, pinned by tests/ring-history.test.mjs):
    // monitor=null (even with engine.up) is unproven — nothing was measured —
    // and stays a gap, as does a down engine
    const measured = p.strata?.engine?.up === true && mon != null;
    ans0.push(measured ? a ?? 0 : null);
    pre0.push(measured ? pre ?? 0 : null);
    act0.push(measured ? act ?? 0 : null);
    // PCIe over the engine's GPUs only: a second card carries traffic that
    // is not the model's. No monitor → the chart stays EMPTY (a whole-host
    // fallback would draw traffic of a model that is not loaded).
    const pc = pcieSum(p.gpus, engineDevsOf(mon));
    const pcie = pc.rx == null && pc.tx == null ? null : (pc.rx ?? 0) + (pc.tx ?? 0);
    pcieTotal.push(mon ? pcie : null);

    cpuAvg.push(avg(p.cpu?.cores_pct));
    load1.push(p.cpu?.load1 ?? null);
    load5.push(p.cpu?.load5 ?? null);
    load15.push(p.cpu?.load15 ?? null);
    cpuTemp.push(p.cpu?.temp_c ?? null);

    memUsed.push(p.mem?.used_gib ?? null);
    memAvail.push(p.mem?.avail_gib ?? null);
    // null stays a gap: missing hugepages is no reading, not zero
    hugeGiB.push(p.mem?.hugepages_mib != null ? p.mem.hugepages_mib / 1024 : null);

    dRead.push(p.disk?.read_mib_s ?? null);
    dWrite.push(p.disk?.write_mib_s ?? null);
    dIo.push(p.disk?.io_pct ?? null);

    netRx.push(p.net?.rx_mib_s ?? null);
    netTx.push(p.net?.tx_mib_s ?? null);

    const byIdx = new Map((p.gpus ?? []).map((g) => [g.idx, g]));
    for (let i = 0; i < cols.length; i++) {
      const g = byIdx.get(cols[i]);
      gpuUtil[i].push(g ? (g.util_pct ?? null) : null);
      gpuTemp[i].push(g ? (g.temp_c ?? null) : null);
      gpuPcie[i].push(
        g && (g.pcie_rx_mib_s != null || g.pcie_tx_mib_s != null)
          ? (g.pcie_rx_mib_s ?? 0) + (g.pcie_tx_mib_s ?? 0)
          : null,
      );
    }
  }

  return {
    times,
    ans0,
    // the mean of the PLOTTED series: idle (zero-filled) periods drag it
    // down; a gap blanks it at once — no line over unmeasured time
    ansMean: trailingMean(times, ans0, MEAN_LOOKBACK_SEC).map((m, i) => (ans0[i] == null ? null : m)),
    pre0,
    act0,
    pcieTotal,
    // same blanking rule as ansMean
    pcieMean: trailingMean(times, pcieTotal, MEAN_LOOKBACK_SEC).map((m, i) => (pcieTotal[i] == null ? null : m)),
    cpuAvg, load1, load5, load15, cpuTemp,
    memUsed, memAvail, hugeGiB,
    dRead, dWrite, dIo,
    netRx, netTx,
    gpus: cols.map((idx, i) => ({ idx, util: gpuUtil[i], temp: gpuTemp[i], pcie: gpuPcie[i] })),
  };
}

/** the production ring load: one GET /api/history round trip through the
 *  shared request machinery (timeout guard, central 401 gate) */
export function loadRingHistory(
  windowSec: number,
  signal?: AbortSignal | null,
): Promise<HistoryPoint[]> {
  return fetchHistory(windowSec, { signal: signal ?? null }).then((res) => {
    // a malformed body is a failure like any other: the fetcher keeps the
    // last good series instead of blanking the charts
    if (!res || !Array.isArray(res.points)) {
      throw new Error("malformed /api/history response");
    }
    return res.points;
  });
}

interface TimerHost {
  setTimeout: (fn: () => void, ms: number) => number;
  clearTimeout: (id: number) => void;
}

function hostTimers(): TimerHost {
  return (typeof window !== "undefined" ? window : globalThis) as unknown as TimerHost;
}

export interface RingFetcherDeps {
  /** one round trip: the fetch width in seconds → ring points ascending by
   *  ts; a rejection (network, timeout, HTTP, malformed body) keeps the last
   *  good series on screen */
  load: (windowSec: number, signal: AbortSignal | null) => Promise<HistoryPoint[]>;
  /** every successful fetch hands over the freshly mapped series */
  onSeries: (series: RingSeries) => void;
  /** timer host seam (node tests); resolved from the window at call time */
  timers?: TimerHost | null;
}

export interface RingFetcher {
  /** a new chart window: refetch immediately at the new width. A width that
   *  did not change is a no-op — the same window asks for the same slice,
   *  and this also keeps the mount-time effect pair from double-fetching. */
  setWindowSec(windowSec: number): void;
  /** refetch now (an SSE reconnect): supersedes any in-flight fetch, so the
   *  answer is never stale */
  refresh(): void;
  /** unmount: stop the loop, abort the in-flight fetch */
  stop(): void;
}

/** The polling fetcher behind useRingHistory, with the usePoll guards: the
 *  next fetch is scheduled only after the previous settled (a slow backend
 *  cannot pile requests up), a supersede aborts the in-flight request, and a
 *  generation counter drops late answers of a superseded/stopped run. */
export function createRingFetcher(
  opts: RingFetcherDeps,
  windowSec: number,
  intervalMs: number = RING_FETCH_MS,
): RingFetcher {
  let disposed = false;
  let seq = 0;
  let width = ringFetchWidth(windowSec);
  let active: AbortController | null = null;
  let timer: number | undefined;
  const timers = (): TimerHost => opts.timers ?? hostTimers();

  function clearTimer(): void {
    if (timer !== undefined) {
      timers().clearTimeout(timer);
      timer = undefined;
    }
  }

  async function run(): Promise<void> {
    if (disposed) return;
    const current = ++seq;
    active?.abort();
    const ctl = new AbortController();
    active = ctl;
    const w = width;
    try {
      const points = await opts.load(w, ctl.signal);
      // superseded or stopped while in flight: a late answer is dropped
      if (disposed || seq !== current) return;
      opts.onSeries(mapRingPoints(points));
    } catch {
      // a failed fetch keeps the last good series on screen; the loop below
      // retries on the next tick either way
    }
    if (disposed || seq !== current) return;
    if (active === ctl) active = null;
    timer = timers().setTimeout(() => {
      timer = undefined;
      void run();
    }, intervalMs);
  }

  function supersede(): void {
    if (disposed) return;
    // the new run owns the loop now: drop the pending tick, run() aborts any
    // in-flight request itself
    clearTimer();
    void run();
  }

  void run(); // immediate first fetch

  return {
    setWindowSec(next: number): void {
      const w = ringFetchWidth(next);
      if (w === width) return; // same slice: nothing to refetch
      width = w;
      supersede();
    },
    refresh(): void {
      supersede();
    },
    stop(): void {
      disposed = true;
      seq += 1;
      clearTimer();
      active?.abort();
      active = null;
    },
  };
}

// the shared snapshot channel (sse.ts keys by URL): App's useSSE already runs
// it — subscribing here attaches one listener to the existing socket
const SNAPSHOT_URL = "/api/events";
const SNAPSHOT_EVENT = "snapshot";
const SNAPSHOT_RECONNECT_MS = 1000;

/** The ring history behind every unified chart (Strata tab + Dashboard):
 *  returns the last good series — empty before the first fetch, frozen on
 *  failure. `windowSec` is the chart viewport window; the fetch width adds
 *  the viewport lead and the mean lookback (ringFetchWidth). */
export function useRingHistory(windowSec: number): RingSeries {
  const [series, setSeries] = useState<RingSeries>(EMPTY_RING_SERIES);
  const fetcherRef = useRef<RingFetcher | null>(null);
  const windowRef = useRef(windowSec);

  useEffect(() => {
    const fetcher = createRingFetcher(
      { load: loadRingHistory, onSeries: setSeries },
      windowRef.current,
    );
    fetcherRef.current = fetcher;
    // SSE reconnect: refetch the ring immediately. An already-open socket
    // fires no onOpen for late subscribers, and the fetcher's immediate first
    // fetch covers exactly that case.
    const { stop } = subscribeSse(SNAPSHOT_URL, {
      event: SNAPSHOT_EVENT,
      reconnectMs: SNAPSHOT_RECONNECT_MS,
      onFrame: () => {
        /* the ring, not the stream, feeds the charts */
      },
      onOpen: () => fetcherRef.current?.refresh(),
      onStatus: () => {
        /* the stale banner reads the app-level connection state */
      },
    });
    return () => {
      stop();
      fetcherRef.current?.stop();
      fetcherRef.current = null;
    };
  }, []);

  // window change: refetch immediately at the new width (the fetcher ignores
  // an unchanged width, so the mount pass above never doubles up)
  useEffect(() => {
    windowRef.current = windowSec;
    fetcherRef.current?.setWindowSec(windowSec);
  }, [windowSec]);

  return series;
}
