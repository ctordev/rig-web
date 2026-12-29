// theme.js — the shared theme (dark / light) core: pre-paint application,
// runtime toggle, persistence and a subscribe channel for canvas consumers.
//
// Plain ES module (named exports) with a small window.Theme compatibility
// shim, so both bundler consumers (Vite/TS imports) and classic-script
// consumers can use it without a build step.
//
// Mechanism: dark is the default (`:root` in tokens.css), light is an
// override set under `[data-theme="light"]` on <html>. The choice persists
// in localStorage under the app's own key and is applied before first paint
// (the script is loaded blocking, or the runtime calls init() itself).
//
// The storage key is PARAMETERIZED: init({key}) sets it. For classic-script
// consumers that cannot pass arguments, the key may ride on the document
// element — <html data-theme-key="app.theme"> — and this module auto-inits
// from it (CSP-safe: no inline script needed to carry the key).

export const DEFAULT_THEME = "dark";

let storageKey = null;
let current = DEFAULT_THEME;
const listeners = new Set();

function readStored() {
  if (!storageKey) return DEFAULT_THEME;
  try {
    const v = localStorage.getItem(storageKey);
    return v === "light" || v === "dark" ? v : DEFAULT_THEME;
  } catch (e) {
    // storage blocked (private mode, disabled cookies): keep the default
    return DEFAULT_THEME;
  }
}

// Put the theme on <html> and tell the UA (form controls, native scrollbars,
// selection colour) which scheme to render with.
function apply(t) {
  const el = document.documentElement;
  el.setAttribute("data-theme", t);
  el.style.colorScheme = t;
}

// Read the stored choice and apply it. Call once at startup (the auto-init
// below covers classic-script consumers; app runtimes call this directly
// with their own key). Returns the active theme.
export function init(opts) {
  if (opts && opts.key) storageKey = opts.key;
  if (typeof document !== "undefined") {
    current = readStored();
    apply(current);
  }
  return current;
}

export function getTheme() {
  return current;
}

export function setTheme(t) {
  if (t !== "dark" && t !== "light") return;
  if (t === current) return;
  current = t;
  if (storageKey) {
    try {
      localStorage.setItem(storageKey, t);
    } catch (e) {
      // storage blocked: the switch still applies for this page
    }
  }
  apply(t);
  for (const l of listeners) l(t);
}

export function toggleTheme() {
  setTheme(current === "dark" ? "light" : "dark");
}

// Notify on every toggle (canvas charts repaint their colours from the CSS
// variables, which canvas alone cannot follow). Returns the unsubscribe fn.
export function subscribe(listener) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

// Auto-init for classic-script consumers: the key from <html data-theme-key>.
// Consumers that manage the key themselves (React hooks, app runtimes) call
// init({key}) directly and ignore this.
if (typeof document !== "undefined") {
  const attrKey = document.documentElement.getAttribute("data-theme-key");
  if (attrKey) init({ key: attrKey });
}

if (typeof window !== "undefined") {
  window.Theme = {
    init: init,
    get: getTheme,
    set: setTheme,
    toggle: toggleTheme,
    subscribe: subscribe,
  };
}
