// App shell: one compact horizontal topbar (brand + tab navigation + live
// status), view switching below it.

import { Component, Suspense, lazy, useEffect, useRef, useState, type ReactNode } from "react";
import {
  errorText,
  fetchComfyStatus,
  projectHistoryPoint,
  storageGet,
  storageSet,
  usePoll,
  useSSE,
  withTimeout,
} from "./api";
import { toggleTheme, useTheme } from "./theme";
import { cycleLang, langInfo, t, useLang } from "./i18n";
import { TipLayer } from "./components/ui";
import { AuthChip } from "./components/AuthChip";
import { AuthGate } from "./components/AuthGate";
import { VpnToggle } from "./components/VpnToggle";
import { applyWidthForTab, loadWidths } from "./views/widthPrefs";
import { Dashboard } from "./views/Dashboard";
import { Models } from "./views/Models";
import { Strata } from "./views/Strata";
import { Stats } from "./views/Stats";
import { Comfy } from "./views/Comfy";
import { Settings } from "./views/Settings";

// xterm is heavy; keep it out of the main bundle until the tab is opened
const Server = lazy(() => import("./views/Server"));

// A stale tab after a redeploy clicks into a lazy chunk that no longer exists
// (rsync wipes old hashed assets): contain the rejected import here and offer
// a reload. Keyed by the active tab, so switching tabs resets a failed state.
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
          <div className="empty-title">{t("shell.chunkTitle")}</div>
          <div className="empty-hint">{t("shell.chunkHint")}</div>
          <button type="button" className="btn" onClick={() => window.location.reload()}>
            {t("shell.chunkReload")}
          </button>
        </div>
      );
    }
    return this.props.children;
  }
}

type TabId = "dashboard" | "models" | "strata" | "stats" | "comfy" | "server" | "settings";

// the labels are dictionary keys, resolved through t() at render time (the
// ids stay untouched — they drive storage and the view switching)
const TABS: { id: TabId; labelKey: string; icon: JSX.Element }[] = [
  {
    id: "dashboard",
    labelKey: "nav.dashboard",
    icon: (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M3 12h4l3 7 4-16 3 9h4" />
      </svg>
    ),
  },
  {
    id: "models",
    labelKey: "nav.models",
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
    labelKey: "nav.strata",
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
    labelKey: "nav.stats",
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
    labelKey: "nav.server",
    icon: (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M12 3v8" />
        <path d="M6.3 6.3a8 8 0 1 0 11.4 0" />
      </svg>
    ),
  },
  {
    id: "settings",
    labelKey: "nav.settings",
    icon: (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M3 7h8M18 7h3" />
        <circle cx="14" cy="7" r="2.4" />
        <path d="M3 17h3M13 17h8" />
        <circle cx="10" cy="17" r="2.4" />
      </svg>
    ),
  },
];

// the ComfyUI tab exists only where the image daemon is installed: the status
// poll decides, so a rig without it never shows a dead button
const COMFY_TAB: { id: TabId; labelKey: string; icon: JSX.Element } = {
  id: "comfy",
  labelKey: "nav.comfy",
  icon: (
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
      <rect x="3" y="4" width="18" height="16" rx="2" />
      <circle cx="9" cy="10" r="1.6" />
      <path d="m3 17 5-4 4 3 3-2 6 5" />
    </svg>
  ),
};

function Clock() {
  // the language subscription re-renders the clock when the locale changes
  const lang = useLang();
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const t = window.setInterval(() => setNow(new Date()), 1000);
    return () => window.clearInterval(t);
  }, []);
  return <span className="clock mono">{now.toLocaleTimeString(langInfo(lang).locale)}</span>;
}

const TAB_KEY = "rigweb.tab";

function loadTab(): TabId {
  const saved = storageGet(TAB_KEY);
  return saved === "models" || saved === "strata" || saved === "stats"
    || saved === "comfy" || saved === "server" || saved === "settings"
    ? saved
    : "dashboard";
}

function saveTab(tab: TabId): void {
  storageSet(TAB_KEY, tab);
}

// the hash of the bundle this page loaded: a deploy replaces the file
// silently and an open tab keeps rendering yesterday's UI from memory. Poll
// the served index once a minute; on a hash mismatch, offer the reload.
const LOADED_BUNDLE: string | null = (() => {
  const src = document.querySelector("script[src*='assets/index-']")?.getAttribute("src") ?? "";
  const m = src.match(/index-([A-Za-z0-9_-]+)\.js/);
  return m ? m[1] : null;
})();

export default function App() {
  const [tab, setTab] = useState<TabId>(loadTab);
  const theme = useTheme();
  // the shell re-renders on a language switch; `lang` names the active
  // language for the switcher button (the Clock subscribes on its own)
  const lang = useLang();
  useEffect(() => {
    saveTab(tab);
  }, [tab]);
  // <html data-width> carries the effective width preset of the ACTIVE tab
  // (per-tab override included): re-apply on every switch; the pre-paint
  // script in index.html already covered the initial tab
  useEffect(() => {
    applyWidthForTab(loadWidths(), tab);
  }, [tab]);

  // expose the topbar height as --topbar-h (measured, not hardcoded): the
  // Models tab sizes its panels against it; a fixed px drifts with zoom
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
  usePoll(async (signal, isCurrent) => {
    if (!LOADED_BUNDLE) return;
    try {
      // a hung server would park this task forever (usePoll's in-flight guard
      // never releases) and the new-version chip would silently die
      const guard = withTimeout(signal);
      try {
        const res = await fetch(`/index.html?cb=${Date.now()}`, { cache: "no-store", signal: guard.signal });
        const html = await res.text();
        if (!isCurrent()) return;
        const m = html.match(/index-([A-Za-z0-9_-]+)\.js/);
        if (m && m[1] !== LOADED_BUNDLE) setNewVer(true);
      } finally {
        guard.cancel();
      }
    } catch {
      // the rig is unreachable: nothing to report, the next tick retries
    }
  }, 60000, { enabled: LOADED_BUNDLE != null });

  // the ComfyUI tab appears only where the daemon is installed; polled slowly
  // (the install state changes with hardware). `null` is «still checking» —
  // it must not read as «not installed».
  const [comfyOn, setComfyOn] = useState<boolean | null>(null);
  const [comfyErr, setComfyErr] = useState<string | null>(null);
  usePoll(async (signal, isCurrent) => {
    try {
      const s = await fetchComfyStatus({ signal });
      if (!isCurrent()) return;
      setComfyOn(!!s.installed);
      setComfyErr(null);
    } catch (e) {
      // keep the last known value, but surface the failure: an initial null
      // must not read «проверка ComfyUI…» forever
      if (isCurrent()) setComfyErr(errorText(e));
    }
  }, 15000);

  // a saved ComfyUI tab on a rig without the daemon must land on the
  // dashboard, not on a dead tab with no active navigation item
  useEffect(() => {
    if (tab === "comfy" && comfyOn === false) setTab("dashboard");
  }, [tab, comfyOn]);

  // the nav list in display order: the ComfyUI tab exists only where the
  // daemon is installed. The settings width rows reuse the same list, so a
  // tab never appears in one place and not the other.
  const navTabs = comfyOn === true ? [...TABS.slice(0, 3), COMFY_TAB, ...TABS.slice(3)] : TABS;

  // no explicit type arguments: the snapshot overload types the ring buffer as
  // HistoryPoint[] and `latest` as the full StateSnapshot
  const sse = useSSE("/api/events", {
    event: "snapshot",
    bufferSize: 2400,
    historyUrl: "/api/history",
    // keep 20 minutes of compact chart points, not 20 minutes of full
    // snapshots; `latest` remains the full live frame
    project: projectHistoryPoint,
  });
  const latest = sse.latest;
  const engine = latest?.strata?.engine;
  const engineUp = engine?.up ?? false;
  // the pill ellipsises the model name on narrow screens — the same text goes
  // into the title attribute. up=false with known=false means the engine is
  // not responding.
  const enginePillText =
    latest == null
      ? t("status.connecting")
      : engine?.known === false
        ? t("status.engineNoResponse")
        : engineUp
          ? t("status.engineModel", { model: engine?.model_id ?? "—" })
          : t("status.engineStopped");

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
          {navTabs.map((item) => (
            <button
              key={item.id}
              type="button"
              className={`nav-item${tab === item.id ? " nav-item-active" : ""}`}
              onClick={() => setTab(item.id)}
              data-tip={t(item.labelKey)}
            >
              <span className="nav-icon">{item.icon}</span>
              {/* phones drop the label (icons only, ≤480 px); the tip
                  above keeps the name available either way */}
              <span className="nav-label">{t(item.labelKey)}</span>
            </button>
          ))}
        </nav>

        <div className="topbar-right">
          {/* the dot alone says "flowing" when connected; text appears only
              on trouble and in the tooltip */}
          <span
            className={`conn${sse.connected ? " conn-on" : " conn-off"}`}
            data-tip={sse.connected ? t("status.connLive") : sse.lastError ?? t("status.connecting")}
          >
            <span className="dot" />
            {!sse.connected && (
              <span className="conn-text">{sse.lastError ?? t("status.connecting")}</span>
            )}
          </span>
          {/* while no live frame has arrived yet the pill must stay neutral
              instead of flashing the red "stopped" state on every load */}
          <span
            className={`engine-pill${latest == null ? "" : engineUp ? " engine-on" : " engine-off"}`}
            data-tip={enginePillText}
          >
            <span className="dot" />
            {enginePillText}
          </span>
          {newVer && (
            <button
              type="button"
              className="btn btn-sm ver-chip"
              data-tip={t("shell.newVersionTip")}
              onClick={() => window.location.reload()}
            >
              {t("shell.newVersion")}
            </button>
          )}
          {/* the auth chip renders nothing on a rig without authorization */}
          <AuthChip />
          <VpnToggle />
          <button
            type="button"
            className="btn btn-sm lang-toggle"
            onClick={cycleLang}
            data-tip={t("shell.langTip")}
            aria-label={t("shell.langTip")}
          >
            {langInfo(lang).short}
          </button>
          <button
            type="button"
            className="btn btn-sm theme-toggle"
            onClick={toggleTheme}
            data-tip={theme === "dark" ? t("shell.themeTipDark") : t("shell.themeTipLight")}
            aria-label={t("shell.themeToggle")}
          >
            {theme === "dark" ? (
              // sun — the way out of the dark theme
              <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                <circle cx="12" cy="12" r="4" />
                <path d="M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4" />
              </svg>
            ) : (
              // moon — the way back
              <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                <path d="M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8Z" />
              </svg>
            )}
          </button>
          <Clock />
        </div>
      </header>

      <main className="main">
        {/* the view wrapper carries no key (keying it remounted the whole tab
            on every switch); the boundary is keyed instead */}
        <div className="view">
          <ChunkErrorBoundary key={tab}>
            {tab === "dashboard" && <Dashboard points={sse.points} latest={sse.latest} />}
            {tab === "models" && <Models snapshot={latest} />}
            {tab === "strata" && <Strata snapshot={latest} points={sse.points} />}
            {tab === "stats" && <Stats />}
            {tab === "comfy" && (
              comfyOn === true ? (
                <Comfy latest={latest} points={sse.points} />
              ) : comfyOn === false ? (
                <Dashboard points={sse.points} latest={latest} />
              ) : comfyErr ? (
                <div className="hint">
                  {t("shell.comfyCheckFailed", { error: comfyErr })}
                </div>
              ) : (
                <div className="hint">{t("shell.comfyChecking")}</div>
              )
            )}
            {tab === "server" && (
              <Suspense fallback={<div className="hint">{t("shell.terminalLoading")}</div>}>
                <Server />
              </Suspense>
            )}
            {tab === "settings" && <Settings activeTab={tab} widthTabs={navTabs} />}
          </ChunkErrorBoundary>
        </div>
      </main>
      <AuthGate />
      <TipLayer />
    </div>
  );
}
