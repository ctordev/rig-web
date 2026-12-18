import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/views/modelsLogic.ts");
after(cleanup);
const {
  DEFAULT_PENDING_TIMEOUT_MS,
  loadingTtlMs,
  pendingExpired,
  serverGuardsPending,
  serverLoadingElapsedMs,
  serverNowMs,
} = mod;

const pending = { id: "m", startedAt: 1_000_000 };

test("loadingTtlMs prefers the server TTL", () => {
  assert.equal(loadingTtlMs({ ttl_sec: 600 }), 600_000);
});

test("loadingTtlMs falls back for old/invalid backends", () => {
  assert.equal(loadingTtlMs(null), DEFAULT_PENDING_TIMEOUT_MS);
  assert.equal(loadingTtlMs({}), DEFAULT_PENDING_TIMEOUT_MS);
  assert.equal(loadingTtlMs({ ttl_sec: 0 }), DEFAULT_PENDING_TIMEOUT_MS);
  assert.equal(loadingTtlMs({ ttl_sec: -5 }), DEFAULT_PENDING_TIMEOUT_MS);
});

test("an active server guard never expires the local wait", () => {
  const loading = { model_id: "m", since: 1, ttl_sec: 1 };
  assert.equal(serverGuardsPending(loading, "m"), true);
  assert.equal(pendingExpired(pending, loading, pending.startedAt + 999_999), false);
});

test("without a guard the server TTL bounds the wait", () => {
  const loading = { model_id: "other", since: 1, ttl_sec: 10 };
  assert.equal(pendingExpired(pending, loading, pending.startedAt + 10_001), true);
  assert.equal(pendingExpired(pending, loading, pending.startedAt + 9_000), false);
});

test("without any server info the legacy 5-minute fallback applies", () => {
  assert.equal(
    pendingExpired(pending, null, pending.startedAt + DEFAULT_PENDING_TIMEOUT_MS + 1),
    true,
  );
  assert.equal(
    pendingExpired(pending, null, pending.startedAt + DEFAULT_PENDING_TIMEOUT_MS - 1),
    false,
  );
});

test("serverNowMs uses the snapshot clock, not the browser clock", () => {
  assert.equal(serverNowMs(1_700_000_000, 123), 1_700_000_000_000);
  assert.equal(serverNowMs(null, 123), 123);
  assert.equal(serverNowMs(0, 123), 123);
});

test("serverLoadingElapsedMs measures the guard on the server clock", () => {
  const loading = { model_id: "m", since: 1_700_000_000, ttl_sec: 300 };
  // browser clock is an hour ahead: elapsed must still be 30 s
  const localNow = 1_700_003_600_000 + 30_000;
  assert.equal(serverLoadingElapsedMs(loading, 1_700_000_030, localNow), 30_000);
  // no snapshot yet -> local fallback
  assert.equal(serverLoadingElapsedMs(loading, null, localNow), 3_630_000);
  // a frame older than the guard start never goes negative
  assert.equal(serverLoadingElapsedMs(loading, 1_699_999_999, localNow), 0);
  assert.equal(serverLoadingElapsedMs(null, 1_700_000_030, localNow), 0);
});