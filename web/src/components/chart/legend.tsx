// The legend layer: one chip per series — a colour swatch, the label and the
// current value. Pure DOM, no canvas: Chart.tsx keeps the render gate (compact
// mode and the legend prop) and renders this when the chips are wanted.

// direct module import: the ../../api barrel would drag React and the
// network layer into this pure module
import { fmtNum, lastValue } from "../../api/format";
import type { SeriesSpec } from "./types";

export function ChartLegend({ specs, values, fmt }: {
  specs: SeriesSpec[];
  values: (number | null)[][];
  fmt?: (v: number | null) => string;
}) {
  return (
    <div className="chart-legend">
      {specs.map((s, i) => {
        // last element only: a trailing null must read «—», not resurrect
        // the previous finite sample as if it were current
        const v = lastValue(values[i]);
        return (
          <span className="legend-chip" key={i}>
            <i style={{ background: s.colorAt && v != null ? s.colorAt(v) : s.color }} />
            {s.label}
            <b>{fmt ? fmt(v) : fmtNum(v, 1)}</b>
          </span>
        );
      })}
    </div>
  );
}
