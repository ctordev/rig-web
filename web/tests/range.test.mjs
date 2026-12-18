import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/api/range.ts");
after(cleanup);
const { clampStatsRange, normalizeCustomRange } = mod;

const NOW = 1_800_000_000;

test("clamps both ends to now", () => {
  const r = normalizeCustomRange(NOW + 100, NOW + 200, NOW);
  assert.equal(r.to, NOW);
  assert.ok(r.to > r.from);
});

test("swaps a backwards range and makes the to day inclusive", () => {
  const day = 86400;
  const r = normalizeCustomRange(NOW - 2 * day, NOW - 5 * day, NOW);
  assert.equal(r.from, NOW - 5 * day);
  assert.equal(r.to, NOW - day);
});

test("defaults: a week ending now", () => {
  const r = normalizeCustomRange(null, null, NOW);
  assert.equal(r.from, NOW - 7 * 86400);
  assert.equal(r.to, NOW);
});

test("a range ending today stops at now, not tomorrow", () => {
  const startToday = NOW - (NOW % 86400);
  const r = normalizeCustomRange(startToday, startToday, NOW);
  assert.equal(r.from, startToday);
  assert.equal(r.to, NOW);
});

test("always returns to > from", () => {
  for (const [f, t] of [
    [NOW, NOW],
    [NOW + 10, NOW],
    [NOW - 1, NOW - 1],
    [0, 0],
  ]) {
    const r = normalizeCustomRange(f, t, NOW);
    assert.ok(r.to > r.from, `${f},${t} -> ${r.from},${r.to}`);
  }
});

test("clampStatsRange clamps a stored [from, to) without adding a day", () => {
  const r = clampStatsRange(NOW + 100, NOW + 200, NOW);
  assert.equal(r.to, NOW);
  assert.ok(r.to > r.from);
  const ok = clampStatsRange(NOW - 100, NOW - 50, NOW);
  assert.deepEqual(ok, { from: NOW - 100, to: NOW - 50 });
});