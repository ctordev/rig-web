// The shared top bar (base.css .topbar recipe): brand, the four page tabs,
// the theme toggle and the logout control — the vanilla nav's React form.
// The login/landing pages render the bar without tabs/logout (the vanilla
// login.html/index.html nav carries brand + theme toggle only).
//
// The bar also carries the session indicator (owner follow-up directive
// 2026-12-31, AUTH-CLIENT addendum): a dead web session must be visible
// from every page, not only by stumbling into the settings. The state
// machine and the remembered-login flag live in api/sessionState.ts; the
// probe hook below is the wiring. The hook is exported and takes a probe
// flag: the settings page owns ONE instance of the machine and passes its
// verdict down as a prop instead of probing twice (SETTINGS-PUBLIC batch).
//
// Two more public-header additions (owner directive 2026-12-31): the
// content-width presets left the admin-gated settings for the WidthControl
// popover below («в настройках есть опции которые могут быть видны всем.
// все что касается интерфейса веб»), and the quiet build-version badge
// (VERSION-CORE batch) rides the version/commit fields of the public
// GET /api/status. A third (SETTINGS-PUBLIC): the quiet «Войти» text link
// for visitors without a remembered session — the settings page hides its
// admin sections behind the login instead of walling the visitor off.

import { useEffect, useRef, useState } from "react";
import { getSettings, getStatus, logout } from "../api/client";
import {
  forgetLogin,
  initialSessionState,
  isLoginRemembered,
  probeVerdict,
  sessionStateOf,
  topbarLoginLinkVisible,
  type SessionState,
} from "../api/sessionState";
import { versionBadgeText } from "../format";
import { toggleTheme, useTheme } from "../theme";
import { linkProps, navigate } from "../router";
import { applyWidth, loadWidth, saveWidth, WIDTH_PRESETS, type WidthPref } from "../widthPrefs";
import { toastErr } from "./Toasts";

const TABS: Array<{ path: string; label: string }> = [
  { path: "/dashboard", label: "Дашборд" },
  { path: "/settings", label: "Настройки" },
  { path: "/stats", label: "Статистика" },
  { path: "/state", label: "Состояние" },
];

/** the probe cadence while the browser remembers a login */
const PROBE_INTERVAL_MS = 60_000;

/** The session-state machine of the indicator (the pure half is
 *  api/sessionState.ts): while the remembered-login flag is set, probe
 *  GET /api/settings with skipAuthGate — on mount, every 60 s and when the
 *  tab becomes visible. The probe never toasts and never fires the central
 *  auth gate. THROTTLE-SAFETY DEPENDENCY (owner directive 2026-12-31):
 *  the credential-less admin GET must answer 401 WITHOUT feeding the auth
 *  throttle — that is the parallel AUTH-SERVER change; both halves ship in
 *  the same deploy. A network failure or 5xx is NOT an auth verdict: the
 *  state keeps its last known value.
 *
 *  The `enabled` flag lets an owner page (settings, SETTINGS-PUBLIC batch)
 *  run the machine itself and pass the verdict down: with enabled=false
 *  the hook keeps the initial flag-derived state and fires nothing. */
export function useSessionState(enabled = true): SessionState {
  const [state, setState] = useState<SessionState>(() => initialSessionState(isLoginRemembered()));

  useEffect(() => {
    if (!enabled) return;
    let disposed = false;

    const probe = () => {
      if (!isLoginRemembered()) {
        // logged out in another tab (localStorage is shared per origin):
        // the indicator goes quiet
        setState("anonymous");
        return;
      }
      getSettings({ skipAuthGate: true })
        .then(() => {
          if (!disposed) setState("alive");
        })
        .catch((err) => {
          if (disposed) return;
          setState((prev) => sessionStateOf(true, probeVerdict(err), prev));
        });
    };

    probe();
    const timer = window.setInterval(probe, PROBE_INTERVAL_MS);
    const onVisibility = () => {
      if (document.visibilityState === "visible") probe();
    };
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      disposed = true;
      window.clearInterval(timer);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [enabled]);

  return state;
}

/** The build-version badge data (VERSION-CORE batch, owner directive
 *  2026-12-31: «введи версионирование в ллм-хаб и ллм киоск, чтобы было
 *  понятно какая версия раскатана»). ONE public status read on mount: the
 *  route is public, so anonymous visitors see the badge too; the version
 *  never changes within a page lifetime, so there is no poll. A failed
 *  read or an absent version field (the wire fields are omitempty) simply
 *  renders nothing — the bar stays quiet. */
function useBuildVersion(): string {
  const [text, setText] = useState("");
  useEffect(() => {
    let disposed = false;
    getStatus({ skipAuthGate: true })
      .then((st) => {
        if (!disposed) setText(versionBadgeText(st?.version, st?.commit));
      })
      .catch(() => {
        /* quiet failure: no badge is better than noise in the bar */
      });
    return () => {
      disposed = true;
    };
  }, []);
  return text;
}

/** The content-width preset picker (owner directive 2026-12-31: interface
 *  options are visible to everyone — «все что касается интерфейса веб» —
 *  the presets moved out of the admin-gated «Интерфейс» settings section
 *  into this public header control). A compact popover next to the theme
 *  toggle: the trigger shows the current choice, the menu lists the
 *  whitelist in display order. The persistence helpers stay in
 *  widthPrefs.ts and are reused as-is (loadWidth / saveWidth / applyWidth
 *  — the same storage key and whitelist resolution as the old settings
 *  section; prepaint.js applies the choice before the first paint). */
function WidthControl() {
  const [width, setWidth] = useState<WidthPref>(() => loadWidth());
  const [open, setOpen] = useState(false);
  const rootRef = useRef<HTMLDivElement | null>(null);

  // close on an outside click or Escape (the popover needs no focus trap:
  // the trigger keeps its place and the menu closes on any other target)
  useEffect(() => {
    if (!open) return;
    const onPointerDown = (ev: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(ev.target as Node)) setOpen(false);
    };
    const onKeyDown = (ev: KeyboardEvent) => {
      if (ev.key === "Escape") setOpen(false);
    };
    document.addEventListener("mousedown", onPointerDown);
    document.addEventListener("keydown", onKeyDown);
    return () => {
      document.removeEventListener("mousedown", onPointerDown);
      document.removeEventListener("keydown", onKeyDown);
    };
  }, [open]);

  function change(p: WidthPref) {
    setWidth(applyWidth(saveWidth(p)));
    setOpen(false);
  }

  const label = width === "full" ? "вся ширина" : width + " px";
  return (
    <div className="width-pop" ref={rootRef}>
      <button
        type="button"
        className="btn btn-sm width-pop-trigger"
        onClick={() => setOpen((o) => !o)}
        aria-haspopup="menu"
        aria-expanded={open}
        title="Ширина содержимого"
      >
        {label}
      </button>
      {open && (
        <div className="width-pop-menu" role="menu" aria-label="Пресет ширины содержимого">
          {WIDTH_PRESETS.map((p) => (
            <button
              key={p}
              type="button"
              role="menuitemradio"
              aria-checked={width === p}
              className={"width-pop-item" + (width === p ? " width-pop-item-active" : "")}
              onClick={() => change(p)}
            >
              {p === "full" ? "вся ширина" : p + " px"}
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

export function TopBar({
  page,
  withLogout = true,
  sessionState,
}: {
  page?: string;
  withLogout?: boolean;
  /** the owner page passes its own session-state verdict (settings,
   *  SETTINGS-PUBLIC batch): the bar renders the same state instead of
   *  probing a second machine; unset everywhere else */
  sessionState?: SessionState;
}) {
  const theme = useTheme();
  const [busy, setBusy] = useState(false);
  // the bar probes its own machine only when no owner page supplies one
  const ownSession = useSessionState(sessionState === undefined);
  const session = sessionState ?? ownSession;
  const version = useBuildVersion();

  // the label names the theme the click switches to (the vanilla relabel)
  const themeLabel = theme === "light" ? "Тёмная тема" : "Светлая тема";

  // the login page is the cure, not the diagnosis: the pill stays quiet
  // there (LoginView names the expired session itself); the TopBar mounts
  // fresh on every view switch, so the pathname read is the current page
  const onLoginPage = window.location.pathname === "/login";

  function doLogout() {
    if (busy) return;
    setBusy(true);
    logout()
      .then(() => {
        // the remembered-login flag goes away with the session: the
        // indicator stays silent until the next successful login
        forgetLogin();
        navigate("/login");
      })
      .catch((err) => {
        toastErr(err);
      })
      .finally(() => setBusy(false));
  }

  return (
    <header className="topbar">
      <a className="brand" {...linkProps("/")}>
        <span className="brand-title">llm-hub</span>
      </a>
      {page !== undefined && (
        <nav className="nav" aria-label="разделы">
          {TABS.map((t) => (
            <a
              key={t.path}
              className={"nav-item" + (t.path === page ? " nav-item-active" : "")}
              {...linkProps(t.path)}
            >
              {t.label}
            </a>
          ))}
        </nav>
      )}
      <div className="topbar-right">
        {version !== "" && (
          // the quiet build-version badge (VERSION-CORE): muted tokens
          // only, nothing interactive — anonymous visitors see it too
          <span className="version-badge" title="Версия хаба">
            {version}
          </span>
        )}
        <WidthControl />
        {topbarLoginLinkVisible(session) && !onLoginPage && (
          // the quiet «Войти» link for visitors without a remembered
          // session (SETTINGS-PUBLIC, owner directive 2026-12-31: «все что
          // скрыто без токена должно просто скрываться» — the settings page
          // hides its admin sections instead of walling the visitor off,
          // and the header offers the way in). Muted tokens only; hidden
          // when alive («Выход» already there) and when dead (the amber
          // pill below carries the login action).
          <a
            className="muted"
            {...linkProps("/login")}
            style={{ fontSize: "13px", textDecoration: "none", whiteSpace: "nowrap" }}
          >
            Войти
          </a>
        )}
        {session === "dead" && !onLoginPage && (
          // the dead-session pill (state c): the browser remembers a login
          // the server rejects — the amber link parks the visitor on the
          // login view. The logout button below stays the only «выйти»
          // affordance (state d renders nothing extra: it already exists).
          <a
            className="pill"
            {...linkProps("/login")}
            style={{
              background: "var(--amber-soft)",
              color: "var(--warn-solid)",
              borderColor: "var(--amber-border)",
            }}
          >
            Сессия истекла — войти
          </a>
        )}
        <button
          type="button"
          className="btn btn-sm theme-toggle"
          onClick={toggleTheme}
          aria-label={themeLabel}
          title={themeLabel}
        >
          {themeLabel}
        </button>
        {withLogout && page !== undefined && (
          <button type="button" className="btn btn-sm" onClick={doLogout} disabled={busy}>
            Выход
          </button>
        )}
      </div>
    </header>
  );
}
