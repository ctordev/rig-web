// Chart/series colour palette: CSS variable REFERENCES, not literal hex, so
// a theme swap re-colours every chart from styles.css. Canvas consumers
// (Chart.tsx, CpuCores.tsx) must resolve var() themselves (resolveColor()) —
// a canvas stroke/fill rejects a var(). Keep in sync with styles.css tokens.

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
