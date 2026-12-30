// qrSpoiler helper tests (2026-12-30 «QR spoilers + auto-regeneration»):
// the PURE core of the change, pinned without a DOM — the scheduler table
// for both code TTLs (provision 600 s / pair 60 s, with the lead windows
// and the expiry boundaries), the accordion reducer (default closed, one
// open per group: opening a sibling closes it) and the regeneration
// endpoint mapping per QR kind (provision → reveal, pair → pair-url — the
// EXISTING session-protected endpoints, no server change). No DOM, no
// React rendering: the pure functions run through the real source via
// loadTs (the clipboard.test.mjs pattern); the hooks and the QrSpoiler
// component are glue over these pinned functions.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/components/qrSpoiler.tsx");
after(() => cleanup());

const {
  CODE_TTL_S,
  REGEN_LEAD_S,
  codeState,
  needsRegeneration,
  regenEndpoint,
  accordionReducer,
} = mod;

const S = 1000; // seconds → ms
const BASE = 1_700_000_000_000; // an arbitrary issue epoch, ms

test("the TTL/lead constants match the server contract", () => {
  // the provision code lives 10 min, the pair code 60 s (server docstrings);
  // the visible-surface lead: provision 30 s, pair 10 s (spec S2)
  assert.equal(CODE_TTL_S.provision, 600);
  assert.equal(CODE_TTL_S.pair, 60);
  assert.equal(REGEN_LEAD_S.provision, 30);
  assert.equal(REGEN_LEAD_S.pair, 10);
});

test("provision scheduler table: fresh / due / stale (TTL 600 s, lead 30 s)", () => {
  // well inside the window
  assert.equal(codeState(BASE, BASE + 0 * S, "provision"), "fresh");
  assert.equal(codeState(BASE, BASE + 300 * S, "provision"), "fresh");
  // one second before the lead window: still fresh
  assert.equal(codeState(BASE, BASE + 569 * S, "provision"), "fresh");
  // the lead boundary (ttl - lead = 570 s): due — a visible surface refetches
  assert.equal(codeState(BASE, BASE + 570 * S, "provision"), "due");
  assert.equal(codeState(BASE, BASE + 599 * S, "provision"), "due");
  // the expiry boundary: stale — an opened surface refetches before showing
  assert.equal(codeState(BASE, BASE + 600 * S, "provision"), "stale");
  assert.equal(codeState(BASE, BASE + 900 * S, "provision"), "stale");
});

test("pair scheduler table: fresh / due / stale (TTL 60 s, lead 10 s)", () => {
  assert.equal(codeState(BASE, BASE + 0 * S, "pair"), "fresh");
  assert.equal(codeState(BASE, BASE + 49 * S, "pair"), "fresh");
  // the lead boundary (ttl - lead = 50 s): due
  assert.equal(codeState(BASE, BASE + 50 * S, "pair"), "due");
  assert.equal(codeState(BASE, BASE + 59 * S, "pair"), "due");
  // the expiry boundary: stale
  assert.equal(codeState(BASE, BASE + 60 * S, "pair"), "stale");
  assert.equal(codeState(BASE, BASE + 120 * S, "pair"), "stale");
});

test("no issue epoch yet reads fresh (the loading placeholder never regenerates)", () => {
  // issuedAt null: no code has been issued (loading/error) — the initial
  // load flow owns that code, the scheduler stays quiet however old «now» is
  assert.equal(codeState(null, BASE + 999_999 * S, "provision"), "fresh");
  assert.equal(codeState(null, BASE + 999_999 * S, "pair"), "fresh");
});

test("needsRegeneration: only visible due/stale surfaces refetch", () => {
  // a visible due or stale surface re-mints …
  assert.equal(needsRegeneration("due", true), true);
  assert.equal(needsRegeneration("stale", true), true);
  // … a fresh one never does …
  assert.equal(needsRegeneration("fresh", true), false);
  // … and a CLOSED surface never burns a request («opened while stale»
  // falls out of this: opening flips visible, the stale epoch refetches)
  assert.equal(needsRegeneration("due", false), false);
  assert.equal(needsRegeneration("stale", false), false);
});

test("accordion reducer: default closed, opening one closes the sibling", () => {
  // the default state: every spoiler closed
  let open = null;
  assert.equal(open, null);
  // opening one slot opens exactly it
  open = accordionReducer(open, { type: "open", id: "lan" });
  assert.equal(open, "lan");
  // opening the sibling REPLACES it — at most one QR per group, ever
  open = accordionReducer(open, { type: "open", id: "hub" });
  assert.equal(open, "hub");
  // toggling the open slot closes it (back to the default closed state)
  open = accordionReducer(open, { type: "toggle", id: "hub" });
  assert.equal(open, null);
  // toggling a closed slot opens it
  open = accordionReducer(open, { type: "toggle", id: "lan" });
  assert.equal(open, "lan");
  // an explicit close drops everything (the done button resets the group)
  open = accordionReducer(open, { type: "close" });
  assert.equal(open, null);
  // closing an already-closed group is a no-op
  assert.equal(accordionReducer(null, { type: "close" }), null);
});

test("regen endpoint mapping per QR kind: provision -> reveal, pair -> pair-url", () => {
  // the EXISTING session-protected endpoints (server/app.py): the mapping
  // the components reach through revealToken()/issuePairUrl()
  assert.equal(
    regenEndpoint("provision", "tok-1"),
    "/api/auth/tokens/tok-1/reveal",
  );
  assert.equal(regenEndpoint("pair", "tok-1"), "/api/auth/tokens/tok-1/pair-url");
  // the id is URL-encoded exactly like the api helpers do
  assert.equal(
    regenEndpoint("provision", "a/b c"),
    "/api/auth/tokens/a%2Fb%20c/reveal",
  );
  assert.equal(
    regenEndpoint("pair", "a/b c"),
    "/api/auth/tokens/a%2Fb%20c/pair-url",
  );
});
