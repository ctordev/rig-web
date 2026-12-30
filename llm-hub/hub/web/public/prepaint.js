// prepaint.js — applies the stored theme before the first paint. A classic
// blocking script (an ES module would defer and flash the wrong palette),
// loaded from the head of index.html AND of the server-side 404 document.
// The hub CSP allows only 'self' scripts, so this lives in a file, not
// inline — the same pattern as the vanilla theme.js it replaces.
//
// The React runtime imports web-common/theme.js and calls
// init({ key: "llmhub.theme" }); both layers share the same storage key
// and the same data-theme attribute contract.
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
})();
