// Public-page auth degradation (audit N151): the stats page is public
// nav, but GET /api/toolcalls stays admin-scoped (the owner table is
// untouched). The client must let a view opt out of the central auth
// gate (RequestOptions.skipAuthGate) so an anonymous visitor degrades to
// a section hint instead of being ejected to /login behind a false
// «session expired» banner.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/api/client.ts");
test.after(cleanup);
const { request, ApiError, setUnauthorizedHandler } = mod;

function mockResponse(status, body) {
  return {
    ok: status >= 200 && status < 300,
    status,
    text: async () => body,
  };
}

function installFetch(t, handler) {
  const prev = globalThis.fetch;
  globalThis.fetch = async (url, init) => handler(url, init);
  t.after(() => {
    globalThis.fetch = prev;
  });
}

/** the client resolves its timers through window (browser) — stub it */
function installWindow(t) {
  const had = Object.prototype.hasOwnProperty.call(globalThis, "window");
  const prev = globalThis.window;
  globalThis.window = {
    setTimeout: (fn, ms) => setTimeout(fn, ms),
    clearTimeout: (id) => clearTimeout(id),
  };
  t.after(() => {
    if (had) globalThis.window = prev;
    else delete globalThis.window;
  });
}

const UNAUTHORIZED_401 = '{"error":"unauthorized","message":"нет сессии"}';
const UNAUTHORIZED_400 = '{"error":"unauthorized","message":"missing or wrong credential for this scope"}';

test("skipAuthGate suppresses the central auth gate on a 401", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(401, UNAUTHORIZED_401));
  const seen = [];
  setUnauthorizedHandler(() => seen.push(1));
  t.after(() => setUnauthorizedHandler(null));
  await assert.rejects(
    request("GET", "/api/toolcalls", undefined, { skipAuthGate: true }),
    (err) => {
      assert.ok(err instanceof ApiError);
      assert.equal(err.status, 401);
      return true;
    },
  );
  assert.equal(seen.length, 0, "the gate must stay quiet: the view degrades on its own");
});

test("skipAuthGate covers the 400 unauthorized envelope too", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(400, UNAUTHORIZED_400));
  const seen = [];
  setUnauthorizedHandler(() => seen.push(1));
  t.after(() => setUnauthorizedHandler(null));
  await assert.rejects(
    request("GET", "/api/toolcalls", undefined, { skipAuthGate: true }),
    (err) => {
      assert.ok(err instanceof ApiError);
      assert.equal(err.code, "unauthorized");
      return true;
    },
  );
  assert.equal(seen.length, 0);
});

test("without skipAuthGate a 401 still parks the app on /login", async (t) => {
  // the regression pair: the opt-out must not weaken the default gate
  installWindow(t);
  installFetch(t, async () => mockResponse(401, UNAUTHORIZED_401));
  const seen = [];
  setUnauthorizedHandler(() => seen.push(1));
  t.after(() => setUnauthorizedHandler(null));
  await assert.rejects(request("GET", "/api/toolcalls"));
  assert.equal(seen.length, 1);
});

test("the client source threads skipAuthGate through RequestOptions and getToolcalls", () => {
  // source-level pin (node --test setup): the option exists on the shared
  // RequestOptions, request() honours it in the central gate, and the
  // toolcall read keeps passing its opts through (the window query moved
  // to the shared StatsQueryParams shape — owner task 2026-12-31)
  const src = readFileSync(new URL("../src/api/client.ts", import.meta.url), "utf8");
  assert.match(src, /skipAuthGate\?:\s*boolean/, "RequestOptions.skipAuthGate missing");
  assert.match(src, /skipAuthGate\s*=\s*false/, "request() must destructure skipAuthGate with a false default");
  assert.match(src, /!skipAuthGate\s*&&\s*isUnauthorizedError/, "the gate must fire only when NOT skipped");
  const fn = src.match(/export function getToolcalls\([\s\S]*?\n\}/);
  assert.ok(fn, "getToolcalls not found");
  assert.match(fn[0], /query:\s*StatsQueryParams/);
  assert.match(fn[0], /opts\?:\s*RequestOptions\)/, "getToolcalls must accept RequestOptions");
  assert.match(fn[0], /,\s*undefined,\s*opts\)/, "getToolcalls must thread opts into request()");
});

test("StatsView opts the toolcall read out of the auth gate", () => {
  const src = readFileSync(new URL("../src/views/StatsView.tsx", import.meta.url), "utf8");
  assert.match(
    src,
    /getToolcalls\(params,\s*\{\s*skipAuthGate:\s*true\s*\}\)/,
    "StatsView must call getToolcalls with skipAuthGate: true",
  );
  // the anonymous 401 degrades to a local hint, not a toast or a redirect
  assert.match(src, /setToolsDenied\(true\)/);
  assert.match(src, /войдите для подробностей/);
});
