// settings-form.test.mjs — the settings form contract (T-N follow-up to
// the idle batch, report-idle.md): the health+limits form mirrors GET
// /api/settings field by field and its save body ALWAYS carries
// limits.stream_idle_timeout_s. The server replaces the whole limits
// block on PUT, so a field missing from the body resets to zero — the
// gap this batch closes: a save used to drop the field and silently
// disable the stream idle cut. The real view source is bundled and
// exercised (no DOM: only the two pure form helpers run).
//
// Build note: the shared loadTs harness cannot bundle this view — its
// import graph reaches QrImage.tsx -> qrcode, and that package requires
// node builtins ("fs") at module scope, which an ESM bundle rejects
// ("Dynamic require ... is not supported"). The build below replaces
// qrcode with a throwing stub through an esbuild plugin: nothing renders
// in this test, so the stub is never called, and the bundle stays
// self-contained (no external runtime resolution from the temp dir).
import test from "node:test";
import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { build } from "esbuild";

const qrcodeStub = {
  name: "qrcode-stub",
  setup(b) {
    b.onResolve({ filter: /^qrcode$/ }, () => ({ path: "qrcode", namespace: "qrcode-stub" }));
    b.onLoad({ filter: /.*/, namespace: "qrcode-stub" }, () => ({
      contents:
        "export function create() { throw new Error('qrcode stub'); }\n" +
        "export function toDataURL() { throw new Error('qrcode stub'); }\n",
      loader: "js",
    }));
  },
};

const tempBase = existsSync("/tmp/opencode") ? "/tmp/opencode" : tmpdir();
const dir = await mkdtemp(join(tempBase, "llm-hub-settings-form-"));
const outfile = join(dir, "mod.mjs");
await build({
  entryPoints: [fileURLToPath(new URL("../src/views/SettingsView.tsx", import.meta.url))],
  outfile,
  bundle: true,
  format: "esm",
  platform: "node",
  target: "node18",
  plugins: [qrcodeStub],
  logLevel: "silent",
});
const { settingsFormFrom, settingsPutBody } = await import(pathToFileURL(outfile).href);
test.after(() => rm(dir, { recursive: true, force: true }));

/** a full GET /api/settings payload with the idle field set to a custom
 *  value (the §5.2 default is 120; 45 keeps it obviously custom) */
const SETTINGS_RESPONSE = {
  health: {
    probes_enabled: true,
    probe_interval_s: 60,
    probe_max_tokens: 16,
    probe_daily_token_cap: 1000,
    fail_threshold: 3,
    recover_threshold: 2,
    retry_statuses: [429, 500],
    models_refresh_s: 300,
    degraded_error_rate_pct: 20,
    degraded_window_s: 60,
  },
  limits: {
    max_body_bytes: 1048576,
    read_header_timeout_s: 5,
    idle_timeout_s: 30,
    stream_idle_timeout_s: 45,
    stream_max_duration_s: 1800,
    stream_max_bytes: 268435456,
    sse_clients_max: 64,
    auth_throttle: { attempts_per_minute: 10, retry_after_s: 60 },
  },
};

test("the settings form state includes stream_idle_timeout_s from GET", () => {
  const form = settingsFormFrom(SETTINGS_RESPONSE);
  assert.equal(form["lm-stream-idle"], "45");
});

test("the form keeps an explicit 0 (the documented disabled value)", () => {
  const s = JSON.parse(JSON.stringify(SETTINGS_RESPONSE));
  s.limits.stream_idle_timeout_s = 0;
  const form = settingsFormFrom(s);
  assert.equal(form["lm-stream-idle"], "0");
});

test("the PUT body always serializes limits.stream_idle_timeout_s", () => {
  const body = settingsPutBody(settingsFormFrom(SETTINGS_RESPONSE), true);
  assert.ok(
    Object.prototype.hasOwnProperty.call(body.limits, "stream_idle_timeout_s"),
    "PUT body must carry stream_idle_timeout_s (the server resets absent fields to 0)",
  );
  assert.equal(body.limits.stream_idle_timeout_s, 45);
});

test("an emptied field serializes 0 (disabled), never undefined", () => {
  const form = settingsFormFrom(SETTINGS_RESPONSE);
  form["lm-stream-idle"] = "";
  const body = settingsPutBody(form, true);
  assert.equal(body.limits.stream_idle_timeout_s, 0);
});

test("the save body keeps every neighbouring limits and health field", () => {
  const body = settingsPutBody(settingsFormFrom(SETTINGS_RESPONSE), true);
  for (const key of [
    "max_body_bytes",
    "read_header_timeout_s",
    "idle_timeout_s",
    "stream_max_duration_s",
    "stream_max_bytes",
    "sse_clients_max",
  ]) {
    assert.ok(
      Object.prototype.hasOwnProperty.call(body.limits, key),
      `limits.${key} missing from the PUT body`,
    );
  }
  assert.deepEqual(body.limits.auth_throttle, {
    attempts_per_minute: 10,
    retry_after_s: 60,
  });
  assert.equal(body.health.probe_interval_s, 60);
  assert.deepEqual(body.health.retry_statuses, [429, 500]);
  assert.equal(body.health.probes_enabled, true);
});
