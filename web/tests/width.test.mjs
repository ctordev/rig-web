// widthPrefs tests: the preset whitelist resolution, the persisted read and
// the apply-to-DOM path. No real DOM/localStorage in node — the tests stub
// globalThis.localStorage (and a minimal documentElement for applyWidth),
// esbuild bundles the real source through loadTs.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/views/widthPrefs.ts");
after(() => {
  cleanup();
  delete globalThis.localStorage;
  delete globalThis.document;
});

const { WIDTH_PRESETS, DEFAULT_WIDTH, resolveWidth, loadStoredWidth, applyWidth } = mod;

// a localStorage stub over a plain Map; `broken` makes the accessors throw
// (private windows, blocked site data — the module must absorb that)
function stubStorage(initial = {}, broken = false) {
  const store = new Map(Object.entries(initial));
  globalThis.localStorage = {
    getItem: (k) => {
      if (broken) throw new Error("storage blocked");
      return store.has(k) ? store.get(k) : null;
    },
    setItem: (k, v) => {
      if (broken) throw new Error("storage blocked");
      store.set(k, String(v));
    },
    removeItem: (k) => {
      store.delete(k);
    },
  };
  return store;
}

// a minimal <html> stub recording the dataset writes of applyWidth
function stubDocument() {
  const dataset = {};
  globalThis.document = { documentElement: { dataset } };
  return dataset;
}

// ---------------------------------------------------------------------------
// the whitelist itself
// ---------------------------------------------------------------------------

test("the ladder is the eight approved presets in display order, default full", () => {
  assert.deepEqual(
    [...WIDTH_PRESETS],
    ["960", "1200", "1440", "1920", "2560", "3440", "3840", "full"],
  );
  assert.equal(DEFAULT_WIDTH, "full");
});

test("resolveWidth passes every whitelisted value through", () => {
  for (const p of WIDTH_PRESETS) {
    assert.equal(resolveWidth(p), p);
  }
  // the 4K/ultrawide additions specifically (added after the first three)
  assert.equal(resolveWidth("1920"), "1920");
  assert.equal(resolveWidth("2560"), "2560");
  assert.equal(resolveWidth("3440"), "3440");
  assert.equal(resolveWidth("3840"), "3840");
});

test("resolveWidth falls back to full for garbage, null and unknown values", () => {
  const garbage = [
    null, undefined, "", " ", "FULL", "Full", "960px", "px", "0", "1080",
    "1600", "2000", "5120", "961", 960, 1200, true, false, NaN, {}, [],
    ["960"], " 960", "960\n",
  ];
  for (const g of garbage) {
    assert.equal(resolveWidth(g), "full", `expected ${JSON.stringify(g)} → full`);
  }
});

// ---------------------------------------------------------------------------
// loadStoredWidth: the persisted read
// ---------------------------------------------------------------------------

test("loadStoredWidth reads the stored choice and validates it", () => {
  stubStorage({ "rig-web.width": "2560" });
  assert.equal(loadStoredWidth(), "2560");
  stubStorage({ "rig-web.width": "3440" });
  assert.equal(loadStoredWidth(), "3440");
  stubStorage({ "rig-web.width": "full" });
  assert.equal(loadStoredWidth(), "full");
  // garbage in storage resolves to the default, never throws
  stubStorage({ "rig-web.width": "nonsense" });
  assert.equal(loadStoredWidth(), "full");
  // nothing stored: the default keeps today's behavior
  stubStorage({});
  assert.equal(loadStoredWidth(), "full");
});

test("loadStoredWidth survives a blocked or absent localStorage", () => {
  stubStorage({ "rig-web.width": "1200" }, true); // every access throws
  assert.equal(loadStoredWidth(), "full");
  delete globalThis.localStorage; // node has none by default
  assert.equal(loadStoredWidth(), "full");
});

// ---------------------------------------------------------------------------
// applyWidth: resolve → persist → apply
// ---------------------------------------------------------------------------

test("applyWidth persists, applies the attribute and returns the resolved value", () => {
  const store = stubStorage();
  const dataset = stubDocument();
  assert.equal(applyWidth("3440"), "3440");
  assert.equal(store.get("rig-web.width"), "3440");
  assert.equal(dataset.width, "3440");
  assert.equal(applyWidth("3840"), "3840");
  assert.equal(store.get("rig-web.width"), "3840");
  assert.equal(dataset.width, "3840");
  // "full" removes the attribute: the default leaves no trace on <html>
  assert.equal(applyWidth("full"), "full");
  assert.equal(store.get("rig-web.width"), "full");
  assert.equal(dataset.width, undefined);
});

test("applyWidth resolves garbage before touching storage or the DOM", () => {
  const store = stubStorage();
  const dataset = stubDocument();
  assert.equal(applyWidth("2000"), "full");
  assert.equal(store.get("rig-web.width"), "full");
  assert.equal(dataset.width, undefined);
  assert.equal(applyWidth(null), "full");
});

test("applyWidth applies to the DOM even when storage is blocked", () => {
  stubStorage({}, true);
  const dataset = stubDocument();
  // the session still works, the choice just does not persist
  assert.equal(applyWidth("1920"), "1920");
  assert.equal(dataset.width, "1920");
});

test("applyWidth without a document (node) does not throw", () => {
  stubStorage();
  delete globalThis.document;
  assert.equal(applyWidth("1440"), "1440");
});
