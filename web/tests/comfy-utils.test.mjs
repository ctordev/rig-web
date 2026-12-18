import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/views/comfyUtils.ts");
after(cleanup);
const { dedupeRuns, focusModelOf } = mod;

test("dedupeRuns keeps the first row per id and preserves order", () => {
  const runs = [
    { id: "a", status: "running" },
    { id: "b", status: "pending" },
    { id: "a", status: "success" },
    { id: "c", status: "success" },
  ];
  assert.deepEqual(dedupeRuns(runs).map((r) => `${r.id}:${r.status}`), [
    "a:running",
    "b:pending",
    "c:success",
  ]);
});

test("dedupeRuns keeps rows with empty ids", () => {
  const runs = [{ id: "" }, { id: "" }, { id: "x" }];
  assert.equal(dedupeRuns(runs).length, 3);
});

test("focusModelOf falls through empty primary to current_model", () => {
  assert.equal(
    focusModelOf({ running: [{ primary: "" }], current_model: "m1", runs: [] }),
    "m1",
  );
});

test("focusModelOf falls through to the most recent run", () => {
  assert.equal(
    focusModelOf({ running: [], current_model: "", runs: [{ model: "m2" }] }),
    "m2",
  );
  assert.equal(focusModelOf({ running: [], current_model: "", runs: [] }), null);
});