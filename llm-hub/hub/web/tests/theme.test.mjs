// Theme contract tests (plan §12.1): the app wrapper keeps the vanilla
// storage key byte-identical (public/prepaint.js mirrors it), dark stays
// the default, and the shared core's toggle/subscribe semantics survive.
// The core guards `typeof document` at init, so the tests stub the DOM and
// the storage before the bundle evaluates.
import test from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

function stubDom(t, store) {
  const attrs = {};
  const style = {};
  const prevDoc = globalThis.document;
  const prevLS = globalThis.localStorage;
  const hadDoc = Object.prototype.hasOwnProperty.call(globalThis, "document");
  const hadLS = Object.prototype.hasOwnProperty.call(globalThis, "localStorage");
  globalThis.document = {
    documentElement: {
      setAttribute: (k, v) => {
        attrs[k] = v;
      },
      getAttribute: (k) => (k in attrs ? attrs[k] : null),
      style,
    },
  };
  globalThis.localStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: (k) => store.delete(k),
  };
  t.after(() => {
    if (hadDoc) globalThis.document = prevDoc;
    else delete globalThis.document;
    if (hadLS) globalThis.localStorage = prevLS;
    else delete globalThis.localStorage;
  });
  return { attrs, style };
}

test("the stored light theme applies at init (pre-paint parity)", async (t) => {
  const store = new Map([["llmhub.theme", "light"]]);
  const { attrs } = stubDom(t, store);
  const { mod, cleanup } = await loadTs("../src/theme.ts");
  t.after(cleanup);

  assert.equal(mod.getTheme(), "light");
  assert.equal(attrs["data-theme"], "light");
});

test("toggle flips the theme, persists under the vanilla key and repaints", async (t) => {
  const store = new Map();
  const { attrs, style } = stubDom(t, store);
  const { mod, cleanup } = await loadTs("../src/theme.ts");
  t.after(cleanup);

  // dark is the default with nothing stored
  assert.equal(mod.getTheme(), "dark");
  assert.equal(attrs["data-theme"], "dark");

  // toggleTheme through the wrapper
  mod.toggleTheme();
  assert.equal(mod.getTheme(), "light");
  // byte-identical key: public/prepaint.js reads the very same entry
  assert.equal(store.get("llmhub.theme"), "light");
  assert.equal(attrs["data-theme"], "light");
  // the UA color-scheme sync rides on the same apply()
  assert.equal(style.colorScheme, "light");

  mod.toggleTheme();
  assert.equal(mod.getTheme(), "dark");
  assert.equal(store.get("llmhub.theme"), "dark");
});

test("a garbage stored value falls back to the dark default", async (t) => {
  const store = new Map([["llmhub.theme", "banana"]]);
  stubDom(t, store);
  const { mod, cleanup } = await loadTs("../src/theme.ts");
  t.after(cleanup);
  assert.equal(mod.getTheme(), "dark");
});

test("the theme module exposes the hook surface the components use", async (t) => {
  stubDom(t, new Map());
  const { mod, cleanup } = await loadTs("../src/theme.ts");
  t.after(cleanup);
  assert.equal(typeof mod.getTheme, "function");
  assert.equal(typeof mod.toggleTheme, "function");
  assert.equal(typeof mod.useTheme, "function");
});
