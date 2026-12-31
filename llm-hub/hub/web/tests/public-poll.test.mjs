// Public-view polling degradation (audit AUTH-CLIENT, owner directive
// 2026-12-31): the public pages poll while the owner just clicks around
// the tabs, so a failed poll must never toast the raw B.20 envelope and
// must never fire the central auth gate. Two halves:
//   - api/pollState.ts decides (pure): failure = banner on / toast off /
//     gate off, success = banner off;
//   - api/client.ts humanError maps the known envelope codes to human
//     Russian messages for the USER-ACTION toast sites (Toasts.toastErr);
//     errorText keeps the raw «code: message» form for the rest.
// Test names stay ASCII (the node 18.13 TAP lexer breaks on non-ASCII).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

const client = await loadTs("../src/api/client.ts");
test.after(client.cleanup);
const { ApiError, errorText, humanError, request, setUnauthorizedHandler } = client.mod;

const poll = await loadTs("../src/api/pollState.ts");
test.after(poll.cleanup);
const { publicPollDecision } = poll.mod;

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

// --- the humanError mapping table ----------------------------------------

test("humanError maps the known envelope codes to human Russian messages", () => {
  assert.equal(
    humanError(new ApiError(401, "unauthorized", "нет сессии")),
    "Сессия истекла, войдите заново",
  );
  // the 400 unauthorized envelope (the proxy-rewritten form) maps too
  assert.equal(
    humanError(new ApiError(400, "unauthorized", "missing or wrong credential")),
    "Сессия истекла, войдите заново",
  );
  // the motivating case of the directive: the raw toast «auth_throttled:
  // too many failed authentication attempts» on the public dashboard
  assert.equal(
    humanError(new ApiError(429, "auth_throttled", "too many failed authentication attempts")),
    "Слишком много попыток входа, подождите минуту",
  );
  assert.equal(
    humanError(new ApiError(429, "rate_limited", "too many requests from this address")),
    "Слишком много запросов, подождите",
  );
  assert.equal(
    humanError(new ApiError(503, "no_admin_token", "нет токена администратора")),
    "Админ-доступ не настроен",
  );
});

test("humanError keeps unknown codes and plain values as generic fallbacks", () => {
  // method_not_allowed / not_found stay on the raw «code: message» form
  assert.equal(
    humanError(new ApiError(405, "method_not_allowed", "нет метода")),
    "method_not_allowed: нет метода",
  );
  assert.equal(
    humanError(new ApiError(404, "not_found", "не найдено")),
    "not_found: не найдено",
  );
  // an unknown envelope code falls back the same way
  assert.equal(
    humanError(new ApiError(400, "invalid", "плохой id")),
    "invalid: плохой id",
  );
  // code-less ApiErrors, plain Errors and strings keep the errorText form
  assert.equal(humanError(new ApiError(0, "", "Сетевая ошибка")), "Сетевая ошибка");
  assert.equal(humanError(new ApiError(500, "", "упала")), "упала");
  assert.equal(humanError(new Error("сетевая")), "сетевая");
  assert.equal(humanError("строка"), "строка");
  assert.equal(humanError(42), "42");
});

test("humanError agrees with errorText on everything it does not map", () => {
  const cases = [
    new ApiError(405, "method_not_allowed", "нет метода"),
    new ApiError(404, "not_found", "не найдено"),
    new ApiError(0, "", "Сетевая ошибка"),
    new Error("сетевая"),
    "строка",
    42,
  ];
  for (const c of cases) {
    assert.equal(humanError(c), errorText(c), "humanError must fall back to errorText for " + String(c));
  }
});

// --- the polling decision helper (api/pollState.ts) ----------------------

test("a public-view poll failure yields banner-on, toast-off, gate-off", () => {
  const failures = [
    new ApiError(0, "", "Сетевая ошибка"),
    new ApiError(429, "rate_limited", "too many requests from this address"),
    new ApiError(429, "auth_throttled", "too many failed authentication attempts"),
    new ApiError(401, "unauthorized", "нет сессии"),
    new ApiError(500, "", "упала"),
    new Error("сетевая"),
    "строка",
  ];
  for (const err of failures) {
    assert.deepEqual(
      publicPollDecision(err),
      { banner: true, toast: false, gate: false },
      "a failed public poll must be banner-only: " + String(err),
    );
  }
});

test("a public-view poll success yields banner-off", () => {
  assert.deepEqual(publicPollDecision(null), { banner: false, toast: false, gate: false });
  assert.deepEqual(publicPollDecision(undefined), { banner: false, toast: false, gate: false });
});

test("a rate_limited failure on a skipAuthGate read never reaches the gate", async (t) => {
  // the owner-complaint shape: the throttle window armed, every poll
  // answered 429 — the public read opts out of the gate and the decision
  // keeps the toast off (the banner covers it)
  installWindow(t);
  installFetch(
    t,
    async () =>
      mockResponse(429, '{"error":"rate_limited","message":"too many requests from this address"}'),
  );
  const seen = [];
  setUnauthorizedHandler(() => seen.push(1));
  t.after(() => setUnauthorizedHandler(null));
  let caught = null;
  try {
    await request("GET", "/api/status", undefined, { skipAuthGate: true });
  } catch (err) {
    caught = err;
  }
  assert.ok(caught instanceof ApiError, "the read must still reject");
  assert.equal(caught.code, "rate_limited");
  assert.equal(seen.length, 0, "the gate must stay quiet for a public read");
  assert.deepEqual(publicPollDecision(caught), { banner: true, toast: false, gate: false });
});

// --- the source pins of the wiring ---------------------------------------

test("the public views pass skipAuthGate on every poll read and never toast", () => {
  const dash = readFileSync(new URL("../src/views/DashboardView.tsx", import.meta.url), "utf8");
  assert.match(dash, /getHistory\(winRef\.current,\s*\{\s*skipAuthGate:\s*true\s*\}\)/);
  assert.match(dash, /getStatus\(\{\s*skipAuthGate:\s*true\s*\}\)/);
  assert.match(dash, /publicPollDecision/);
  assert.match(dash, /ConnBanner/);
  assert.doesNotMatch(dash, /toastErr/, "the dashboard polls must not toast");

  const state = readFileSync(new URL("../src/views/StateView.tsx", import.meta.url), "utf8");
  assert.match(state, /getStatus\(\{\s*skipAuthGate:\s*true\s*\}\)/);
  assert.match(state, /publicPollDecision/);
  assert.match(state, /ConnBanner/);
  assert.doesNotMatch(state, /toastErr/, "the state refetches must not toast");

  const stats = readFileSync(new URL("../src/views/StatsView.tsx", import.meta.url), "utf8");
  assert.match(stats, /getStats\(params,\s*\{\s*skipAuthGate:\s*true\s*\}\)/);
  assert.match(stats, /getToolcalls\(params,\s*\{\s*skipAuthGate:\s*true\s*\}\)/);
  assert.match(stats, /publicPollDecision/);
  assert.match(stats, /ConnBanner/);
  assert.doesNotMatch(stats, /toastErr/, "the stats reads must not toast");
});

test("the toast layer humanizes the known envelope codes", () => {
  const toasts = readFileSync(new URL("../src/components/Toasts.tsx", import.meta.url), "utf8");
  assert.match(toasts, /humanError\(err\)/, "toastErr must read through humanError");
});

test("the settings view carries no polling loop (the first 401 cannot storm)", () => {
  // item 3 of the directive: no interval exists to clear — every section
  // loads once on mount. The SETTINGS-PUBLIC batch replaced the gate
  // contract below: the page never redirects on its own — the session-state
  // machine decides what renders, and every request opts out of the central
  // gate (a 401 read fails silently, a 401 save toasts through toastErr)
  const settings = readFileSync(new URL("../src/views/SettingsView.tsx", import.meta.url), "utf8");
  assert.doesNotMatch(settings, /setInterval/, "an admin view must not grow a polling loop");
  // the shared opts constant carries the flag (SETTINGS-PUBLIC): every
  // admin request of the page passes it, so the page itself never parks
  // the app on /login (the settings-public test pins every call site)
  assert.match(settings, /skipAuthGate:\s*true/);
  assert.doesNotMatch(settings, /\breplace\(/, "the page must not navigate on its own");
});

test("the central gate stays installed and parks once on /login", () => {
  const app = readFileSync(new URL("../src/App.tsx", import.meta.url), "utf8");
  assert.match(app, /setUnauthorizedHandler/);
  assert.match(app, /replace\("\/login\?session=expired"\)/);
  // the stay-put guard: after the first redirect the pathname is /login,
  // so every later 401 of the same episode parks silently (no duplicates)
  assert.match(app, /window\.location\.pathname === "\/login"/);
});
