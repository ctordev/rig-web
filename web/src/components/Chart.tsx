// Thin React wrapper around uPlot: one component for full charts and
// compact sparklines. Data flows in as aligned arrays; the chart instance
// is created once and updated with setData() on every tick.

import { useEffect, useMemo, useRef } from "react";
import uPlot from "uplot";
import "uplot/dist/uPlot.min.css";
import { fmtNum } from "../api";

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
}

export interface ChartProps {
  /** epoch seconds, ascending */
  times: number[];
  /** one array per series, same length as times (null = gap) */
  values: (number | null)[][];
  specs: SeriesSpec[];
  /** canvas height in px (default 150) */
  height?: number;
  /** rolling window in seconds; null = show everything passed in */
  windowSec?: number | null;
  /** fixed left-axis range, e.g. [0, 100] for percent charts */
  yRange?: [number, number] | null;
  /** fixed right-axis range */
  y2Range?: [number, number] | null;
  /** format tick values on the left axis */
  yTickFmt?: (v: number) => string;
  /** format legend values (default: fmtNum) */
  fmt?: (v: number | null) => string;
  /** sparkline mode: no axes, grid, legend or cursor */
  compact?: boolean;
  /** placeholder shown while there is no data */
  emptyHint?: string;
}

function cssVar(name: string, fallback: string): string {
  if (typeof window === "undefined") return fallback;
  const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return v || fallback;
}

const AXIS_FONT = '11px system-ui, -apple-system, "Segoe UI", Roboto, sans-serif';

function toAligned(times: number[], values: (number | null)[][]): uPlot.AlignedData {
  const ms = times.map((t) => t * 1000);
  return [ms, ...values] as uPlot.AlignedData;
}

function lastNonNull(arr: (number | null)[] | undefined): number | null {
  if (!arr) return null;
  for (let i = arr.length - 1; i >= 0; i--) {
    const v = arr[i];
    if (v !== null && v !== undefined && !Number.isNaN(v)) return v;
  }
  return null;
}

export function Chart({
  times,
  values,
  specs,
  height = 150,
  windowSec = null,
  yRange = null,
  y2Range = null,
  yTickFmt,
  fmt,
  compact = false,
  emptyHint = "нет данных",
}: ChartProps) {
  const wrapRef = useRef<HTMLDivElement | null>(null);
  const chartRef = useRef<uPlot | null>(null);
  const dataRef = useRef({ times, values });
  dataRef.current = { times, values };

  const yKey = yRange ? yRange.join(":") : "";
  const y2Key = y2Range ? y2Range.join(":") : "";
  const hasY2 = specs.some((s) => s.scale === "y2");
  const specsKey = specs.map((s) => `${s.label}|${s.scale ?? "y"}`).join(",");
  const empty = times.length === 0;

  // create / recreate the chart when its structure changes
  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;

    const gridColor = cssVar("--chart-grid", "#1c2330");
    const axisColor = cssVar("--chart-axis", "#626c7d");

    const axes: uPlot.Axis[] = compact
      ? [{ show: false }, { show: false }]
      : [
          {
            stroke: axisColor,
            font: AXIS_FONT,
            size: 26,
            grid: { show: true, stroke: gridColor, width: 1 },
          },
          {
            stroke: axisColor,
            font: AXIS_FONT,
            size: 46,
            grid: { show: true, stroke: gridColor, width: 1 },
            values: yTickFmt
              ? (_self: uPlot, splits: number[]) => splits.map((v) => yTickFmt(v))
              : undefined,
          },
          // uPlot's default side for the third axis is LEFT (side: 3), which
          // drew a second column of ticks next to the y axis; only create it
          // when a series actually uses the y2 scale, and pin it to the right
          ...(hasY2
            ? [
                {
                  stroke: axisColor,
                  font: AXIS_FONT,
                  size: 46,
                  scale: "y2",
                  side: 1,
                  grid: { show: false },
                },
              ]
            : []),
        ];

    const scales: Record<string, uPlot.Scale> = { x: { time: true } };
    if (yRange) scales.y = { range: yRange };
    if (y2Range) scales.y2 = { range: y2Range };

    const opts: uPlot.Options = {
      width: el.clientWidth || 320,
      height,
      ms: 1,
      legend: { show: false },
      cursor: compact ? { show: false } : { drag: { x: false, y: false } },
      scales,
      axes,
      series: [
        {},
        ...specs.map((s) => ({
          label: s.label,
          stroke: s.color,
          fill: s.fill ?? undefined,
          width: s.width ?? 1.6,
          scale: s.scale ?? "y",
          dash: s.dash,
          spanGaps: true,
          pxAlign: 0,
        })),
      ],
    };

    const chart = new uPlot(opts, toAligned(dataRef.current.times, dataRef.current.values), el);
    chartRef.current = chart;

    const ro = new ResizeObserver(() => {
      const w = wrapRef.current?.clientWidth ?? 0;
      if (w > 0) chart.setSize({ width: w, height });
    });
    ro.observe(el);

    return () => {
      ro.disconnect();
      chart.destroy();
      chartRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [compact, height, specsKey, yKey, y2Key]);

  // push new data on every tick
  useEffect(() => {
    const chart = chartRef.current;
    if (!chart || empty) return;
    chart.setData(toAligned(times, values));
    if (windowSec != null) {
      const t1 = times[times.length - 1];
      chart.setScale("x", { min: (t1 - windowSec) * 1000, max: t1 * 1000 });
    }
  }, [times, values, windowSec, empty]);

  const legend = useMemo(() => {
    if (compact) return null;
    return (
      <div className="chart-legend">
        {specs.map((s, i) => {
          const v = lastNonNull(values[i]);
          return (
            <span className="legend-chip" key={s.label}>
              <i style={{ background: s.color }} />
              {s.label}
              <b>{fmt ? fmt(v) : fmtNum(v, 1)}</b>
            </span>
          );
        })}
      </div>
    );
  }, [specs, values, fmt, compact]);

  return (
    <div className={compact ? "chart chart-compact" : "chart"}>
      {legend}
      <div className="chart-canvas-wrap" ref={wrapRef}>
        {empty && <div className="chart-empty">{emptyHint}</div>}
      </div>
    </div>
  );
}

export function Sparkline({
  times,
  values,
  color,
  fill,
  height = 36,
}: {
  times: number[];
  values: (number | null)[][];
  color: string;
  fill?: string;
  height?: number;
}) {
  const specs = useMemo<SeriesSpec[]>(() => [{ label: "", color, fill: fill ?? null }], [color, fill]);
  return (
    <Chart
      compact
      times={times}
      values={values}
      specs={specs}
      height={height}
      emptyHint=""
    />
  );
}
