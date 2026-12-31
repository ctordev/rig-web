// The SSE client of the web UI (plan §10.5, §12.1, §12.2 «Transport»):
// manual reconnect with exponential backoff and a silence watchdog. The
// heartbeat is an SSE comment, which EventSource consumes without
// dispatching, so the client watches the NAMED events instead — the ring
// sampler publishes a live point every 500 ms without appending (the
// history ring gains an append every 2 s), therefore a silence longer
// than WATCHDOG_SILENCE_MS means the link is broken. On every
// (re)connect the onOpen callback fires so the page re-seeds its history
// from GET /api/history (B.17).
//
// Kept free of React so the reconnect/backoff logic is testable in node:
// timers resolve at call time (window in the browser, globalThis in tests)
// and EventSource is looked up at connect time, so a test can install a
// fake before the first connect.

export const WATCHDOG_SILENCE_MS = 15_000; // no named event for this long: reconnect
export const BACKOFF_BASE_MS = 1_000; // first reconnect delay
export const BACKOFF_CAP_MS = 10_000; // delay cap
export const JITTER_MS = 500; // 0–500 ms random jitter

export type SseState = "connecting" | "live" | "reconnecting" | "closed";

export interface SseOptions {
  /** event names to listen for (default point/status/toolcall) */
  events?: string[];
  /** per named event, with the parsed frame */
  onEvent?: (name: string, data: unknown) => void;
  /** every successful (re)open — re-seed the history here (B.17) */
  onOpen?: () => void;
  /** state changes: connecting/live/reconnecting/closed */
  onState?: (state: SseState) => void;
}

export interface SseConnection {
  close(): void;
}

type TimerHost = {
  setTimeout: (fn: () => void, ms: number) => number;
  clearTimeout: (id: number) => void;
};

// Browsers expose timers on window; node tests do not. Resolve at call time
// so a test can drive the module with its own clock.
function timers(): TimerHost {
  return (typeof window !== "undefined" ? window : globalThis) as unknown as TimerHost;
}

export function connect(url: string, opts: SseOptions = {}): SseConnection {
  const names = opts.events ?? ["point", "status", "toolcall"];
  let es: EventSource | null = null;
  let closed = false;
  let attempts = 0;
  let watchdogTimer = 0;
  let reconnectTimer = 0;

  function setState(state: SseState) {
    opts.onState?.(state);
  }

  function armWatchdog() {
    timers().clearTimeout(watchdogTimer);
    watchdogTimer = timers().setTimeout(() => {
      if (closed) return;
      // Silence longer than the ring period: the connection is dead even
      // though the browser may still consider it open.
      hardClose();
      scheduleReconnect();
    }, WATCHDOG_SILENCE_MS);
  }

  function hardClose() {
    timers().clearTimeout(watchdogTimer);
    watchdogTimer = 0;
    if (es) {
      es.close();
      es = null;
    }
  }

  function scheduleReconnect() {
    if (closed) return;
    setState("reconnecting");
    let delay = Math.min(BACKOFF_CAP_MS, BACKOFF_BASE_MS * Math.pow(2, attempts));
    attempts++;
    delay += Math.floor(Math.random() * (JITTER_MS + 1));
    reconnectTimer = timers().setTimeout(open, delay);
  }

  function open() {
    if (closed) return;
    setState("connecting");
    es = new EventSource(url);
    es.onopen = () => {
      attempts = 0;
      armWatchdog();
      setState("live");
      opts.onOpen?.(); // re-seed the history (B.17)
    };
    es.onerror = () => {
      // The browser fires error both on a dropped stream and on a closed
      // one; always reconnect manually with backoff.
      hardClose();
      if (!closed) scheduleReconnect();
    };
    for (const name of names) {
      es.addEventListener(name, (ev: MessageEvent<string>) => {
        armWatchdog();
        let data: unknown = null;
        try {
          data = JSON.parse(ev.data);
        } catch {
          return; // malformed frame: ignore, the watchdog guards
        }
        opts.onEvent?.(name, data);
      });
    }
  }

  open();

  return {
    close() {
      closed = true;
      timers().clearTimeout(reconnectTimer);
      reconnectTimer = 0;
      hardClose();
      setState("closed");
    },
  };
}
