// theme.js — applies the saved theme before the first paint. Loaded as a
// synchronous <script> in the <head> of every page (it blocks rendering,
// so the palette is correct on the very first frame); the page CSP allows
// 'self' scripts only, so the pre-paint logic lives here instead of an
// inline snippet. The nav toggle in app.js switches the theme at runtime
// and persists it under the same neutral key.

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
