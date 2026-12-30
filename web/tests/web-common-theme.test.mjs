// Theme delegation gate (Q37/W2): the app theme wrapper (src/theme.ts) and
// the shared core (web-common/theme.js) must roundtrip init / toggle /
// subscribe / persist. The DOM and localStorage are mocked before the bundle
// loads (the core touches both at init/toggle time); each loadTs call builds
// a fresh bundle, so a second load simulates a page restart reading the
// persisted choice.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

// --- DOM + storage mocks (installed before any bundle evaluation) ---------
const store = new Map();
globalThis.localStorage = {
  getItem: (k) => (store.has(k) ? store.get(k) : null),
  setItem: (k, v) => void store.set(k, String(v)),
  removeItem: (k) => void store.delete(k),
};
const attrs = new Map();
globalThis.document = {
  documentElement: {
    style: {},
    setAttribute: (k, v) => void attrs.set(k, String(v)),
    getAttribute: (k) => (attrs.has(k) ? attrs.get(k) : null),
  },
};

const KEY = "rig-web.theme";
const themeAttr = () => attrs.get("data-theme");

// --- phase A: the app wrapper (src/theme.ts) -------------------------------
const app = await loadTs("../src/theme.ts");
after(app.cleanup);

test("app wrapper: default theme on an empty store, applied to <html>", () => {
  assert.equal(app.mod.getTheme(), "dark");
  assert.equal(themeAttr(), "dark");
  assert.equal(globalThis.document.documentElement.style.colorScheme, "dark");
});

test("app wrapper: toggle flips the theme, the attribute and the storage", () => {
  app.mod.toggleTheme();
  assert.equal(app.mod.getTheme(), "light");
  assert.equal(themeAttr(), "light");
  assert.equal(store.get(KEY), "light");
  app.mod.toggleTheme();
  assert.equal(app.mod.getTheme(), "dark");
  assert.equal(store.get(KEY), "dark");
});

// --- phase B: the shared core, as a fresh page load -------------------------
const core = await loadTs("../../web-common/theme.js");
after(core.cleanup);

test("core: init reads the choice the app wrapper persisted", () => {
  // phase A left "dark" in the store; a fresh core instance must pick it up
  assert.equal(core.mod.init({ key: KEY }), "dark");
  assert.equal(core.mod.getTheme(), "dark");
});

test("core: subscribe fires on toggle, unsubscribe stops it", () => {
  const seen = [];
  const unsub = core.mod.subscribe((t) => seen.push(t));
  core.mod.toggleTheme(); // dark -> light
  assert.deepEqual(seen, ["light"]);
  assert.equal(store.get(KEY), "light");
  unsub();
  core.mod.toggleTheme(); // light -> dark, no listener anymore
  assert.deepEqual(seen, ["light"]);
  assert.equal(core.mod.getTheme(), "dark");
});

test("core: a later page load reads the persisted theme back", async () => {
  core.mod.setTheme("light");
  assert.equal(store.get(KEY), "light");
  // the same key, a fresh module instance: the persisted choice wins
  const restart = await loadTs("../../web-common/theme.js");
  try {
    assert.equal(restart.mod.init({ key: KEY }), "light");
    assert.equal(restart.mod.getTheme(), "light");
    assert.equal(themeAttr(), "light");
  } finally {
    await restart.cleanup();
  }
});
