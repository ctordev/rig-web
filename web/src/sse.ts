// Shared SSE transport: one EventSource per URL, fan-out by named event.
// Kept free of React so the reconnect/backoff logic can be tested in node.
// (The ./i18n leaf t() import is React-free at call time: the status texts
// are translated where they are composed, outside any component tree.)

import { t } from "./i18n";

export interface SseStatus {
  connected: boolean;
  lastError: string | null;
}

export interface SseSubscriber {
  /** named SSE event, undefined = plain "message" frames */
  event: string | undefined;
  reconnectMs: number;
  onFrame: (data: unknown) => void;
  /** fires on every (re)connect — the moment to refetch the server history */
  onOpen: () => void;
  onStatus: (status: SseStatus) => void;
}

export const MAX_BACKOFF_MS = 10_000;
/** The server ticks at 2 Hz: a socket silent this long is dead even though
 *  EventSource still calls it open. MIN_LIVE_MS: after this much uptime a
 *  drop counts as a failure worth resetting the backoff for. */
export const SILENCE_MS = 15_000;
export const MIN_LIVE_MS = 5_000;

/** Exponential reconnect delay with jitter, shared by SSE and the log
 *  WebSocket: jitter keeps every open tab from reconnecting in the same
 *  millisecond. `attempt` is zero-based. */
export function backoffDelay(baseMs: number, attempt: number, capMs = MAX_BACKOFF_MS): number {
  return Math.min(
    baseMs * 2 ** Math.max(0, attempt) * (1 + Math.random() * 0.2),
    capMs,
  );
}

/** every live socket, keyed by URL; App and Models share one `/api/events` */
const channels = new Map<string, SseChannel>();

// Browsers expose timers on window; node tests do not. Resolve at call time
// so a test can install a fake window.
type TimerHost = {
  setTimeout: (fn: () => void, ms: number) => number;
  clearTimeout: (id: number) => void;
  setInterval: (fn: () => void, ms: number) => number;
  clearInterval: (id: number) => void;
};
function timers(): TimerHost {
  return (typeof window !== "undefined" ? window : globalThis) as unknown as TimerHost;
}

/**
 * One `EventSource` per URL, fan-out by named event. Closes the socket as
 * soon as the last subscriber leaves — a remount must not leave a second
 * connection behind (duplicate frames → duplicated chart points).
 */
export class SseChannel {
  private es: EventSource | null = null;
  private timer: number | undefined;
  private retry = 0;
  /** when the current socket opened: the backoff resets only after a
   *  connection that LIVED (a crash-loop must not keep resetting it).
   *  0 means "not opened yet" — never qualifies for a reset. */
  private openedAt = 0;
  private lastFrameAt = 0;
  private watchdog: number | undefined;
  /** bumped whenever the current socket is dropped: a handler firing late for
   *  an already-dropped socket must not schedule a second reconnect */
  private generation = 0;
  private connected = false;
  private lastError: string | null = null;
  private readonly subs = new Set<SseSubscriber>();
  /** event name ("" = plain message) → dispatch function */
  private readonly listeners = new Map<string, EventListener>();

  constructor(readonly url: string) {}

  get isConnected(): boolean {
    return this.connected;
  }

  add(sub: SseSubscriber): void {
    this.subs.add(sub);
    sub.onStatus({ connected: this.connected, lastError: this.lastError });
    this.start();
    // A subscriber added to an ALREADY connected channel needs its named
    // event attached now; start() returns early when the socket exists.
    this.syncListeners();
  }

  remove(sub: SseSubscriber): void {
    this.subs.delete(sub);
    if (this.subs.size > 0) {
      this.syncListeners();
      return;
    }
    this.stop();
    if (channels.get(this.url) === this) channels.delete(this.url);
  }

  private start(): void {
    if (this.subs.size === 0) return;
    if (this.es !== null || this.timer !== undefined) return; // exactly one socket / timer
    const gen = ++this.generation;
    // Reset before opening: without it a failure before onopen would measure
    // the age of the PREVIOUS socket and wrongly reset the backoff.
    this.openedAt = 0;
    let es: EventSource;
    try {
      es = new EventSource(this.url);
    } catch {
      // invalid URL: treat as a failed attempt so the backoff retries
      // instead of throwing out of a React effect
      this.fail(t("status.streamOpenFailed"));
      return;
    }
    this.es = es;

    es.onopen = () => {
      if (gen !== this.generation) return; // stale socket
      this.openedAt = Date.now();
      this.lastFrameAt = this.openedAt;
      this.connected = true;
      this.lastError = null;
      this.notifyStatus();
      for (const sub of [...this.subs]) sub.onOpen();
    };

    es.onerror = () => {
      if (gen !== this.generation) return; // stale socket
      this.fail(t("status.streamLost"));
    };

    if (this.watchdog === undefined) {
      this.watchdog = timers().setInterval(() => this.checkSilence(), 5000);
    }
    this.syncListeners();
  }

  /** The single place that drops the socket and schedules the next attempt
   *  (network error and silence watchdog share it). Only a connection that
   *  lived a while counts as a success — a crash-loop socket must not keep
   *  resetting the backoff. */
  private fail(reason: string): void {
    this.generation += 1;
    this.closeSocket();
    if (this.subs.size === 0) return;
    if (this.timer !== undefined) return; // one error → one timer
    if (this.openedAt > 0 && Date.now() - this.openedAt >= MIN_LIVE_MS) this.retry = 0;
    const delay = backoffDelay(this.baseDelay(), this.retry);
    this.retry += 1;
    this.connected = false;
    this.lastError = t("status.reconnectIn", {
      reason,
      seconds: Math.round(delay / 1000),
    });
    this.notifyStatus();
    this.timer = timers().setTimeout(() => {
      this.timer = undefined;
      this.start();
    }, delay);
  }

  /** A half-open TCP or a wedged server leaves EventSource «open» with
   *  nothing flowing (the green chip would sit over frozen charts): silence
   *  past SILENCE_MS is a dead stream — drop and reconnect. */
  private checkSilence(): void {
    if (!this.connected || this.es === null) return;
    if (Date.now() - this.lastFrameAt <= SILENCE_MS) return;
    this.fail(t("status.noFrames", { seconds: Math.round(SILENCE_MS / 1000) }));
  }

  private stop(): void {
    this.generation += 1;
    if (this.watchdog !== undefined) {
      timers().clearInterval(this.watchdog);
      this.watchdog = undefined;
    }
    if (this.timer !== undefined) {
      timers().clearTimeout(this.timer);
      this.timer = undefined;
    }
    this.closeSocket();
    this.connected = false;
    this.lastError = null;
    this.retry = 0;
  }

  private closeSocket(): void {
    const es = this.es;
    this.es = null;
    if (es === null) return;
    es.onopen = null;
    es.onerror = null;
    es.onmessage = null;
    // Named listeners belong to this socket: leaving them attached lets a
    // queued callback from the dead EventSource inject a stale frame after a
    // reconnect.
    for (const [name, fn] of this.listeners) {
      if (name !== "") es.removeEventListener(name, fn);
    }
    this.listeners.clear();
    es.close();
  }

  /** attach the dispatch functions the current subscribers need, drop the rest */
  private syncListeners(): void {
    const needed = new Set<string>();
    for (const sub of this.subs) needed.add(sub.event ?? "");
    for (const [name, fn] of [...this.listeners]) {
      if (needed.has(name)) continue;
      if (this.es !== null) {
        if (name === "") this.es.onmessage = null;
        else this.es.removeEventListener(name, fn);
      }
      this.listeners.delete(name);
    }
    if (this.es === null) return;
    for (const name of needed) {
      const fn = this.listenerFor(name);
      if (name === "") this.es.onmessage = fn;
      else this.es.addEventListener(name, fn); // same fn twice is a no-op
    }
  }

  private listenerFor(name: string): EventListener {
    const known = this.listeners.get(name);
    if (known) return known;
    const gen = this.generation;
    const fn = ((e: MessageEvent<string>) => {
      // A callback already queued by the previous socket must not refresh
      // the watchdog or deliver a stale frame into the new connection.
      if (gen !== this.generation) return;
      let data: unknown;
      try {
        data = JSON.parse(e.data) as unknown;
      } catch {
        return; // malformed frame — skip
      }
      this.lastFrameAt = Date.now();
      for (const sub of [...this.subs]) {
        if ((sub.event ?? "") === name) sub.onFrame(data);
      }
    }) as EventListener;
    this.listeners.set(name, fn);
    return fn;
  }

  private baseDelay(): number {
    let min = MAX_BACKOFF_MS;
    for (const sub of this.subs) min = Math.min(min, sub.reconnectMs);
    return min;
  }

  private notifyStatus(): void {
    const status: SseStatus = { connected: this.connected, lastError: this.lastError };
    for (const sub of [...this.subs]) sub.onStatus(status);
  }
}

export function subscribeSse(
  url: string,
  sub: SseSubscriber,
): { stop: () => void; connected: boolean } {
  let channel = channels.get(url);
  if (!channel) {
    channel = new SseChannel(url);
    channels.set(url, channel);
  }
  const target = channel;
  target.add(sub);
  const connected = target.isConnected;
  return { stop: () => target.remove(sub), connected };
}
