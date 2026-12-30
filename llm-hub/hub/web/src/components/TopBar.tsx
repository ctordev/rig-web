// The shared top bar (base.css .topbar recipe): brand, the four page tabs,
// the theme toggle and the logout control — the vanilla nav's React form.
// The login/landing pages render the bar without tabs/logout (the vanilla
// login.html/index.html nav carries brand + theme toggle only).

import { useState } from "react";
import { logout } from "../api/client";
import { toggleTheme, useTheme } from "../theme";
import { linkProps, navigate } from "../router";
import { toastErr } from "./Toasts";

const TABS: Array<{ path: string; label: string }> = [
  { path: "/dashboard", label: "Дашборд" },
  { path: "/settings", label: "Настройки" },
  { path: "/stats", label: "Статистика" },
  { path: "/state", label: "Состояние" },
];

export function TopBar({ page, withLogout = true }: { page?: string; withLogout?: boolean }) {
  const theme = useTheme();
  const [busy, setBusy] = useState(false);

  // the label names the theme the click switches to (the vanilla relabel)
  const themeLabel = theme === "light" ? "Тёмная тема" : "Светлая тема";

  function doLogout() {
    if (busy) return;
    setBusy(true);
    logout()
      .then(() => {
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
