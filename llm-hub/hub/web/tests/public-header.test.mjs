// The width presets moved to the public header (owner directive 2026-12-31:
// «в настройках есть опции которые могут быть видны всем. все что касается
// интерфейса веб» — everything interface-related is visible to everyone):
// the «Интерфейс» section left the admin-gated settings for a compact
// popover in TopBar, reusing the widthPrefs persistence helpers as-is.
// Import-level + source pins; test names stay ASCII (the node 18.13 TAP
// lexer breaks on non-ASCII).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { loadTs } from "./helpers.mjs";

const prefs = await loadTs("../src/widthPrefs.ts");
test.after(prefs.cleanup);
const { WIDTH_PRESETS, DEFAULT_WIDTH, loadWidth, saveWidth, applyWidth } = prefs.mod;

test("the persistence helpers stay in widthPrefs and work outside the settings view", () => {
  // the module is untouched by the move: the whitelist and the guarded
  // helpers import straight into the header component (node: no storage,
  // no document — the guards keep every call total)
  assert.deepEqual([...WIDTH_PRESETS], ["960", "1200", "1440", "1920", "2560", "3440", "3840", "full"]);
  assert.equal(DEFAULT_WIDTH, "full");
  assert.equal(loadWidth(), DEFAULT_WIDTH); // blocked storage: the default
  assert.equal(saveWidth("1920"), "1920"); // does not throw without storage
  assert.equal(applyWidth("1920"), "1920"); // does not throw without a document
  assert.equal(applyWidth("garbage"), DEFAULT_WIDTH); // the whitelist resolves
});

test("TopBar carries the width control and reuses the widthPrefs helpers", () => {
  const topbar = readFileSync(new URL("../src/components/TopBar.tsx", import.meta.url), "utf8");
  // the helpers are imported, not forked: the same module the old
  // settings section used
  assert.match(topbar, /from "\.\.\/widthPrefs"/);
  assert.match(topbar, /loadWidth/);
  assert.match(topbar, /saveWidth/);
  assert.match(topbar, /applyWidth/);
  assert.match(topbar, /WIDTH_PRESETS/);
  // the Russian labels stay as they were
  assert.match(topbar, /вся ширина/);
  assert.match(topbar, /" px"/);
  // the control sits in the public header cluster, next to the theme toggle
  const right = topbar.match(/<div className="topbar-right">[\s\S]*?\n      <\/div>/);
  assert.ok(right, "the topbar-right cluster not found");
  assert.match(right[0], /<WidthControl \/>/);
  assert.match(right[0], /theme-toggle/);
});

test("SettingsView lost the interface section; the admin sections stay", () => {
  const settings = readFileSync(new URL("../src/views/SettingsView.tsx", import.meta.url), "utf8");
  // the section, its hint and the persistence import are gone
  assert.doesNotMatch(settings, /InterfaceSection/);
  assert.doesNotMatch(settings, /from "\.\.\/widthPrefs"/);
  assert.doesNotMatch(settings, /WIDTH_PRESETS/);
  assert.doesNotMatch(settings, /Клиентские настройки интерфейса/);
  // the remaining admin-gated sections are untouched
  const sections = [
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
  ];
  for (const name of sections) {
    assert.match(settings, new RegExp(name), "missing section: " + name);
  }
});
