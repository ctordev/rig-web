// kioskRelease tests in node:test: the pure helpers behind the «Киоск
// (APK)» settings block — the download URL built from the page origin,
// the hub-origin check (a page served through the hub cannot hand out a
// working APK link), the release view-state mapping, and the guarantee
// that every label key the mapping can return exists in both dictionaries
// (an unknown key renders as the key itself — a typo must fail here, not
// in production). No DOM, no React: esbuild bundles the real source
// through loadTs.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const mod = await loadTs("../src/views/kioskRelease.ts");
// the dictionaries through the i18n store (the same bundle hub-status.test
// uses: react is bundled, localStorage is absent here and the store guards it)
const store = await loadTs("../src/i18n/index.ts");
after(() => {
  mod.cleanup();
  store.cleanup();
});

const { APK_PATH, apkUrl, isHubOrigin, releaseView } = mod.mod;
const { DICTIONARIES } = store.mod;

/** a KioskRelease fixture with overrides (the full contract of api/kiosk.ts) */
function release(over = {}) {
  return { versionCode: 54, versionName: "0.8.4", ...over };
}

// ---------------------------------------------------------------------------
// apkUrl: the download link from the page origin
// ---------------------------------------------------------------------------

test("apkUrl appends the pinned download path to the origin", () => {
  // the path itself is pinned: it must stay the backend route
  // (server/app.py, api_kiosk_apk)
  assert.equal(APK_PATH, "/api/kiosk/apk");
  assert.equal(apkUrl("https://rig.example:8090"), "https://rig.example:8090" + APK_PATH);
  assert.equal(apkUrl("http://192.168.1.6:8090"), "http://192.168.1.6:8090" + APK_PATH);
});

test("apkUrl trims trailing slashes and refuses an empty origin", () => {
  assert.equal(apkUrl("https://rig.example/"), "https://rig.example" + APK_PATH);
  assert.equal(apkUrl("https://rig.example///"), "https://rig.example" + APK_PATH);
  // an empty origin yields "": the component hides the link row (the
  // contract stays total, the browser always has an origin)
  assert.equal(apkUrl(""), "");
  assert.equal(apkUrl("///"), "");
});

// ---------------------------------------------------------------------------
// isHubOrigin: the dead-link warning when the page runs through the hub
// ---------------------------------------------------------------------------

test("isHubOrigin matches the page origin against the hub origin", () => {
  assert.equal(isHubOrigin("https://203.0.113.7:8443", "https://203.0.113.7:8443"), true);
  // trailing slashes never decide
  assert.equal(isHubOrigin("https://203.0.113.7:8443/", "https://203.0.113.7:8443"), true);
  assert.equal(isHubOrigin("https://203.0.113.7:8443", "https://203.0.113.7:8443/"), true);
});

test("isHubOrigin stays false for a LAN origin and an unknown hub origin", () => {
  assert.equal(isHubOrigin("https://192.168.1.6:8090", "https://203.0.113.7:8443"), false);
  // the relay off / a dev ws:// relay: no public origin to compare
  assert.equal(isHubOrigin("https://192.168.1.6:8090", null), false);
  assert.equal(isHubOrigin("https://192.168.1.6:8090", undefined), false);
  assert.equal(isHubOrigin("https://192.168.1.6:8090", ""), false);
  // an empty origin never matches (the link row hides anyway)
  assert.equal(isHubOrigin("", "https://203.0.113.7:8443"), false);
});

// ---------------------------------------------------------------------------
// releaseView: the state mapping behind the block
// ---------------------------------------------------------------------------

test("nothing known yet reads as loading", () => {
  const view = releaseView(null, null);
  assert.equal(view.state, "loading");
  assert.equal(view.tone, "dim");
  assert.equal(view.labelKey, "common.loading");
  assert.equal(view.text, null);
});

test("a failed first load reads as error", () => {
  const view = releaseView(null, "boom");
  assert.equal(view.state, "error");
  assert.equal(view.tone, "err");
  assert.equal(view.labelKey, "settings.kioskStateError");
  assert.equal(view.text, null);
});

test("a failed refresh after a successful load keeps the last manifest", () => {
  const view = releaseView(release(), "boom");
  assert.equal(view.state, "ready");
  assert.equal(view.tone, "ok");
  assert.equal(view.text, "0.8.4");
});

test("versionCode 0 reads as no-release-staged", () => {
  const view = releaseView(release({ versionCode: 0, versionName: "" }), null);
  assert.equal(view.state, "none");
  assert.equal(view.tone, "dim");
  assert.equal(view.labelKey, "settings.kioskNone");
  assert.equal(view.text, null);
});

test("a staged release carries its version name as the badge text", () => {
  const view = releaseView(release(), null);
  assert.equal(view.state, "ready");
  assert.equal(view.tone, "ok");
  // the badge shows raw data (the version name), not a dictionary key
  assert.equal(view.labelKey, null);
  assert.equal(view.text, "0.8.4");
  // a malformed manifest with an empty name falls back to the numeric code
  assert.equal(releaseView(release({ versionName: "" }), null).text, "54");
});

// ---------------------------------------------------------------------------
// the dictionary contract
// ---------------------------------------------------------------------------

test("every label key the mapping can return exists in both dictionaries", () => {
  const views = [
    releaseView(null, null),
    releaseView(null, "boom"),
    releaseView(release({ versionCode: 0, versionName: "" }), null),
    releaseView(release(), null),
    releaseView(release(), "boom"),
  ];
  for (const view of views) {
    // exactly one of the two label channels is filled
    assert.equal(view.labelKey !== null, view.text === null);
    if (view.labelKey === null) continue;
    for (const lang of Object.keys(DICTIONARIES)) {
      assert.ok(view.labelKey in DICTIONARIES[lang], `${lang} lacks ${view.labelKey}`);
    }
  }
});
