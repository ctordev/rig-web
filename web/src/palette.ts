// Chart/series colour palette.
//
// These are CSS variable REFERENCES, not literal hex, so a theme swap
// re-colours every chart from one source of truth (styles.css: `:root` is the
// dark palette, `[data-theme="light"]` the light one). Consumers that paint
// through CSS — legend swatches, GpuBar, inline `style=` — resolve var()
// natively. The canvas consumers (Chart.tsx, CpuCores.tsx) cannot: they run
// each value through resolveColor()/getComputedStyle first, because a canvas
// stroke/fill rejects a var(). Keep the two lists in sync with the --series /
// --*-soft variables in styles.css.

export const C = {
  blue: "var(--blue)",
  green: "var(--green)",
  amber: "var(--amber)",
  red: "var(--red)",
  violet: "var(--violet)",
  cyan: "var(--cyan)",
  pink: "var(--pink)",
  dim: "var(--dim)",
};

// soft area fills under a line; also var() references (Chart.tsx resolves them
// for the canvas). Each maps to the matching --<colour>-soft token.
export const FILL = {
  blue: "var(--blue-soft)",
  green: "var(--green-soft)",
  amber: "var(--amber-soft)",
  cyan: "var(--cyan-soft)",
  violet: "var(--violet-soft)",
  pink: "var(--pink-soft)",
};
