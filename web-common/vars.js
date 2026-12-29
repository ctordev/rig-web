// vars.js — the single getComputedStyle helper for CSS variables: canvas
// consumers resolve var() references to concrete colours (a canvas
// stroke/fill rejects a var()), everything else reads tokens through the
// cascade. Plain ES module (named exports) with a small window.Vars
// compatibility shim.

// Read a CSS custom property off <html>; fall back when unset or blank.
export function cssVar(name, fallback) {
  if (typeof window === "undefined") return fallback;
  const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return v || fallback;
}

// Series colours arrive as CSS variable references ("var(--green)") so a
// theme swap re-colours them; the canvas cannot paint a var(), so resolve it
// to the concrete colour before any stroke/fill/alpha math. Plain colours
// pass through.
export function resolveColor(c) {
  if (typeof c !== "string") return c;
  const m = /^var\(\s*(--[\w-]+)\s*\)$/.exec(c.trim());
  return m ? cssVar(m[1], "#888888") : c;
}

if (typeof window !== "undefined") {
  window.Vars = {
    cssVar: cssVar,
    resolveColor: resolveColor,
  };
}
