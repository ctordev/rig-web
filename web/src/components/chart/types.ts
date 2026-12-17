// Shared types of the chart layers: the series spec and the component props.
// Kept in their own module so every layer (plot construction, overlay
// painter, legend) can import them without a cycle through Chart.tsx.

export interface SeriesSpec {
  label: string;
  color: string;
  /** area fill color (rgba string); omit for a plain line */
  fill?: string | null;
  /** line width in CSS px (default 1.5) */
  width?: number;
  /** scale key: "y" (default, left) or "y2" (right) */
  scale?: "y" | "y2";
  dash?: number[];
  /** colour the line by value instead of a fixed color (0=green -> 100=red) */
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
  /** canvas height in px (default 150) */
  height?: number;
  /** stretch to the flex container instead of a fixed pixel height: the wrap
   *  takes flex:1 (floored at `height` px) and the uPlot canvas plus overlay
   *  follow the measured wrap height. For cards the grid stretches, where the
   *  charts should eat the free height instead of leaving a gap below them.
   *  The floor is exposed to the stylesheet as the --fill-min custom property
   *  (value: `height`), so a layout can lower it per context: the dashboard
   *  speed block shrinks its floor in the two-column row (the CPU card must
   *  anchor the row height) and keeps the design height in the stack. There
   *  is no separate prop: no caller ever passed one */
  fill?: boolean;
  /** rolling window in seconds; null = show everything passed in */
  windowSec?: number | null;
  /** fixed left-axis range, e.g. [0, 100] for percent charts */
  yRange?: [number, number] | null;
  /** keep the auto range at least this wide on top: the axis never shows
   *  less than `yMaxAtLeast` at the top, and follows the data above it */
  yMaxAtLeast?: number | null;
  /** pin the bottom edge at this value; the axis only grows below it if the
   *  data does — the temperature chart pins the floor at 20 °C */
  yLowerAt?: number | null;
  /** hard-pin the axis bottom at this value regardless of the data or the
   *  auto-range padding: uPlot pads a zero-based counter into negative
   *  territory, so the active-requests chart pins the bottom at exactly 0
   *  while the top keeps auto-ranging */
  yMinFixed?: number | null;
  /** hard-pin the axis top at this value regardless of the data or the
   *  auto-range padding: the RAM chart caps the axis at the system's total
   *  memory, so the fill heights always read against the whole machine */
  yMaxFixed?: number | null;
  /** fixed right-axis range */
  y2Range?: [number, number] | null;
  /** format legend values (default: fmtNum) */
  fmt?: (v: number | null) => string;
  /** drop the legend entirely (the card labels its series elsewhere) */
  legend?: boolean;
  /** sparkline mode: no axes, grid, legend or cursor */
  compact?: boolean;
  /** placeholder shown while there is no data */
  emptyHint?: string;
}
