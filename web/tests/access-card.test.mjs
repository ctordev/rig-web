// AccessCard reveal-QR target tests in node:test: the «Показать» dialog's QR
// must encode the provisionUrl-wrapped target (<origin>/#prov=<code>), the
// shape the kiosk strict parser (net/ProvisionPayload) accepts — the raw-code
// regression (audit N29) that left the LAN reveal provisioning path dead.
// No DOM, no React renderer: esbuild bundles the real component source and
// the tests call the pure revealQrTarget function.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { createRequire } from "node:module";

// The shared helpers.mjs loader bundles for platform=node; AccessCard pulls
// in qrcode, whose NODE entry require()s fs (its renderer modules) — the
// ESM bundle cannot do that. The app itself is bundled for the browser, so
// the test mirrors the app's resolution: platform=browser picks qrcode's
// fs-free browser build.
const require = createRequire(new URL("../package.json", import.meta.url));
const { build } = require("esbuild");

const tempBase = existsSync("/tmp/opencode") ? "/tmp/opencode" : tmpdir();
const dir = await mkdtemp(join(tempBase, "rig-web-ac-test-"));
const outfile = join(dir, "mod.mjs");
await build({
  entryPoints: [
    fileURLToPath(new URL("../src/components/AccessCard.tsx", import.meta.url)),
  ],
  outfile,
  bundle: true,
  format: "esm",
  platform: "browser",
  logLevel: "silent",
});
after(() => {
  rm(dir, { recursive: true, force: true });
});

// minimal window stub BEFORE the bundle loads (relay.test.mjs shape): the
// timer stubs cover the api modules in the bundle graph, and location.origin
// is the rig origin revealQrTarget wraps the fresh code with.
globalThis.window = {
  setTimeout: (fn, ms) => setTimeout(fn, ms),
  clearTimeout: (id) => clearTimeout(id),
  location: { origin: "https://rig.example:8090" },
};

const mod = await import(pathToFileURL(outfile).href);
const { revealQrTarget } = mod;

/** a reveal-answer fixture: the secret never travels in the QR */
function revealedAnswer(code) {
  return { secret: "SECRET-VALUE", name: "kiosk-1", provision_code: code };
}

test("the reveal QR target is the provisionUrl-wrapped fresh code", () => {
  const target = revealQrTarget(revealedAnswer("CODE42"));
  // the kiosk strict parser's two pins: an https origin + the #prov= fragment
  assert.ok(
    target.startsWith("https://"),
    `expected an https origin, got ${target}`,
  );
  assert.ok(target.includes("#prov="), `expected a #prov= fragment, got ${target}`);
  // the exact shape: the rig origin the user sees + the one-time code
  assert.equal(target, "https://rig.example:8090/#prov=CODE42");
  // the secret never travels in the QR
  assert.ok(!target.includes("SECRET-VALUE"), "the secret must not be encoded");
});

test("the raw code is NOT the target (the N29 regression)", () => {
  // the dead path: the QR used to encode the bare provision_code, which the
  // kiosk parser rejects (NOT_HTTPS/NO_FRAGMENT) — the wrapper is the fix
  const target = revealQrTarget(revealedAnswer("CODE42"));
  assert.notEqual(target, "CODE42");
});

test("no answer yet: null (the hook resets the QR)", () => {
  // the dialog opens in the loading state (answer=null) and a 409/error
  // answer carries no code: both hide the QR until a fresh answer lands
  assert.equal(revealQrTarget(null), null);
  assert.equal(revealQrTarget(undefined), null);
});
