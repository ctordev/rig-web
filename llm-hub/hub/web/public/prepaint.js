// prepaint.js — applies the stored theme before the first paint. A classic
// blocking script (an ES module would defer and flash the wrong palette),
// loaded from the head of index.html AND of the server-side 404 document.
// The hub CSP allows only 'self' scripts, so this lives in a file, not
// inline — the same pattern as the vanilla theme.js it replaces.
//
// The React runtime imports web-common/theme.js and calls
// init({ key: "llmhub.theme" }); both layers share the same storage key
// and the same data-theme attribute contract.
//
// The same script applies the stored content-width preset (owner decision
// 2026-12-30, the rig-web width mechanism) before the first paint: the
// whitelist below mirrors WIDTH_PRESETS in src/widthPrefs.ts — anything
// else (garbage, a foreign key) resolves to the default. The attribute is
// ALWAYS set, "full" included (owner bug report 2026-12-31: «вся ширина»
// must be literally full-width — the styles.css rule lifts the column cap
// for data-width="full"; the base 1200px rules are the no-JS fallback).
(function () {
  "use strict";

  var KEY = "llmhub.theme";

  var theme = "dark"; // dark stays the default
  try {
    var v = localStorage.getItem(KEY);
    if (v === "light" || v === "dark") theme = v;
  } catch (e) {
    // storage blocked (private mode, disabled cookies): keep the default
  }

  document.documentElement.setAttribute("data-theme", theme);
  document.documentElement.style.colorScheme = theme;

  var WIDTH_PRESETS = ["960", "1200", "1440", "1920", "2560", "3440", "3840", "full"];
  var width = "full";
  try {
    var w = localStorage.getItem("llmhub.width");
    if (WIDTH_PRESETS.indexOf(w) !== -1) width = w;
  } catch (e) {
    // storage blocked: keep the default
  }
  document.documentElement.setAttribute("data-width", width);
})();
