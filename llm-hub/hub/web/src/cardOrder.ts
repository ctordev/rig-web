// Transition-driven model-card order (owner directive 2026-12-31, the
// «плашки скачут» complaint): the dashboard cards must NOT be re-sorted on
// every SSE tick — the raw inflight/rate numbers flicker between requests
// (a pause between turns reads as inactive, the next request flips it back),
// so a per-tick sort makes the cards jump. The order here is an explicit
// array of model ids that mutates ONLY on activation transitions and on the
// initial population — ring-buffer semantics («активные вперед, неактивные
// сами уйдут назад»): fresh actives queue up front behind the already-active
// ones, inactive cards never get pushed back by their own deactivation.
//
// Pure helpers only (no React, no DOM): the node:test suite exercises the
// real source through tests/card-order.test.mjs.

import type { ModelStatus, PointModel } from "./api/types";
import { orderModelCards } from "./logic";

/** The hysteresis window (seconds): a model counts as active while it had
 *  activity (inflight > 0 OR tokens/rate > 0 in a point) within the last N
 *  seconds. A flicker to zero inside the window does NOT change the active
 *  state; only a gap longer than N expires it. Exported for the tests. */
export const CARD_ACTIVE_HYSTERESIS_S = 30;

/** One activity signal of a point row: the activity test of the reducer
 *  (inflight > 0 OR rate > 0). active_sessions is deliberately NOT part of
 *  it — the owner directive defines the hysteresis activity on inflight /
 *  tokens alone (the session count lingers between turns). */
function hasActivity(m: PointModel): boolean {
  return m.inflight > 0 || m.tok_s_agg > 0;
}

/** The card-order state the dashboard keeps between ticks:
 *  - `order` — the explicit display order of the model ids; mutates ONLY on
 *    activation transitions and initial population (the «не перемешивать»
 *    pin: repeated ticks with unchanged activity states return the SAME
 *    order array, by reference);
 *  - `lastActiveTS` — per model id, the wire ts (unix seconds) of the last
 *    observed activity; the hysteresis clock;
 *  - `activeBlock` — the currently-active model ids in ACTIVATION order
 *    (FIFO: the first activated holds the block top, fresh ones queue behind
 *    it — «не на ее место, а после нее»). Expiry removes an id from here
 *    WITHOUT touching `order`; a promotion appends to it. */
export interface CardOrderState {
  order: string[];
  lastActiveTS: Record<string, number>;
  activeBlock: string[];
}

/** The seed timestamp of the initial arrangement: the hub clock from
 *  StatusResponse.server_time (RFC3339) when parseable, the client clock
 *  otherwise — the hysteresis window compares against the point ts (hub
 *  clock), so the hub clock is the preferred source. */
export function cardOrderSeedTs(serverTime: string | undefined): number {
  const parsed = serverTime ? Date.parse(serverTime) : NaN;
  return Number.isFinite(parsed) ? Math.floor(parsed / 1000) : Math.floor(Date.now() / 1000);
}

/** The INITIAL population (owner directive: «первая загрузка — как сейчас»):
 *  one arrangement via the existing active-first tier sort (orderModelCards),
 *  then transition-driven from there. The hysteresis seed marks every model
 *  carrying activity right now (the same test the reducer uses) as active
 *  with `lastActiveTS = ts`, so the first points never demote a busy card.
 *  Pure: the input is never mutated. */
export function initCardOrder(models: ModelStatus[], ts: number): CardOrderState {
  const ordered = orderModelCards(models);
  const lastActiveTS: Record<string, number> = {};
  const activeBlock: string[] = [];
  for (const m of ordered) {
    if (m.inflight > 0 || m.tok_s_agg > 0) {
      activeBlock.push(m.id);
      lastActiveTS[m.id] = ts;
    }
  }
  return { order: ordered.map((m) => m.id), lastActiveTS, activeBlock };
}

/** Fold one SSE point into the card-order state. The order changes ONLY when
 *  an activation transition happens (a model that was not active becomes
 *  active): the promotion rebuilds the list as [active block in activation
 *  order] + [everyone else in their current relative order] — the inactive
 *  cards drift behind the active block «сами» as a side effect of the
 *  insertion, never as a re-sort of untouched cards. A deactivation (or a
 *  hysteresis expiry) moves NOTHING: the card simply stays where it is. A
 *  point without transitions returns the SAME order array (reference
 *  identity included) — the core stability pin. New ids the order never saw
 *  join it: an active newcomer enters the block, an inactive one the tail.
 *  Pure: the input state is never mutated. */
export function applyCardOrderPoint(
  state: CardOrderState,
  models: PointModel[],
  ts: number,
): CardOrderState {
  const lastActiveTS = { ...state.lastActiveTS };
  let block = state.activeBlock;
  const blockSet = new Set(block);
  let promoted = 0;

  // every id the state knows plus every id this point carries
  const byId = new Map<string, PointModel>();
  for (const m of models) byId.set(m.id, m);
  const ids = new Set<string>(state.order);
  for (const id of block) ids.add(id);
  for (const id of byId.keys()) ids.add(id);

  for (const id of ids) {
    const m = byId.get(id);
    const had = m !== undefined && hasActivity(m);
    if (had) lastActiveTS[id] = ts;
    const was = blockSet.has(id);
    if (had) {
      if (!was) {
        // the activation transition: the card queues behind the already-active
        // block (FIFO — the first activated keeps the top)
        blockSet.add(id);
        block = [...block, id];
        promoted += 1;
      }
      // already active: the hysteresis clock moves, the state does not
    } else if (was && ts - lastActiveTS[id] > CARD_ACTIVE_HYSTERESIS_S) {
      // the window expired: the card leaves the block material, the ORDER
      // does not move (owner: «если модель стала неактивной, то не надо ее
      // обратно в конец смещать»)
      blockSet.delete(id);
      block = block.filter((b) => b !== id);
    }
    // had=false, was=true, within the window: the flicker is absorbed — the
    // model stays active until the window expires
  }

  // ids this point carries that the order never saw (new inventory): the
  // inactive ones join the tail (the active ones are already in the block)
  const known = new Set(state.order);
  const appended: string[] = [];
  for (const id of ids) {
    if (!known.has(id) && !blockSet.has(id)) appended.push(id);
  }

  let order = state.order;
  if (promoted > 0) {
    // a promotion settles: the active block goes first (activation order),
    // everyone else keeps their current relative order behind it — the
    // «активные в начало» invariant, re-established as a side effect of the
    // insertion only
    order = [...block, ...state.order.filter((id) => !blockSet.has(id)), ...appended];
  } else if (appended.length > 0) {
    order = [...state.order, ...appended];
  }
  // no promotion and no newcomer: `order` stays the SAME reference — the
  // repeated-tick stability pin

  return { order, lastActiveTS, activeBlock: block };
}

/** Map the current inventory rows into the explicit order: the rows follow
 *  `state.order`; ids the order never saw (should not happen — the reducer
 *  appends them) keep the inventory order at the tail (the stable sort).
 *  A null state (the snapshot has not loaded yet) falls back to the initial
 *  arrangement, which renders identically to the first paint. */
export function orderModelsByCardOrder(
  models: ModelStatus[],
  state: CardOrderState | null,
): ModelStatus[] {
  if (!state) return orderModelCards(models);
  const rank = new Map<string, number>();
  state.order.forEach((id, i) => rank.set(id, i));
  return [...models].sort(
    (a, b) => (rank.get(a.id) ?? Number.MAX_SAFE_INTEGER) - (rank.get(b.id) ?? Number.MAX_SAFE_INTEGER),
  );
}
