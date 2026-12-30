// web-common consumption gates (Q37/W2): the shared CSS layer must be closed
// (every var() a recipe references is defined by the token file), the app
// stylesheet must not re-define any shared token (single source of truth),
// and the rig-web-only tokens must survive the trim. Pure file parsing —
// no DOM, no bundling.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const tokensCss = readFileSync(fileURLToPath(new URL("../../web-common/tokens.css", import.meta.url)), "utf8");
const baseCss = readFileSync(fileURLToPath(new URL("../../web-common/base.css", import.meta.url)), "utf8");
const stylesCss = readFileSync(fileURLToPath(new URL("../src/styles.css", import.meta.url)), "utf8");

// every --name: value; declaration inside the :root / [data-theme="light"] blocks
function declNames(css) {
  const names = new Set();
  const re = /(:root|\[data-theme="light"\])\s*\{([^{}]*)\}/g;
  let m;
  while ((m = re.exec(css)) !== null) {
    const dre = /(--[\w-]+)\s*:/g;
    let d;
    while ((d = dre.exec(m[2])) !== null) names.add(d[1]);
  }
  return names;
}

// every var(--name) reference in a stylesheet (fallbacks included: the name
// is what matters for closure)
function varRefs(css) {
  const refs = new Set();
  const re = /var\(\s*(--[\w-]+)/g;
  let m;
  while ((m = re.exec(css)) !== null) refs.add(m[1]);
  return refs;
}

// var() references WITHOUT a fallback — these must resolve against a real
// definition (a fallback-bearing reference is valid even when unset: the
// runtime tokens --fill-min / --topbar-h are set from JS with a CSS floor)
function varRefsNoFallback(css) {
  const refs = new Set();
  const re = /var\(\s*(--[\w-]+)\s*(,)?\s*[^)]*\)/g;
  let m;
  while ((m = re.exec(css)) !== null) {
    if (!m[2]) refs.add(m[1]);
  }
  return refs;
}

const tokenNames = declNames(tokensCss);
const styleNames = declNames(stylesCss);

test("every var() reference in base.css is defined in tokens.css", () => {
  const missing = [...varRefs(baseCss)].filter((n) => !tokenNames.has(n));
  assert.deepEqual(missing, [], `base.css references undefined tokens: ${missing.join(", ")}`);
});

test("styles.css re-defines none of the shared tokens (no duplicate definitions)", () => {
  const dupes = [...styleNames].filter((n) => tokenNames.has(n));
  assert.deepEqual(dupes, [], `styles.css duplicates shared tokens: ${dupes.join(", ")}`);
});

test("the rig-web-only tokens survive the trim", () => {
  for (const name of ["--view-pad-top", "--slot-read", "--chart-val-halo", "--logo-ink"]) {
    assert.ok(styleNames.has(name), `styles.css lost the app-specific token ${name}`);
  }
});

test("every var() reference in styles.css resolves against tokens.css + styles.css", () => {
  const defined = new Set([...tokenNames, ...styleNames]);
  const dangling = [...varRefsNoFallback(stylesCss)].filter((n) => !defined.has(n));
  assert.deepEqual(dangling, [], `styles.css references undefined tokens: ${dangling.join(", ")}`);
});

test("color-scheme lives in tokens.css only (styles.css does not redefine it)", () => {
  assert.ok(/color-scheme:\s*dark/.test(tokensCss) && /color-scheme:\s*light/.test(tokensCss));
  assert.ok(!/color-scheme:/.test(stylesCss), "styles.css must not redefine color-scheme");
});
