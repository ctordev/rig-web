// pollState.ts — the pure failure decision of the PUBLIC views' polling
// loops (owner directive 2026-12-31, AUTH-CLIENT batch).
//
// The public pages (dashboard, state, stats) keep polling the hub while the
// owner just clicks around the tabs. The old amplifier: every failed poll
// toasted the raw B.20 envelope, so while the auth-throttle window was
// armed the dashboard spammed red toasts at the visitor. The rule for
// every read of a public view now:
//
//   - the read opts out of the central auth gate (RequestOptions.
//     skipAuthGate) — a public page never ejects the visitor to /login;
//   - a failure switches on a quiet inline banner (components/ConnBanner)
//     and nothing else: no toast, no gate;
//   - the first success switches the banner off; the reconnect/retry
//     cadence stays as it is, silent.
//
// The decision lives here as a pure function (NOT in logic.ts — outside
// this batch's write set) so the node tests pin the contract without React.

/** The three reactions of a public-view poll to one read result. */
export interface PollDecision {
  /** show the inline connection banner at the top of the view */
  banner: boolean;
  /** push an error toast (never for a public-view poll) */
  toast: boolean;
  /** fire the central auth gate (never for a public-view poll) */
  gate: boolean;
}

/** The decision for ONE public-view poll result: `err` null/undefined is
 *  the success case (banner off), anything else is a failure (banner on,
 *  toast off, gate off). The auth-specific degradation of an optional
 *  admin section (the StatsView toolcall hint) is decided by the view
 *  BEFORE this decision applies — it is a section state, not a connection
 *  failure, and it never toasts or gates either. */
export function publicPollDecision(err: unknown): PollDecision {
  if (err === null || err === undefined) {
    return { banner: false, toast: false, gate: false };
  }
  return { banner: true, toast: false, gate: false };
}
