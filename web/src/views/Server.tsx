// Server tab: web terminals + power buttons.
//
// A terminal is a SESSION on the rig (server/term.py): the strip below is the
// registry, every tab attaches a window to one session over /ws/term?sid=N.
// Switching or closing a tab never kills the shell — it survives until its
// shell exits, a kill/restart call or the server process itself. ⟳ restarts a
// session (the button for a hung process: it takes the whole job tree down),
// × ends it; both confirm with a second click, like the power buttons.

import { useCallback, useEffect, useRef, useState } from "react";
import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";
import { Badge, Card } from "../components/ui";
import {
  ApiError,
  createTermSession,
  errorText,
  fetchTermSessions,
  killTermSession,
  powerAction,
  restartTermSession,
  usePoll,
} from "../api";

type ConnState = "connecting" | "open" | "closed" | "exit";

const TERM_THEME = {
  background: "#0d1119",
  foreground: "#d5dee8",
  cursor: "#7ee2a8",
  cursorAccent: "#0d1119",
  selectionBackground: "#264f7880",
  black: "#0d1119",
  red: "#e06c75",
  green: "#98c379",
  yellow: "#e5c07b",
  blue: "#61afef",
  magenta: "#c678dd",
  cyan: "#56b6c2",
  white: "#d5dee8",
  brightBlack: "#5c6370",
  brightRed: "#e06c75",
  brightGreen: "#98c379",
  brightYellow: "#e5c07b",
  brightBlue: "#61afef",
  brightMagenta: "#c678dd",
  brightCyan: "#56b6c2",
  brightWhite: "#ffffff",
};

/** Russian plural: 1 сессия / 2 сессии / 5 сессий */
function pluralSessions(n: number): string {
  const m10 = n % 10;
  const m100 = n % 100;
  if (m10 === 1 && m100 !== 11) return "сессия";
  if (m10 >= 2 && m10 <= 4 && (m100 < 12 || m100 > 14)) return "сессии";
  return "сессий";
}

function errText(e: unknown): string {
  return errorText(e);
}

// ---------------------------------------------------------------------------
// one pane: the xterm + websocket attachment of a single session
// ---------------------------------------------------------------------------

function TermPane({
  sid,
  active,
  onExit,
  onConn,
}: {
  sid: number;
  active: boolean;
  /** the shell quit ({"type":"exit"} frame): the session is over */
  onExit: (sid: number) => void;
  onConn: (sid: number, conn: ConnState) => void;
}) {
  const hostRef = useRef<HTMLDivElement>(null);
  const termRef = useRef<Terminal | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [conn, setConn] = useState<ConnState>("connecting");
  // last {"type":"error"} text from the backend: it is written to the
  // terminal too, but the closed overlay sits on top of it (~85 % opaque),
  // so without this state the reason a session died is invisible
  const [termError, setTermError] = useState<string | null>(null);
  // callbacks and the active flag read through refs: the ws handlers below
  // are created once per attempt and must not capture stale values
  const onExitRef = useRef(onExit);
  onExitRef.current = onExit;
  const activeRef = useRef(active);
  activeRef.current = active;

  useEffect(() => {
    onConn(sid, conn);
  }, [sid, conn, onConn]);

  // the tab became visible/active: reclaim focus and re-fit (a hidden pane
  // has no layout, its ResizeObserver fit was a no-op until now)
  useEffect(() => {
    if (active) termRef.current?.focus();
  }, [active]);

  useEffect(() => {
    const host = hostRef.current;
    if (!host) return;
    setConn("connecting");
    setTermError(null);
    const term = new Terminal({
      fontFamily: "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace",
      fontSize: 14,
      cursorBlink: true,
      scrollback: 4000,
      theme: TERM_THEME,
    });
    termRef.current = term;
    const fit = new FitAddon();
    term.loadAddon(fit);
    term.open(host);
    fit.fit();

    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const ws = new WebSocket(`${proto}//${location.host}/ws/term?sid=${sid}`);
    ws.binaryType = "arraybuffer";
    let disposed = false;

    ws.onopen = () => {
      // buffered events can land after the cleanup closed the socket and
      // disposed the terminal — the xterm contract forbids a disposed one
      if (disposed) return;
      setConn("open");
      ws.send(JSON.stringify({ type: "resize", cols: term.cols, rows: term.rows }));
      if (activeRef.current) term.focus();
    };
    ws.onmessage = (e: MessageEvent) => {
      if (disposed) return;
      if (typeof e.data === "string") {
        try {
          const ctl = JSON.parse(e.data) as { type?: string; error?: string };
          if (ctl.type === "exit") {
            setConn("exit");
            onExitRef.current(sid);
          }
          if (ctl.type === "error") {
            const text = ctl.error ?? "?";
            setTermError(text);
            term.writeln(`\r\n\x1b[33m[rig-web] ${text}\x1b[0m`);
          }
        } catch {
          /* ignore malformed control frame */
        }
        return;
      }
      term.write(new Uint8Array(e.data));
    };
    ws.onerror = () => {
      /* onclose follows and sets the state */
    };
    ws.onclose = () => {
      if (!disposed) setConn((c) => (c === "exit" ? c : "closed"));
    };

    const onData = term.onData((d) => {
      if (ws.readyState === WebSocket.OPEN) ws.send(new TextEncoder().encode(d));
    });
    // xterm only receives keys while its hidden textarea has focus; a click
    // anywhere non-interactive (card title, hint, chart) used to strand the
    // keystrokes, so reclaim focus for the terminal on every such click —
    // but only for the ACTIVE pane: with several terminals mounted, every
    // pane re-focusing would hand the keyboard to the last-mounted one
    const refocus = (ev: PointerEvent) => {
      const t = ev.target as HTMLElement | null;
      if (t && t.closest("button, a, input, select, textarea:not(.xterm-helper-textarea)")) return;
      window.setTimeout(() => {
        if (disposed || !activeRef.current) return;
        term.focus();
      }, 0);
    };
    document.addEventListener("pointerdown", refocus);
    const onResize = term.onResize(({ cols, rows }) => {
      if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ type: "resize", cols, rows }));
    });
    const doFit = () => {
      try {
        fit.fit();
      } catch {
        /* host not laid out yet (hidden pane) */
      }
    };
    const ro = new ResizeObserver(doFit);
    ro.observe(host);
    window.addEventListener("resize", doFit);

    return () => {
      disposed = true;
      termRef.current = null;
      ro.disconnect();
      document.removeEventListener("pointerdown", refocus);
      window.removeEventListener("resize", doFit);
      onData.dispose();
      onResize.dispose();
      ws.close(); // detach only: the session lives on the rig
      term.dispose();
    };
  }, [attempt, sid]);

  return (
    <div className={`term-pane${active ? "" : " term-pane-hidden"}`}>
      <div ref={hostRef} className="term-host" />
      {(conn === "closed" || conn === "exit") && (
        <div className="term-overlay">
          <span>
            {conn === "exit"
              ? "shell завершился (exit)"
              : "соединение с терминалом закрыто"}
            {termError && (
              <span style={{ display: "block", marginTop: 6, color: "var(--amber)" }}>
                причина: {termError}
              </span>
            )}
            {conn === "exit" && (
              <span style={{ display: "block", marginTop: 6, fontSize: 12.5 }}>
                ⟳ в заголовке вкладки — новый shell на месте этого
              </span>
            )}
          </span>
          {conn === "closed" && (
            <button type="button" className="btn btn-primary" onClick={() => setAttempt((a) => a + 1)}>
              переподключить
            </button>
          )}
        </div>
      )}
    </div>
  );
}

// ---------------------------------------------------------------------------
// the registry: strip of sessions + panes
// ---------------------------------------------------------------------------

function TerminalManager({ wide = false }: { wide?: boolean }) {
  const [tabs, setTabs] = useState<number[]>([]);
  const [activeId, setActiveId] = useState<number | null>(null);
  const [loaded, setLoaded] = useState(false);
  // the deployment switched the terminal off (RIG_WEB_TERM_ENABLED=0)
  const [disabled, setDisabled] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  // tabs whose shell is known to be over: they stay in the strip (the last
  // screen is still readable, ⟳/× act on them) until the user dismisses them
  const [dead, setDead] = useState<number[]>([]);
  const [conns, setConns] = useState<Record<number, ConnState>>({});
  // second-click confirmation for the destructive strip buttons, like power
  const [armed, setArmed] = useState<{ id: number; act: "kill" | "restart" } | null>(null);
  const [creating, setCreating] = useState(false);
  const creatingRef = useRef(false);
  const armTimer = useRef(0);
  const deadRef = useRef(dead);
  deadRef.current = dead;
  const tabsRef = useRef(tabs);
  tabsRef.current = tabs;
  const refreshBusy = useRef(false);

  useEffect(() => () => window.clearTimeout(armTimer.current), []);

  // drop connection-state entries together with their tabs: the record must
  // not grow forever as sessions come and go
  const dropConns = useCallback((ids: number[]) => {
    if (ids.length === 0) return;
    setConns((prev) => {
      let changed = false;
      const next = { ...prev };
      for (const id of ids) {
        if (id in next) {
          delete next[id];
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, []);

  const refresh = useCallback(async (signal?: AbortSignal, isCurrent?: () => boolean) => {
    // in-flight guard: direct refreshes (after an action) must not overlap
    if (refreshBusy.current) return;
    refreshBusy.current = true;
    try {
      const d = await fetchTermSessions({ signal });
      if (signal?.aborted || (isCurrent && !isCurrent())) return;
      setDisabled(false);
      setErr(null);
      const reg = d.sessions.map((s) => s.id);
      // drop tabs the registry no longer knows (killed in another window,
      // server restarted) — except locally-dead ones, which wait for the
      // user; then append sessions created elsewhere
      const prev = tabsRef.current;
      const kept = prev.filter((id) => reg.includes(id) || deadRef.current.includes(id));
      const next = [...kept, ...reg.filter((id) => !kept.includes(id))];
      setTabs(next);
      dropConns(prev.filter((id) => !next.includes(id)));
    } catch (e) {
      if (signal?.aborted || (isCurrent && !isCurrent())) return;
      if (e instanceof ApiError && e.status === 403) setDisabled(true);
      else setErr(errText(e));
    } finally {
      refreshBusy.current = false;
    }
  }, [dropConns]);

  // first load: attach to whatever the rig already has, or start one
  useEffect(() => {
    let disposed = false;
    (async () => {
      try {
        const d = await fetchTermSessions();
        if (disposed) return;
        const reg = d.sessions.map((s) => s.id);
        if (reg.length > 0) {
          setTabs(reg);
          setActiveId(reg[reg.length - 1]);
        } else {
          const r = await createTermSession();
          if (disposed) return;
          setTabs([r.id]);
          setActiveId(r.id);
        }
        setLoaded(true);
      } catch (e) {
        if (disposed) return;
        if (e instanceof ApiError && e.status === 403) setDisabled(true);
        else setErr(errText(e));
        setLoaded(true);
      }
    })();
    return () => {
      disposed = true;
    };
  }, []);

  // keep the strip in sync with the rig registry (sessions started or killed
  // in another window appear here too)
  usePoll((signal, isCurrent) => refresh(signal, isCurrent), 5000, {
    enabled: loaded && !disabled,
    immediate: false,
  });

  // the active tab must exist: fall back to the last one
  useEffect(() => {
    if (activeId != null && tabs.includes(activeId)) return;
    setActiveId(tabs.length > 0 ? tabs[tabs.length - 1] : null);
  }, [tabs, activeId]);

  const onExit = useCallback((sid: number) => {
    setDead((prev) => (prev.includes(sid) ? prev : [...prev, sid]));
  }, []);

  const onConn = useCallback((sid: number, conn: ConnState) => {
    setConns((prev) => (prev[sid] === conn ? prev : { ...prev, [sid]: conn }));
  }, []);

  const removeTab = useCallback((id: number) => {
    setTabs((prev) => prev.filter((x) => x !== id));
    setDead((prev) => prev.filter((x) => x !== id));
    dropConns([id]);
  }, [dropConns]);

  const createNew = async () => {
    // a double click must not create two sessions/tabs
    if (creatingRef.current) return;
    creatingRef.current = true;
    setCreating(true);
    try {
      const r = await createTermSession();
      setErr(null);
      // idempotent by id: the same session is never appended twice
      setTabs((prev) => (prev.includes(r.id) ? prev : [...prev, r.id]));
      setActiveId(r.id);
    } catch (e) {
      setErr(errText(e));
    } finally {
      creatingRef.current = false;
      setCreating(false);
    }
  };

  const killTab = async (id: number) => {
    try {
      await killTermSession(id);
      setErr(null);
      removeTab(id);
    } catch (e) {
      setErr(errText(e));
      // 404 means the session is already gone, so the tab can go too. A
      // network error (status 0) says nothing about the session: keep it.
      if (e instanceof ApiError && e.status === 404) removeTab(id);
    }
  };

  const restartTab = async (id: number) => {
    try {
      const r = await restartTermSession(id);
      setErr(null);
      setTabs((prev) => prev.map((x) => (x === id ? r.id : x)));
      dropConns([id]);
      setActiveId(r.id);
    } catch (e) {
      setErr(errText(e));
      // only a confirmed-dead session removes the tab; a network failure
      // leaves both the session and its tab in place
      if (e instanceof ApiError && e.status === 404) {
        removeTab(id);
        void refresh();
      }
    }
  };

  /** ⟳ on a dead tab: the session is over, so this just starts a replacement */
  const restartDeadTab = async (id: number) => {
    if (creatingRef.current) return;
    creatingRef.current = true;
    setCreating(true);
    try {
      const r = await createTermSession();
      setErr(null);
      setTabs((prev) => {
        const next = prev.map((x) => (x === id ? r.id : x));
        return next.filter((x, i) => next.indexOf(x) === i);
      });
      setDead((prev) => prev.filter((x) => x !== id));
      dropConns([id]);
      setActiveId(r.id);
    } catch (e) {
      setErr(errText(e));
    } finally {
      creatingRef.current = false;
      setCreating(false);
    }
  };

  const dismissDeadTab = (id: number) => {
    removeTab(id);
  };

  const arm = (id: number, act: "kill" | "restart") => {
    if (armed && armed.id === id && armed.act === act) {
      // second click within 5 s: fire
      window.clearTimeout(armTimer.current);
      setArmed(null);
      if (act === "kill") void killTab(id);
      else void restartTab(id);
      return;
    }
    setArmed({ id, act });
    window.clearTimeout(armTimer.current);
    armTimer.current = window.setTimeout(() => setArmed(null), 5000);
  };

  const badge = disabled ? (
    <Badge tone="warn">терминал отключён</Badge>
  ) : (
    <Badge tone={loaded ? "ok" : "info"}>
      {loaded ? `${tabs.length} ${pluralSessions(tabs.length)} на риге` : "загрузка…"}
    </Badge>
  );

  return (
    <Card wide={wide} className="card-term" title="Терминал" badge={badge}>
      <div className="term-strip">
        {tabs.map((id) => {
          const isDead = dead.includes(id);
          const c = conns[id];
          const dot =
            isDead || c === "exit" ? "dead"
            : c === "open" ? "open"
            : c === "connecting" ? "wait"
            : c === "closed" ? "closed"
            : "wait";
          const armedKill = armed?.id === id && armed.act === "kill";
          const armedRestart = armed?.id === id && armed.act === "restart";
          return (
            <div
              key={id}
              className={`term-tab${id === activeId ? " term-tab-active" : ""}${isDead ? " term-tab-dead" : ""}`}
              onClick={() => setActiveId(id)}
            >
              <span className={`term-dot term-dot-${dot}`} />
              <span className="term-tab-label">терминал {id}</span>
              {isDead ? (
                <>
                  <button
                    type="button"
                    className="term-tab-btn"
                    data-tip="новый shell на месте этого"
                    onClick={(e) => {
                      e.stopPropagation();
                      void restartDeadTab(id);
                    }}
                  >
                    ⟳
                  </button>
                  <button
                    type="button"
                    className="term-tab-btn"
                    data-tip="закрыть вкладку"
                    onClick={(e) => {
                      e.stopPropagation();
                      dismissDeadTab(id);
                    }}
                  >
                    ×
                  </button>
                </>
              ) : (
                <>
                  <button
                    type="button"
                    className={`term-tab-btn${armedRestart ? " term-tab-armed" : ""}`}
                    data-tip="перезапуск: убить shell и его процессы, начать новый (два клика)"
                    onClick={(e) => {
                      e.stopPropagation();
                      arm(id, "restart");
                    }}
                  >
                    {armedRestart ? "точно?" : "⟳"}
                  </button>
                  <button
                    type="button"
                    className={`term-tab-btn${armedKill ? " term-tab-armed" : ""}`}
                    data-tip="закрыть сессию: убить shell и его процессы (два клика)"
                    onClick={(e) => {
                      e.stopPropagation();
                      arm(id, "kill");
                    }}
                  >
                    {armedKill ? "точно?" : "×"}
                  </button>
                </>
              )}
            </div>
          );
        })}
        <button
          type="button"
          className="term-tab term-tab-add"
          data-tip="новый терминал"
          disabled={disabled || !loaded || creating}
          onClick={() => void createNew()}
        >
          {creating ? "создание…" : "+ терминал"}
        </button>
      </div>

      <div className="term-wrap">
        {tabs.map((id) => (
          <TermPane key={id} sid={id} active={id === activeId} onExit={onExit} onConn={onConn} />
        ))}
        {!loaded && !disabled && <div className="term-overlay">подключение к терминалу…</div>}
        {disabled && <div className="term-overlay">терминал отключён (RIG_WEB_TERM_ENABLED=0)</div>}
      </div>

      {err && <div className="hint power-msg power-err">ошибка терминала: {err}</div>}
    </Card>
  );
}

export default function Server() {
  const [armed, setArmed] = useState<"" | "reboot" | "shutdown">("");
  const [msg, setMsg] = useState<{ tone: "ok" | "warn" | "err"; text: string } | null>(null);
  const armTimer = useRef(0);

  useEffect(() => () => window.clearTimeout(armTimer.current), []);

  const onPower = async (action: "reboot" | "shutdown") => {
    if (armed !== action) {
      // first click only arms; a second click within 5 s fires the command
      setArmed(action);
      window.clearTimeout(armTimer.current);
      armTimer.current = window.setTimeout(() => setArmed(""), 5000);
      return;
    }
    window.clearTimeout(armTimer.current);
    setArmed("");
    setMsg({ tone: "ok", text: "отправляю команду…" });
    try {
      const d = await powerAction(action);
      if (d.ok) {
        setMsg({
          tone: "warn",
          text:
            action === "reboot"
              ? "команда отправлена: сервер перезагрузится через ~1 с"
              : "команда отправлена: сервер выключится через ~1 с",
        });
      } else {
        setMsg({ tone: "err", text: `ошибка: ${d.error ?? "неизвестная ошибка"}` });
      }
    } catch (e) {
      setMsg({ tone: "err", text: `сервер не ответил: ${errText(e)}` });
    }
  };

  return (
    <div className="server-view">
      <div className="power-bar">
        <button
          type="button"
          className={`btn${armed === "reboot" ? " btn-danger" : ""}`}
          onClick={() => onPower("reboot")}
        >
          {armed === "reboot" ? "точно? ещё раз" : "перезагрузить"}
        </button>
        <button
          type="button"
          className={`btn${armed === "shutdown" ? " btn-danger" : ""}`}
          onClick={() => onPower("shutdown")}
        >
          {armed === "shutdown" ? "точно? ещё раз" : "выключить"}
        </button>
        {msg && <span className={`power-msg power-${msg.tone}`}>{msg.text}</span>}
        <span className="power-hint">
          sudo -n reboot / shutdown -h now · подтверждение вторым нажатием за 5 с
        </span>
      </div>

      <TerminalManager wide />
    </div>
  );
}
