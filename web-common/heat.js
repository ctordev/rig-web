// heat.js — the shared load-heat ramp: 0 % green -> 55 % amber -> 100 % red,
// one definition for the chart heat line and the per-core grid. Theme-aware:
// dark stops are pale pastels, light swaps in deeper stops of the same hue
// family. Plain ES module (named exports) with a small window.Heat
// compatibility shim.
//
// The theme getter is PARAMETERIZED: setThemeGetter(fn). The default reads
// the `data-theme` attribute of <html> (set by theme.js); consumers that own
// their theme state (a React store, an app runtime) pass their getter so the
// ramp follows it.

const DARK_STOPS = [
  [0, [74, 222, 128]], // #4ade80 — idle
  [55, [251, 191, 36]], // #fbbf24 — busy
  [100, [248, 113, 113]], // #f87171 — hot
];

// light surfaces: the same green->amber->red story, deepened (≈700-level
// hues) so a 1-2 px line keeps >=4.5:1 contrast on a light cell
const LIGHT_STOPS = [
  [0, [21, 128, 61]], // #15803d — idle
  [55, [180, 83, 9]], // #b45309 — busy
  [100, [185, 28, 28]], // #b91c1c — hot
];

let getTheme = () => {
  const el = typeof document !== "undefined" ? document.documentElement : null;
  return el && el.getAttribute("data-theme") === "light" ? "light" : "dark";
};

export function setThemeGetter(fn) {
  if (typeof fn === "function") getTheme = fn;
}

function loadStops() {
  return getTheme() === "light" ? LIGHT_STOPS : DARK_STOPS;
}

// Interpolate a stop list at pct, clamped to the stop range.
function rampIn(stops, pct) {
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

// Load % -> "rgb(...)" colour for a heat line.
export function heatColor(pct) {
  const [r, g, b] = rampIn(loadStops(), pct);
  return `rgb(${r},${g},${b})`;
}

// Same ramp with alpha — for the area fill under a heat line.
export function heatRgba(pct, alpha) {
  const [r, g, b] = rampIn(loadStops(), pct);
  return `rgba(${r},${g},${b},${alpha})`;
}

// CSS gradient matching the ramp — for legend chips. Derived from the stops
// so the chip cannot drift from the plotted colours. Call at render time
// (not module scope) so a theme swap re-derives it.
export function heatGradient() {
  const parts = loadStops().map(([p, rgb]) => `rgb(${rgb.join(",")}) ${p}%`);
  return `linear-gradient(90deg,${parts.join(",")})`;
}

// °C -> "rgb(...)" temperature line colour: green below 40 °C, amber around
// 60, red at 80+. One ramp for every temperature readout; theme-aware like
// the load ramp.
const DARK_TEMP_STOPS = [
  [40, [74, 222, 128]], // #4ade80 — cool
  [60, [251, 191, 36]], // #fbbf24 — warm
  [80, [239, 68, 68]], // #ef4444 — hot
];
const LIGHT_TEMP_STOPS = [
  [40, [21, 128, 61]], // #15803d — cool
  [60, [180, 83, 9]], // #b45309 — warm
  [80, [185, 28, 28]], // #b91c1c — hot
];

export function tempColor(v) {
  const stops = getTheme() === "light" ? LIGHT_TEMP_STOPS : DARK_TEMP_STOPS;
  // the temperature ramp is calibrated between 40 and 80 °C; clamp before
  // interpolating so a cold or scorching reading pins to an end stop
  const c = Math.max(40, Math.min(80, v));
  const [r, g, b] = rampIn(stops, c);
  return `rgb(${r},${g},${b})`;
}

if (typeof window !== "undefined") {
  window.Heat = {
    setThemeGetter: setThemeGetter,
    heatColor: heatColor,
    heatRgba: heatRgba,
    heatGradient: heatGradient,
    tempColor: tempColor,
  };
}
