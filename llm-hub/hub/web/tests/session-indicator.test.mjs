// The TopBar session indicator (owner follow-up directive 2026-12-31,
// AUTH-CLIENT addendum): a dead web session must be discoverable from
// every page, not only by stumbling into the settings. The pure half is
// api/sessionState.ts — the state machine (flag absent/present x probe
// verdict 200/401/other) and the remembered-login flag rules (set on a
// successful login, cleared on a successful logout; a 401 probe never
// clears it). Test names stay ASCII (the node 18.13 TAP lexer breaks on
// non-ASCII).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

const session = await loadTs("../src/api/sessionState.ts");
test.after(session.cleanup);
const {
  ApiError,
  SESSION_FLAG_KEY,
  forgetLogin,
  initialSessionState,
  isLoginRemembered,
  probeVerdict,
  rememberLogin,
  sessionStateOf,
} = session.mod;

/** install a fake window.localStorage for the flag helpers */
function installStorage(t) {
  const store = new Map();
  const had = Object.prototype.hasOwnProperty.call(globalThis, "window");
  const prev = globalThis.window;
  globalThis.window = {
    localStorage: {
      getItem: (k) => (store.has(k) ? store.get(k) : null),
      setItem: (k, v) => store.set(k, String(v)),
      removeItem: (k) => store.delete(k),
    },
  };
  t.after(() => {
    if (had) globalThis.window = prev;
    else delete globalThis.window;
  });
  return store;
}

// --- the state machine ----------------------------------------------------

test("the flag absent means anonymous on every verdict", () => {
  assert.equal(initialSessionState(false), "anonymous");
  for (const verdict of [null, "ok", "unauthorized", "other"]) {
    assert.equal(sessionStateOf(false, verdict, "alive"), "anonymous");
    assert.equal(sessionStateOf(false, verdict, "dead"), "anonymous");
  }
});

test("the remembered flag starts alive and flips only on a 401 verdict", () => {
  // state (b): remembered + accepted — nothing rendered
  assert.equal(initialSessionState(true), "alive");
  // no probe result yet: the initial state stands
  assert.equal(sessionStateOf(true, null, "alive"), "alive");
  // 200 keeps it alive, also from dead (a later good probe heals it)
  assert.equal(sessionStateOf(true, "ok", "alive"), "alive");
  assert.equal(sessionStateOf(true, "ok", "dead"), "alive");
  // state (c): 401 flips to dead — the amber pill
  assert.equal(sessionStateOf(true, "unauthorized", "alive"), "dead");
  assert.equal(sessionStateOf(true, "unauthorized", "dead"), "dead");
});

test("a network failure or 5xx verdict keeps the last known state", () => {
  // "other" is NOT an auth verdict: neither direction moves
  assert.equal(sessionStateOf(true, "other", "alive"), "alive");
  assert.equal(sessionStateOf(true, "other", "dead"), "dead");
});

test("probeVerdict maps the probe outcome", () => {
  assert.equal(probeVerdict(null), "ok");
  assert.equal(probeVerdict(undefined), "ok");
  // the client throws ApiError for both auth forms
  assert.equal(probeVerdict(new ApiError(401, "unauthorized", "нет сессии")), "unauthorized");
  assert.equal(probeVerdict(new ApiError(400, "unauthorized", "нет сессии")), "unauthorized");
  // everything else is "other": network, 5xx, rate limit, plain errors
  assert.equal(probeVerdict(new ApiError(0, "", "Сетевая ошибка")), "other");
  assert.equal(probeVerdict(new ApiError(500, "", "упала")), "other");
  assert.equal(probeVerdict(new ApiError(429, "rate_limited", "slow down")), "other");
  assert.equal(probeVerdict(new Error("сетевая")), "other");
});

// --- the remembered-login flag rules --------------------------------------

test("the remembered-login flag is set on login and cleared on logout", (t) => {
  const store = installStorage(t);
  assert.equal(isLoginRemembered(), false);
  rememberLogin();
  assert.equal(store.has(SESSION_FLAG_KEY), true);
  // the flag carries a timestamp; only its presence matters
  assert.match(store.get(SESSION_FLAG_KEY), /^[0-9]+$/);
  assert.equal(isLoginRemembered(), true);
  forgetLogin();
  assert.equal(store.has(SESSION_FLAG_KEY), false);
  assert.equal(isLoginRemembered(), false);
});

test("a 401 probe does NOT clear the remembered flag", (t) => {
  // the pill stays until the visitor logs in again or out: only
  // rememberLogin/forgetLogin touch the flag, never the verdict
  installStorage(t);
  rememberLogin();
  assert.equal(probeVerdict(new ApiError(401, "unauthorized", "нет сессии")), "unauthorized");
  assert.equal(isLoginRemembered(), true);
  assert.equal(sessionStateOf(true, probeVerdict(null), "alive"), "alive");
});

// --- the source pins of the wiring ----------------------------------------

test("TopBar probes the settings read with skipAuthGate and never toasts the probe", () => {
  const src = readFileSync(new URL("../src/components/TopBar.tsx", import.meta.url), "utf8");
  // the probe read itself
  assert.match(src, /getSettings\(\{\s*skipAuthGate:\s*true\s*\}\)/);
  // the cadence: mount + every 60 s + visibilitychange->visible
  assert.match(src, /PROBE_INTERVAL_MS = 60_000/);
  assert.match(src, /setInterval\(probe, PROBE_INTERVAL_MS\)/);
  assert.match(src, /visibilitychange/);
  assert.match(src, /visibilityState === "visible"/);
  // cleanup on unmount: the interval and the listener both go away
  assert.match(src, /clearInterval\(timer\)/);
  assert.match(src, /removeEventListener\("visibilitychange", onVisibility\)/);
  // the probe itself never toasts (the logout button keeps its own toast)
  const probeBlock = src.match(/const probe = \(\) => \{[\s\S]*?\n    \};/);
  assert.ok(probeBlock, "the probe block not found");
  assert.match(probeBlock[0], /getSettings\(\{\s*skipAuthGate:\s*true\s*\}\)/);
  assert.doesNotMatch(probeBlock[0], /toastErr/);
});

test("the dead-session pill names the state and links to the login view", () => {
  const src = readFileSync(new URL("../src/components/TopBar.tsx", import.meta.url), "utf8");
  assert.match(src, /Сессия истекла — войти/);
  assert.match(src, /linkProps\("\/login"\)/);
  // state (a)/(b)/(d) render nothing extra: the pill only for "dead"
  assert.match(src, /session === "dead"/);
  // the login page itself stays quiet (LoginView names the session there)
  assert.match(src, /onLoginPage/);
});

test("login records the flag and logout clears it", () => {
  const login = readFileSync(new URL("../src/views/LoginView.tsx", import.meta.url), "utf8");
  assert.match(login, /rememberLogin\(\)/);
  const topbar = readFileSync(new URL("../src/components/TopBar.tsx", import.meta.url), "utf8");
  assert.match(topbar, /forgetLogin\(\)/);
  // the logout flow clears the flag BEFORE the navigation
  const logoutBlock = topbar.match(/logout\(\)[\s\S]*?\.finally/);
  assert.ok(logoutBlock, "the logout flow not found");
  assert.match(logoutBlock[0], /forgetLogin\(\);\s*\n\s*navigate\("\/login"\)/);
});
