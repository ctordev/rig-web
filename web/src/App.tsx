// App shell: one compact horizontal topbar (brand + tab navigation + live
// status), view switching below it.

import { Component, Suspense, lazy, useEffect, useRef, useState, type ReactNode } from "react";
import { fetchComfyStatus, storageGet, storageSet, useSSE, type StateSnapshot } from "./api";
import { Dashboard } from "./views/Dashboard";
import { Models } from "./views/Models";
import { Strata } from "./views/Strata";
import { Stats } from "./views/Stats";
import { Comfy } from "./views/Comfy";

// xterm is heavy; keep it out of the main bundle until the tab is opened
const Server = lazy(() => import("./views/Server"));

// A stale tab after a redeploy clicks into a lazy chunk that no longer
// exists (rsync wipes the old hashed assets): the rejected dynamic import
// would unmount the whole React tree (white screen). Contain it here and
// offer a reload. The boundary is keyed by the active tab (see the render
// below), so switching tabs resets a failed state without keying the whole
// view wrapper.
class ChunkErrorBoundary extends Component<{ children: ReactNode }, { failed: boolean }> {
  state: { failed: boolean } = { failed: false };

  static getDerivedStateFromError(): { failed: boolean } {
    return { failed: true };
  }

  componentDidCatch(error: unknown, info: unknown) {
    // a stale lazy chunk after a deploy is silent in production without this
    console.error("tab chunk failed to load", error, info);
  }

  render() {
    if (this.state.failed) {
      return (
        <div className="empty-state">
          <div className="empty-title">Вкладка не загрузилась</div>
          <div className="empty-hint">
            приложение обновилось на сервере или вкладка сломалась — обновите страницу,
            чтобы забрать новую версию
          </div>
          <button type="button" className="btn" onClick={() => window.location.reload()}>
            перезагрузить
          </button>
        </div>
      );
    }
    return this.props.children;
  }
}

type TabId = "dashboard" | "models" | "strata" | "stats" | "comfy" | "server";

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
    id: "stats",
    label: "Статистика",
    icon: (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M4 20V10" />
        <path d="M10 20V4" />
        <path d="M16 20v-8" />
        <path d="M22 20H2" />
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

// the ComfyUI tab exists only where the image daemon is installed: the status
// poll decides, so a rig without it never shows a dead button
const COMFY_TAB: { id: TabId; label: string; icon: JSX.Element } = {
  id: "comfy",
  label: "ComfyUI",
  icon: (
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
      <rect x="3" y="4" width="18" height="16" rx="2" />
      <circle cx="9" cy="10" r="1.6" />
      <path d="m3 17 5-4 4 3 3-2 6 5" />
    </svg>
  ),
};

function Clock() {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const t = window.setInterval(() => setNow(new Date()), 1000);
    return () => window.clearInterval(t);
  }, []);
  return <span className="clock mono">{now.toLocaleTimeString("ru-RU")}</span>;
}

const TAB_KEY = "rigweb.tab";

function loadTab(): TabId {
  const saved = storageGet(TAB_KEY);
  return saved === "models" || saved === "strata" || saved === "stats"
    || saved === "comfy" || saved === "server"
    ? saved
    : "dashboard";
}

function saveTab(tab: TabId): void {
  storageSet(TAB_KEY, tab);
}

// the hash of the bundle this page loaded: a deploy replaces the file on
// the server silently and an open tab keeps rendering yesterday's UI from
// memory — that is how an already-fixed table kept reading «crooked» and a
// restored tab kept staying hidden. Poll the served index once a minute and,
// when its hash differs from the loaded one, offer the reload.
const LOADED_BUNDLE: string | null = (() => {
  const src = document.querySelector("script[src*='assets/index-']")?.getAttribute("src") ?? "";
  const m = src.match(/index-([A-Za-z0-9_-]+)\.js/);
  return m ? m[1] : null;
})();

export default function App() {
  const [tab, setTab] = useState<TabId>(loadTab);
  useEffect(() => {
    saveTab(tab);
  }, [tab]);

  // The Models tab stretches its panels to the full viewport height minus
  // the topbar. The topbar's height depends on the font/zoom, so expose it
  // as --topbar-h (measured with a ResizeObserver) instead of hardcoding a
  // pixel value that drifts when the user zooms the UI.
  const topbarRef = useRef<HTMLElement>(null);
  useEffect(() => {
    const el = topbarRef.current;
    if (!el) return;
    const apply = () =>
      document.documentElement.style.setProperty("--topbar-h", `${el.offsetHeight}px`);
    apply();
    const ro = new ResizeObserver(apply);
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  const [newVer, setNewVer] = useState(false);
  useEffect(() => {
    if (!LOADED_BUNDLE) return;
    let stop = false;
    const check = async () => {
      try {
        const res = await fetch(`/index.html?cb=${Date.now()}`, { cache: "no-store" });
        const html = await res.text();
        const m = html.match(/index-([A-Za-z0-9_-]+)\.js/);
        if (!stop && m && m[1] !== LOADED_BUNDLE) setNewVer(true);
      } catch {
        // the rig is unreachable: nothing to report, the next tick retries
      }
    };
    const t = window.setInterval(check, 60000);
    return () => {
      stop = true;
      window.clearInterval(t);
    };
  }, []);

  // the ComfyUI tab appears only where the image daemon is installed (the
  // backend answers «not installed» elsewhere); polled slowly — the install
  // state changes with the hardware, not with the traffic
  const [comfyOn, setComfyOn] = useState(false);
  useEffect(() => {
    let stop = false;
    const check = () => {
      fetchComfyStatus()
        .then((s) => {
          if (!stop) setComfyOn(s.installed);
        })
        .catch(() => undefined);
    };
    check();
    const t = window.setInterval(check, 15000);
    return () => {
      stop = true;
      window.clearInterval(t);
    };
  }, []);

  const sse = useSSE<StateSnapshot>("/api/events", { event: "snapshot", bufferSize: 2400, historyUrl: "/api/history" });
  const latest = sse.latest;
  const engine = latest?.strata?.engine;
  const engineUp = engine?.up ?? false;
  // the pill ellipsises the model name on narrow screens where touch has
  // no hover to reveal it — the same text goes into the title attribute
  const enginePillText =
    latest == null
      ? "подключение…"
      : engineUp
        ? `движок: ${engine?.model_id ?? "—"}`
        : "движок остановлен";

  return (
    <div className="app">
      <header className="topbar" ref={topbarRef}>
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
            <div className="brand-sub">{window.location.hostname}</div>
          </div>
        </div>

        <nav className="nav">
          {(comfyOn ? [...TABS.slice(0, 3), COMFY_TAB, ...TABS.slice(3)] : TABS).map((t) => (
            <button
              key={t.id}
              type="button"
              className={`nav-item${tab === t.id ? " nav-item-active" : ""}`}
              onClick={() => setTab(t.id)}
              title={t.label}
            >
              <span className="nav-icon">{t.icon}</span>
              {/* phones drop the label (icons only, ≤480 px); the title
                  above keeps the name available either way */}
              <span className="nav-label">{t.label}</span>
            </button>
          ))}
        </nav>

        <div className="topbar-right">
          {/* the dot alone says "flowing" when connected; text appears only
              on trouble and in the tooltip */}
          <span
            className={`conn${sse.connected ? " conn-on" : " conn-off"}`}
            title={sse.connected ? "поток данных" : sse.lastError ?? "подключение…"}
          >
            <span className="dot" />
            {!sse.connected && (
              <span className="conn-text">{sse.lastError ?? "подключение…"}</span>
            )}
          </span>
          {/* while no live frame has arrived yet (the hub seeds `models` at
              subscribe and sends the first snapshot on its next tick, up to
              ~500 ms later) the pill must stay neutral instead of flashing
              the red "stopped" state on every load */}
          <span
            className={`engine-pill${latest == null ? "" : engineUp ? " engine-on" : " engine-off"}`}
            title={enginePillText}
          >
            <span className="dot" />
            {enginePillText}
          </span>
          {newVer && (
            <button
              type="button"
              className="btn btn-sm ver-chip"
              title="на сервере сборка новее, страница показывает старую"
              onClick={() => window.location.reload()}
            >
              новая версия · обновить
            </button>
          )}
          <Clock />
        </div>
      </header>

      <main className="main">
        {/* the view wrapper itself carries no key: keying it remounted the
            whole tab on every switch. The boundary is keyed instead, so a
            failed boundary resets when the tab changes */}
        <div className="view">
          <ChunkErrorBoundary key={tab}>
            {tab === "dashboard" && <Dashboard points={sse.points} latest={sse.latest} />}
            {tab === "models" && <Models snapshot={latest} />}
            {tab === "strata" && <Strata snapshot={latest} points={sse.points} />}
            {tab === "stats" && <Stats />}
            {tab === "comfy" && (
              comfyOn ? <Comfy latest={latest} points={sse.points} /> : <Dashboard points={sse.points} latest={latest} />
            )}
            {tab === "server" && (
              <Suspense fallback={<div className="hint">загрузка терминала…</div>}>
                <Server />
              </Suspense>
            )}
          </ChunkErrorBoundary>
        </div>
      </main>
    </div>
  );
}
