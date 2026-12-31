// The content-width preference contracts (owner decision 2026-12-30, the
// rig-web width mechanism mirrored into llm-hub): the whitelist resolution,
// the stateless fallback and the guarded storage access. The module must
// work without a DOM/storage (node): loadWidth falls back to the default.
import test from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/widthPrefs.ts");
test.after(cleanup);
const { WIDTH_PRESETS, DEFAULT_WIDTH, resolveWidth, loadWidth, applyWidth } = mod;

test("the whitelist spans the rig-web ladder and ends with the default", () => {
  assert.deepEqual([...WIDTH_PRESETS], ["960", "1200", "1440", "1920", "2560", "3440", "3840", "full"]);
  assert.equal(DEFAULT_WIDTH, "full");
});

test("resolveWidth: every whitelisted value passes, everything else is the default", () => {
  for (const p of WIDTH_PRESETS) assert.equal(resolveWidth(p), p);
  // garbage, foreign values and prototype-ish keys never reach the DOM
  assert.equal(resolveWidth("full "), "full");
  assert.equal(resolveWidth("1440px"), "full");
  assert.equal(resolveWidth(""), "full");
  assert.equal(resolveWidth(null), "full");
  assert.equal(resolveWidth(undefined), "full");
  assert.equal(resolveWidth(1440), "full");
  assert.equal(resolveWidth({}), "full");
  assert.equal(resolveWidth("__proto__"), "full");
  assert.equal(resolveWidth("constructor"), "full");
});

test("loadWidth: no storage (node) falls back to the default", () => {
  // localStorage is absent here — the guarded read must not throw
  assert.equal(loadWidth(), DEFAULT_WIDTH);
});

test("applyWidth: no document (node) is a no-op that still resolves", () => {
  assert.equal(applyWidth("1920"), "1920");
  assert.equal(applyWidth("garbage"), DEFAULT_WIDTH);
});

test("applyWidth: the data-width attribute is always set, full included", () => {
  // owner bug report 2026-12-31: «вся ширина» must be literally
  // full-width — the attribute can no longer be deleted for "full", the
  // CSS max-width: none rule needs it to match
  const el = { documentElement: { dataset: {} } };
  globalThis.document = el;
  try {
    assert.equal(applyWidth("full"), "full");
    assert.equal(el.documentElement.dataset.width, "full");
    assert.equal(applyWidth("1920"), "1920");
    assert.equal(el.documentElement.dataset.width, "1920");
    // garbage still resolves to the default before it reaches the DOM
    assert.equal(applyWidth("garbage"), DEFAULT_WIDTH);
    assert.equal(el.documentElement.dataset.width, DEFAULT_WIDTH);
  } finally {
    delete globalThis.document;
  }
});
