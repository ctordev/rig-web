// Shared load-heat ramp: 0 % green -> 55 % amber -> 100 % red. One
// definition for the chart heat line (Chart.tsx) and the per-core grid
// plus its area fills (CpuCores.tsx) — the same stops used to be
// duplicated in both files.
//
// The ramp is theme-aware. The dark stops are pale pastels that pop on a
// dark cell but wash out on white, so the light theme swaps in deeper stops
// of the same hue family. Consumers read the theme per call via getTheme()
// (a plain variable read, cheap enough to run per sample); canvases repaint
// at 10 Hz and charts rebuild on a theme swap, so both pick the new ramp up
// immediately.

import { getTheme } from "../theme";

type Stop = [number, [number, number, number]];

const DARK_STOPS: Stop[] = [
  [0, [74, 222, 128]], // #4ade80 — idle
  [55, [251, 191, 36]], // #fbbf24 — busy
  [100, [248, 113, 113]], // #f87171 — hot
];

// light surfaces: the same green->amber->red story, deepened (≈700-level
// hues) so a 1-2 px line keeps >=4.5:1 contrast on a light cell
const LIGHT_STOPS: Stop[] = [
  [0, [21, 128, 61]], // #15803d — idle
  [55, [180, 83, 9]], // #b45309 — busy
  [100, [185, 28, 28]], // #b91c1c — hot
];

function loadStops(): Stop[] {
  return getTheme() === "light" ? LIGHT_STOPS : DARK_STOPS;
}

/** interpolate a stop list at pct, clamped to the stop range */
function rampIn(stops: Stop[], pct: number): [number, number, number] {
  const p = Math.max(0, Math.min(100, pct));
  let a = stops[0];
  let b = stops[stops.length - 1];
  for (let i = 0; i < stops.length - 1; i++) {
    if (p >= stops[i][0] && p <= stops[i + 1][0]) {
      a = stops[i];
      b = stops[i + 1];
      break;
    }
  }
  const t = b[0] === a[0] ? 0 : (p - a[0]) / (b[0] - a[0]);
  return [
    Math.round(a[1][0] + (b[1][0] - a[1][0]) * t),
    Math.round(a[1][1] + (b[1][1] - a[1][1]) * t),
    Math.round(a[1][2] + (b[1][2] - a[1][2]) * t),
  ];
}

/** load % -> "rgb(...)" colour for a heat line */
export function heatColor(pct: number): string {
  const [r, g, b] = rampIn(loadStops(), pct);
  return `rgb(${r},${g},${b})`;
}

/** same ramp with alpha — for the area fill under a heat line */
export function heatRgba(pct: number, alpha: number): string {
  const [r, g, b] = rampIn(loadStops(), pct);
  return `rgba(${r},${g},${b},${alpha})`;
}

/** CSS gradient matching the ramp — for legend chips (Dashboard). Derived
 *  from the stops with their percent positions, so the chip cannot drift from
 *  the colours the heat line actually plots. Call it at render time (not at
 *  module scope) so a theme swap re-derives it. */
export function heatGradient(): string {
  const parts = loadStops().map(([p, rgb]) => `rgb(${rgb.join(",")}) ${p}%`);
  return `linear-gradient(90deg,${parts.join(",")})`;
}

/** °C -> "rgb(...)" temperature line colour: green below 40 °C, amber
 *  around 60, red at 80+. One ramp for the dashboard's temperature charts
 *  and the ComfyUI tab's process-card temperatures — the same stops the
 *  files used to duplicate. Theme-aware like the load ramp. */
const DARK_TEMP_STOPS: Stop[] = [
  [40, [74, 222, 128]], // #4ade80 — cool
  [60, [251, 191, 36]], // #fbbf24 — warm
  [80, [239, 68, 68]], // #ef4444 — hot
];
const LIGHT_TEMP_STOPS: Stop[] = [
  [40, [21, 128, 61]], // #15803d — cool
  [60, [180, 83, 9]], // #b45309 — warm
  [80, [185, 28, 28]], // #b91c1c — hot
];

export function tempColor(v: number): string {
  const stops = getTheme() === "light" ? LIGHT_TEMP_STOPS : DARK_TEMP_STOPS;
  // the temperature ramp is calibrated between 40 and 80 °C; clamp before
  // interpolating so a cold or scorching reading pins to an end stop
  const c = Math.max(40, Math.min(80, v));
  const [r, g, b] = rampIn(stops, c);
  return `rgb(${r},${g},${b})`;
}