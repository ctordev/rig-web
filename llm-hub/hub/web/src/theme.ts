// Theme (dark / light) state — the app-facing wrapper around the shared
// theme core (web-common/theme.js). Dark is the default (`:root` in
// tokens.css), light is an override under `[data-theme="light"]`; the core
// owns the mechanism (the <html> attribute, the UA color-scheme sync, the
// localStorage persistence and the subscribe channel), this module keeps the
// typed app API and the React hook for components. public/prepaint.js (and
// the server-side 404 document) apply the stored theme before first paint;
// the core re-applies it (idempotently) the moment the bundle evaluates.

import { useSyncExternalStore } from "react";
import {
  init as coreInit,
  getTheme as coreGetTheme,
  toggleTheme as coreToggleTheme,
  subscribe as coreSubscribe,
} from "../../../../web-common/theme.js";

export type Theme = "dark" | "light";

// the app's storage key — byte-identical to the vanilla UI (parity) and to
// public/prepaint.js, which mirrors it
const KEY = "llmhub.theme";
const DEFAULT: Theme = "dark";

// boot the shared core once at module evaluation, before any component
// renders
coreInit({ key: KEY });

export function getTheme(): Theme {
  return coreGetTheme() as Theme;
}

export function toggleTheme() {
  coreToggleTheme();
}

function subscribe(l: () => void) {
  return coreSubscribe(l);
}

/** React hook: the active theme, re-rendering the consumer on a toggle. The
 *  charts use it (via Chart.tsx) to repaint their canvas colours, which CSS
 *  variables alone cannot reach. */
export function useTheme(): Theme {
  return useSyncExternalStore(subscribe, getTheme, () => DEFAULT);
}
