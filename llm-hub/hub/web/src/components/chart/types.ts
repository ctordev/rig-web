// Shared types of the chart layers: the series spec and the component props.
// Own module so every layer can import them without a cycle through Chart.tsx.

export interface SeriesSpec {
  label: string;
  /** CSS colour or a var() reference (resolved at paint time — the chart
   *  follows the theme) */
  color: string;
  /** area fill COLOR — a CSS colour or var() reference, never a pre-alpha'd
   *  rgba: the painter applies the theme-aware fill alpha (~22 % dark, thinned
   *  in the light theme); omit for a plain line */
  fill?: string | null;
  /** line width in CSS px (default 1.6) */
  width?: number;
  /** scale key: "y" (default, left) or "y2" (right, plan §12.2) */
  scale?: "y" | "y2";
  dash?: number[];
  /** colour the line by value instead of a fixed color (0=green -> 100=red,
   *  the web-common/heat.js ramp — plan §12.2 «Load color») */
  heat?: boolean;
  /** per-value stroke colour (gradient along the line); e.g. temperature */
  colorAt?: (v: number) => string;
}

export interface ChartProps {
  /** epoch seconds, ascending */
  times: number[];
  /** one array per series, same length as times (null = gap) */
  values: (number | null)[][];
  specs: SeriesSpec[];
  /** canvas height in px (default 150); the ResizeObserver caps it at 16:9 */
  height?: number;
  /** stretch to the wrap's laid-out height (the .chart-fill-wrap 16:9
   *  aspect-ratio box) instead of the fixed prop: the dashboard/stats chart
   *  blocks drive their height from the width, plan §12.2 «Proportions» */
  fill?: boolean;
  /** rolling window in seconds; null = show everything passed in */
  windowSec?: number | null;
  /** fixed left-axis range, e.g. [0, 100] for percent charts */
  yRange?: [number, number] | null;
  /** keep the auto range at least this wide on top */
  yMaxAtLeast?: number | null;
  /** pin the bottom edge at this value; the axis only grows below it if the
   *  data does */
  yLowerAt?: number | null;
  /** hard-pin the axis bottom at this value (uPlot pads a zero-based counter
   *  into negative territory otherwise) */
  yMinFixed?: number | null;
  /** hard-pin the axis top */
  yMaxFixed?: number | null;
  /** fixed right-axis range */
  y2Range?: [number, number] | null;
  /** format legend values (default: fmtNum) */
  fmt?: (v: number | null) => string;
  /** drop the legend entirely */
  legend?: boolean;
  /** sparkline mode: no axes, grid, legend or cursor */
  compact?: boolean;
  /** placeholder shown while there is no data (plan §12.2: a localized
   *  empty state — the default is the Russian product string) */
  emptyHint?: string;
}
