// widthPrefs tests: the preset whitelist resolution, the effective-width
// precedence (per-tab override > global > full), the "rig-web.widths"
// document read/write with the legacy "rig-web.width" fallback, the select
// value mapping and the apply-to-DOM path. No real DOM/localStorage in
// node — the tests stub globalThis.localStorage (and a minimal
// documentElement for applyWidthForTab), esbuild bundles the real source
// through loadTs.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/views/widthPrefs.ts");
after(() => {
  cleanup();
  delete globalThis.localStorage;
  delete globalThis.document;
});

const {
  WIDTH_PRESETS,
  DEFAULT_WIDTH,
  resolveWidth,
  resolveEffective,
  loadWidths,
  saveWidths,
  tabWidthInput,
  applyWidthForTab,
} = mod;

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

// a minimal <html> stub recording the dataset writes of applyWidthForTab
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
// resolveEffective: override > global > full
// ---------------------------------------------------------------------------

test("resolveEffective prefers the tab override, then the global, then full", () => {
  const widths = { global: "1440", overrides: { dashboard: "2560" } };
  // the override wins for its own tab
  assert.equal(resolveEffective(widths, "dashboard"), "2560");
  // every other tab falls back to the global
  assert.equal(resolveEffective(widths, "stats"), "1440");
  assert.equal(resolveEffective(widths, "settings"), "1440");
  // nothing stored at all: the default
  assert.equal(resolveEffective({ global: "full", overrides: {} }, "dashboard"), "full");
  // an override may also be "full" (an explicit choice, not "missing")
  assert.equal(
    resolveEffective({ global: "1440", overrides: { stats: "full" } }, "stats"),
    "full",
  );
});

test("resolveEffective output stays whitelisted even for pathological input", () => {
  // garbage in the global never reaches the output (loadWidths sanitizes,
  // the re-resolution is the second belt)
  assert.equal(resolveEffective({ global: "junk", overrides: {} }, "stats"), "full");
  // a prototype key as the tab id can never leak a function into the DOM
  assert.equal(resolveEffective({ global: "1440", overrides: {} }, "toString"), "full");
  assert.equal(resolveEffective({ global: "1440", overrides: {} }, "constructor"), "full");
});

// ---------------------------------------------------------------------------
// loadWidths: the "rig-web.widths" document read
// ---------------------------------------------------------------------------

test("loadWidths reads the document and validates every entry", () => {
  stubStorage({ "rig-web.widths": JSON.stringify({ global: "1440", dashboard: "2560" }) });
  assert.deepEqual(loadWidths(), { global: "1440", overrides: { dashboard: "2560" } });
  // a missing global resolves to the default
  stubStorage({ "rig-web.widths": JSON.stringify({ stats: "960" }) });
  assert.deepEqual(loadWidths(), { global: "full", overrides: { stats: "960" } });
  // a garbage global resolves to the default
  stubStorage({ "rig-web.widths": JSON.stringify({ global: "nonsense" }) });
  assert.deepEqual(loadWidths(), { global: "full", overrides: {} });
  // per-entry validation: garbage entries drop (the tab inherits), "full"
  // is a valid stored override like any other preset
  stubStorage({
    "rig-web.widths": JSON.stringify({
      global: "1920", stats: "junk", server: 123, models: null, strata: "full",
    }),
  });
  assert.deepEqual(loadWidths(), { global: "1920", overrides: { strata: "full" } });
});

test("loadWidths falls back to the legacy key while the new one is absent", () => {
  stubStorage({ "rig-web.width": "1920" });
  assert.deepEqual(loadWidths(), { global: "1920", overrides: {} });
  // garbage legacy → the default
  stubStorage({ "rig-web.width": "nonsense" });
  assert.deepEqual(loadWidths(), { global: "full", overrides: {} });
  // nothing stored → the default
  stubStorage({});
  assert.deepEqual(loadWidths(), { global: "full", overrides: {} });
});

test("the new key wins: the legacy value is ignored once it exists", () => {
  stubStorage({
    "rig-web.width": "1920",
    "rig-web.widths": JSON.stringify({ global: "1440" }),
  });
  assert.deepEqual(loadWidths(), { global: "1440", overrides: {} });
  // even an empty document counts as "exists" — no legacy fallback
  stubStorage({ "rig-web.width": "1920", "rig-web.widths": "{}" });
  assert.deepEqual(loadWidths(), { global: "full", overrides: {} });
});

test("a corrupt document falls back to the legacy key instead of losing the choice", () => {
  stubStorage({ "rig-web.width": "2560", "rig-web.widths": "not json" });
  assert.deepEqual(loadWidths(), { global: "2560", overrides: {} });
  // valid JSON, but not a plain object: treated as absent
  stubStorage({ "rig-web.width": "2560", "rig-web.widths": "[1,2]" });
  assert.deepEqual(loadWidths(), { global: "2560", overrides: {} });
  stubStorage({ "rig-web.width": "2560", "rig-web.widths": "42" });
  assert.deepEqual(loadWidths(), { global: "2560", overrides: {} });
  // corrupt without a legacy value → the default
  stubStorage({ "rig-web.widths": "not json" });
  assert.deepEqual(loadWidths(), { global: "full", overrides: {} });
});

test("loadWidths survives a blocked or absent localStorage", () => {
  stubStorage({ "rig-web.width": "1200" }, true); // every access throws
  assert.deepEqual(loadWidths(), { global: "full", overrides: {} });
  delete globalThis.localStorage; // node has none by default
  assert.deepEqual(loadWidths(), { global: "full", overrides: {} });
});

// ---------------------------------------------------------------------------
// saveWidths: the merge-write round trip
// ---------------------------------------------------------------------------

test("saveWidths merge-writes and round-trips through the flat document", () => {
  const store = stubStorage();
  assert.deepEqual(saveWidths({ global: "1440" }), { global: "1440", overrides: {} });
  // the second write merges over the first: the global survives
  assert.deepEqual(saveWidths({ dashboard: "2560" }), {
    global: "1440",
    overrides: { dashboard: "2560" },
  });
  // the stored shape is flat: "global" plus the tab keys as siblings
  assert.deepEqual(
    JSON.parse(store.get("rig-web.widths")),
    { global: "1440", dashboard: "2560" },
  );
  assert.deepEqual(loadWidths(), { global: "1440", overrides: { dashboard: "2560" } });
  // a null value removes the entry: the tab goes back to inheriting
  assert.deepEqual(saveWidths({ dashboard: null }), { global: "1440", overrides: {} });
  assert.deepEqual(JSON.parse(store.get("rig-web.widths")), { global: "1440" });
});

test("the first write migrates the legacy global into the new document", () => {
  const store = stubStorage({ "rig-web.width": "1920" });
  saveWidths({ stats: "960" });
  // the legacy key stays untouched (read-only fallback), the new document
  // carries the migrated global
  assert.equal(store.get("rig-web.width"), "1920");
  assert.deepEqual(
    JSON.parse(store.get("rig-web.widths")),
    { global: "1920", stats: "960" },
  );
  assert.deepEqual(loadWidths(), { global: "1920", overrides: { stats: "960" } });
});

test("saveWidths resolves garbage before writing and survives blocked storage", () => {
  stubStorage();
  // the write path never persists garbage: the entry resolves to the default
  saveWidths({ models: "2000" });
  assert.deepEqual(loadWidths(), { global: "full", overrides: { models: "full" } });
  // a null global resets to the default, the tab entries stay
  saveWidths({ global: "1440", dashboard: "960" });
  saveWidths({ global: null });
  assert.deepEqual(loadWidths(), {
    global: "full",
    overrides: { models: "full", dashboard: "960" },
  });
  // blocked storage: the state is still returned, nothing persists
  stubStorage({}, true);
  assert.deepEqual(saveWidths({ global: "3440" }), { global: "3440", overrides: {} });
});

// ---------------------------------------------------------------------------
// tabWidthInput: the select value to storage mapping
// ---------------------------------------------------------------------------

test("tabWidthInput maps the select value to the storage input", () => {
  // the inherit option ("" value) removes the entry
  assert.equal(tabWidthInput(""), null);
  // presets pass through
  assert.equal(tabWidthInput("2560"), "2560");
  assert.equal(tabWidthInput("full"), "full");
  // defensive: garbage resolves to the default instead of leaking
  assert.equal(tabWidthInput("2000"), "full");
});

// ---------------------------------------------------------------------------
// applyWidthForTab: resolve → apply to <html>
// ---------------------------------------------------------------------------

test("applyWidthForTab applies the effective preset and removes it for full", () => {
  const dataset = stubDocument();
  const widths = { global: "1440", overrides: { dashboard: "2560" } };
  assert.equal(applyWidthForTab(widths, "dashboard"), "2560");
  assert.equal(dataset.width, "2560");
  // another tab falls back to the global: the attribute follows the switch
  assert.equal(applyWidthForTab(widths, "stats"), "1440");
  assert.equal(dataset.width, "1440");
  // "full" removes the attribute: the default leaves no trace on <html>
  assert.equal(applyWidthForTab({ global: "full", overrides: {} }, "settings"), "full");
  assert.equal(dataset.width, undefined);
});

test("applyWidthForTab without a document (node) does not throw", () => {
  stubStorage();
  delete globalThis.document;
  assert.equal(
    applyWidthForTab({ global: "full", overrides: { stats: "3440" } }, "stats"),
    "3440",
  );
});
