// Server tab: web terminals + power buttons.
//
// A terminal is a SESSION on the rig (server/term.py): the strip below is the
// registry, every tab attaches a window to one session over /ws/term?sid=N.
// Switching or closing a tab never kills the shell — it survives until its
// shell exits, a kill/restart call or the server process itself. ⟳ restarts a
// session (the button for a hung process: it takes the whole job tree down),
// × ends it; both confirm with a second click, like the power buttons.

import { memo, useCallback, useEffect, useRef, useState, type KeyboardEvent } from "react";
import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";
import { Badge, Card } from "../components/ui";
import { TERM_THEME } from "../components/termTheme";
import { AccessCard } from "../components/AccessCard";
import { useArmConfirm } from "../components/useArmConfirm";
import { useGuardedFetch } from "../components/useGuardedFetch";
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
import { t, tPlural, useLang } from "../i18n";

type ConnState = "connecting" | "open" | "closed" | "exit";

// ---------------------------------------------------------------------------
// one pane: the xterm + websocket attachment of a single session
// ---------------------------------------------------------------------------

function TermPane({
  sid,
  active,
  onExit,
  onConn,
  onGone,
}: {
  sid: number;
  active: boolean;
  /** the shell quit ({"type":"exit"} frame): the session is over */
  onExit: (sid: number) => void;
  onConn: (sid: number, conn: ConnState) => void;
  /** the session itself is unusable (gone / never made it into the registry):
   *  the manager refreshes the list right away instead of waiting for the poll */
  onGone: (sid: number, text: string) => void;
}) {
  const hostRef = useRef<HTMLDivElement>(null);
  const termRef = useRef<Terminal | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [conn, setConn] = useState<ConnState>("connecting");
  // last {"type":"error"} text from the backend: it is written to the
  // terminal too, but the closed overlay sits on top of it (~85 % opaque),
  // so without this state the reason a session died is invisible
  const [termError, setTermError] = useState<string | null>(null);
  // a persistent refusal (code 429 / close 1013 — the per-session or the
  // per-rig window limit): the overlay names it as the main message, and
  // retrying stays a manual press, never a silent reconnect loop
  const [rejected, setRejected] = useState(false);
  // callbacks and the active flag read through refs: the ws handlers below
  // are created once per attempt and must not capture stale values
  const onExitRef = useRef(onExit);
  onExitRef.current = onExit;
  const onGoneRef = useRef(onGone);
  onGoneRef.current = onGone;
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
    setRejected(false);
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
          const ctl = JSON.parse(e.data) as { type?: string; code?: number; error?: string };
          if (ctl.type === "exit") {
            setConn("exit");
            onExitRef.current(sid);
          }
          if (ctl.type === "error") {
            const text = ctl.error ?? "?";
            setTermError(text);
            term.writeln(`\r\n\x1b[33m[rig-web] ${text}\x1b[0m`);
            if (ctl.code === 429) {
              // window/session limit: a persistent refusal — the overlay names
              // it, the retry stays a manual press
              setRejected(true);
            } else {
              // a session-level failure (gone before the attach, the race of
              // an instantly-dead creation): let the manager refresh the
              // registry instead of leaving a phantom tab behind
              onGoneRef.current(sid, text);
            }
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
    ws.onclose = (ev: CloseEvent) => {
      // Try Again Later (the limit refusals close with 1013): show the
      // refusal even if the error frame never arrived
      if (ev.code === 1013) setRejected(true);
      if (!disposed) setConn((c) => (c === "exit" ? c : "closed"));
    };

    const onData = term.onData((d) => {
      if (ws.readyState === WebSocket.OPEN) ws.send(new TextEncoder().encode(d));
    });
    // xterm only receives keys while its hidden textarea has focus; reclaim
    // focus for the terminal on every click on a non-interactive element
    // (card title, hint, chart) — but only for the ACTIVE pane: with several
    // terminals mounted, every pane re-focusing would hand the keyboard to
    // the last-mounted one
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
    <div
      className={`term-pane${active ? "" : " term-pane-hidden"}`}
      role="tabpanel"
      id={`term-panel-${sid}`}
      aria-labelledby={`term-tab-${sid}`}
    >
      <div ref={hostRef} className="term-host" />
      {(conn === "closed" || conn === "exit") && (
        <div className="term-overlay">
          <span>
            {rejected
              ? termError ?? t("server.rejected")
              : conn === "exit"
                ? t("server.shellExited")
                : t("server.connClosed")}
            {termError && !rejected && (
              <span style={{ display: "block", marginTop: 6, color: "var(--amber)" }}>
                {t("server.reason", { reason: termError })}
              </span>
            )}
            {rejected && (
              <span style={{ display: "block", marginTop: 6, fontSize: 12.5 }}>
                {t("server.noAutoReconnect", { btn: t("server.reconnect") })}
              </span>
            )}
            {conn === "exit" && (
              <span style={{ display: "block", marginTop: 6, fontSize: 12.5 }}>
                {t("server.exitHint")}
              </span>
            )}
          </span>
          {conn === "closed" && (
            <button type="button" className="btn btn-primary" onClick={() => setAttempt((a) => a + 1)}>
              {t("server.reconnect")}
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
  const tabArm = useArmConfirm<string>();
  const [creating, setCreating] = useState(false);
  const creatingRef = useRef(false);
  const deadRef = useRef(dead);
  deadRef.current = dead;
  const tabsRef = useRef(tabs);
  tabsRef.current = tabs;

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

  // the poll and the post-action refresh merge the same tab list, so a
  // refresh overlapping an in-flight one is dropped (the shared guard's
  // skipIfBusy), and a stale answer never lands after a supersede/unmount
  //
  // `gen` guards the merge itself: every local mutation (create/kill/restart/
  // dismiss) bumps it, and a refresh that started BEFORE the mutation merges
  // a stale registry snapshot — its answer would drop the fresh tab or
  // resurrect the killed one. A bumped generation discards the answer; the
  // next poll re-reads the registry.
  const genRef = useRef(0);
  const { load: refresh } = useGuardedFetch(async (signal, isCurrent) => {
    const gen = genRef.current;
    try {
      const d = await fetchTermSessions({ signal });
      if (!isCurrent() || genRef.current !== gen) return;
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
      if (!isCurrent() || genRef.current !== gen) return;
      if (e instanceof ApiError && e.status === 403) setDisabled(true);
      else setErr(errorText(e));
    }
  }, { skipIfBusy: true });

  // a session the attach rejected (gone, or dead the instant it was created):
  // mark the tab dead so the strip keeps ⟳/× for it, refresh the registry at
  // once instead of waiting up to 5 s, and say what happened
  const onGone = useCallback((sid: number, text: string) => {
    setDead((prev) => (prev.includes(sid) ? prev : [...prev, sid]));
    // the message is composed when the event lands: it keeps the language
    // active at that moment (the next event re-composes it)
    void refresh().finally(() => setErr(t("server.termGone", { sid, text })));
  }, [refresh]);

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
        else setErr(errorText(e));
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
    // a local removal: any refresh in flight merges a stale registry and
    // must not resurrect the tab (see the gen guard in refresh)
    genRef.current += 1;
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
      genRef.current += 1; // a local addition: stale refresh answers must not drop it
      // idempotent by id: the same session is never appended twice
      setTabs((prev) => (prev.includes(r.id) ? prev : [...prev, r.id]));
      setActiveId(r.id);
    } catch (e) {
      setErr(errorText(e));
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
      setErr(errorText(e));
      // 404 means the session is already gone, so the tab can go too. A
      // network error (status 0) says nothing about the session: keep it.
      if (e instanceof ApiError && e.status === 404) removeTab(id);
    }
  };

  const restartTab = async (id: number) => {
    try {
      const r = await restartTermSession(id);
      setErr(null);
      genRef.current += 1; // the tab id is replaced locally: stale refresh answers must not revert it
      setTabs((prev) => prev.map((x) => (x === id ? r.id : x)));
      dropConns([id]);
      setActiveId(r.id);
    } catch (e) {
      setErr(errorText(e));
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
      genRef.current += 1; // the dead tab is replaced locally: stale refresh answers must not revert it
      setTabs((prev) => {
        const next = prev.map((x) => (x === id ? r.id : x));
        return next.filter((x, i) => next.indexOf(x) === i);
      });
      setDead((prev) => prev.filter((x) => x !== id));
      dropConns([id]);
      setActiveId(r.id);
    } catch (e) {
      setErr(errorText(e));
    } finally {
      creatingRef.current = false;
      setCreating(false);
    }
  };

  const dismissDeadTab = (id: number) => {
    removeTab(id);
  };

  const arm = (id: number, act: "kill" | "restart") => {
    // a second click on the SAME button within 5 s fires; clicking another
    // button re-arms without firing the first (the hook's key semantics)
    if (tabArm.press(`${id}:${act}`)) {
      if (act === "kill") void killTab(id);
      else void restartTab(id);
    }
  };

  // arrow-key navigation for the tab strip (Enter/Space are native button
  // activation); focus follows the selection
  const onTabKeyDown = (e: KeyboardEvent<HTMLButtonElement>, id: number) => {
    const idx = tabs.indexOf(id);
    if (idx < 0 || tabs.length === 0) return;
    let next: number;
    if (e.key === "ArrowRight") next = tabs[(idx + 1) % tabs.length];
    else if (e.key === "ArrowLeft") next = tabs[(idx - 1 + tabs.length) % tabs.length];
    else if (e.key === "Home") next = tabs[0];
    else if (e.key === "End") next = tabs[tabs.length - 1];
    else return;
    e.preventDefault();
    setActiveId(next);
    document
      .querySelector<HTMLButtonElement>(`[data-term-tab="${next}"]`)
      ?.focus();
  };

  const badge = disabled ? (
    <Badge tone="warn">{t("server.disabled")}</Badge>
  ) : (
    <Badge tone={loaded ? "ok" : "info"}>
      {loaded ? tPlural("server.sessionsOnRig", tabs.length, { n: tabs.length }) : t("common.loading")}
    </Badge>
  );

  return (
    <Card wide={wide} className="card-term" title={t("server.terminal")} badge={badge}>
      <div className="term-strip" role="tablist" aria-label={t("server.termAria")}>
        {tabs.map((id) => {
          const isDead = dead.includes(id);
          const c = conns[id];
          const dot =
            isDead || c === "exit" ? "dead"
            : c === "open" ? "open"
            : c === "connecting" ? "wait"
            : c === "closed" ? "closed"
            : "wait";
          const armedKill = tabArm.armed === `${id}:kill`;
          const armedRestart = tabArm.armed === `${id}:restart`;
          return (
            <div
              key={id}
              className={`term-tab${id === activeId ? " term-tab-active" : ""}${isDead ? " term-tab-dead" : ""}`}
            >
              <button
                type="button"
                role="tab"
                id={`term-tab-${id}`}
                aria-selected={id === activeId}
                aria-controls={`term-panel-${id}`}
                tabIndex={id === activeId ? 0 : -1}
                className="term-tab-main"
                data-term-tab={id}
                onClick={() => setActiveId(id)}
                onKeyDown={(e) => onTabKeyDown(e, id)}
              >
                <span className={`term-dot term-dot-${dot}`} />
                <span className="term-tab-label">{t("server.termTab", { id })}</span>
              </button>
              {isDead ? (
                <>
                  <button
                    type="button"
                    className="term-tab-btn"
                    data-tip={t("server.newShellTip")}
                    aria-label={t("server.newShellAria", { id })}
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
                    data-tip={t("server.closeTabTip")}
                    aria-label={t("server.closeTabAria", { id })}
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
                    data-tip={t("server.restartTip")}
                    aria-label={t("server.restartAria", { id })}
                    onClick={(e) => {
                      e.stopPropagation();
                      arm(id, "restart");
                    }}
                  >
                    {armedRestart ? t("server.sure") : "⟳"}
                  </button>
                  <button
                    type="button"
                    className={`term-tab-btn${armedKill ? " term-tab-armed" : ""}`}
                    data-tip={t("server.killTip")}
                    aria-label={t("server.killAria", { id })}
                    onClick={(e) => {
                      e.stopPropagation();
                      arm(id, "kill");
                    }}
                  >
                    {armedKill ? t("server.sure") : "×"}
                  </button>
                </>
              )}
            </div>
          );
        })}
        <button
          type="button"
          className="term-tab term-tab-add"
          data-tip={t("server.addTip")}
          disabled={disabled || !loaded || creating}
          onClick={() => void createNew()}
        >
          {creating ? t("server.creating") : t("server.addTab")}
        </button>
      </div>

      <div className="term-wrap">
        {tabs.map((id) => (
          <TermPane key={id} sid={id} active={id === activeId} onExit={onExit} onConn={onConn} onGone={onGone} />
        ))}
        {!loaded && !disabled && <div className="term-overlay">{t("server.connecting")}</div>}
        {disabled && <div className="term-overlay">{t("server.disabledEnv")}</div>}
      </div>

      {err && <div className="hint power-msg power-err">{t("server.termErr", { error: err })}</div>}
    </Card>
  );
}

// memo: App re-renders at 2 Hz off the SSE stream; this tab takes no props,
// so without memo every tick re-rendered the terminal registry for nothing
export default memo(function Server() {
  // language subscription: the component takes no props, so App's own
  // re-render cannot reach it — it must subscribe to the language itself
  // (TerminalManager/TermPane re-render along with it)
  useLang();
  const powerArm = useArmConfirm<"reboot" | "shutdown">();
  const [msg, setMsg] = useState<{ tone: "ok" | "warn" | "err"; text: string } | null>(null);

  const onPower = async (action: "reboot" | "shutdown") => {
    // first click only arms; a second click within 5 s fires the command
    if (!powerArm.press(action)) return;
    // the messages are composed when the event lands: they keep the language
    // active at that moment (a later action re-composes them)
    setMsg({ tone: "ok", text: t("server.sending") });
    try {
      const d = await powerAction(action);
      if (d.ok) {
        // the contract carries the delay (delay_s): print the server's own
        // number instead of a hardcoded ~1 s that would lie the moment the
        // backend changes it; an older backend without the field keeps the
        // ~1 s fallback
        const delay = t("server.inDelay", {
          n: typeof d.delay_s === "number" && Number.isFinite(d.delay_s)
            ? Math.max(0, Math.round(d.delay_s))
            : 1,
        });
        setMsg({
          tone: "warn",
          text:
            action === "reboot"
              ? t("server.rebootMsg", { delay })
              : t("server.shutdownMsg", { delay }),
        });
      } else {
        setMsg({ tone: "err", text: t("server.errPrefix", { error: d.error ?? t("errors.unknown") }) });
      }
    } catch (e) {
      // an ApiError WITH a status means the server answered and explained
      // (403 — power disabled, 502 — no passwordless sudo); status 0 is the
      // request never reaching it (network/timeout), and only then the
      // "server did not answer" wording fits
      const answered = e instanceof ApiError && e.status !== 0;
      setMsg({
        tone: "err",
        text: answered ? t("server.errPrefix", { error: errorText(e) }) : t("server.noAnswer", { error: errorText(e) }),
      });
    }
  };

  return (
    <>
      <div className="server-view">
        <div className="power-bar">
          <button
            type="button"
            className={`btn${powerArm.armed === "reboot" ? " btn-danger" : ""}`}
            onClick={() => onPower("reboot")}
          >
            {powerArm.armed === "reboot" ? t("server.confirmAgain") : t("server.reboot")}
          </button>
          <button
            type="button"
            className={`btn${powerArm.armed === "shutdown" ? " btn-danger" : ""}`}
            onClick={() => onPower("shutdown")}
          >
            {powerArm.armed === "shutdown" ? t("server.confirmAgain") : t("server.shutdown")}
          </button>
          {msg && <span className={`power-msg power-${msg.tone}`}>{msg.text}</span>}
          <span className="power-hint">
            {t("server.powerHint")}
          </span>
        </div>

        <TerminalManager wide />
      </div>

      {/* the «Доступ» card: renders nothing while authorization is disabled,
          so the tab keeps its exact pre-auth layout; with auth on it sits
          below the fixed-height terminal block (the page scrolls) */}
      <AccessCard />
    </>
  );
});
