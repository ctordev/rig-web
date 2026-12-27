import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/views/strataUtils.ts");
after(cleanup);
const { MAX_SLOT_INDEX, slotColumn, cacheTokensOf } = mod;

test("valid slot numbers pass through", () => {
  assert.equal(slotColumn(0, 5), 0);
  assert.equal(slotColumn(7, 0), 7);
  assert.equal(slotColumn(MAX_SLOT_INDEX, 0), MAX_SLOT_INDEX);
});

test("a missing slot number falls back to the array index", () => {
  assert.equal(slotColumn(null, 3), 3);
  assert.equal(slotColumn(undefined, 4), 4);
});

test("huge/invalid slot numbers are rejected instead of sizing the grid", () => {
  assert.equal(slotColumn(MAX_SLOT_INDEX + 1, 0), null);
  assert.equal(slotColumn(1e9, 0), null);
  assert.equal(slotColumn(-1, 0), null);
  assert.equal(slotColumn(1.5, 0), null);
  assert.equal(slotColumn("3", 0), null);
});

test("cacheTokensOf sums the held tokens only when every slot reports", () => {
  assert.equal(cacheTokensOf([{ held_tokens: 100 }, { held_tokens: 250 }]), 350);
  assert.equal(cacheTokensOf([{ held_tokens: 0 }, { held_tokens: 7 }]), 7);
});

test("cacheTokensOf returns null on a partial or empty slot list", () => {
  // one slot did not report: a partial sum must not read as the whole
  assert.equal(cacheTokensOf([{ held_tokens: 100 }, { held_tokens: null }]), null);
  assert.equal(cacheTokensOf([{ held_tokens: 100 }, {}]), null);
  // no slots at all: the total is unknown, not zero
  assert.equal(cacheTokensOf([]), null);
});