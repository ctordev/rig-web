// index.html width-whitelist pin (audit N71): the inline pre-paint script's
// ok() whitelist must stay in sync with WIDTH_PRESETS from widthPrefs.ts.
// ok() holds the px presets; okAll() additionally accepts "full". The TS
// module is bundled through helpers.mjs loadTs (node cannot import .ts).
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/views/widthPrefs.ts");
after(() => cleanup());

const { WIDTH_PRESETS } = mod;

const html = readFileSync(new URL("../index.html", import.meta.url), "utf8");

// the pre-paint content-width script: the one defining the inline ok()
const scripts = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(
  (m) => m[1],
);
const widthScript = scripts.find((s) => /var\s+ok\s*=\s*function/.test(s));
assert.ok(widthScript, "index.html must carry the inline width pre-paint script");

function extractFn(src, name) {
  const m = src.match(
    new RegExp(`var ${name} = function \\(v\\) \\{[\\s\\S]*?\\n\\s*\\};`),
  );
  assert.ok(m, `inline ${name}() not found in the width script`);
  return m[0];
}

const okSrc = extractFn(widthScript, "ok");
const okAllSrc = extractFn(widthScript, "okAll");

// evaluate the inline functions exactly as the browser sees them
const inline = new Function(`${okSrc}\n${okAllSrc}\nreturn { ok, okAll };`)();

// string literals compared against v inside each function
function literals(fnSrc) {
  return [...fnSrc.matchAll(/v === "([^"]*)"/g)].map((m) => m[1]);
}

const okLiterals = literals(okSrc);
const okAllLiterals = literals(okAllSrc);

test("inline ok() px whitelist equals WIDTH_PRESETS minus full", () => {
  const expected = WIDTH_PRESETS.filter((p) => p !== "full");
  assert.equal(okLiterals.length, expected.length);
  assert.deepEqual(new Set(okLiterals), new Set(expected));
  assert.ok(!okLiterals.includes("full"), "ok() must not accept full");
});

test("inline okAll() accepts every preset plus full", () => {
  assert.deepEqual(new Set(okAllLiterals), new Set(["full"]));
  const expected = new Set(WIDTH_PRESETS);
  for (const p of WIDTH_PRESETS) {
    assert.equal(inline.okAll(p), true, `okAll(${JSON.stringify(p)})`);
    assert.equal(inline.ok(p), p !== "full", `ok(${JSON.stringify(p)})`);
  }
  // every literal in okAll() must be a known preset
  for (const v of okAllLiterals) {
    assert.ok(expected.has(v), `unknown okAll() literal ${JSON.stringify(v)}`);
  }
});

test("inline whitelist rejects values outside the presets", () => {
  for (const bad of ["", "900", "960px", "1080", "full ", "FULL", "0", "2560.0"]) {
    assert.equal(inline.ok(bad), false, `ok(${JSON.stringify(bad)})`);
    assert.equal(inline.okAll(bad), false, `okAll(${JSON.stringify(bad)})`);
  }
});
