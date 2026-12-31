// sessionState.ts — the session-state machine behind the TopBar indicator
// (owner follow-up directive 2026-12-31, AUTH-CLIENT addendum): a dead web
// session must be discoverable from EVERY page, not only by stumbling into
// the settings. The pure half lives here (no React) so the node tests pin
// the contract; TopBar.tsx carries the probe hook and the pill.
//
// The three states:
//   anonymous — no remembered login in this browser: nothing rendered (the
//               dashboard is public — do not nag);
//   alive     — the browser remembers a login and the server still accepts
//               the session: nothing rendered;
//   dead      — the browser remembers a login but the server rejects it
//               (401): the amber «Сессия истекла — войти» pill links to
//               /login.
//
// The remembered-login flag is one localStorage key (a timestamp written on
// a successful POST /api/login, removed on a successful logout). A 401
// probe NEVER clears the flag: the pill stays until the visitor logs in
// again or out.
//
// The probe (GET /api/settings with skipAuthGate) runs while the flag is
// set: on mount, every 60 s and on visibilitychange->visible. It is
// throttle-safe ONLY because the parallel AUTH-SERVER change makes a
// credential-less admin GET answer 401 WITHOUT feeding the auth throttle —
// both halves ship in the same deploy. The probe never toasts and never
// fires the central auth gate (skipAuthGate covers it).

import { isUnauthorizedError } from "./client";

// Re-exported so consumers (and the node tests, which bundle this module
// separately from client.ts — the instanceof identity must stay one) can
// build the auth-envelope errors the verdict helper recognizes.
export { ApiError, isUnauthorizedError } from "./client";

/** the localStorage key of the remembered-login flag */
export const SESSION_FLAG_KEY = "hub-web-logged-in";

export type SessionState = "anonymous" | "alive" | "dead";

/** the verdict of one probe attempt: "ok" (a 200), "unauthorized" (the 401
 *  or the 400 unauthorized envelope), "other" (network, 5xx — NOT an auth
 *  verdict) */
export type ProbeVerdict = "ok" | "unauthorized" | "other";

/** The initial state from the remembered-login flag: a remembered login
 *  starts optimistic ("alive" — nothing rendered) and flips to "dead" only
 *  on an actual 401 verdict. */
export function initialSessionState(remembered: boolean): SessionState {
  return remembered ? "alive" : "anonymous";
}

/** The state machine (pure): the remembered-login flag decides between
 *  anonymous and the probe-driven alive/dead; `prev` carries the last known
 *  state so the "other" verdict and the no-result-yet case keep it
 *  unchanged. */
export function sessionStateOf(
  remembered: boolean,
  verdict: ProbeVerdict | null,
  prev: SessionState,
): SessionState {
  if (!remembered) return "anonymous";
  if (verdict === null) return prev;
  if (verdict === "ok") return "alive";
  if (verdict === "unauthorized") return "dead";
  return prev; // "other": a network failure or 5xx is not an auth verdict
}

/** Map one probe outcome to a verdict: a resolved read is "ok"; a thrown
 *  value is "unauthorized" for the auth envelope (isUnauthorizedError: any
 *  401 + the 400 unauthorized envelope) and "other" for everything else. */
export function probeVerdict(err: unknown): ProbeVerdict {
  if (err === null || err === undefined) return "ok";
  return isUnauthorizedError(err) ? "unauthorized" : "other";
}

// The flag helpers resolve window/localStorage at CALL time so a node test
// can install a fake before the first call; a blocked storage (private
// mode) degrades to "anonymous" — the indicator just stays silent.

/** whether this browser remembers a login (the flag carries a timestamp;
 *  only its presence matters) */
export function isLoginRemembered(): boolean {
  try {
    return window.localStorage.getItem(SESSION_FLAG_KEY) !== null;
  } catch {
    return false;
  }
}

/** record a successful login: the flag gets the current timestamp */
export function rememberLogin(): void {
  try {
    window.localStorage.setItem(SESSION_FLAG_KEY, String(Date.now()));
  } catch {
    /* storage blocked: the indicator stays silent */
  }
}

/** forget the login (a successful logout): the flag goes away */
export function forgetLogin(): void {
  try {
    window.localStorage.removeItem(SESSION_FLAG_KEY);
  } catch {
    /* nothing to clear */
  }
}
