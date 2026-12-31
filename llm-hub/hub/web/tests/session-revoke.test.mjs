// The web session revocation (plan §10.2, batch SESSION-REVOKE): the
// revokeOtherSessions client helper hits POST /api/sessions/revoke with
// the CSRF header and resolves null on 204; the SettingsView SessionsSection
// wiring clears the remembered-login flag ONLY on the success path —
// through the session-state module (the module owns the localStorage
// key, the string is never forked) — and routes failures through the
// human error toast. Test names stay ASCII (the node 18.13 TAP lexer
// breaks on non-ASCII).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

const client = await loadTs("../src/api/client.ts");
test.after(client.cleanup);
const { revokeOtherSessions, ApiError } = client.mod;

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

// --- the client helper -----------------------------------------------------

test("revokeOtherSessions posts to /api/sessions/revoke with the CSRF header", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(204, ""));
  const out = await revokeOtherSessions();
  assert.equal(out, null); // the 204 resolves null (no body)
  assert.equal(lastCall.url, "/api/sessions/revoke");
  assert.equal(lastCall.init.method, "POST");
  assert.equal(lastCall.init.headers["X-Hub-UI"], "1");
  assert.equal(lastCall.init.credentials, "same-origin");
  assert.equal(lastCall.init.body, undefined); // no request body
});

test("revokeOtherSessions rejects with the envelope error on failure", async (t) => {
  installWindow(t);
  installFetch(
    t,
    async () => mockResponse(403, '{"error":"csrf_rejected","message":"mutation requires the triple"}'),
  );
  await assert.rejects(revokeOtherSessions(), (err) => {
    assert.ok(err instanceof ApiError);
    assert.equal(err.status, 403);
    assert.equal(err.code, "csrf_rejected");
    return true;
  });
});

// --- the SessionsSection wiring (source pins) -------------------------------

test("the revoke button carries the label and the kill-switch hint", () => {
  const src = readFileSync(new URL("../src/views/SettingsView.tsx", import.meta.url), "utf8");
  // the button label (owner wording) and the danger styling
  assert.match(src, /Отозвать остальные сессии/);
  // the hint explains the semantics: every web session except the
  // current one goes; at TTL=0 this is the only admin kill switch
  assert.match(src, /Отзыв убивает все веб-сессии, кроме текущей/);
  assert.match(src, /единственный админский kill switch/);
});

test("the revoke flow clears the remembered-login flag only on success", () => {
  const src = readFileSync(new URL("../src/views/SettingsView.tsx", import.meta.url), "utf8");
  // the flag key is NEVER forked: the wiring imports forgetLogin from
  // the session-state module, which owns the key string (the import list
  // grew with the SETTINGS-PUBLIC rendering contract — the pin stays on
  // the source of the flag helper, not on the exact list shape)
  assert.match(src, /import \{[^}]*\bforgetLogin\b[^}]*\} from "\.\.\/api\/sessionState";/);
  assert.doesNotMatch(src, /hub-web-logged-in/);
  // the flow: confirm -> revoke -> success clears the flag, toasts and
  // reloads the listing; the failure path is the human error toast
  const block = src.match(/function revokeOthers\(\)[\s\S]*?\n  \}/);
  assert.ok(block, "the revokeOthers block not found");
  assert.match(block[0], /window\.confirm/);
  // the revoke call carries the page-wide gate opts (SETTINGS-PUBLIC): a
  // lost session toasts through toastErr instead of redirecting
  assert.match(block[0], /revokeOtherSessions\(NO_GATE\)/);
  assert.match(block[0], /\.then\(\(\) => \{[\s\S]*?forgetLogin\(\);[\s\S]*?reload\(\);/);
  assert.match(block[0], /\.catch\(toastErr\)/);
  // exactly one flag clear, inside the success path: the failure path
  // (toastErr) never touches the flag
  assert.equal((block[0].match(/forgetLogin\(\)/g) || []).length, 1);
});
