// uPlot construction: the axis/scale setup (including the custom range
// functions that pin or clamp the y axes) and the small helpers the chart
// wrapper needs around it. Pure functions — no React, no canvas painting.

import uPlot from "uplot";
// direct module import: the ../../api barrel would drag React and the
// network layer into this pure module
import { fmtNum } from "../../api/format";

function cssVar(name: string, fallback: string): string {
  if (typeof window === "undefined") return fallback;
  const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return v || fallback;
}

// Series colours arrive as CSS variable references ("var(--green)") so a theme
// swap re-colours them; the canvas cannot paint a var(), so resolve it to the
// concrete colour before any stroke/fill/alpha math. Plain colours pass through.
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
          // burst) rounded every tick to the same «0» — scale the decimals
          // to the tick step
          values: (u: uPlot, vs: number[]) => {
            const r = u.scales.y;
            const span = (r?.max ?? 0) - (r?.min ?? 0);
            const dec = span > 0 ? Math.max(0, Math.min(6, Math.ceil(-Math.log10(span / 4)))) : 0;
            return vs.map((v) => fmtNum(v, dec));
          },
        },
        // uPlot's default side for the third axis is LEFT; only create it when
        // a series actually uses y2, and pin it to the right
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
  // fixed ranges keep a small absolute margin so 0 % / 100 % lines do not sit
  // on the plot border; dynamic scales use uPlot's native auto-range — a
  // custom range FUNCTION compounds: uPlot re-invokes it with the
  // already-ranged min/max, so the span grew every draw
  if (yRange) scales.y = { range: [yRange[0] - 2, yRange[1] + 2] };
  else if (yMinFixed != null)
    // hard bottom: uPlot's default snapNumY pads a zero-based counter into
    // negative territory, so pin the bottom exactly and let the top auto-range.
    // A custom range REPLACES snapNumY: the ~10 % top headroom has to be added
    // here, or a plateau at the data max sits on the plot border. Guards: null
    // max (empty series) and 0 (all-zero) would NaN the axis — both fall back
    // to a 1-unit top. With yMaxFixed the scale is fully fixed.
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
    // hard top: the axis never climbs past this value (the RAM chart caps it
    // at total memory); the bottom keeps auto-ranging with ~10 % padding
    scales.y = {
      range: (_self: uPlot, initMin: number | null, initMax: number | null) => {
        const lo = Number.isFinite(initMin as number) ? (initMin as number) : 0;
        const hi = Number.isFinite(initMax as number) ? (initMax as number) : lo;
        return [lo - Math.max(hi - lo, 1) * 0.1, yMaxFixed];
      },
    };
  else if (yMaxAtLeast != null || yLowerAt != null)
    // clamps, idempotent on purpose: uPlot may re-invoke a range function with
    // the already-ranged min/max, and clamps settle instead of growing. The
    // data side gets the same ~10 % headroom snapNumY would have padded.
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
