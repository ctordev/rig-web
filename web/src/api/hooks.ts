// React hooks: usePoll (polling loop) and useSSE (shared EventSource with a
// ring buffer). The only api/ module that imports React.

import { useEffect, useRef, useState } from "react";
import { subscribeSse } from "../sse";
import type { HistoryPoint, StateSnapshot } from "./types";

export interface UsePollOptions {
  /** false pauses the loop (and aborts an in-flight request) */
  enabled?: boolean;
  /** run immediately on mount/enable; false waits one interval (default true) */
  immediate?: boolean;
}

/**
 * Polling loop with the three guards every view needs:
 *
 * - in-flight guard: the next tick is scheduled only after the previous task
 *   settled, so a slow backend cannot pile up requests;
 * - AbortController: aborted on unmount, option change, or a superseding run;
 * - sequence: `isCurrent()` is false after that same supersede/unmount, so a
 *   late response can be dropped instead of overwriting fresh state.
 *
 * The task receives `(signal, isCurrent)`; pass `signal` to the fetch helper
 * and check `isCurrent()` after every await before touching React state.
 * Errors are deliberately swallowed here — the task owns its error UI.
 */
export function usePoll(
  task: (signal: AbortSignal, isCurrent: () => boolean) => void | Promise<unknown>,
  ms: number,
  opts: UsePollOptions = {},
): void {
  const taskRef = useRef(task);
  taskRef.current = task;
  const { enabled = true, immediate = true } = opts;

  useEffect(() => {
    if (!enabled) return;

    let disposed = false;
    let timer: number | undefined;
    let seq = 0;
    let active: AbortController | null = null;
    const delay = Number.isFinite(ms) ? Math.max(50, ms) : 1000;

    function run(): void {
      timer = undefined;
      if (disposed) return;
      const current = ++seq;
      active?.abort();
      const ctl = new AbortController();
      active = ctl;
      const isCurrent = () => !disposed && seq === current && !ctl.signal.aborted;

      void (async () => {
        try {
          await taskRef.current(ctl.signal, isCurrent);
        } catch {
          /* the task renders its own error state */
        }
        if (disposed || seq !== current) return;
        if (active === ctl) active = null;
        timer = window.setTimeout(run, delay);
      })();
    }

    if (immediate) run();
    else timer = window.setTimeout(run, delay);

    return () => {
      disposed = true;
      seq += 1;
      if (timer !== undefined) {
        window.clearTimeout(timer);
        timer = undefined;
      }
      active?.abort();
      active = null;
    };
  }, [enabled, immediate, ms]);
}

// ---------------------------------------------------------------------------
// SSE transport: one EventSource per URL, shared by every hook instance
// ---------------------------------------------------------------------------

export interface UseSSEOptions {
  /** named SSE event to listen for (default: plain "message" events) */
  event?: string;
  /** how many recent points to keep (default 1800 = 15 min at 2 Hz) */
  bufferSize?: number;
  /** base reconnect delay in ms, exponential backoff up to 10 s (default 1000) */
  reconnectMs?: number;
  /** one-shot URL returning {points: T[]}: server-side chart history that
   *  pre-fills the buffer, so a freshly opened page starts with full graphs.
   *  Re-fetched on every (re)connect: a backend/proxy restart leaves a hole in
   *  the ring buffer that only the server-side history can fill. */
  historyUrl?: string;
}

export interface UseSSEResult<T, L = T> {
  /** recent points, oldest first. The ring buffer mixes the compact
   *  server-history points with the full live frames, so it is typed by the
   *  narrower `T` (HistoryPoint on the snapshot stream) */
  points: T[];
  /** most recent point, null before the first one arrives. Live frames
   *  only: `L` (StateSnapshot on the snapshot stream) stays the full shape */
  latest: L | null;
  connected: boolean;
  lastError: string | null;
}

/** epoch seconds of a buffered point; 0 when the payload carries no `ts` */
function pointTs(point: unknown): number {
  if (point === null || typeof point !== "object") return 0;
  const ts = (point as { ts?: unknown }).ts;
  return typeof ts === "number" && Number.isFinite(ts) ? ts : 0;
}

/**
 * EventSource with manual reconnect (exponential backoff) and a ring buffer of
 * the most recent parsed points. The socket is shared: all hooks pointed at the
 * same URL subscribe to a single connection and filter by event name.
 */
/** snapshot stream: `points` carry the compact history shape, `latest` the
 *  full StateSnapshot (live frames only) */
export function useSSE(url: string, options?: UseSSEOptions): UseSSEResult<HistoryPoint, StateSnapshot>;
/** non-snapshot payloads (e.g. the `models` event) carry no `ts` */
export function useSSE<T>(url: string, options?: UseSSEOptions): UseSSEResult<T>;
export function useSSE<T, L = T>(url: string, options: UseSSEOptions = {}): UseSSEResult<T, L> {
  const { event, bufferSize = 1800, reconnectMs = 1000, historyUrl } = options;
  const [points, setPoints] = useState<T[]>([]);
  const [live, setLive] = useState<L | null>(null);
  const [connected, setConnected] = useState(false);
  const [lastError, setLastError] = useState<string | null>(null);
  const bufRef = useRef<T[]>([]);
  const keyRef = useRef<string>("");

  useEffect(() => {
    // another URL or event type → the old buffer means nothing
    const key = `${event ?? ""}\u0000${url}`;
    if (keyRef.current !== key) {
      const first = keyRef.current === "";
      keyRef.current = key;
      if (!first) {
        bufRef.current = [];
        setPoints([]);
        setLive(null);
      }
    }

    let disposed = false;
    let seedCtl: AbortController | null = null;

    const trim = (buf: T[]): T[] => {
      if (buf.length > bufferSize) buf.splice(0, buf.length - bufferSize);
      return buf;
    };

    const push = (data: T) => {
      if (disposed) return;
      const buf = trim(bufRef.current.concat([data]));
      bufRef.current = buf;
      setPoints(buf);
      // a live frame is the full snapshot, `L` on the snapshot stream; the
      // buffer only ever promises the narrower `T`, hence the cast
      setLive(data as unknown as L);
    };

    // seed the buffer from the server-side history; merged by ts so points
    // that already arrived over SSE are not duplicated. `latest` stays driven
    // by live frames only — history records are a chart-only projection and
    // may lack full-state fields.
    const merge = (history: T[]) => {
      // Chronological merge, not a concatenation: after a reconnect the
      // server ring is FRESHER than the buffer (which only holds what
      // arrived before the disconnect), and windowed() scans from the
      // newest point backwards — a mis-ordered buffer would hide the
      // freshly fetched history until live frames refilled the window.
      // The buffer wins ts ties: live frames carry the full state, history
      // records are a compact projection. Records without a ts (none
      // should exist) stay at the head as the anomaly they are.
      const byTs = new Map<number, T>();
      const loose: T[] = [];
      for (const p of bufRef.current) {
        const ts = pointTs(p);
        if (ts > 0) byTs.set(ts, p);
        else loose.push(p);
      }
      let added = 0;
      for (const p of history) {
        const ts = pointTs(p);
        if (ts <= 0 || byTs.has(ts)) continue;
        byTs.set(ts, p);
        added++;
      }
      if (added === 0) return;
      const buf = trim(
        loose.concat([...byTs.entries()].sort((a, b) => a[0] - b[0]).map((e) => e[1])),
      );
      bufRef.current = buf;
      if (!disposed) setPoints(buf);
    };

    const seed = () => {
      if (!historyUrl || disposed) return;
      seedCtl?.abort();
      const ctl = new AbortController();
      seedCtl = ctl;
      const timer = window.setTimeout(() => ctl.abort(), 8000);
      fetch(historyUrl, { signal: ctl.signal })
        .then((r) => (r.ok ? (r.json() as Promise<{ points?: T[] }>) : null))
        .then((d) => {
          if (disposed || ctl.signal.aborted || !d || !Array.isArray(d.points)) return;
          merge(d.points);
        })
        .catch(() => {
          /* no history (or old server) — charts fill from the live stream */
        })
        .finally(() => window.clearTimeout(timer));
    };

    const { stop, connected: alreadyConnected } = subscribeSse(url, {
      event,
      reconnectMs,
      onFrame: (data) => push(data as T),
      // Seed on every (re)connect: a backend/proxy restart leaves a hole only
      // the server-side history can fill. merge() dedupes by ts, so this is
      // safe even when an already-connected channel also seeds below.
      onOpen: () => seed(),
      onStatus: (status) => {
        if (disposed) return;
        setConnected(status.connected);
        setLastError(status.lastError);
      },
    });

    // The onOpen callback only fires for a socket that opens AFTER this
    // subscriber joined. If the shared channel was already live, seed now —
    // and do not also seed unconditionally, which fetched /api/history twice
    // on the first mount.
    if (alreadyConnected) seed();

    return () => {
      disposed = true;
      seedCtl?.abort();
      seedCtl = null;
      stop();
    };
  }, [url, event, bufferSize, reconnectMs, historyUrl]);

  return {
    points,
    latest: live,
    connected,
    lastError,
  };
}
