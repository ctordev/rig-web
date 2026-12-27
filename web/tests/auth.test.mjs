// Authorization UI tests in node:test: the #pair= hash parsing and cleanup,
// the kiosk provision URL builder, the central 401 -> login gate ->
// single-retry machinery (client.ts against a mock fetch), the device-list
// time formatter, the auth store (shallow compare, gating predicate,
// login-request plumbing) and the pair bootstrap.
// No DOM, no React renderer — esbuild bundles the real source through one
// fixture entry (tests/auth-fixture.ts) so the modules share state.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

// deterministic date rendering (the machine zone would shift the stamps)
process.env.TZ = "UTC";

// minimal window stub BEFORE the bundle loads: client.ts's withTimeout reads
// window.setTimeout, i18n probes window.localStorage (guarded), the pair
// helpers read window.location/history. No document: every module guards it.
globalThis.window = {
  location: { hash: "", pathname: "/", search: "" },
  history: { state: null, replaceState: () => {} },
  setTimeout: (fn, ms) => setTimeout(fn, ms),
  clearTimeout: (id) => clearTimeout(id),
};

const { mod, cleanup } = await loadTs("./auth-fixture.ts");
after(cleanup);

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

/** Response stand-ins: jsonOrThrow reads .ok/.status/.text() only. */
function resJson(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    text: async () => JSON.stringify(body),
  };
}
function res401(error = "authentication required") {
  return resJson({ ok: false, error }, 401);
}
function res404() {
  return resJson({ ok: false, error: "not found" }, 404);
}

/** replace the window stub with a recorded location/history pair */
function stubWindow(loc, replaced) {
  globalThis.window = {
    ...globalThis.window,
    location: { ...loc },
    history: {
      state: null,
      replaceState(_state, _title, url) {
        replaced.push(url);
      },
    },
  };
}

/** wait until pred() holds (the concurrent-401 tests park requests on the
 *  gate and must observe that before settling the flow) */
async function until(pred, timeoutMs = 2000) {
  const start = Date.now();
  while (!pred()) {
    if (Date.now() - start > timeoutMs) throw new Error("condition timed out");
    await new Promise((r) => setTimeout(r, 5));
  }
}

/** the shared-state resets between tests (one bundle = one module state) */
function resetAuth() {
  mod.setLoginFlow(null);
  mod.setAuthStatus(null);
  mod.clearPendingLoginRequest();
  // the window stub goes back to the pristine baseline: stubWindow() in the
  // pair tests leaves a hash behind, and a later test must not see it
  globalThis.window = {
    location: { hash: "", pathname: "/", search: "" },
    history: { state: null, replaceState: () => {} },
    setTimeout: (fn, ms) => setTimeout(fn, ms),
    clearTimeout: (id) => clearTimeout(id),
  };
}

// ---------------------------------------------------------------------------
// parsePairCode: the #pair=<code> fragment parser
// ---------------------------------------------------------------------------

test("parsePairCode extracts the code from the location hash", () => {
  assert.equal(mod.parsePairCode("#pair=abc123"), "abc123");
  // a fragment without the leading # is tolerated (the callers pass it as is)
  assert.equal(mod.parsePairCode("pair=abc123"), "abc123");
  assert.equal(mod.parsePairCode("#pair=abc&next=1"), "abc");
  // the backend's token_urlsafe alphabet survives untouched
  assert.equal(mod.parsePairCode("#pair=AbC-_123"), "AbC-_123");
  // empty / whitespace-only codes read as absent
  assert.equal(mod.parsePairCode("#pair="), null);
  assert.equal(mod.parsePairCode("#pair=%20"), null);
  assert.equal(mod.parsePairCode("#other=1"), null);
  assert.equal(mod.parsePairCode("#"), null);
  assert.equal(mod.parsePairCode(""), null);
});

// ---------------------------------------------------------------------------
// clearPairHash: the fragment scrub (no history entry, no navigation)
// ---------------------------------------------------------------------------

test("clearPairHash replaces the URL without the fragment", () => {
  const replaced = [];
  stubWindow({ hash: "#pair=secret", pathname: "/", search: "" }, replaced);
  mod.clearPairHash();
  assert.deepEqual(replaced, ["/"]);
  // the query survives, the fragment does not
  stubWindow({ hash: "#pair=secret", pathname: "/x", search: "?a=1" }, replaced);
  mod.clearPairHash();
  assert.deepEqual(replaced, ["/", "/x?a=1"]);
});

// ---------------------------------------------------------------------------
// provisionUrl: the kiosk QR target (origin + one-time code, never the secret)
// ---------------------------------------------------------------------------

test("provisionUrl builds the kiosk QR target: origin + #prov=code", () => {
  // the rig base URL the user sees is window.location.origin; the one-time
  // provision code rides in the #prov fragment for the kiosk app to exchange
  assert.equal(mod.provisionUrl("http://192.168.1.6:8090", "CODE42"),
               "http://192.168.1.6:8090/#prov=CODE42");
  // the token_urlsafe alphabet needs no escaping in a fragment
  assert.equal(mod.provisionUrl("https://rig.local", "AbC-_123"),
               "https://rig.local/#prov=AbC-_123");
  // an empty code still produces the fragment shape (the server answers 400)
  assert.equal(mod.provisionUrl("http://rig.local:8090", ""),
               "http://rig.local:8090/#prov=");
});

// ---------------------------------------------------------------------------
// revealToken: the «Показать» answer (recovered secret + fresh provision code)
// ---------------------------------------------------------------------------

test("revealToken posts to the reveal route and returns the answer", async () => {
  resetAuth();
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({ url, method: init?.method });
    return resJson({ secret: "SEC", name: "phone", provision_code: "CODE42" });
  };
  const answer = await mod.revealToken("abc 123");
  // the id is URI-encoded, the method is POST, the answer passes through as
  // is (the dialog reads secret + provision_code straight from it)
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, "/api/auth/tokens/abc%20123/reveal");
  assert.equal(calls[0].method, "POST");
  assert.deepEqual(answer,
                   { secret: "SEC", name: "phone", provision_code: "CODE42" });
  resetAuth();
});

test("revealToken legacy 409 rejects with the server's reason", async () => {
  resetAuth();
  globalThis.fetch = async () =>
    resJson({ ok: false,
              error: "secret is not recoverable for this account" }, 409);
  // the dialog wraps the 409 into its localized line; the helper itself
  // carries the status and the server's English reason untouched
  await assert.rejects(
    mod.revealToken("deadbeef"),
    (e) =>
      e instanceof mod.ApiError &&
      e.status === 409 &&
      e.message === "secret is not recoverable for this account",
  );
  resetAuth();
});

// ---------------------------------------------------------------------------
// issuePairUrl: the reveal dialog's «URL для браузера» (fresh one-time pair URL)
// ---------------------------------------------------------------------------

test("issuePairUrl posts to the pair-url route and returns the answer", async () => {
  resetAuth();
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({ url, method: init?.method });
    return resJson({ ok: true,
                     pair_url: "http://rig.local:8090/#pair=CODE42" });
  };
  const answer = await mod.issuePairUrl("abc 123");
  // the id is URI-encoded, the method is POST; the answer passes through
  // untouched — the dialog renders the pair_url EXACTLY as the endpoint
  // answered it (the server builds the origin, the client never rewrites it)
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, "/api/auth/tokens/abc%20123/pair-url");
  assert.equal(calls[0].method, "POST");
  assert.deepEqual(answer,
                   { ok: true,
                     pair_url: "http://rig.local:8090/#pair=CODE42" });
  resetAuth();
});

test("issuePairUrl legacy 409 rejects with the server's reason", async () => {
  resetAuth();
  globalThis.fetch = async () =>
    resJson({ ok: false,
              error: "secret is not recoverable for this account" }, 409);
  // same contract as revealToken: the dialog wraps the 409 into its
  // localized line; the helper carries the status and reason untouched
  await assert.rejects(
    mod.issuePairUrl("deadbeef"),
    (e) =>
      e instanceof mod.ApiError &&
      e.status === 409 &&
      e.message === "secret is not recoverable for this account",
  );
  resetAuth();
});

// ---------------------------------------------------------------------------
// createToken: the creation answer nests the account under `token`
// ---------------------------------------------------------------------------

test("createToken posts the name and returns the nested creation answer as is", async () => {
  resetAuth();
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({ url, method: init?.method,
                 body: typeof init?.body === "string" ? init.body : "" });
    return resJson({ ok: true,
                     token: { id: "tok-1", name: "phone",
                              created_at: 1718452800, last_used_at: null },
                     secret: "SEC",
                     pair_url: "http://rig.local:8090/#pair=CODE42",
                     provision_code: "PROV42",
                     created_by: "admin" });
  };
  const answer = await mod.createToken("phone");
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, "/api/auth/tokens");
  assert.equal(calls[0].method, "POST");
  assert.equal(JSON.parse(calls[0].body).name, "phone");
  // the server contract nests the new account under `token`: the creation
  // panel reads the device name as answer.token.name; the answer passes
  // through untouched (the secret/pair_url/provision_code reads stay flat)
  assert.equal(answer.token.name, "phone");
  assert.deepEqual(answer,
                   { ok: true,
                     token: { id: "tok-1", name: "phone",
                              created_at: 1718452800, last_used_at: null },
                     secret: "SEC",
                     pair_url: "http://rig.local:8090/#pair=CODE42",
                     provision_code: "PROV42",
                     created_by: "admin" });
  resetAuth();
});

// ---------------------------------------------------------------------------
// consumePairHash: the startup bootstrap (main.tsx calls it once)
// ---------------------------------------------------------------------------

test("consumePairHash exchanges the code, scrubs the hash first, flips the store", async () => {
  resetAuth();
  const replaced = [];
  const order = [];
  stubWindow({ hash: "#pair=CODE42", pathname: "/", search: "" }, replaced);
  globalThis.window.history.replaceState = (_s, _t, url) => {
    order.push("replace");
    replaced.push(url);
  };
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({ url, body: typeof init?.body === "string" ? init.body : "" });
    order.push(url);
    if (url === "/api/auth/pair") return resJson({ ok: true, name: "phone" });
    // the CA probe (and anything else) finds nothing in this scenario
    return res404();
  };

  await mod.consumePairHash();

  // the pair call fired with the code from the hash…
  const pairCall = calls.find((c) => c.url === "/api/auth/pair");
  assert.ok(pairCall !== undefined, "the pair endpoint was called");
  assert.equal(JSON.parse(pairCall.body).code, "CODE42");
  // …and the scrub happened BEFORE the exchange (the secret must not
  // survive in history even if the call fails); the CA probe that follows
  // the success lands after both
  assert.deepEqual(order.slice(0, 2), ["replace", "/api/auth/pair"]);
  assert.deepEqual(replaced, ["/"]);
  // the store flipped to the paired account (the chip follows)
  assert.deepEqual(mod.getAuthStatus(), { enabled: true, authed: true, name: "phone" });
  resetAuth();
});

test("consumePairHash failure keeps the hash scrubbed and asks for the login modal", async () => {
  resetAuth();
  const replaced = [];
  stubWindow({ hash: "#pair=EXPIRED", pathname: "/", search: "" }, replaced);
  globalThis.fetch = async (url) => {
    if (url === "/api/auth/pair") return res401("invalid or expired pair code");
    return res404();
  };

  await mod.consumePairHash();

  // the fragment is gone even on the failure path
  assert.deepEqual(replaced, ["/"]);
  // the login modal was requested with the backend's reason (the ru default
  // composes «не удалось войти по QR-коду: …»)
  const pending = mod.peekPendingLoginRequest();
  assert.ok(pending !== null, "the login modal was requested");
  assert.match(pending.hint, /QR-/);
  assert.match(pending.hint, /invalid or expired pair code/);
  // the store stays unauthenticated (the status poll found nothing)
  assert.equal(mod.getAuthStatus(), null);
  resetAuth();
});

test("consumePairHash is a no-op without a pair fragment", async () => {
  resetAuth();
  let fetchCalls = 0;
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return res404();
  };
  await mod.consumePairHash(); // the baseline window stub has hash: ""
  assert.equal(fetchCalls, 0);
  assert.equal(mod.peekPendingLoginRequest(), null);
});

// ---------------------------------------------------------------------------
// the central 401 machinery (client.ts against a mock fetch)
// ---------------------------------------------------------------------------

test("401 without an installed flow propagates untouched (inert machinery)", async () => {
  resetAuth();
  let fetchCalls = 0;
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return res401();
  };
  assert.equal(mod.hasLoginFlow(), false);
  await assert.rejects(
    mod.fetchState(),
    (e) => e instanceof mod.ApiError && e.status === 401,
  );
  assert.equal(fetchCalls, 1);
});

test("401 -> gate -> login ok -> ONE retry resolves the call", async () => {
  resetAuth();
  let fetchCalls = 0;
  let flowCalls = 0;
  mod.setLoginFlow(async () => {
    flowCalls += 1;
    return { ok: true };
  });
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return fetchCalls === 1 ? res401() : resJson({ up: true, seen: fetchCalls });
  };
  const r = await mod.fetchState();
  assert.deepEqual(r, { up: true, seen: 2 });
  assert.equal(fetchCalls, 2, "one failed call + exactly one retry");
  assert.equal(flowCalls, 1);
});

test("a retry that answers 401 again propagates - no retry loop", async () => {
  resetAuth();
  let fetchCalls = 0;
  let flowCalls = 0;
  mod.setLoginFlow(async () => {
    flowCalls += 1;
    return { ok: true };
  });
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return res401();
  };
  await assert.rejects(
    mod.fetchState(),
    (e) => e instanceof mod.ApiError && e.status === 401,
  );
  assert.equal(fetchCalls, 2, "initial + exactly one retry, then the error");
  assert.equal(flowCalls, 1, "the gate ran once");
});

test("a cancelled flow propagates the original 401 (no retry)", async () => {
  resetAuth();
  let fetchCalls = 0;
  mod.setLoginFlow(async () => ({ ok: false, error: "cancelled" }));
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return res401();
  };
  await assert.rejects(
    mod.fetchState(),
    (e) => e instanceof mod.ApiError && e.status === 401,
  );
  assert.equal(fetchCalls, 1);
});

test("a throwing flow reads as a cancel: the 401 propagates, one fetch", async () => {
  resetAuth();
  let fetchCalls = 0;
  mod.setLoginFlow(async () => {
    throw new Error("modal exploded");
  });
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return res401();
  };
  await assert.rejects(
    mod.fetchState(),
    (e) => e instanceof mod.ApiError && e.status === 401,
  );
  assert.equal(fetchCalls, 1);
});

test("concurrent 401s share ONE flow and each retry once", async () => {
  resetAuth();
  let fetchCalls = 0;
  let flowCalls = 0;
  let settleFlow = null;
  mod.setLoginFlow(
    () => {
      flowCalls += 1;
      return new Promise((resolve) => {
        settleFlow = resolve;
      });
    },
  );
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return res401();
  };

  const p1 = mod.fetchState();
  const p2 = mod.fetchState();
  // both requests failed and are parked on the gate before the flow settles;
  // the rejection chains need microtasks after fetchCalls hits 2, so let the
  // loop fully settle before counting the flow calls (a per-401 gate would
  // show 2 here)
  await until(() => fetchCalls === 2);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(flowCalls, 1, "the modal opens once for every in-flight 401");

  // the login succeeds: flip the backend and settle the shared flow
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return resJson({ up: true });
  };
  settleFlow({ ok: true });

  const [r1, r2] = await Promise.all([p1, p2]);
  assert.deepEqual(r1, { up: true });
  assert.deepEqual(r2, { up: true });
  assert.equal(fetchCalls, 4, "two initial calls + two retries");
});

test("dedupe joiners see the retried result (one shared request)", async () => {
  resetAuth();
  let fetchCalls = 0;
  let flowCalls = 0;
  mod.setLoginFlow(async () => {
    flowCalls += 1;
    return { ok: true };
  });
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return fetchCalls === 1 ? res401() : resJson({ ok: true, fake: true });
  };
  // two concurrent startModel calls share one in-flight request (dedupe):
  // the shared call parks on the gate and both joiners get the retry result
  const [a, b] = await Promise.all([mod.startModel("m1"), mod.startModel("m1")]);
  assert.deepEqual(a, { ok: true, fake: true });
  assert.deepEqual(b, { ok: true, fake: true });
  assert.equal(fetchCalls, 2, "one shared request + one retry");
  assert.equal(flowCalls, 1);
});

test("authRetry:false endpoints propagate the 401 without touching the gate", async () => {
  resetAuth();
  let fetchCalls = 0;
  let flowCalls = 0;
  mod.setLoginFlow(async () => {
    flowCalls += 1;
    return { ok: true };
  });
  globalThis.fetch = async () => {
    fetchCalls += 1;
    return res401();
  };
  // the login endpoint itself: its 401 is the error signal the modal shows,
  // retrying it through the gate would park the gate on itself
  await assert.rejects(
    mod.login("bad-token"),
    (e) => e instanceof mod.ApiError && e.status === 401,
  );
  assert.equal(fetchCalls, 1);
  assert.equal(flowCalls, 0);
});

// ---------------------------------------------------------------------------
// authFlow: the promise model itself
// ---------------------------------------------------------------------------

test("awaitLogin shares ONE promise while a flow is in flight, then clears", async () => {
  resetAuth();
  let flowCalls = 0;
  let settle = null;
  mod.setLoginFlow(
    () => {
      flowCalls += 1;
      return new Promise((resolve) => {
        settle = resolve;
      });
    },
  );
  const p1 = mod.awaitLogin();
  const p2 = mod.awaitLogin();
  assert.equal(p1, p2, "the same promise instance — all waiters await one outcome");
  settle({ ok: true });
  const [o1, o2] = await Promise.all([p1, p2]);
  assert.deepEqual(o1, { ok: true });
  assert.deepEqual(o2, { ok: true });
  assert.equal(flowCalls, 1);

  // the slot cleared as soon as it settled: the next 401 opens a fresh flow
  mod.setLoginFlow(async () => ({ ok: false }));
  const o3 = await mod.awaitLogin();
  assert.deepEqual(o3, { ok: false });
});

test("awaitLogin without a flow resolves ok:false at once", async () => {
  resetAuth();
  const o = await mod.awaitLogin();
  assert.deepEqual(o, { ok: false });
});

// ---------------------------------------------------------------------------
// the auth store: shallow compare, gating predicate, login-request plumbing
// ---------------------------------------------------------------------------

test("the status store compares shallowly and emits only on change", () => {
  resetAuth();
  let emits = 0;
  const unsub = mod.subscribeAuthStatus(() => {
    emits += 1;
  });
  mod.setAuthStatus({ enabled: true, authed: false, name: null });
  assert.equal(emits, 1);
  // an identical answer (the poll's typical one) must not re-render
  mod.setAuthStatus({ enabled: true, authed: false, name: null });
  assert.equal(emits, 1);
  mod.setAuthStatus({ enabled: true, authed: true, name: "phone" });
  assert.equal(emits, 2);
  assert.deepEqual(mod.getAuthStatus(), { enabled: true, authed: true, name: "phone" });
  unsub();
  mod.setAuthStatus(null);
  assert.equal(emits, 2, "unsubscribed: no more emits");
  mod.setAuthStatus(null);
  assert.equal(emits, 2, "null over null: nothing changed");
  resetAuth();
});

test("authUiEnabled gates the auth UI on status.enabled", () => {
  // the single predicate the chip and the «Доступ» card share: null (never
  // answered) and enabled:false both hide the auth UI — a rig without auth
  // keeps its pre-auth header and views
  assert.equal(mod.authUiEnabled(null), false);
  assert.equal(mod.authUiEnabled(undefined), false);
  assert.equal(mod.authUiEnabled({ enabled: false, authed: false, name: null }), false);
  assert.equal(mod.authUiEnabled({ enabled: true, authed: false, name: null }), true);
  assert.equal(mod.authUiEnabled({ enabled: true, authed: true, name: "x" }), true);
});

test("refreshAuthStatus stores the answer and swallows failures", async () => {
  resetAuth();
  globalThis.fetch = async () => resJson({ enabled: true, authed: true, name: "admin" });
  const s = await mod.refreshAuthStatus();
  assert.deepEqual(s, { enabled: true, authed: true, name: "admin" });
  assert.deepEqual(mod.getAuthStatus(), { enabled: true, authed: true, name: "admin" });
  // a failing poll keeps the last known state (the VPN-toggle degradation)
  globalThis.fetch = async () => resJson({ ok: false, error: "boom" }, 500);
  const s2 = await mod.refreshAuthStatus();
  assert.equal(s2, null);
  assert.deepEqual(mod.getAuthStatus(), { enabled: true, authed: true, name: "admin" });
  resetAuth();
});

test("requestLogin notifies listeners and stays pending until consumed", () => {
  resetAuth();
  const seen = [];
  const unsub = mod.subscribeLoginRequests((req) => seen.push(req));
  mod.requestLogin("hint-a");
  assert.deepEqual(seen, [{ hint: "hint-a" }]);
  assert.deepEqual(mod.peekPendingLoginRequest(), { hint: "hint-a" });
  mod.clearPendingLoginRequest();
  assert.equal(mod.peekPendingLoginRequest(), null);
  unsub();
  // a request that arrives with no listener stays pending for the mount-time
  // peek (the pair exchange can beat the first render)
  mod.requestLogin();
  assert.deepEqual(mod.peekPendingLoginRequest(), { hint: null });
  resetAuth();
});

// ---------------------------------------------------------------------------
// the device-list time formatter
// ---------------------------------------------------------------------------

test("parseDeviceTime accepts epoch seconds, millis and ISO strings; refuses junk", () => {
  const sec = 1718452800; // 2024-06-15T12:00:00Z
  assert.equal(mod.parseDeviceTime(sec).getTime(), sec * 1000);
  assert.equal(mod.parseDeviceTime(sec * 1000).getTime(), sec * 1000);
  assert.equal(mod.parseDeviceTime("1718452800").getTime(), sec * 1000);
  assert.equal(mod.parseDeviceTime("2024-06-15T12:00:00Z").getTime(), sec * 1000);
  assert.equal(mod.parseDeviceTime(null), null);
  assert.equal(mod.parseDeviceTime(undefined), null);
  assert.equal(mod.parseDeviceTime(0), null);
  assert.equal(mod.parseDeviceTime(-5), null);
  assert.equal(mod.parseDeviceTime(Number.NaN), null);
  assert.equal(mod.parseDeviceTime(""), null);
  assert.equal(mod.parseDeviceTime("   "), null);
  assert.equal(mod.parseDeviceTime("not a date"), null);
});

test("formatDeviceTime renders per locale and passes null through", () => {
  assert.equal(mod.formatDeviceTime(null, "ru-RU"), null);
  assert.equal(mod.formatDeviceTime(undefined, "en-US"), null);
  // TZ pinned to UTC above: the stamps are deterministic
  assert.match(mod.formatDeviceTime(1718452800, "ru-RU"), /15 июн\. 2024/);
  assert.match(mod.formatDeviceTime(1718452800, "en-US"), /Jun 15, 2024/);
});
