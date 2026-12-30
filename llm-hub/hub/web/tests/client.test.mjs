// API client contract tests (plan §10.2, §12.1): the CSRF header and
// same-origin credentials on every call, the B.20 {error, message} envelope
// as a thrown ApiError, the central auth gate (any 401 + the 400
// unauthorized envelope) and the timeout guard.
import test from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/api/client.ts");
test.after(cleanup);
const { request, ApiError, errorText, setUnauthorizedHandler, isUnauthorizedError } = mod;

let lastCall = null;

function mockResponse(status, body) {
  return {
    ok: status >= 200 && status < 300,
    status,
    text: async () => body,
  };
}

/** install a fetch mock that records the last call; restored after the test */
function installFetch(t, handler) {
  const prev = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    lastCall = { url, init };
    return handler(url, init);
  };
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

test("GET carries X-Hub-UI and same-origin credentials, no body", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(204, ""));
  const out = await request("GET", "/api/status");
  assert.equal(out, null);
  assert.equal(lastCall.url, "/api/status");
  assert.equal(lastCall.init.headers["X-Hub-UI"], "1");
  assert.equal(lastCall.init.credentials, "same-origin");
  assert.equal(lastCall.init.headers["Content-Type"], undefined);
  assert.equal(lastCall.init.body, undefined);
});

test("POST serializes the JSON body with the content type", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(204, ""));
  await request("POST", "/api/gateways", { id: "gw1", paid: true });
  assert.equal(lastCall.init.headers["Content-Type"], "application/json");
  assert.equal(lastCall.init.body, '{"id":"gw1","paid":true}');
  assert.equal(lastCall.init.headers["X-Hub-UI"], "1");
});

test("the {error, message} envelope becomes an ApiError", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(400, '{"error":"invalid","message":"плохой id"}'));
  await assert.rejects(request("POST", "/api/aliases", {}), (err) => {
    assert.ok(err instanceof ApiError);
    assert.equal(err.status, 400);
    assert.equal(err.code, "invalid");
    assert.equal(err.message, "плохой id");
    return true;
  });
});

test("a plain-text error body passes through as the message", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(500, "внутренняя ошибка"));
  await assert.rejects(request("GET", "/api/status"), (err) => {
    assert.ok(err instanceof ApiError);
    assert.equal(err.status, 500);
    assert.equal(err.code, "");
    assert.equal(err.message, "внутренняя ошибка");
    return true;
  });
});

test("a 200 with an empty body resolves null", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(200, ""));
  assert.equal(await request("GET", "/api/qr/lan"), null);
});

test("a 200 with broken JSON throws an ApiError", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(200, "{oops"));
  await assert.rejects(request("GET", "/api/status"), (err) => {
    assert.ok(err instanceof ApiError);
    assert.equal(err.status, 200);
    assert.match(err.message, /Некорректный JSON/);
    return true;
  });
});

test("a 401 invokes the unauthorized handler, then throws", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(401, '{"error":"unauthorized","message":"нет сессии"}'));
  const seen = [];
  setUnauthorizedHandler(() => seen.push(1));
  t.after(() => setUnauthorizedHandler(null));
  await assert.rejects(request("GET", "/api/status"), (err) => {
    assert.ok(err instanceof ApiError);
    assert.equal(err.status, 401);
    return true;
  });
  assert.equal(seen.length, 1);
});

test("a 400 unauthorized envelope invokes the unauthorized handler too", async (t) => {
  // a deployment behind a status-rewriting proxy surfaces the §10.1
  // auth-scope envelope as 400 — the session-lost state must still park
  // the app on the login view instead of toasting every poll
  installWindow(t);
  installFetch(
    t,
    async () => mockResponse(400, '{"error":"unauthorized","message":"missing or wrong credential for this scope"}'),
  );
  const seen = [];
  setUnauthorizedHandler(() => seen.push(1));
  t.after(() => setUnauthorizedHandler(null));
  await assert.rejects(request("GET", "/api/status"), (err) => {
    assert.ok(err instanceof ApiError);
    assert.equal(err.status, 400);
    assert.equal(err.code, "unauthorized");
    return true;
  });
  assert.equal(seen.length, 1);
});

test("a 400 with another code does NOT invoke the unauthorized handler", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(400, '{"error":"invalid","message":"плохой id"}'));
  const seen = [];
  setUnauthorizedHandler(() => seen.push(1));
  t.after(() => setUnauthorizedHandler(null));
  await assert.rejects(request("GET", "/api/status"));
  assert.equal(seen.length, 0);
});

test("isUnauthorizedError: any 401 and the 400 unauthorized envelope only", () => {
  assert.ok(isUnauthorizedError(new ApiError(401, "unauthorized", "нет сессии")));
  // a failed login itself answers 401 invalid_credentials — still an auth
  // error for the gate (the App handler stays put when already on /login)
  assert.ok(isUnauthorizedError(new ApiError(401, "invalid_credentials", "wrong admin token")));
  assert.ok(isUnauthorizedError(new ApiError(400, "unauthorized", "missing or wrong credential")));
  assert.ok(!isUnauthorizedError(new ApiError(400, "invalid", "плохой id")));
  assert.ok(!isUnauthorizedError(new ApiError(403, "forbidden", "credential not allowed")));
  assert.ok(!isUnauthorizedError(new ApiError(503, "no_admin_token", "нет токена")));
  assert.ok(!isUnauthorizedError(new ApiError(0, "", "Запрос отменён")));
  assert.ok(!isUnauthorizedError(new Error("сетевая")));
  assert.ok(!isUnauthorizedError(null));
  assert.ok(!isUnauthorizedError("401"));
});

test("the timeout guard aborts a hung request", async (t) => {
  installWindow(t);
  const prev = globalThis.fetch;
  globalThis.fetch = (_url, init) =>
    new Promise((_resolve, reject) => {
      init.signal.addEventListener("abort", () => {
        const e = new Error("aborted");
        e.name = "AbortError";
        reject(e);
      });
    });
  t.after(() => {
    globalThis.fetch = prev;
  });
  await assert.rejects(request("GET", "/api/status", undefined, { timeoutMs: 5 }), (err) => {
    assert.ok(err instanceof ApiError);
    assert.equal(err.status, 0);
    assert.match(err.message, /Превышено время ожидания/);
    return true;
  });
});

test("errorText formats ApiError as 'code: message' (the vanilla toastErr)", () => {
  assert.equal(errorText(new ApiError(400, "invalid", "плохой id")), "invalid: плохой id");
  assert.equal(errorText(new ApiError(500, "", "упала")), "упала");
  // an ApiError without a message falls back to the status
  assert.equal(errorText(new ApiError(502, "", "")), "HTTP 502");
  assert.equal(errorText(new Error("сетевая")), "сетевая");
  assert.equal(errorText("строка"), "строка");
  assert.equal(errorText("   "), "Неизвестная ошибка");
  assert.equal(errorText(42), "42");
});
