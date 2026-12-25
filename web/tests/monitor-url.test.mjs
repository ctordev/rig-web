// monitorUrl() scheme pin: the engine link must stay http: even when the page
// itself is served over https — the Strata engine listens on plain http only,
// and top-level navigation from an https page to http is allowed by browsers
// (mixed-content restrictions apply to subresource fetches, not navigations).
// No DOM, no React: esbuild bundles the real client.ts through loadTs with a
// minimal window stub (same pattern as auth.test.mjs).
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

// window stub BEFORE the bundle loads: monitorUrl() reads
// window.location.hostname. The stub page scheme is deliberately https: the
// link must not inherit it.
globalThis.window = {
  location: { protocol: "https:", hostname: "rig.example", hash: "", pathname: "/", search: "" },
  setTimeout: (fn, ms) => setTimeout(fn, ms),
  clearTimeout: (id) => clearTimeout(id),
};

const { mod, cleanup } = await loadTs("../src/api/client.ts");
after(cleanup);

test("monitorUrl keeps the http scheme on an https page", () => {
  assert.equal(mod.monitorUrl(8080), "http://rig.example:8080/#monitor");
  assert.equal(mod.monitorUrl(9000), "http://rig.example:9000/#monitor");
});

test("monitorUrl falls back to port 8080 for missing or invalid ports", () => {
  assert.equal(mod.monitorUrl(null), "http://rig.example:8080/#monitor");
  assert.equal(mod.monitorUrl(undefined), "http://rig.example:8080/#monitor");
  assert.equal(mod.monitorUrl(0), "http://rig.example:8080/#monitor");
  assert.equal(mod.monitorUrl(-1), "http://rig.example:8080/#monitor");
});
