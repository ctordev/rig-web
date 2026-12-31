// settings-public.test.mjs — the SETTINGS-PUBLIC batch (owner directive
// 2026-12-31, verbatim fragment «все что скрыто без токена должно просто
// скрываться»): the settings page must NOT wall off anonymous visitors
// with a login prompt. Everything that needs a token simply HIDES: an
// anonymous or dead session gets the «Конфигурация скрыта» card instead of
// the admin sections, the TopBar carries a quiet «Войти» link for visitors
// without a remembered session, and no read or save on the page can fire
// the router redirect (the server answer stays the only gate: a 401 save
// toasts through the humanError path). Pure-helper cases + the client gate
// contract + source pins of the wiring. Test names stay ASCII (the node
// 18.13 TAP lexer breaks on non-ASCII).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

// --- the pure rendering contract (api/sessionState.ts) ----------------------

const session = await loadTs("../src/api/sessionState.ts");
test.after(session.cleanup);
const {
  HIDDEN_CONFIG_HINT,
  HIDDEN_CONFIG_TITLE,
  adminSectionsVisible,
  hiddenConfigLoginLabel,
  topbarLoginLinkVisible,
} = session.mod;

test("anonymous: sections hidden, the card shows with the plain login action", () => {
  assert.equal(adminSectionsVisible("anonymous"), false);
  assert.equal(hiddenConfigLoginLabel("anonymous"), "Войти");
  // the quiet header link appears: the visitor gets a way in
  assert.equal(topbarLoginLinkVisible("anonymous"), true);
});

test("dead: sections hidden, the card reuses the expired-session wording", () => {
  assert.equal(adminSectionsVisible("dead"), false);
  const label = hiddenConfigLoginLabel("dead");
  assert.equal(label, "Сессия истекла — войти");
  assert.match(label, /Сессия истекла/);
  // the amber pill already carries the login action: no second link
  assert.equal(topbarLoginLinkVisible("dead"), false);
});

test("alive: sections render, the card and the header link stay away", () => {
  assert.equal(adminSectionsVisible("alive"), true);
  assert.equal(hiddenConfigLoginLabel("alive"), null);
  // «Выход» already exists for an alive session
  assert.equal(topbarLoginLinkVisible("alive"), false);
});

test("the card replaces the sections exactly when they are hidden", () => {
  for (const s of ["anonymous", "alive", "dead"]) {
    assert.equal(hiddenConfigLoginLabel(s) !== null, !adminSectionsVisible(s));
  }
});

test("the card constants carry one shared title and hint, hygiene-clean", () => {
  assert.equal(HIDDEN_CONFIG_TITLE, "Конфигурация скрыта");
  assert.equal(
    HIDDEN_CONFIG_HINT,
    "Разделы конфигурации видны только после входа; настройки интерфейса — в шапке на всех страницах",
  );
  // the russian-hygiene rule: no CJK glyphs, no half-Latin letters glued
  // to Cyrillic ones (the same regex as the token-grep gate)
  const cjk = /[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af\uf900-\ufaff]/;
  const mixed = /[A-Za-z][А-Яа-яЁё]|[А-Яа-яЁё][A-Za-z]/;
  for (const s of [
    HIDDEN_CONFIG_TITLE,
    HIDDEN_CONFIG_HINT,
    hiddenConfigLoginLabel("anonymous"),
    hiddenConfigLoginLabel("dead"),
  ]) {
    assert.ok(!cjk.test(s), "CJK glyph in: " + s);
    assert.ok(!mixed.test(s), "mixed script in: " + s);
  }
});

// --- the client gate contract: a 401 save toasts, never navigates -----------

const client = await loadTs("../src/api/client.ts");
test.after(client.cleanup);
const { ApiError, humanError, isUnauthorizedError, putSettings, setUnauthorizedHandler } = client.mod;

const UNAUTHORIZED_401 = '{"error":"unauthorized","message":"нет сессии"}';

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

test("a save answering 401 with the gate opts yields the toast sentence and NO navigation", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(401, UNAUTHORIZED_401));
  let redirected = 0;
  setUnauthorizedHandler(() => redirected++);
  t.after(() => setUnauthorizedHandler(null));
  let toastText = null;
  await assert.rejects(
    putSettings({ limits: {} }, { skipAuthGate: true }),
    (err) => {
      assert.ok(err instanceof ApiError);
      assert.equal(err.status, 401);
      assert.ok(isUnauthorizedError(err));
      // the save catch is toastErr: humanError turns the envelope into the
      // Russian sentence the visitor reads
      toastText = humanError(err);
      return true;
    },
  );
  assert.equal(toastText, "Сессия истекла, войдите заново");
  // the central gate never fired: the page does not redirect on its own
  assert.equal(redirected, 0);
});

test("the same 401 WITHOUT the gate opts does fire the central gate (contrast)", async (t) => {
  installWindow(t);
  installFetch(t, async () => mockResponse(401, UNAUTHORIZED_401));
  let redirected = 0;
  setUnauthorizedHandler(() => redirected++);
  t.after(() => setUnauthorizedHandler(null));
  await assert.rejects(putSettings({ limits: {} }));
  assert.equal(redirected, 1);
});

// --- the source pins of the wiring -------------------------------------------

const settingsSrc = readFileSync(new URL("../src/views/SettingsView.tsx", import.meta.url), "utf8");
const topbarSrc = readFileSync(new URL("../src/components/TopBar.tsx", import.meta.url), "utf8");

/** every balanced call site of `name(` in the source: the argument lists */
function callSites(src, name) {
  const sites = [];
  const re = new RegExp("\\b" + name + "\\(", "g");
  let m;
  while ((m = re.exec(src))) {
    let i = m.index + m[0].length;
    let depth = 1;
    let args = "";
    while (i < src.length && depth > 0) {
      const ch = src[i];
      if (ch === "(") depth++;
      else if (ch === ")") depth--;
      if (depth > 0) args += ch;
      i++;
    }
    sites.push(args);
  }
  return sites;
}

test("every admin request of the settings page opts out of the auth gate", () => {
  // the shared opts constant carries the flag exactly once
  assert.match(settingsSrc, /const NO_GATE: RequestOptions = \{ skipAuthGate: true \};/);
  const helpers = [
    "getGateways",
    "createGateway",
    "updateGateway",
    "deleteGateway",
    "testGateway",
    "getAliases",
    "createAlias",
    "updateAlias",
    "deleteAlias",
    "getSettings",
    "putSettings",
    "getPrices",
    "putPrices",
    "getSessions",
    "dropSession",
    "revokeOtherSessions",
    "getRouting",
    "putRouting",
    "listRoutingTokens",
    "createRoutingToken",
    "deleteRoutingToken",
    "getPolicy",
    "putPolicy",
    "getToolPolicy",
    "putToolPolicy",
    "getRelayStatus",
    "getQrRelay",
    "getQrLan",
    "getStatus",
  ];
  let total = 0;
  for (const name of helpers) {
    const found = callSites(settingsSrc, name);
    assert.ok(found.length > 0, "no call site found for " + name);
    for (const args of found) {
      total++;
      assert.match(
        args,
        /NO_GATE/,
        name + " must pass the gate opts: " + name + "(" + args.trim() + ")",
      );
    }
  }
  assert.ok(total >= 30, "the call-site inventory shrank: " + total);
});

test("the sections render behind the state machine; the hidden states get the card", () => {
  // the state machine is imported from the shared module (never forked)
  assert.match(settingsSrc, /from "\.\.\/api\/sessionState"/);
  // the page owns ONE machine instance and passes it back down to the bar
  assert.match(settingsSrc, /const session = useSessionState\(\);/);
  assert.match(settingsSrc, /<TopBar page="\/settings" sessionState=\{session\} \/>/);
  // the gate around the sections and the card as the only other content
  const body = settingsSrc.match(/<h1>Настройки<\/h1>([\s\S]*?)<\/main>/);
  assert.ok(body, "the settings page body not found");
  assert.match(body[1], /adminSectionsVisible\(session\) \? \(/);
  assert.match(body[1], /<HiddenConfigCard state=\{session\} \/>/);
  // every admin section sits inside the alive branch
  const branch = body[1].match(/\? \(([\s\S]*?)\) : \(/);
  assert.ok(branch, "the alive branch not found");
  for (const name of [
    "GatewaysSection",
    "AliasesSection",
    "HealthSection",
    "PricesSection",
    "HiddenModelsSection",
    "SessionsSection",
    "RoutingSection",
    "PolicySection",
    "ToolPolicySection",
    "RemoteSection",
    "LanQrSection",
  ]) {
    assert.match(branch[1], new RegExp("<" + name + " />"), "missing section: " + name);
  }
  // the card reads its title, hint and login action from the shared module
  assert.match(settingsSrc, /<Section title=\{HIDDEN_CONFIG_TITLE\} hint=\{HIDDEN_CONFIG_HINT\}>/);
  assert.match(settingsSrc, /hiddenConfigLoginLabel\(state\)/);
  // the card action is a user-driven anchor to the login view
  assert.match(settingsSrc, /\{\.\.\.linkProps\("\/login"\)\}/);
});

test("the page never calls the router redirect on its own reads or saves", () => {
  // no replace()/navigate() call in the view: the only navigation is the
  // user-driven login link of the hidden-config card (linkProps anchor)
  assert.doesNotMatch(settingsSrc, /\breplace\(/);
  assert.doesNotMatch(settingsSrc, /\bnavigate\(/);
  assert.doesNotMatch(settingsSrc, /setUnauthorizedHandler/);
  // the settings save keeps the toast path: the PUT carries the gate opts
  // and a 401 answers through toastErr (humanError), never a redirect
  assert.match(
    settingsSrc,
    /putSettings\(settingsPutBody\(form, probesEnabled\), NO_GATE\)[\s\S]*?\.catch\(toastErr\)/,
  );
});

test("TopBar: the quiet anonymous link, the prop-driven state, the pill untouched", () => {
  // the link visibility comes from the shared state machine
  assert.match(topbarSrc, /topbarLoginLinkVisible\(session\)/);
  // quiet on the login page too (the visitor is already there)
  assert.match(topbarSrc, /topbarLoginLinkVisible\(session\) && !onLoginPage/);
  // the muted link sits in the right cluster, next to the width control
  const right = topbarSrc.match(/<div className="topbar-right">[\s\S]*?\n      <\/div>/);
  assert.ok(right, "the topbar-right cluster not found");
  assert.match(right[0], /topbarLoginLinkVisible/);
  assert.match(right[0], /className="muted"/);
  assert.match(right[0], /Войти\s*<\/a>/);
  // the owner page passes its own verdict: the bar probes only without it
  assert.match(topbarSrc, /export function useSessionState\(enabled = true\)/);
  assert.match(topbarSrc, /if \(!enabled\) return;/);
  assert.match(topbarSrc, /useSessionState\(sessionState === undefined\)/);
  assert.match(topbarSrc, /sessionState \?\? ownSession/);
  // the dead-session pill keeps its own condition and wording (the
  // existing AUTH-CLIENT contract, pinned in session-indicator.test.mjs)
  assert.match(topbarSrc, /session === "dead"/);
  assert.match(topbarSrc, /Сессия истекла — войти/);
});
