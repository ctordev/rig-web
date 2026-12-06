// App shell: sidebar navigation + topbar with live status, view switching.

import { Suspense, lazy, useEffect, useState } from "react";
import { useSSE, type StateSnapshot } from "./api";
import { Dashboard } from "./views/Dashboard";
import { Models } from "./views/Models";
import { Strata } from "./views/Strata";

// xterm is heavy; keep it out of the main bundle until the tab is opened
const Server = lazy(() => import("./views/Server"));

type TabId = "dashboard" | "models" | "strata" | "server";

const TABS: { id: TabId; label: string; icon: JSX.Element }[] = [
  {
    id: "dashboard",
    label: "Дашборд",
    icon: (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M3 12h4l3 7 4-16 3 9h4" />
      </svg>
    ),
  },
  {
    id: "models",
    label: "Модели",
    icon: (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M12 3 3 7.5 12 12l9-4.5L12 3Z" />
        <path d="m3 12 9 4.5L21 12" />
        <path d="m3 16.5 9 4.5 9-4.5" />
      </svg>
    ),
  },
  {
    id: "strata",
    label: "Strata",
    icon: (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <rect x="5" y="5" width="14" height="14" rx="2" />
        <rect x="9" y="9" width="6" height="6" rx="1" />
        <path d="M9 2v3M15 2v3M9 19v3M15 19v3M2 9h3M2 15h3M19 9h3M19 15h3" />
      </svg>
    ),
  },
  {
    id: "server",
    label: "Сервер",
    icon: (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M12 3v8" />
        <path d="M6.3 6.3a8 8 0 1 0 11.4 0" />
      </svg>
    ),
  },
];

function Clock() {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const t = window.setInterval(() => setNow(new Date()), 1000);
    return () => window.clearInterval(t);
  }, []);
  return <span className="clock mono">{now.toLocaleTimeString("ru-RU")}</span>;
}

export default function App() {
  const [tab, setTab] = useState<TabId>(() => {
    const saved = localStorage.getItem("rigweb.tab");
    return saved === "models" || saved === "strata" || saved === "server" ? saved : "dashboard";
  });
  useEffect(() => {
    localStorage.setItem("rigweb.tab", tab);
  }, [tab]);

  const sse = useSSE<StateSnapshot>("/api/events", { event: "snapshot", bufferSize: 1800, historyUrl: "/api/history" });
  const latest = sse.latest;
  const engine = latest?.strata?.engine;
  const engineUp = engine?.up ?? false;

  const currentTab = TABS.find((t) => t.id === tab) ?? TABS[0];

  return (
    <div className="app">
      <aside className="sidebar">
        <div className="brand">
          <div className="brand-logo" aria-hidden>
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round">
              <path d="M12 2 2 7l10 5 10-5-10-5Z" />
              <path d="m2 12 10 5 10-5" />
              <path d="m2 17 10 5 10-5" />
            </svg>
          </div>
          <div className="brand-text">
            <div className="brand-title">Strata Rig</div>
            <div className="brand-sub">192.168.1.6</div>
          </div>
        </div>

        <nav className="nav">
          {TABS.map((t) => (
            <button
              key={t.id}
              type="button"
              className={`nav-item${tab === t.id ? " nav-item-active" : ""}`}
              onClick={() => setTab(t.id)}
            >
              <span className="nav-icon">{t.icon}</span>
              {t.label}
            </button>
          ))}
        </nav>

        <div className="sidebar-foot">
          <div className={`conn${sse.connected ? " conn-on" : " conn-off"}`}>
            <span className="dot" />
            {sse.connected ? "поток данных" : sse.lastError ?? "подключение…"}
          </div>
        </div>
      </aside>

      <main className="main">
        <header className="topbar">
          <h1 className="topbar-title">{currentTab.label}</h1>
          <div className="topbar-right">
            <span className={`engine-pill${engineUp ? " engine-on" : " engine-off"}`}>
              <span className="dot" />
              {engineUp ? `движок: ${engine?.model_id ?? "—"}` : "движок остановлен"}
            </span>
            <Clock />
          </div>
        </header>

        <div className="view" key={tab}>
          {tab === "dashboard" && <Dashboard points={sse.points} />}
          {tab === "models" && <Models snapshot={latest} />}
          {tab === "strata" && <Strata snapshot={latest} points={sse.points} />}
          {tab === "server" && (
            <Suspense fallback={<div className="hint">загрузка терминала…</div>}>
              <Server />
            </Suspense>
          )}
        </div>
      </main>
    </div>
  );
}
