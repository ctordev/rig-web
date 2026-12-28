// hubStatus tests in node:test: the pure view-state mapping behind the
// «Хаб (релей)» settings block — which state (loading/error/off/connected/
// down) the block shows for a given relay status, the stale-vs-error rule
// on a failed refresh, and the guarantee that every label key the mapping
// can return exists in both dictionaries (an unknown key renders as the key
// itself — a typo must fail here, not in production). No DOM, no React:
// esbuild bundles the real source through loadTs.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const hub = await loadTs("../src/views/hubStatus.ts");
// the dictionaries through the i18n store (the same bundle i18n.test uses:
// react is bundled, localStorage is absent here and the store guards it)
const store = await loadTs("../src/i18n/index.ts");
after(() => {
  hub.cleanup();
  store.cleanup();
});

const { hubView } = hub.mod;
const { DICTIONARIES } = store.mod;

/** a RelayStatus fixture with overrides (the full contract of api/relay.ts) */
function status(over = {}) {
  return {
    enabled: false,
    url: null,
    connected: false,
    last_error: null,
    public_url: null,
    ...over,
  };
}

// ---------------------------------------------------------------------------
// the state mapping
// ---------------------------------------------------------------------------

test("nothing known yet reads as loading", () => {
  const view = hubView(null, null);
  assert.equal(view.state, "loading");
  assert.equal(view.tone, "dim");
  assert.equal(view.labelKey, "common.loading");
});

test("a failed first load reads as error", () => {
  const view = hubView(null, "boom");
  assert.equal(view.state, "error");
  assert.equal(view.tone, "err");
  assert.equal(view.labelKey, "settings.hubStateError");
});

test("a failed refresh after a successful load keeps the last status", () => {
  // the AccessCard degradation: a flaky poll never blanks the block — the
  // error only surfaces when nothing arrived yet
  const view = hubView(status({ enabled: true, connected: true }), "boom");
  assert.equal(view.state, "connected");
});

test("enabled:false reads as off, even with a stale error", () => {
  const view = hubView(status(), "boom");
  assert.equal(view.state, "off");
  assert.equal(view.tone, "dim");
  assert.equal(view.labelKey, "settings.hubStateOff");
});

test("enabled + connected reads as connected", () => {
  const view = hubView(
    status({ enabled: true, connected: true, url: "hub.example:8443", public_url: "https://hub.example:8443" }),
    null,
  );
  assert.equal(view.state, "connected");
  assert.equal(view.tone, "ok");
  assert.equal(view.labelKey, "settings.hubStateConnected");
});

test("enabled without a connection reads as down", () => {
  const view = hubView(status({ enabled: true, connected: false, last_error: "x" }), null);
  assert.equal(view.state, "down");
  assert.equal(view.tone, "warn");
  assert.equal(view.labelKey, "settings.hubStateDown");
});

// ---------------------------------------------------------------------------
// the label keys are real dictionary keys in both languages
// ---------------------------------------------------------------------------

test("every label key the mapping can return exists in ru and en", () => {
  const cases = [
    [null, null],
    [null, "boom"],
    [status(), null],
    [status({ enabled: true, connected: true }), null],
    [status({ enabled: true }), null],
  ];
  for (const [s, err] of cases) {
    const view = hubView(s, err);
    for (const lang of ["ru", "en"]) {
      assert.ok(
        view.labelKey in DICTIONARIES[lang],
        `${lang} dictionary lacks ${view.labelKey}`,
      );
    }
  }
});
