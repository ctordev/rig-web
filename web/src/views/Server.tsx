// Server tab: web terminal (interactive shell over WebSocket) + power buttons.
//
// The terminal bridges to a pty on the rig itself (server/term.py) — the same
// shell an SSH login would give. Power actions go through POST /api/power
// (sudo -n reboot / shutdown); both ask for a second click before firing.

import { useEffect, useRef, useState } from "react";
import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";
import { Badge, Card } from "../components/ui";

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

function TerminalCard({ wide = false }: { wide?: boolean }) {
  const hostRef = useRef<HTMLDivElement>(null);
  const [attempt, setAttempt] = useState(0);
  const [conn, setConn] = useState<ConnState>("connecting");
  // last {"type":"error"} text from the backend: it is written to the
  // terminal too, but the closed overlay sits on top of it (~85 % opaque),
  // so without this state the reason a session died is invisible
  const [termError, setTermError] = useState<string | null>(null);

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
    const fit = new FitAddon();
    term.loadAddon(fit);
    term.open(host);
    fit.fit();

    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const ws = new WebSocket(`${proto}//${location.host}/ws/term`);
    ws.binaryType = "arraybuffer";
    let disposed = false;

    ws.onopen = () => {
      // buffered events can land after the cleanup closed the socket and
      // disposed the terminal — the xterm contract forbids a disposed one
      if (disposed) return;
      setConn("open");
      ws.send(JSON.stringify({ type: "resize", cols: term.cols, rows: term.rows }));
      term.focus();
    };
    ws.onmessage = (e: MessageEvent) => {
      if (disposed) return;
      if (typeof e.data === "string") {
        try {
          const ctl = JSON.parse(e.data) as { type?: string; error?: string };
          if (ctl.type === "exit") setConn("exit");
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
    // keystrokes, so reclaim focus for the terminal on every such click
    const refocus = (ev: PointerEvent) => {
      const t = ev.target as HTMLElement | null;
      if (t && t.closest("button, a, input, select, textarea:not(.xterm-helper-textarea)")) return;
      window.setTimeout(() => {
        if (disposed) return;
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
        /* host not laid out yet */
      }
    };
    const ro = new ResizeObserver(doFit);
    ro.observe(host);
    window.addEventListener("resize", doFit);

    return () => {
      disposed = true;
      ro.disconnect();
      document.removeEventListener("pointerdown", refocus);
      window.removeEventListener("resize", doFit);
      onData.dispose();
      onResize.dispose();
      ws.close();
      term.dispose();
    };
  }, [attempt]);

  return (
    <Card
      wide={wide}
      className="card-term"
      title="Терминал"
      badge={
        <Badge tone={conn === "open" ? "ok" : conn === "connecting" ? "info" : "warn"}>
          {conn === "open" ? "shell на риге" : conn === "connecting" ? "подключение…" : conn === "exit" ? "shell завершился" : "соединение закрыто"}
        </Badge>
      }
    >
      <div className="term-wrap">
        <div ref={hostRef} className="term-host" />
        {(conn === "closed" || conn === "exit") && (
          <div className="term-overlay">
            <span>
              {conn === "exit" ? "shell завершился (exit)" : "соединение с терминалом закрыто"}
              {termError && (
                <span style={{ display: "block", marginTop: 6, color: "var(--amber)" }}>
                  причина: {termError}
                </span>
              )}
            </span>
            <button type="button" className="btn btn-primary" onClick={() => setAttempt((a) => a + 1)}>
              переподключить
            </button>
          </div>
        )}
      </div>
      <div className="hint">
        интерактивный shell пользователя rig-web на риге (pty-сессия, как SSH-логин на самом сервере);
        вкладка открыта как весь UI — доверенная LAN
      </div>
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
      const r = await fetch("/api/power", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action }),
      });
      const d = (await r.json()) as { ok?: boolean; error?: string };
      if (d.ok) {
        setMsg({
          tone: "warn",
          text:
            action === "reboot"
              ? "команда отправлена: сервер перезагрузится через ~1 с"
              : "команда отправлена: сервер выключится через ~1 с",
        });
      } else {
        setMsg({ tone: "err", text: `ошибка: ${d.error ?? r.status}` });
      }
    } catch (e) {
      setMsg({ tone: "err", text: `сервер не ответил: ${String(e)}` });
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

      <TerminalCard wide />
    </div>
  );
}