// Relay status tests in node:test: the pure hub-QR target helper
// (relayQrTargets — the hiding rule of the second «Через хаб» QR on the
// «Доступ» card) and the fetchRelayStatus endpoint wiring. No DOM, no React
// renderer: esbuild bundles the real source through loadTs.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

// minimal window stub BEFORE the bundle loads: client.ts's withTimeout reads
// window.setTimeout/clearTimeout when a request runs; i18n and the rest guard
// every DOM touch themselves (localStorage is absent here — storageGet's
// try/catch reads it as «nothing stored»).
globalThis.window = {
  setTimeout: (fn, ms) => setTimeout(fn, ms),
  clearTimeout: (id) => clearTimeout(id),
};

const relay = await loadTs("../src/api/relay.ts");
// the provisionUrl helper the hub targets must equal: the second QR uses the
// SAME format as the LAN one (<origin>/#prov=<code>), only the origin differs
const auth = await loadTs("../src/api/auth.ts");
after(() => {
  relay.cleanup();
  auth.cleanup();
});

const { relayQrTargets, fetchRelayStatus } = relay.mod;
const { provisionUrl } = auth.mod;

/** a valid status fixture: the relay is up through the public hub */
function relayStatus(overrides = {}) {
  return {
    enabled: true,
    url: "hub.example.net:8443",
    connected: true,
    last_error: null,
    public_url: "https://hub.example.net:8443",
    ...overrides,
  };
}

// ---------------------------------------------------------------------------
// relayQrTargets: the second QR's hiding rule
// ---------------------------------------------------------------------------

test("enabled + public_url + code: one target equal to provisionUrl(public_url, code)", () => {
  const s = relayStatus();
  const targets = relayQrTargets(s, "CODE42");
  // exactly the LAN-QR shape through the same helper: <origin>/#prov=<code>
  assert.deepEqual(targets, [provisionUrl(s.public_url, "CODE42")]);
  assert.deepEqual(targets, ["https://hub.example.net:8443/#prov=CODE42"]);
});

test("the target does not depend on the connection state", () => {
  // the chip colours by connected, the QR hides by enabled/public_url/code
  // only: a configured-but-down relay still offers the hub QR
  const targets = relayQrTargets(relayStatus({ connected: false }), "CODE42");
  assert.deepEqual(targets, ["https://hub.example.net:8443/#prov=CODE42"]);
});

test("enabled=false hides the block (empty array)", () => {
  // the whole relay is off: nothing to point the kiosk at
  assert.deepEqual(
    relayQrTargets(relayStatus({ enabled: false, url: null, connected: false, public_url: null }), "CODE42"),
    [],
  );
  // and the origin alone does not resurrect it
  assert.deepEqual(relayQrTargets(relayStatus({ enabled: false }), "CODE42"), []);
});

test("public_url=null hides the block (the dev ws:// relay)", () => {
  // a dev relay speaks ws:// on loopback: no https origin exists and the
  // kiosk provisioner would refuse an http origin (NOT_HTTPS)
  assert.deepEqual(relayQrTargets(relayStatus({ public_url: null }), "CODE42"), []);
});

test("an empty or missing code hides the block", () => {
  const s = relayStatus();
  assert.deepEqual(relayQrTargets(s, ""), []);
  assert.deepEqual(relayQrTargets(s, "   "), []);
  assert.deepEqual(relayQrTargets(s), []);
});

test("a null status hides the block (never answered)", () => {
  assert.deepEqual(relayQrTargets(null, "CODE42"), []);
  assert.deepEqual(relayQrTargets(null), []);
});

// ---------------------------------------------------------------------------
// fetchRelayStatus: the endpoint wiring
// ---------------------------------------------------------------------------

test("fetchRelayStatus GETs /api/relay/status and passes the answer through", async () => {
  const calls = [];
  const body = {
    enabled: true,
    url: "hub.example.net:8443",
    connected: true,
    last_error: null,
    public_url: "https://hub.example.net:8443",
  };
  globalThis.fetch = async (url, init) => {
    calls.push({ url, method: init?.method });
    return { ok: true, status: 200, text: async () => JSON.stringify(body) };
  };
  const s = await fetchRelayStatus();
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, "/api/relay/status");
  assert.equal(calls[0].method, undefined, "a bare GET");
  assert.deepEqual(s, body);
});
