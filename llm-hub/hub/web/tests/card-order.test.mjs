// The card-order reducer tests (owner directive 2026-12-31, the «плашки
// скачут» fix): ring-buffer ordering — the cards move ONLY on activation
// transitions, never on data ticks. The core pin: repeated SSE ticks with
// unchanged activity states produce the IDENTICAL order. ASCII test names
// only — the node 18.13 TAP lexer breaks on non-ASCII names.
import test from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/cardOrder.ts");
test.after(cleanup);
const {
  CARD_ACTIVE_HYSTERESIS_S,
  applyCardOrderPoint,
  cardOrderSeedTs,
  initCardOrder,
  orderModelsByCardOrder,
} = mod;

const T0 = 1000; // the synthetic wire ts of the initial snapshot

/** an inventory row (ModelStatus) for the init tests */
function row(id, status = "up", inflight = 0, activeSessions = 0, tokSAgg = 0) {
  return { id, gateway: "gateway-a", status, inflight, active_sessions: activeSessions, tok_s_agg: tokSAgg };
}

/** a point row (PointModel): the reducer's activity test reads inflight/tok_s_agg */
function pt(id, inflight = 0, tokSAgg = 0, activeSessions = 0) {
  return { id, inflight, active_sessions: activeSessions, tok_s_agg: tokSAgg };
}

// ---------------------------------------------------------------- init

test("init: the first load keeps the existing active-first arrangement and seeds the hysteresis grace", () => {
  const s = initCardOrder(
    [row("idle-up"), row("busy-down", "down", 3), row("idle-degraded", "degraded"), row("rate-up", "up", 0, 0, 5)],
    T0,
  );
  // orderModelCards tiers: busy first (inflight), then up (inventory order),
  // then degraded — exactly the arrangement the dashboard had before
  assert.deepEqual(s.order, ["busy-down", "idle-up", "rate-up", "idle-degraded"]);
  // the hysteresis seed uses the reducer activity test (inflight OR rate):
  // both busy models get the grace window, the idle ones stay inactive
  assert.deepEqual(s.activeBlock, ["busy-down", "rate-up"]);
  assert.equal(s.lastActiveTS["busy-down"], T0);
  assert.equal(s.lastActiveTS["rate-up"], T0);
  assert.equal(s.lastActiveTS["idle-up"], undefined);
});

test("init: nothing busy keeps the base status-rank order and an empty block", () => {
  const s = initCardOrder([row("a"), row("b", "degraded"), row("c", "down")], T0);
  assert.deepEqual(s.order, ["a", "b", "c"]); // up, degraded, rest
  assert.deepEqual(s.activeBlock, []);
  assert.deepEqual(s.lastActiveTS, {});
});

// ------------------------------------------------- the core stability pin

test("core pin: repeated ticks with unchanged activity keep the IDENTICAL order", () => {
  let s = initCardOrder([row("a"), row("b"), row("c")], T0);
  s = applyCardOrderPoint(s, [pt("a"), pt("b", 1), pt("c")], T0 + 1);
  assert.deepEqual(s.order, ["b", "a", "c"]); // one visible promotion
  const settled = s.order;
  // 20 consecutive ticks, activity unchanged: b keeps inflight, a/c idle
  for (let t = T0 + 2; t <= T0 + 21; t++) {
    s = applyCardOrderPoint(s, [pt("a"), pt("b", 1), pt("c")], t);
    assert.equal(s.order, settled); // the SAME array by reference, not just equal content
    assert.deepEqual(s.order, ["b", "a", "c"]);
  }
  assert.equal(s.lastActiveTS.b, T0 + 21); // the hysteresis clock keeps moving
});

test("core pin: silent ticks inside the window keep the IDENTICAL order", () => {
  let s = initCardOrder([row("a"), row("b"), row("c")], T0);
  s = applyCardOrderPoint(s, [pt("a"), pt("b", 1), pt("c")], T0 + 1);
  const settled = s.order;
  // every model quiet (the between-turns pause) but within the window
  for (let t = T0 + 2; t <= T0 + 31; t++) {
    s = applyCardOrderPoint(s, [pt("a"), pt("b"), pt("c")], t);
    assert.equal(s.order, settled);
  }
});

test("flicker inside the hysteresis window causes NO moves", () => {
  let s = initCardOrder([row("m1"), row("m2"), row("m3")], T0);
  s = applyCardOrderPoint(s, [pt("m3", 1), pt("m1"), pt("m2")], T0 + 1);
  const settled = s.order; // m3 promoted to the top
  assert.deepEqual(settled, ["m3", "m1", "m2"]);
  // the turn ends: zero-rate ticks ...
  s = applyCardOrderPoint(s, [pt("m3"), pt("m1"), pt("m2")], T0 + 2);
  assert.equal(s.order, settled);
  s = applyCardOrderPoint(s, [pt("m3"), pt("m1"), pt("m2")], T0 + 3);
  assert.equal(s.order, settled);
  // ... the next turn starts within the window: still NO move (the old
  // per-tick sort dropped m3 to the bottom on every zero tick)
  s = applyCardOrderPoint(s, [pt("m3", 2), pt("m1"), pt("m2")], T0 + 4);
  assert.equal(s.order, settled);
  assert.ok(s.activeBlock.includes("m3")); // m3 never left the active block
  // a quiet gap of exactly the window length since the LAST activity (T0+4)
  // still holds: delta == N is inclusive
  s = applyCardOrderPoint(s, [pt("m3"), pt("m1"), pt("m2")], T0 + 4 + CARD_ACTIVE_HYSTERESIS_S);
  assert.ok(s.activeBlock.includes("m3"));
  s = applyCardOrderPoint(s, [pt("m3", 1), pt("m1"), pt("m2")], T0 + 4 + CARD_ACTIVE_HYSTERESIS_S);
  assert.equal(s.order, settled);
});

test("hysteresis boundary: active within N seconds, expired after, order never moved", () => {
  let s = initCardOrder([row("a"), row("b")], T0);
  s = applyCardOrderPoint(s, [pt("a", 1), pt("b")], T0);
  const settled = s.order;
  s = applyCardOrderPoint(s, [pt("a"), pt("b")], T0 + CARD_ACTIVE_HYSTERESIS_S); // delta == N
  assert.ok(s.activeBlock.includes("a")); // the window is inclusive
  s = applyCardOrderPoint(s, [pt("a"), pt("b")], T0 + CARD_ACTIVE_HYSTERESIS_S + 1); // delta == N+1
  assert.ok(!s.activeBlock.includes("a")); // expired
  assert.equal(s.order, settled); // ...and the expiry moved nothing
});

// ----------------------------------------------------------- promotions

test("promotion with no active card goes to the very top", () => {
  let s = initCardOrder([row("m1"), row("m2"), row("m3")], T0);
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2"), pt("m3", 1)], T0 + 1);
  assert.deepEqual(s.order, ["m3", "m1", "m2"]); // the top, not the inventory slot
});

test("promotion inserts AFTER the existing active block, never in its place", () => {
  let s = initCardOrder([row("m1"), row("m2"), row("m3"), row("m4")], T0);
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2"), pt("m3"), pt("m4", 1)], T0 + 1);
  assert.deepEqual(s.order, ["m4", "m1", "m2", "m3"]); // no actives: m4 to the top
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2", 1), pt("m3"), pt("m4")], T0 + 2);
  assert.deepEqual(s.order, ["m4", "m2", "m1", "m3"]); // m2 queues behind m4 («после нее»)
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2"), pt("m3", 1), pt("m4")], T0 + 3);
  assert.deepEqual(s.order, ["m4", "m2", "m3", "m1"]); // m3 queues behind the block [m4, m2]
});

test("consecutive activations queue FIFO behind the first active", () => {
  let s = initCardOrder([row("m1"), row("m2"), row("m3"), row("m4")], T0);
  // m4 activates first and keeps working (inflight stays 1)
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2"), pt("m3"), pt("m4", 1)], T0 + 1);
  assert.deepEqual(s.order, ["m4", "m1", "m2", "m3"]);
  // m3 activates second: behind m4, the first activated holds the top
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2"), pt("m3", 1), pt("m4", 1)], T0 + 2);
  assert.deepEqual(s.order, ["m4", "m3", "m1", "m2"]);
  // m2 activates third: the queue keeps the activation order (FIFO)
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2", 1), pt("m3", 1), pt("m4", 1)], T0 + 3);
  assert.deepEqual(s.order, ["m4", "m3", "m2", "m1"]);
  assert.deepEqual(s.activeBlock, ["m4", "m3", "m2"]);
});

// -------------------------------------------------------- deactivations

test("deactivation moves NOTHING: the expired card stays exactly where it is", () => {
  let s = initCardOrder([row("m1"), row("m2"), row("m3")], T0);
  s = applyCardOrderPoint(s, [pt("m1", 1), pt("m2"), pt("m3")], T0 + 1);
  const settled = s.order;
  // m1 goes quiet for longer than the window: it leaves the block material,
  // the order does not budge (owner: «не надо ее обратно в конец смещать»)
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2"), pt("m3")], T0 + 1 + CARD_ACTIVE_HYSTERESIS_S + 1);
  assert.equal(s.order, settled);
  assert.ok(!s.activeBlock.includes("m1"));
});

test("expiry then another promotion re-establishes active-first, untouched cards keep relative order", () => {
  let s = initCardOrder([row("m1"), row("m2"), row("m3"), row("m4")], T0);
  s = applyCardOrderPoint(s, [pt("m1", 1), pt("m2"), pt("m3"), pt("m4")], T0 + 1);
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2", 1), pt("m3"), pt("m4")], T0 + 2);
  assert.deepEqual(s.order, ["m1", "m2", "m3", "m4"]); // block [m1, m2] already on top
  // m1 expires while m2 keeps working — the expiry alone moves nothing
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2", 1), pt("m3"), pt("m4")], T0 + 40);
  assert.deepEqual(s.order, ["m1", "m2", "m3", "m4"]);
  assert.ok(!s.activeBlock.includes("m1"));
  // m4 promotes: the active block [m2, m4] goes first; the expired m1 and the
  // untouched m3 keep THEIR relative order behind it (the invariant returns
  // as a side effect of the insertion, never as a re-sort)
  s = applyCardOrderPoint(s, [pt("m1"), pt("m2"), pt("m3"), pt("m4", 1)], T0 + 41);
  assert.deepEqual(s.order, ["m2", "m4", "m1", "m3"]);
});

test("settled promotions keep the active-first invariant: no active card behind an inactive one", () => {
  let s = initCardOrder([row("a"), row("b"), row("c"), row("d")], T0);
  s = applyCardOrderPoint(s, [pt("a", 1), pt("b"), pt("c"), pt("d")], T0 + 1);
  s = applyCardOrderPoint(s, [pt("a"), pt("b", 1), pt("c"), pt("d")], T0 + 2);
  // both expire after a long silence ...
  s = applyCardOrderPoint(s, [pt("a"), pt("b"), pt("c"), pt("d")], T0 + 40);
  // ... then c and d activate in sequence
  s = applyCardOrderPoint(s, [pt("a"), pt("b"), pt("c", 1), pt("d")], T0 + 41);
  s = applyCardOrderPoint(s, [pt("a"), pt("b"), pt("c"), pt("d", 1)], T0 + 42);
  // the settled state: every active card ahead of every inactive one
  const firstInactive = Math.min(s.order.indexOf("a"), s.order.indexOf("b"));
  const lastActive = Math.max(s.order.indexOf("c"), s.order.indexOf("d"));
  assert.ok(lastActive < firstInactive, `actives must sit ahead of the inactives: ${s.order}`);
  assert.deepEqual(s.order, ["c", "d", "a", "b"]);
});

// ------------------------------------------------------- inventory drift

test("new inventory ids: an inactive newcomer joins the tail, an active one the block", () => {
  let s = initCardOrder([row("a"), row("b")], T0);
  s = applyCardOrderPoint(s, [pt("a"), pt("b"), pt("x")], T0 + 1);
  assert.deepEqual(s.order, ["a", "b", "x"]); // inactive newcomer: the tail
  s = applyCardOrderPoint(s, [pt("a"), pt("b"), pt("x"), pt("y", 1)], T0 + 2);
  assert.deepEqual(s.order, ["y", "a", "b", "x"]); // active newcomer: the block (the top here)
  assert.deepEqual(s.activeBlock, ["y"]);
});

test("the reducer is pure: the input state is never mutated", () => {
  const s0 = initCardOrder([row("a"), row("b"), row("c")], T0);
  const snapshot = JSON.parse(JSON.stringify(s0));
  const s1 = applyCardOrderPoint(s0, [pt("a"), pt("b", 1), pt("c")], T0 + 1); // a transition
  assert.notEqual(s1, s0);
  assert.deepEqual(s0, snapshot); // the input keeps every field untouched
  assert.deepEqual(s1.order, ["b", "a", "c"]);
});

// ---------------------------------------------------------- view helpers

test("cardOrderSeedTs: the hub clock when parseable, the client clock otherwise", () => {
  const iso = "2026-12-31T12:00:00Z";
  assert.equal(cardOrderSeedTs(iso), Math.floor(Date.parse(iso) / 1000));
  const now = Math.floor(Date.now() / 1000);
  for (const bad of [undefined, "", "garbage"]) {
    const ts = cardOrderSeedTs(bad);
    assert.ok(Math.abs(ts - now) <= 5, `fallback seed ${ts} vs now ${now}`);
  }
});

test("orderModelsByCardOrder: rows follow the explicit order, unknown ids keep inventory order at the tail", () => {
  let s = initCardOrder([row("a"), row("b"), row("c")], T0);
  s = applyCardOrderPoint(s, [pt("a"), pt("b", 1), pt("c")], T0 + 1); // order [b, a, c]
  const rows = [row("c"), row("d"), row("a"), row("b")]; // inventory order + unknown d
  const out = orderModelsByCardOrder(rows, s);
  assert.deepEqual(out.map((m) => m.id), ["b", "a", "c", "d"]);
  // a null state (the snapshot has not loaded) falls back to the initial arrangement
  const fallback = orderModelsByCardOrder([row("idle"), row("busy", "up", 1)], null);
  assert.deepEqual(fallback.map((m) => m.id), ["busy", "idle"]);
});
