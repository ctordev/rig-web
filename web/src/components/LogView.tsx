// Live engine terminal output rendered in xterm (read-only).
//
// Output is streamed over /ws/log?model=<id>: the backend tails the model's
// output file and pushes every new chunk (backlog first, so the screen
// fills instantly). This is the process' terminal output, not a file viewer:
// colours and \r redraws render live. The UI never owns the engine process,
// so a rig-web restart can never stop a running model.
//
// xterm is imported dynamically to stay out of the main bundle.

import { useEffect, useRef, useState } from "react";
import type { Terminal as XTerm } from "@xterm/xterm";
import { fetchModelLog } from "../api";
import "@xterm/xterm/css/xterm.css"; // styles are small; the JS stays lazy

const RECONNECT_MS = 2000;
const MAX_RECONNECT_MS = 10_000; // backoff cap, like the SSE channel
const RETRY_NOFILE_MS = 3000; // output file missing: poke again soon
const META_WAIT_MS = 5000;    // connected but silent: treat the socket as stuck
const FAILURES_BEFORE_ERROR = 3; // consecutive WS failures = persistent outage

/** The server writes UI-started model logs as <LOG_DIR>/rig-web-<id>.log.
 *  LOG_DIR is configurable, so the old `/tmp/rig-web-` prefix check
 *  mislabeled every custom-dir log as externally started. */
function isUiLogPath(path: string): boolean {
  const name = path.split(/[\\/]/).pop() ?? "";
  return /^rig-web-.+\.log$/i.test(name);
}

const TERM_THEME = {
  background: "#0a0e16",
  foreground: "#c8d3f5",
  cursor: "#c8d3f5",
  selectionBackground: "#264f7880",
};

export function LogView({ modelId, running }: { modelId: string | null; running: boolean }) {
  const hostRef = useRef<HTMLDivElement>(null);
  const termRef = useRef<XTerm | null>(null);
  const [path, setPath] = useState<string | null>(null);
  const [notFound, setNotFound] = useState(false);
  const [streamError, setStreamError] = useState<string | null>(null);
  const [atBottom, setAtBottom] = useState(true);

  useEffect(() => {
    const host = hostRef.current;
    termRef.current = null;
    setPath(null);
    setNotFound(false);
    setStreamError(null);
    setAtBottom(true);
    if (!host || !modelId) return;

    let disposed = false;
    let term: XTerm | null = null;
    let ws: WebSocket | null = null;
    let reconnect: number | null = null;
    let metaTimer: number | null = null;
    let firstOpen = true;
    // created inside the async IIFE below (after the xterm import resolves);
    // the handle lives here so the cleanup can disconnect it — otherwise the
    // observer survives the effect and keeps fitting a disposed terminal
    let ro: ResizeObserver | null = null;

    // Fallback for stuck sockets/silent servers (the backend may accept the
    // upgrade and die before sending any frame, leaving the client OPEN
    // forever with no onclose and therefore no reconnect): fill the screen
    // from the REST snapshot and force a reconnect.
    const snapshot = () => {
      fetchModelLog(modelId, -1)
        .then((chunk) => {
          if (disposed) return;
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
      // exponential backoff like the SSE channel (sse.ts): a socket that
      // keeps dying (a backend restart, a dead rig) must not be retried
      // every 2 s forever. The jitter keeps every open tab from reconnecting
      // in the same millisecond; the banner below still appears after
      // FAILURES_BEFORE_ERROR, exactly as before
      const attempts = Math.max(0, failures - 1);
      const delay = Math.min(
        RECONNECT_MS * 2 ** attempts * (1 + Math.random() * 0.2),
        MAX_RECONNECT_MS,
      );
      reconnect = window.setTimeout(() => {
        reconnect = null;
        connect();
      }, delay);
    };

    const noteFailure = () => {
      failures += 1;
      if (failures >= FAILURES_BEFORE_ERROR) {
        setStreamError("поток лога недоступен — переподключение…");
      }
    };

    const connect = () => {
      if (disposed) return;
      if (ws && (ws.readyState === WebSocket.CONNECTING || ws.readyState === WebSocket.OPEN)) return;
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
            if (ctl.type === "meta") {
              gotMeta = true;
              failures = 0;
              setStreamError(null);
              if (metaTimer !== null) window.clearTimeout(metaTimer);
              setNotFound(!!ctl.error);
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
      sock.onclose = () => {
        if (metaTimer !== null) window.clearTimeout(metaTimer);
        if (disposed) return;
        if (!gotMeta) noteFailure();
        queueReconnect();
      };
    };

    // Chrome throttles/freezes timers in background tabs, so a page left open
    // across a restart may sit on a dead socket for minutes — reconnect the
    // moment the user looks at it again
    const onVisible = () => {
      if (document.visibilityState !== "visible" || disposed) return;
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
        if (!disposed) setStreamError("не удалось загрузить компонент терминала");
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
  }, [modelId]);

  return (
    <div className="log-view">
      <div className="log-head">
        <span
          className={`log-live${running ? " on" : ""}`}
          data-tip={running ? "процесс движка работает" : "процесс остановлен"}
        />
        <span
          className="log-path mono"
          data-tip={streamError ?? path ?? undefined}
          style={streamError ? { color: "var(--red)" } : undefined}
        >
          {streamError
            ? streamError
            : notFound
              ? "модель не найдена"
              : path
                ? path
                : modelId
                  ? "ожидание вывода…"
                  : "нет активной модели"}
        </span>
        {path && !isUiLogPath(path) && (
          <span
            className="log-mode-hint muted"
            data-tip="модель запущена вне web UI — её вывод пишет в свой файл терминала"
          >
            запущена вне UI
          </span>
        )}
        {!atBottom && (
          <button type="button" className="btn btn-sm" onClick={() => termRef.current?.scrollToBottom()}>
            ↓ вниз
          </button>
        )}
        <button type="button" className="btn btn-sm" onClick={() => termRef.current?.reset()} data-tip="очистить экран">
          Очистить
        </button>
      </div>
      <div className="log-body log-term-wrap">
        <div className="log-term-host" ref={hostRef} />
        {streamError ? (
          <div className="log-empty" role="alert" style={{ color: "var(--red)", textAlign: "center" }}>
            {streamError}
          </div>
        ) : !modelId ? (
          <div className="log-empty muted">движок остановлен — вывод появится при запуске модели</div>
        ) : null}
      </div>
    </div>
  );
}
