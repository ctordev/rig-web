// React hooks: usePoll (polling loop) and useSSE (shared EventSource with a
// ring buffer). The only api/ module that imports React.

import { useEffect, useRef, useState } from "react";
import { subscribeSse } from "../sse";
import { insertPoint, pointTs } from "./ring";
import type { HistoryPoint, StateSnapshot } from "./types";

export interface UsePollOptions {
  /** false pauses the loop (and aborts an in-flight request) */
  enabled?: boolean;
  /** run immediately on mount/enable; false waits one interval (default true) */
  immediate?: boolean;
}

/**
 * Polling loop with three guards: in-flight (the next tick is scheduled only
 * after the previous task settled, so a slow backend cannot pile up
 * requests), AbortController (aborted on unmount, option change or a
 * superseding run) and a sequence counter (`isCurrent()` false after a
 * supersede/unmount, so a late response cannot overwrite fresh state).
 * Errors are swallowed — the task owns its error UI.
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

export interface UseSSEOptions<T = unknown, R = T> {
  /** named SSE event to listen for (default: plain "message" events) */
  event?: string;
  /** how many recent points to keep (default 1800 = 15 min at 2 Hz) */
  bufferSize?: number;
  /** base reconnect delay in ms, exponential backoff up to 10 s (default 1000) */
  reconnectMs?: number;
  /** one-shot URL returning {points: T[]}: server-side chart history that
   *  pre-fills the buffer. Re-fetched on every (re)connect: a backend/proxy
   *  restart leaves a hole only the server-side history can fill. */
  historyUrl?: string;
  /** compact projection stored in the ring buffer; `latest` always keeps the
   *  full live frame. Used by the snapshot stream to keep 20 minutes of
   *  chart points without 20 minutes of full snapshots. */
  project?: (data: R) => T;
}

export interface UseSSEResult<T, L = T> {
  /** recent points, oldest first. The ring buffer mixes the compact
   *  server-history points with the projected live frames, so it is typed by
   *  the narrower `T` (HistoryPoint on the snapshot stream) */
  points: T[];
  /** most recent point, null before the first one arrives. Live frames
   *  only: `L` (StateSnapshot on the snapshot stream) stays the full shape */
  latest: L | null;
  /** monotonic counter incremented on every received frame, including
   *  ts-less events (the `models` event). Unlike points.length it keeps
   *  changing after the ring buffer fills. */
  frameSeq: number;
  connected: boolean;
  lastError: string | null;
}

/**
 * EventSource with manual reconnect (exponential backoff) and a ring buffer
 * of recent points. The socket is shared: hooks on the same URL subscribe to
 * a single connection and filter by event name.
 */
/** snapshot stream: `points` carry the compact history shape, `latest` the
 *  full StateSnapshot (live frames only) */
export function useSSE(
  url: string,
  options?: UseSSEOptions<HistoryPoint, StateSnapshot>,
): UseSSEResult<HistoryPoint, StateSnapshot>;
/** non-snapshot payloads (e.g. the `models` event) carry no `ts` */
export function useSSE<T>(url: string, options?: UseSSEOptions<T, T>): UseSSEResult<T>;
export function useSSE<T, L = T>(
  url: string,
  options: UseSSEOptions<T, L> = {},
): UseSSEResult<T, L> {
  const { event, bufferSize = 1800, reconnectMs = 1000, historyUrl, project } = options;
  const [points, setPoints] = useState<T[]>([]);
  const [live, setLive] = useState<L | null>(null);
  const [frameSeq, setFrameSeq] = useState(0);
  const [connected, setConnected] = useState(false);
  const [lastError, setLastError] = useState<string | null>(null);
  const bufRef = useRef<T[]>([]);
  const keyRef = useRef<string>("");
  // the projection is read through a ref: an inline closure from the caller
  // must not tear down and re-open the shared EventSource on every render
  const projectRef = useRef(project);
  projectRef.current = project;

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
      // every frame counts, including ts-less events: points.length stops
      // changing once the ring is full, this counter does not
      setFrameSeq((n) => n + 1);
      const raw = data as unknown as L;
      const stored = projectRef.current ? projectRef.current(raw) : data;
      const { buf, newest } = insertPoint(bufRef.current, stored, bufferSize);
      bufRef.current = buf;
      setPoints(buf);
      // `latest` is always the full live frame, never the projection
      if (newest) setLive(raw);
    };

    // seed the buffer from the server-side history; merged by ts so points
    // that already arrived over SSE are not duplicated. `latest` stays
    // driven by live frames only.
    const merge = (history: T[]) => {
      // Chronological merge, not a concatenation: after a reconnect the
      // server ring is FRESHER than the buffer, and windowed() scans from the
      // newest point backwards — a mis-ordered buffer would hide the freshly
      // fetched history. Buffer wins ts ties (full state over compact).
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
      // the server-side history can fill. merge() dedupes by ts.
      onOpen: () => seed(),
      onStatus: (status) => {
        if (disposed) return;
        setConnected(status.connected);
        setLastError(status.lastError);
      },
    });

    // onOpen only fires for sockets opening AFTER this subscriber joined; if
    // the shared channel was already live, seed now (and not a second time).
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
    frameSeq,
    connected,
    lastError,
  };
}
