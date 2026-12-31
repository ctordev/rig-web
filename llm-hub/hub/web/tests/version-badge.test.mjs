// The build-version badge (VERSION-CORE batch, owner directive 2026-12-31:
// «введи версионирование в ллм-хаб и ллм киоск, чтобы было понятно какая
// версия раскатана»). GET /api/status (public) carries the optional
// version/commit fields; the public TopBar renders the quiet badge from a
// single mount read, so anonymous visitors see it too. Test names stay
// ASCII (the node 18.13 TAP lexer breaks on non-ASCII).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

const fmt = await loadTs("../src/format.ts");
test.after(fmt.cleanup);
const { versionBadgeText } = fmt.mod;

test("versionBadgeText: v + version, commit in parentheses only when present", () => {
  assert.equal(versionBadgeText("1.2.0"), "v1.2.0");
  assert.equal(versionBadgeText("1.2.0", "abc1234"), "v1.2.0 (abc1234)");
  // whitespace-only commit stays off the badge (omitempty semantics)
  assert.equal(versionBadgeText("1.2.0", ""), "v1.2.0");
  assert.equal(versionBadgeText("1.2.0", "   "), "v1.2.0");
  assert.equal(versionBadgeText("1.2.0", undefined), "v1.2.0");
  assert.equal(versionBadgeText("1.2.0", null), "v1.2.0");
});

test("versionBadgeText: an absent version renders nothing", () => {
  // the wire fields are omitempty — an older build simply shows no badge
  assert.equal(versionBadgeText(undefined), "");
  assert.equal(versionBadgeText(null), "");
  assert.equal(versionBadgeText(""), "");
  assert.equal(versionBadgeText("   "), "");
  // a commit without a version stays hidden too (no «(abc1234)» alone)
  assert.equal(versionBadgeText(undefined, "abc1234"), "");
});

test("the status wire type carries the optional version fields", () => {
  const types = readFileSync(new URL("../src/api/types.ts", import.meta.url), "utf8");
  const block = types.match(/export interface StatusResponse \{[\s\S]*?\n\}/);
  assert.ok(block, "StatusResponse not found");
  assert.match(block[0], /version\?:\s*string/);
  assert.match(block[0], /commit\?:\s*string/);
});

test("TopBar renders the badge from one public mount read", () => {
  const topbar = readFileSync(new URL("../src/components/TopBar.tsx", import.meta.url), "utf8");
  // the formatting helper and the quiet badge markup
  assert.match(topbar, /versionBadgeText/);
  assert.match(topbar, /version-badge/);
  // the single public read: skipAuthGate, no toast path
  assert.match(topbar, /getStatus\(\{\s*skipAuthGate:\s*true\s*\}\)/);
  const hook = topbar.match(/function useBuildVersion[\s\S]*?\n\}/);
  assert.ok(hook, "the version hook not found");
  // one read per mount: the version never changes within a page lifetime
  assert.doesNotMatch(hook[0], /setInterval/);
  assert.doesNotMatch(hook[0], /toastErr/);
});
