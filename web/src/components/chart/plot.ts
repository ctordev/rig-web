// uPlot construction: the axis/scale setup (including the custom range
// functions that pin or clamp the y axes) and the small helpers the chart
// wrapper needs around it. Pure functions — no React, no canvas painting.

import uPlot from "uplot";
import { fmtNum } from "../../api";

function cssVar(name: string, fallback: string): string {
  if (typeof window === "undefined") return fallback;
  const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return v || fallback;
}

// Series colours arrive as CSS variable references ("var(--green)") so a theme
// swap re-colours them; the canvas cannot paint a var(), so resolve it to the
// concrete colour the computed style reports before any stroke/fill/alpha math.
// Plain hex / rgb / gradient strings pass through untouched.
export function resolveColor(c: string): string {
  if (typeof c !== "string") return c;
  const m = /^var\(\s*(--[\w-]+)\s*\)$/.exec(c.trim());
  return m ? cssVar(m[1], "#888888") : c;
}

const AXIS_FONT = '11px system-ui, -apple-system, "Segoe UI", Roboto, sans-serif';

export function toAligned(times: number[], values: (number | null)[][]): uPlot.AlignedData {
  const ms = times.map((t) => t * 1000);
  return [ms, ...values] as uPlot.AlignedData;
}

export interface AxesOptions {
  /** sparkline mode: both axes hidden */
  compact: boolean;
  /** narrow containers rebuild the chart with a slimmer axis (the uPlot axis
   *  size is a construction option, so it cannot be swapped in place) */
  narrowAxis: boolean;
  /** a series actually uses the y2 scale (uPlot's default side for the third
   *  axis is LEFT, so it is only created when needed and pinned right) */
  hasY2: boolean;
}

export function buildAxes({ compact, narrowAxis, hasY2 }: AxesOptions): uPlot.Axis[] {
  const gridColor = cssVar("--chart-grid", "#1c2330");
  const axisColor = cssVar("--chart-axis", "#5d6879");

  const axes: uPlot.Axis[] = compact
    ? [{ show: false }, { show: false }]
    : [
        { show: false }, // x: time labels eat a row of space and say little
        {
          stroke: axisColor,
          font: AXIS_FONT,
          size: narrowAxis ? 34 : 46,
          grid: { show: true, stroke: gridColor, width: 1 },
          // adaptive decimals: an axis spanning a tiny range (idle after a
          // burst: ~0.05 tok/s) rounded every tick to the same «0», and a
          // chart whose whole axis reads «0 0 0 0 0» looks like it lies
          // about where its lines are; scale the decimals to the tick step
          values: (u: uPlot, vs: number[]) => {
            const r = u.scales.y;
            const span = (r?.max ?? 0) - (r?.min ?? 0);
            const dec = span > 0 ? Math.max(0, Math.min(6, Math.ceil(-Math.log10(span / 4)))) : 0;
            return vs.map((v) => fmtNum(v, dec));
          },
        },
        // uPlot's default side for the third axis is LEFT (side: 3), which
        // drew a second column of ticks next to the y axis; only create it
        // when a series actually uses the y2 scale, and pin it to the right
        ...(hasY2
          ? [
              {
                stroke: axisColor,
                font: AXIS_FONT,
                size: narrowAxis ? 34 : 46,
                scale: "y2",
                side: 1,
                grid: { show: false },
              },
            ]
          : []),
      ];
  return axes;
}

export interface ScalesOptions {
  yRange: [number, number] | null;
  yMinFixed: number | null;
  yMaxFixed: number | null;
  yMaxAtLeast: number | null;
  yLowerAt: number | null;
  y2Range: [number, number] | null;
}

export function buildScales({
  yRange,
  yMinFixed,
  yMaxFixed,
  yMaxAtLeast,
  yLowerAt,
  y2Range,
}: ScalesOptions): Record<string, uPlot.Scale> {
  const scales: Record<string, uPlot.Scale> = { x: { time: true } };
  // fixed ranges keep a small absolute margin so 0 % / 100 % lines do not
  // sit exactly on the plot border; dynamic scales use uPlot's native
  // auto-range (which pads by 10 % itself) — a custom range FUNCTION here
  // compounds: uPlot re-invokes it with the already-ranged min/max, so the
  // span grew every draw and squeezed the line into a sliver
  if (yRange) scales.y = { range: [yRange[0] - 2, yRange[1] + 2] };
  else if (yMinFixed != null)
    // hard bottom: uPlot's default snapNumY pads a zero-based counter
    // into negative territory, so pin the bottom exactly and let the
    // top auto-range. A custom range REPLACES snapNumY, headroom and all:
    // uPlot hands raw (unpadded) data min/max to the function, so the ~10 %
    // top headroom has to be added here — without it a plateau at the data
    // max sits exactly on the plot border and the stroke reads as "cut off
    // at the top". Guards: uPlot hands null maxes while the series is
    // empty and 0 for an all-zero one — [yMinFixed, null] or a zero span
    // would NaN every position and kill the axis, so both fall back to a
    // 1-unit top (uPlot's own default maps an all-zero counter to
    // [0, 100]; 1 unit keeps the tick labels sane).
    // With yMaxFixed too, the scale is fully fixed: bottom and top both
    // pinned, the fill height reads against the pinned top (VRAM chart:
    // max = the card's memory).
    scales.y = {
      range: (
        _self: uPlot,
        _initMin: number | null,
        initMax: number | null,
      ) => {
        if (yMaxFixed != null) return [yMinFixed, yMaxFixed];
        if (!Number.isFinite(initMax as number) || (initMax as number) <= yMinFixed)
          return [yMinFixed, yMinFixed + 1];
        const m = initMax as number;
        return [yMinFixed, m + (m - yMinFixed) * 0.1];
      },
    };
  else if (yMaxFixed != null)
    // hard top: the axis never climbs past this value (the RAM chart caps
    // it at the system's total memory, so the fills read against the whole
    // machine); the bottom keeps auto-ranging with the usual ~10 % padding.
    // Clamped and idempotent, like the clamps below.
    scales.y = {
      range: (_self: uPlot, initMin: number | null, initMax: number | null) => {
        const lo = Number.isFinite(initMin as number) ? (initMin as number) : 0;
        const hi = Number.isFinite(initMax as number) ? (initMax as number) : lo;
        return [lo - Math.max(hi - lo, 1) * 0.1, yMaxFixed];
      },
    };
  else if (yMaxAtLeast != null || yLowerAt != null)
    // clamps, idempotent on purpose: uPlot may re-invoke a range function
    // with the already-ranged min/max, and clamps settle instead of growing
    // or shrinking on every call. The caps alone leave no headroom when
    // the data crosses them (a 80 °C series in a 75 °C-capped axis would
    // touch the border), so the data side gets the same ~10 % headroom
    // snapNumY would have padded.
    scales.y = {
      range: (_self: uPlot, initMin: number | null, initMax: number | null) => {
        const lo = Number.isFinite(initMin as number) ? (initMin as number) : null;
        const hi = Number.isFinite(initMax as number) ? (initMax as number) : null;
        const delta = lo != null && hi != null ? hi - lo : 0;
        return [
          yLowerAt != null
            ? lo != null
              ? Math.min(yLowerAt, lo - delta * 0.1)
              : yLowerAt
            : (lo as number),
          yMaxAtLeast != null
            ? hi != null
              ? Math.max(yMaxAtLeast, hi + delta * 0.1)
              : yMaxAtLeast
            : (hi as number),
        ];
      },
    };
  if (y2Range) scales.y2 = { range: [y2Range[0] - 2, y2Range[1] + 2] };
  return scales;
}
