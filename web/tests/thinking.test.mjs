import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/components/thinking.ts");
after(cleanup);
const { pickThinkingRequest } = mod;

const req = (id, state, slot = null, admitted_at = 0) => ({
  id,
  state,
  slot,
  admitted_at,
});

test("an explicit thinking request wins over the tracked row", () => {
  const a = req("a", "thinking", 1, 10);
  const b = req("b", "decoding", 2, 20);
  const picked = pickThinkingRequest([a, b], b, { phase: "thinking", state: "generating" });
  assert.equal(picked, a);
  assert.equal(picked.slot, 1);
});

test("the newest explicit thinking request wins", () => {
  const a = req("a", "thinking", 1, 10);
  const b = req("b", "thinking", 2, 20);
  assert.equal(pickThinkingRequest([a, b], a, null), b);
});

test("the global live phase is not pinned on a slotted tracked row", () => {
  const b = req("b", "decoding", 2, 20);
  assert.equal(pickThinkingRequest([b], b, { phase: "thinking", state: "generating" }), null);
});

test("the solo slot-less path may use the live phase when it is the only active request", () => {
  const a = req("a", "admitted", null, 10);
  assert.equal(pickThinkingRequest([a], a, { phase: "thinking", state: "generating" }), a);
});

test("the solo live phase is not used when another request is active", () => {
  const a = req("a", "admitted", null, 10);
  const b = req("b", "reading", null, 20);
  assert.equal(pickThinkingRequest([a, b], b, { phase: "thinking", state: "generating" }), null);
});

test("a queued tracked row never takes the live phase", () => {
  const a = req("a", "queued", null, 10);
  assert.equal(pickThinkingRequest([a], a, { phase: "thinking", state: "generating" }), null);
});

test("an idle live block does not produce a thinking request", () => {
  const a = req("a", "admitted", null, 10);
  assert.equal(pickThinkingRequest([a], a, { phase: "thinking", state: "idle" }), null);
});