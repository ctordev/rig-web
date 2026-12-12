// Theme (dark / light) state for the whole app.
//
// Dark is the default and stays the `:root` palette; light is an opt-in set of
// overrides under `[data-theme="light"]` in styles.css. The choice persists in
// localStorage and is applied to <html> before the first paint (index.html runs
// a matching inline script so there is no flash of the wrong theme), so the
// attribute is already correct when this module loads — `apply` here just keeps
// it in sync for toggles done at runtime.

import { useSyncExternalStore } from "react";

export type Theme = "dark" | "light";

const KEY = "rig-web.theme";
const DEFAULT: Theme = "dark";

function readStored(): Theme {
  try {
    const v = window.localStorage.getItem(KEY);
    if (v === "light" || v === "dark") return v;
  } catch {
    /* storage blocked (private window) — fall through to the default */
  }
  return DEFAULT;
}

let current: Theme = typeof window === "undefined" ? DEFAULT : readStored();
const listeners = new Set<() => void>();

/** Put the theme on <html> and tell the UA (form controls, native scrollbars,
 *  selection colour) which scheme to render with. */
function apply(t: Theme) {
  const el = document.documentElement;
  el.dataset.theme = t;
  el.style.colorScheme = t;
}

export function getTheme(): Theme {
  return current;
}

export function setTheme(t: Theme) {
  if (t === current) return;
  current = t;
  try {
    window.localStorage.setItem(KEY, t);
  } catch {
    /* storage full or read-only — the choice just does not persist */
  }
  apply(t);
  for (const l of listeners) l();
}

export function toggleTheme() {
  setTheme(current === "dark" ? "light" : "dark");
}

function subscribe(l: () => void) {
  listeners.add(l);
  return () => {
    listeners.delete(l);
  };
}

/** React hook: the active theme, re-rendering the consumer on a toggle. Charts
 *  use it (via Chart.tsx) to repaint their canvas colours, which CSS variables
 *  alone cannot reach. */
export function useTheme(): Theme {
  return useSyncExternalStore(subscribe, getTheme, () => DEFAULT);
}

// keep <html> in sync the moment the bundle evaluates (the inline script in
// index.html already set it for the very first paint)
if (typeof document !== "undefined") apply(current);
