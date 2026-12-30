import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/api/derive.ts");
after(cleanup);
const { effRequestState } = mod;

test("effRequestState does not pin the global live phase on the tracked row", () => {
  const r = { id: "a", state: "decoding", slot: 1 };
  const live = { state: "generating", phase: "thinking" };
  assert.equal(effRequestState(r, "a", live), "decoding");
  // the slot-less solo path still borrows the live state
  const solo = { id: "b", state: "admitted", slot: null };
  assert.equal(effRequestState(solo, "b", live), "generating");
  // queued keeps its own state
  const queued = { id: "c", state: "queued", slot: null };
  assert.equal(effRequestState(queued, "c", live), "queued");
});