// Theme (dark / light) state. Dark is the default (`:root`), light is an
// override set under `[data-theme="light"]` in styles.css. Persists in
// localStorage; index.html applies it before first paint, `apply` keeps it in
// sync for runtime toggles.

import { useSyncExternalStore } from "react";
// direct module import: the ./api barrel would drag React and the network
// layer into this leaf module
import { storageGet, storageSet } from "./api/storage";

export type Theme = "dark" | "light";

const KEY = "rig-web.theme";
const DEFAULT: Theme = "dark";

function readStored(): Theme {
  // the guarded storage helpers (api.ts): a blocked getter throws, and an
  // unguarded throw at module evaluation unmounts the whole tree
  const v = storageGet(KEY);
  return v === "light" || v === "dark" ? v : DEFAULT;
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

// module-internal: only toggleTheme below calls it, no view sets the theme
// through any other door
function setTheme(t: Theme) {
  if (t === current) return;
  current = t;
  storageSet(KEY, t);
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
