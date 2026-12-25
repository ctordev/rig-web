// Central login gate — the promise model behind the 401 machinery in
// client.ts. Every ApiError(401) parks here until the global login flow
// finishes: all in-flight waiters share ONE promise (the modal opens once,
// every parked request waits for the same outcome), and after a successful
// login the failed request retries exactly once — the retry flag itself
// lives in client.ts, this module only coordinates the wait.
//
// Leaf module: no React, no DOM, no i18n — the node tests bundle it with
// client.ts through one fixture entry.

export interface LoginOutcome {
  /** true: the user signed in, parked requests may retry their call */
  ok: boolean;
  /** reason when ok is false (cancel, flow failure) — display-only */
  error?: string;
}

/** The global login flow: opens the login modal and settles when it does.
 *  `hint` carries a warning for the modal (a failed pair-code exchange). */
export type LoginFlow = (hint?: string | null) => Promise<LoginOutcome>;

let flow: LoginFlow | null = null;
let pending: Promise<LoginOutcome> | null = null;

/** Install the global login flow (the app does this once at mount and
 *  passes null on unmount). Installing over a running flow does not cancel
 *  it: waiters keep the promise they parked on. */
export function setLoginFlow(fn: LoginFlow | null): void {
  flow = fn;
  if (fn === null) pending = null;
}

/** True when a login flow is installed (the app shell is mounted): without
 *  one a 401 propagates untouched — the machinery stays inert in tests and
 *  before the first mount. */
export function hasLoginFlow(): boolean {
  return flow !== null;
}

/** Park on the current login flow. Every caller that arrives while one is
 *  in flight gets the SAME promise (the promise model: all waiters await
 *  the login outcome). With no flow installed the call resolves ok:false
 *  at once, and the caller propagates the original 401. */
export function awaitLogin(): Promise<LoginOutcome> {
  if (flow === null) return Promise.resolve({ ok: false });
  if (pending === null) {
    const run = flow;
    const settled: Promise<LoginOutcome> = (async () => {
      try {
        const outcome = await run();
        // a flow that misbehaves (throws, resolves nothing) reads as a
        // cancel: the parked requests propagate their 401
        return outcome !== null && typeof outcome.ok === "boolean"
          ? outcome
          : { ok: false };
      } catch (e) {
        return { ok: false, error: e instanceof Error ? e.message : String(e) };
      }
    })();
    pending = settled;
    // Clear the slot as soon as it settles so the NEXT 401 opens a fresh
    // flow instead of replaying the finished one. The cleanup reaction is
    // registered before any waiter resumes (waiters park on `settled`
    // after this line runs), so a resumed waiter never sees a stale slot.
    void settled.then(() => {
      if (pending === settled) pending = null;
    });
  }
  return pending;
}
