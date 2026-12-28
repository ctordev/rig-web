// sectionPrefs tests: the collapse-state storage for the settings tab
// spoilers — the "rig-web.sections" document read with its structural
// whitelist (strict booleans under sane ids), the corrupt/absent/blocked
// degradations, the merge-write round trip and the garbage refusals. No real
// DOM/localStorage in node — the tests stub globalThis.localStorage,
// esbuild bundles the real source through loadTs.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/views/sectionPrefs.ts");
after(() => {
  cleanup();
  delete globalThis.localStorage;
});

const { IFACE_SECTION_ID, HUB_SECTION_ID, KIOSK_SECTION_ID, loadSections, saveSection, isSectionOpen } = mod;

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

// ---------------------------------------------------------------------------
// the default: every block collapsed
// ---------------------------------------------------------------------------

test("the default state is all collapsed: absent storage reads empty", () => {
  stubStorage({});
  assert.deepEqual(loadSections(), {});
  // nothing is open: neither a known id nor the «Интерфейс» id
  assert.equal(isSectionOpen(loadSections(), IFACE_SECTION_ID), false);
  assert.equal(isSectionOpen(loadSections(), "engine"), false);
  // the «Хаб (релей)» block follows the same rule (the user decision of
  // 2026-12-28: no default-open exceptions) — its collapsed header carries
  // the relay state badge instead
  assert.equal(isSectionOpen(loadSections(), HUB_SECTION_ID), false);
  // the «Киоск (APK)» block too (the 2026-12-28 user decision: collapsed
  // by default) — its collapsed header carries the staged version badge
  assert.equal(isSectionOpen(loadSections(), KIOSK_SECTION_ID), false);
  assert.equal(IFACE_SECTION_ID, "iface");
  assert.equal(HUB_SECTION_ID, "hub");
  assert.equal(KIOSK_SECTION_ID, "kiosk");
});

// ---------------------------------------------------------------------------
// loadSections: the document read and its structural whitelist
// ---------------------------------------------------------------------------

test("loadSections keeps strict booleans under sane ids", () => {
  stubStorage({
    "rig-web.sections": JSON.stringify({ iface: true, engine: false, paths: true }),
  });
  assert.deepEqual(loadSections(), { iface: true, engine: false, paths: true });
  // the stored false is kept (an explicit choice), consumption reads true only
  const state = loadSections();
  assert.equal(isSectionOpen(state, "engine"), false);
  assert.equal(isSectionOpen(state, "paths"), true);
  assert.equal(isSectionOpen(state, "timing"), false); // missing → collapsed
});

test("loadSections drops garbage entries: non-boolean values", () => {
  const garbageValues = ["true", "false", 1, 0, null, {}, [], ["true"], { open: true }];
  for (const value of garbageValues) {
    stubStorage({ "rig-web.sections": JSON.stringify({ iface: true, timing: value }) });
    // the valid entry survives, the garbage one drops (reads as collapsed)
    assert.deepEqual(loadSections(), { iface: true }, `value ${JSON.stringify(value)}`);
  }
});

test("loadSections drops garbage entries: insane ids", () => {
  const maxId = "x".repeat(64);
  const longId = "x".repeat(65);
  stubStorage({
    "rig-web.sections": JSON.stringify({
      iface: true,
      "": false,
      [maxId]: true, // the bound itself is valid
      [longId]: true,
    }),
  });
  const state = loadSections();
  assert.deepEqual(state, { iface: true, [maxId]: true });
});

test("loadSections drops prototype-polluting keys", () => {
  // JSON.parse defines "__proto__" as an own property; the sanitizer must
  // refuse it instead of letting it into the state
  stubStorage({ "rig-web.sections": '{"iface":true,"__proto__":true,"constructor":true}' });
  const state = loadSections();
  assert.deepEqual(Object.keys(state), ["iface"]);
  assert.equal(Object.getPrototypeOf(state), Object.prototype);
  // the refused keys never read as open through the state object
  assert.equal(isSectionOpen(state, "__proto__"), false);
  assert.equal(isSectionOpen(state, "constructor"), false);
  assert.equal(isSectionOpen(state, "toString"), false);
});

// ---------------------------------------------------------------------------
// degradation: corrupt documents and blocked/absent storage
// ---------------------------------------------------------------------------

test("a corrupt document reads as absent: all collapsed", () => {
  const corrupt = ["not json", "", "[1,2]", "42", "null", '"string"', "true", "{oops"];
  for (const raw of corrupt) {
    stubStorage({ "rig-web.sections": raw });
    assert.deepEqual(loadSections(), {}, `raw ${JSON.stringify(raw)}`);
  }
});

test("loadSections survives a blocked or absent localStorage", () => {
  stubStorage({ "rig-web.sections": '{"iface":true}' }, true); // every access throws
  assert.deepEqual(loadSections(), {});
  delete globalThis.localStorage; // node has none by default
  assert.deepEqual(loadSections(), {});
});

// ---------------------------------------------------------------------------
// saveSection: the merge-write round trip
// ---------------------------------------------------------------------------

test("saveSection merge-writes and round-trips through the flat document", () => {
  const store = stubStorage();
  assert.deepEqual(saveSection("iface", true), { iface: true });
  // the second write merges over the first: the first block survives
  assert.deepEqual(saveSection("engine", true), { iface: true, engine: true });
  // closing a block writes an explicit false (the choice stays visible)
  assert.deepEqual(saveSection("iface", false), { iface: false, engine: true });
  // the «Хаб» id is an ordinary id: it persists like any other block
  assert.deepEqual(saveSection(HUB_SECTION_ID, true), { iface: false, engine: true, hub: true });
  assert.deepEqual(
    JSON.parse(store.get("rig-web.sections")),
    { iface: false, engine: true, hub: true },
  );
  assert.deepEqual(loadSections(), { iface: false, engine: true, hub: true });
  // the «Киоск (APK)» id behaves like any other block id
  assert.deepEqual(saveSection(KIOSK_SECTION_ID, true), {
    iface: false,
    engine: true,
    hub: true,
    kiosk: true,
  });
});

test("saveSection sanitizes: garbage never accumulates in the document", () => {
  const store = stubStorage({
    "rig-web.sections": JSON.stringify({ iface: true, timing: "junk", "": false }),
  });
  // the read drops the garbage, the write rewrites the clean document only
  const next = saveSection("engine", true);
  assert.deepEqual(next, { iface: true, engine: true });
  assert.deepEqual(
    JSON.parse(store.get("rig-web.sections")),
    { iface: true, engine: true },
  );
});

test("saveSection refuses invalid ids and keeps the state unchanged", () => {
  stubStorage({ "rig-web.sections": '{"iface":true}' });
  assert.deepEqual(saveSection("", true), { iface: true });
  assert.deepEqual(saveSection("constructor", true), { iface: true });
  assert.deepEqual(saveSection("__proto__", true), { iface: true });
  assert.deepEqual(saveSection("x".repeat(65), true), { iface: true });
  // nothing new landed in the document
  assert.equal(JSON.parse(globalThis.localStorage.getItem("rig-web.sections")).iface, true);
});

test("saveSection stores a strict boolean: only true opens", () => {
  stubStorage();
  assert.deepEqual(saveSection("iface", true), { iface: true });
  // the coercion is strict (same rule as isSectionOpen): a non-boolean never
  // becomes an open entry, it stores false — the default, the safe direction
  assert.deepEqual(saveSection("iface", 1), { iface: false });
  assert.deepEqual(saveSection("iface", "yes"), { iface: false });
  const stored = JSON.parse(globalThis.localStorage.getItem("rig-web.sections"));
  assert.equal(stored.iface, false);
  assert.equal(typeof stored.iface, "boolean");
});

test("saveSection survives blocked storage: state returned, nothing persists", () => {
  stubStorage({}, true);
  // every access throws: the call must not crash, the state is still returned
  assert.deepEqual(saveSection("engine", true), { engine: true });
  assert.deepEqual(loadSections(), {});
  delete globalThis.localStorage;
  assert.deepEqual(saveSection("engine", true), { engine: true });
});

// ---------------------------------------------------------------------------
// the id scheme: dynamic server categories
// ---------------------------------------------------------------------------

test("an id the view does not render stays inert, never breaks consumption", () => {
  // a future backend category the user opened once, now absent from the API
  stubStorage({ "rig-web.sections": '{"newcat":true,"iface":false}' });
  const state = loadSections();
  assert.deepEqual(state, { newcat: true, iface: false });
  // the view only asks for the ids it renders; unknown ids read collapsed
  assert.equal(isSectionOpen(state, "newcat"), true); // inert but harmless
  assert.equal(isSectionOpen(state, "missing"), false);
  // a NEW category appearing later defaults to collapsed, stored state intact
  assert.equal(isSectionOpen(state, "another-new-one"), false);
});
