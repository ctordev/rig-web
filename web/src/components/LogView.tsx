// Live engine terminal output rendered in xterm (read-only), streamed over
// /ws/log?model=<id>: the backend tails the model's output file and pushes
// every new chunk (backlog first). This is the process' terminal output, not
// a file viewer. xterm is imported dynamically to stay out of the main bundle.

import { useEffect, useRef, useState } from "react";
import type { Terminal as XTerm } from "@xterm/xterm";
import { backoffDelay, fetchModelLog } from "../api";
import { t, useLang } from "../i18n";
import { TERM_THEME } from "./termTheme";
import "@xterm/xterm/css/xterm.css"; // styles are small; the JS stays lazy

const RECONNECT_MS = 2000;
const MAX_RECONNECT_MS = 10_000; // backoff cap, like the SSE channel
const RETRY_NOFILE_MS = 3000; // output file missing: poke again soon
const META_WAIT_MS = 5000;    // connected but silent: treat the socket as stuck
const FAILURES_BEFORE_ERROR = 3; // consecutive WS failures = persistent outage

/** The server writes UI-started model logs as <LOG_DIR>/rig-web-<id>.log;
 *  match by name — LOG_DIR is configurable. */
function isUiLogPath(path: string): boolean {
  const name = path.split(/[\\/]/).pop() ?? "";
  return /^rig-web-.+\.log$/i.test(name);
}

/** a stream failure shown in the log head: the dictionary key plus the raw
 *  server detail kept as data. The code (not a composed sentence) lives in
 *  state and is resolved through t() at render time, so a language switch
 *  translates an error that is still on screen. */
interface StreamErr {
  key: string;
  detail?: string;
}

export function LogView({ modelId, running }: { modelId: string | null; running: boolean }) {
  const hostRef = useRef<HTMLDivElement>(null);
  const termRef = useRef<XTerm | null>(null);
  const [path, setPath] = useState<string | null>(null);
  const [notFound, setNotFound] = useState(false);
  const [streamError, setStreamError] = useState<StreamErr | null>(null);
  const [atBottom, setAtBottom] = useState(true);
  // language subscription: the head labels and the stream error re-render
  useLang();
  // manual retry after a permanent refusal (1013/429/meta error) and the
  // attempt counter that re-runs the effect
  const [attempt, setAttempt] = useState(0);
  const [canRetry, setCanRetry] = useState(false);

  useEffect(() => {
    const host = hostRef.current;
    termRef.current = null;
    setPath(null);
    setNotFound(false);
    setStreamError(null);
    setAtBottom(true);
    setCanRetry(false);
    if (!host || !modelId) return;

    let disposed = false;
    let term: XTerm | null = null;
    let ws: WebSocket | null = null;
    let reconnect: number | null = null;
    let metaTimer: number | null = null;
    let firstOpen = true;
    // bumped on every connect: a REST snapshot that resolves after a
    // reconnect/reset must not write stale content into the new stream
    let generation = 0;
    // no WebSocket before xterm exists (visibility events can fire while the
    // dynamic import is still in flight)
    let termReady = false;
    // a persistent refusal (meta with error, an error frame, close 1013):
    // reconnecting every 2 s would only spam the server — the channel stops
    // and the reason stays on screen; a modelId change re-runs this effect
    let stopped = false;
    // created inside the async IIFE below; the handle lives here so the
    // cleanup can disconnect it — otherwise the observer fits a disposed terminal
    let ro: ResizeObserver | null = null;

    // per-model log file identity ("dev:ino"): echoed back on the next REST
    // poll so the server detects a replaced file per client (log rotation,
    // model restart). A plain local of this effect — a modelId change re-runs
    // the effect and starts with no ident, i.e. the server-side fallback map
    let logIdent: string | null = null;
    // content generation token: catches a truncate+regrow of the same file
    // (ident stays the same); absent on older backends
    let logToken: string | null = null;

    // Fallback for stuck sockets (the backend may accept the upgrade and die
    // before any frame, leaving the client OPEN forever): fill the screen from
    // the REST snapshot and force a reconnect. The snapshot is always a fresh
    // tail (offset=-1), so a replaced file simply restarts the tail — there is
    // no accumulated offset to reset here.
    const snapshot = () => {
      const gen = generation;
      fetchModelLog(modelId, -1, logIdent ?? undefined, logToken ?? undefined)
        .then((chunk) => {
          // a reconnect (or unmount) happened while the request was in flight
          if (disposed || gen !== generation) return;
          if (chunk.ident) logIdent = chunk.ident;
          if (chunk.token) logToken = chunk.token;
          setNotFound(false);
          if (chunk.path) setPath(chunk.path);
          if (chunk.text) term?.write(chunk.text);
        })
        .catch(() => {
          /* the reconnect loop keeps trying anyway */
        });
    };

    let failures = 0;

    const queueReconnect = () => {
      if (disposed) return;
      if (reconnect !== null) window.clearTimeout(reconnect);
      // exponential backoff with jitter (shared helper, sse.ts): a socket that
      // keeps dying must not be retried every 2 s forever
      const attempts = Math.max(0, failures - 1);
      const delay = backoffDelay(RECONNECT_MS, attempts, MAX_RECONNECT_MS);
      reconnect = window.setTimeout(() => {
        reconnect = null;
        connect();
      }, delay);
    };

    const noteFailure = () => {
      failures += 1;
      if (failures >= FAILURES_BEFORE_ERROR) {
        setStreamError({ key: "log.streamUnavailable" });
      }
    };

    const connect = () => {
      if (disposed || !termReady) return;
      if (ws && (ws.readyState === WebSocket.CONNECTING || ws.readyState === WebSocket.OPEN)) return;
      generation += 1;
      const proto = location.protocol === "https:" ? "wss:" : "ws:";
      let sock: WebSocket;
      try {
        sock = new WebSocket(
          `${proto}//${location.host}/ws/log?model=${encodeURIComponent(modelId)}`,
        );
      } catch {
        noteFailure();
        queueReconnect();
        return;
      }
      sock.binaryType = "arraybuffer";
      ws = sock;
      let gotMeta = false;
      sock.onopen = () => {
        // each (re)connect replays the backlog from scratch — clear the
        // screen first so nothing renders twice
        if (!firstOpen) term?.reset();
        firstOpen = false;
        metaTimer = window.setTimeout(() => {
          if (gotMeta || disposed) return;
          snapshot(); // open but silent: the terminal should not stay empty
          sock.close(); // this fires onclose -> the normal reconnect loop
        }, META_WAIT_MS);
      };
      sock.onmessage = (e: MessageEvent) => {
        if (typeof e.data === "string") {
          try {
            const ctl = JSON.parse(e.data) as { type?: string; path?: string | null; error?: string };
            if (ctl.type === "error") {
              // a persistent refusal (the backend limits the number of log
              // streams and closes with 1013): name the reason, stop the
              // reconnect loop
              stopped = true;
              setCanRetry(true);
              setStreamError(
                ctl.error
                  ? { key: "log.streamRejectedDetail", detail: ctl.error }
                  : { key: "log.streamRejected" },
              );
              return;
            }
            if (ctl.type === "meta") {
              gotMeta = true;
              failures = 0;
              setStreamError(null);
              if (metaTimer !== null) window.clearTimeout(metaTimer);
              setNotFound(!!ctl.error);
              if (ctl.error) {
                // model not found (deleted starter, stale id): terminal for
                // this modelId — reconnecting would retry the same miss
                stopped = true;
                setCanRetry(true);
              }
              setPath(ctl.path ?? null);
              if (!ctl.error && !ctl.path) {
                // no output file yet (model loading) — reconnect a bit later.
                // This is a healthy socket, so do not count it as a failure.
                window.setTimeout(() => {
                  if (!disposed && ws === sock) sock.close();
                }, RETRY_NOFILE_MS);
              }
            }
          } catch {
            /* not control JSON — ignore */
          }
        } else {
          gotMeta = true;
          failures = 0;
          setStreamError(null);
          term?.write(new Uint8Array(e.data as ArrayBuffer));
        }
      };
      sock.onclose = (ev: CloseEvent) => {
        if (metaTimer !== null) window.clearTimeout(metaTimer);
        if (disposed) return;
        if (ev.code === 1013) {
          // Try Again Later (the stream limit): persistent refusal, even if
          // the error frame never arrived
          stopped = true;
          setCanRetry(true);
          setStreamError((p) => p ?? { key: "log.streamRejectedRetry" });
          return;
        }
        if (stopped) return; // terminal refusal: no reconnect until the model changes
        if (!gotMeta) noteFailure();
        queueReconnect();
      };
    };

    // Chrome throttles timers in background tabs, so a page left open across
    // a restart may sit on a dead socket — reconnect when the user returns
    const onVisible = () => {
      if (document.visibilityState !== "visible" || disposed || stopped) return;
      if (!ws || ws.readyState === WebSocket.CLOSED || ws.readyState === WebSocket.CLOSING) {
        if (reconnect !== null) window.clearTimeout(reconnect);
        connect();
      }
    };
    document.addEventListener("visibilitychange", onVisible);

    void (async () => {
      let modules: [
        typeof import("@xterm/xterm"),
        typeof import("@xterm/addon-fit"),
      ];
      try {
        modules = await Promise.all([
          import("@xterm/xterm"),
          import("@xterm/addon-fit"),
        ]);
      } catch {
        if (!disposed) {
          setStreamError({ key: "log.termLoadFailed" });
          setCanRetry(true);
        }
        return;
      }
      const [{ Terminal }, { FitAddon }] = modules;
      if (disposed) return;
      term = new Terminal({
        fontFamily: "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace",
        fontSize: 14,
        lineHeight: 1.35,
        cursorBlink: false,
        disableStdin: true,
        convertEol: true, // output files use plain \n line endings
        scrollback: 6000,
        theme: TERM_THEME,
      });
      termRef.current = term;
      const fit = new FitAddon();
      term.loadAddon(fit);
      term.open(host);
      try {
        fit.fit();
      } catch {
        /* host not laid out yet — the observer will fit it */
      }
      term.onScroll((y) => {
        // baseY lives on the buffer namespace but not in its TS typings
        const baseY = (term?.buffer as unknown as { baseY: number } | undefined)?.baseY ?? 0;
        setAtBottom(y >= baseY);
      });
      ro = new ResizeObserver(() => {
        try {
          fit.fit();
        } catch {
          /* hidden container */
        }
      });
      ro.observe(host);
      termReady = true;
      connect();
    })();

    return () => {
      disposed = true;
      document.removeEventListener("visibilitychange", onVisible);
      if (reconnect !== null) window.clearTimeout(reconnect);
      if (metaTimer !== null) window.clearTimeout(metaTimer);
      if (ws) {
        ws.onopen = ws.onmessage = ws.onclose = null;
        try {
          ws.close();
        } catch {
          /* already closed */
        }
      }
      ro?.disconnect();
      term?.dispose();
      termRef.current = null;
    };
  }, [modelId, attempt]);

  // resolve the stored error code through the active language (the raw
  // server detail rides along as data, never translated)
  const streamErrText =
    streamError === null
      ? null
      : streamError.detail === undefined
        ? t(streamError.key)
        : t(streamError.key, { detail: streamError.detail });

  return (
    <div className="log-view">
      <div className="log-head">
        <span
          className={`log-live${running ? " on" : ""}`}
          data-tip={running ? t("log.procRunning") : t("log.procStopped")}
        />
        <span
          className="log-path mono"
          data-tip={streamErrText ?? path ?? undefined}
          style={streamError ? { color: "var(--red)" } : undefined}
        >
          {streamErrText
            ? streamErrText
            : notFound
              ? t("log.modelNotFound")
              : path
                ? path
                : modelId
                  ? t("log.awaitingOutput")
                  : t("log.noActiveModel")}
        </span>
        {path && !isUiLogPath(path) && (
          <span
            className="log-mode-hint muted"
            data-tip={t("log.outsideUiTip")}
          >
            {t("log.outsideUi")}
          </span>
        )}
        {!atBottom && (
          <button type="button" className="btn btn-sm" onClick={() => termRef.current?.scrollToBottom()}>
            {t("log.scrollToBottom")}
          </button>
        )}
        {canRetry && modelId && (
          <button
            type="button"
            className="btn btn-sm"
            onClick={() => setAttempt((a) => a + 1)}
            data-tip={t("log.retryTip")}
          >
            {t("log.reconnect")}
          </button>
        )}
        <button type="button" className="btn btn-sm" onClick={() => termRef.current?.reset()} data-tip={t("log.clearTip")}>
          {t("log.clear")}
        </button>
      </div>
      <div className="log-body log-term-wrap">
        <div className="log-term-host" ref={hostRef} />
        {streamErrText ? (
          <div className="log-empty" role="alert" style={{ color: "var(--red)", textAlign: "center" }}>
            {streamErrText}
          </div>
        ) : !modelId ? (
          <div className="log-empty muted">{t("log.engineStoppedHint")}</div>
        ) : null}
      </div>
    </div>
  );
}
