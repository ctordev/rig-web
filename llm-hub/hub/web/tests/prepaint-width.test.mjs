// CSP-forced prepaint duplication pin (audit N148): the hub CSP allows only
// 'self' scripts, so the pre-paint width whitelist cannot live inline in
// index.html — it is a copy of WIDTH_PRESETS in public/prepaint.js (the
// rig-web twin is web/tests/index-html.test.mjs, added after N71; there the
// script is inline, here it is a file, but the duplication is the same).
// Parity is exact today; this test pins it: a preset added to widthPrefs.ts
// without the prepaint copy (or the other way round) fails here. The TS
// module goes through helpers.mjs loadTs (node cannot import .ts).
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/widthPrefs.ts");
after(() => cleanup());

const { WIDTH_PRESETS, resolveWidth } = mod;

const prepaint = readFileSync(
  new URL("../public/prepaint.js", import.meta.url),
  "utf8",
);

// the array literal the prepaint script carries, parsed exactly as written
const m = prepaint.match(/var\s+WIDTH_PRESETS\s*=\s*(\[[^\]]*\])\s*;/);
assert.ok(
  m,
  "public/prepaint.js must declare the WIDTH_PRESETS array literal",
);
const prepaintPresets = JSON.parse(m[1]);

test("prepaint.js WIDTH_PRESETS deep-equals widthPrefs.ts WIDTH_PRESETS", () => {
  assert.deepEqual(prepaintPresets, [...WIDTH_PRESETS]);
});

test("every prepaint preset resolves through widthPrefs resolveWidth", () => {
  // the two lists are interchangeable: each stored value the prepaint
  // whitelist accepts resolves to itself in the module
  for (const p of prepaintPresets) {
    assert.equal(resolveWidth(p), p, `resolveWidth(${JSON.stringify(p)})`);
  }
});

test("prepaint keeps the default-first shape (full is the fallback)", () => {
  // the script applies the default ("full") like every other value — the
  // data-width attribute is always set (owner bug report 2026-12-31);
  // pin the default token so a rename of DEFAULT_WIDTH cannot pass
  // prepaint silently
  assert.ok(
    prepaint.includes('var width = "full";'),
    'prepaint default must stay "full"',
  );
  assert.ok(WIDTH_PRESETS.includes("full"));
});
