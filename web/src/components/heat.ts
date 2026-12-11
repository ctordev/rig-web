// Shared load-heat ramp: 0 % green -> 55 % amber -> 100 % red. One
// definition for the chart heat line (Chart.tsx) and the per-core grid
// plus its area fills (CpuCores.tsx) — the same stops used to be
// duplicated in both files.

const STOPS: [number, [number, number, number]][] = [
  [0, [74, 222, 128]], // #4ade80 — idle
  [55, [251, 191, 36]], // #fbbf24 — busy
  [100, [248, 113, 113]], // #f87171 — hot
];

/** load % -> interpolated rgb triplet, clamped to [0, 100] */
function ramp(pct: number): [number, number, number] {
  const p = Math.max(0, Math.min(100, pct));
  let a = STOPS[0];
  let b = STOPS[STOPS.length - 1];
  for (let i = 0; i < STOPS.length - 1; i++) {
    if (p >= STOPS[i][0] && p <= STOPS[i + 1][0]) {
      a = STOPS[i];
      b = STOPS[i + 1];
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
  const [r, g, b] = ramp(pct);
  return `rgb(${r},${g},${b})`;
}

/** same ramp with alpha — for the area fill under a heat line */
export function heatRgba(pct: number, alpha: number): string {
  const [r, g, b] = ramp(pct);
  return `rgba(${r},${g},${b},${alpha})`;
}

/** CSS gradient matching the ramp — for legend chips (Dashboard). Derived
 *  from STOPS with their percent positions, so the chip cannot drift from
 *  the colours the heat line actually plots. */
export function heatGradient(): string {
  const parts = STOPS.map(([p, rgb]) => `rgb(${rgb.join(",")}) ${p}%`);
  return `linear-gradient(90deg,${parts.join(",")})`;
}

/** °C -> "rgb(...)" temperature line colour: green below 40 °C, amber
 *  around 60, red at 80+. One ramp for the dashboard's temperature charts
 *  and the ComfyUI tab's process-card temperatures — the same stops the
 *  files used to duplicate. */
const TEMP_STOPS: [number, [number, number, number]][] = [
  [40, [74, 222, 128]], // #4ade80 — cool
  [60, [251, 191, 36]], // #fbbf24 — warm
  [80, [239, 68, 68]],  // #ef4444 — hot
];

export function tempColor(v: number): string {
  const c = Math.max(TEMP_STOPS[0][0],
                     Math.min(TEMP_STOPS[TEMP_STOPS.length - 1][0], v));
  let a = TEMP_STOPS[0];
  let b = TEMP_STOPS[TEMP_STOPS.length - 1];
  for (let i = 0; i < TEMP_STOPS.length - 1; i++) {
    if (c >= TEMP_STOPS[i][0] && c <= TEMP_STOPS[i + 1][0]) {
      a = TEMP_STOPS[i];
      b = TEMP_STOPS[i + 1];
      break;
    }
  }
  const t = b[0] === a[0] ? 0 : (c - a[0]) / (b[0] - a[0]);
  const rgb = a[1].map((av, i) => Math.round(av + (b[1][i] - av) * t));
  return `rgb(${rgb[0]},${rgb[1]},${rgb[2]})`;
}
