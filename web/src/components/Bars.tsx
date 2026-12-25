// The stacked column chart of the Stats tab: bucket columns with a real Y
// scale, a hover tooltip and an optional per-column click (day drill-down).
// The view supplies the series and the formatters.

import { useEffect, useState } from "react";
import { t, useLang } from "../i18n";

// phone breakpoint for the bar labels; a change listener (not a matchMedia
// read in render) so the label density follows rotations/resizes
function useNarrow(query = "(max-width: 700px)"): boolean {
  const [narrow, setNarrow] = useState(() => window.matchMedia(query).matches);
  useEffect(() => {
    const mq = window.matchMedia(query);
    const onChange = () => setNarrow(mq.matches);
    mq.addEventListener("change", onChange);
    return () => mq.removeEventListener("change", onChange);
  }, [query]);
  return narrow;
}

export interface BarsSeries {
  label: string;
  color: string;
  values: number[];
  /** bars stack; lines overlay the same scale */
  kind?: "bar" | "line";
}

/** ~4 gridlines at round steps (1/2/5 × 10^n) with the top rounded up */
function niceScale(max: number): { top: number; step: number } {
  if (!(max > 0)) return { top: 1, step: 0.25 };
  const pow = 10 ** Math.floor(Math.log10(max / 4));
  const m = max / 4 / pow;
  const step = (m <= 1 ? 1 : m <= 2 ? 2 : m <= 5 ? 5 : 10) * pow;
  return { top: Math.ceil(max / step) * step, step };
}

/**
 * Column chart with a real Y scale: round gridlines, a dashed average line
 * over buckets with data, value labels when columns are few, a hover
 * crosshair + tooltip, an optional click per column, and a minimum bar
 * height so small series stay visible (exact value in the tooltip).
 */
export function Bars({
  series,
  labels,
  fmt,
  yLines,
  onBarClick,
  clickHint,
  extra,
  showAvg = true,
}: {
  series: BarsSeries[];
  labels: string[];
  fmt: (v: number) => string;
  /** optional multi-line Y-axis labels (e.g. the value over its unit): the
   *  lines are joined with newlines and rendered pre-line, so a unit word
   *  stays inside the fixed axis gutter; without it the axis keeps the
   *  single-line fmt(v) */
  yLines?: (v: number) => string[];
  onBarClick?: (i: number) => void;
  clickHint?: string;
  /** extra tooltip lines for bucket i */
  extra?: (i: number) => string[];
  showAvg?: boolean;
}) {
  const [hover, setHover] = useState<number | null>(null);
  // language subscription: the tooltip rows and the legend re-render on a
  // switch
  useLang();
  const bars = series.filter((s) => s.kind !== "line");
  const lines = series.filter((s) => s.kind === "line");
  const totals = labels.map((_, i) => bars.reduce((s, x) => s + (x.values[i] ?? 0), 0));
  const max = Math.max(0, ...totals, ...lines.flatMap((s) => s.values));
  const { top, step } = niceScale(max);
  const ticks: number[] = [];
  for (let v = step; v <= top + step / 2; v += step) ticks.push(v);
  const n = Math.max(labels.length, 1);
  const bw = 100 / n;
  const pad = Math.min(bw * 0.15, 0.9);
  // eight labels across on desktop, six on phones — «05.12» at 12 px clips
  // in a ~260 px plot; the breakpoint arrives through a change listener
  const narrow = useNarrow();
  const every = Math.max(1, Math.ceil(n / (narrow ? 6 : 8)));
  // average of the bucket sums over buckets that actually have data
  const activeN = totals.filter((t) => t > 0).length;
  const avg = showAvg && activeN > 0 ? totals.reduce((s, t) => s + t, 0) / activeN : 0;
  const y = (v: number) => 100 - (Math.min(v, top) / top) * 100;
  const tipLeft = hover === null ? 0 : (hover + 0.5) * bw;
  const tipShift = tipLeft < 34 ? "0" : tipLeft > 66 ? "-100%" : "-50%";
  return (
    <div className="bars">
      <div className="bars-plot">
        <div className="bars-grid mono">
          {ticks.map((v) => (
            <span
              key={v}
              style={{ bottom: `${(v / top) * 100}%`, ...(yLines ? { whiteSpace: "pre-line" } : {}) }}
            >
              {yLines ? yLines(v).join("\n") : fmt(v)}
            </span>
          ))}
        </div>
        <div className="bars-canvas" onMouseLeave={() => setHover(null)}>
          <svg className="bars-svg" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden>
            {ticks.map((v) => (
              <line key={v} x1="0" y1={y(v)} x2="100" y2={y(v)} className="bars-gridline" vectorEffect="non-scaling-stroke" />
            ))}
            <line x1="0" y1="0.5" x2="100" y2="0.5" className="bars-topline" vectorEffect="non-scaling-stroke" />
            {hover !== null && <rect x={hover * bw} y="0" width={bw} height="100" className="bars-hover" />}
            {labels.map((_, i) => (
              <g key={i}>
                {(() => {
                  let acc = 0;
                  return bars.map((s) => {
                    const v = s.values[i] ?? 0;
                    if (v <= 0) return null;
                    const h = Math.min(Math.max((v / top) * 100, 1.6), 100 - acc);
                    acc += h;
                    return (
                      <rect key={s.label} x={i * bw + pad} y={100 - acc} width={Math.max(bw - pad * 2, 0.4)} height={h} style={{ fill: s.color }} />
                    );
                  });
                })()}
              </g>
            ))}
            {avg > 0 && (
              <line x1="0" y1={y(avg)} x2="100" y2={y(avg)} className="bars-avg" vectorEffect="non-scaling-stroke" />
            )}
            {lines.map((s) => {
              // skip the dead zero stretch at the edges: a ledger that starts
              // mid-period would otherwise draw a flat line along the axis
              const nz = s.values.map((v, i) => (v > 0 ? i : -1)).filter((i) => i >= 0);
              if (nz.length === 0) return null;
              const pts: string[] = [];
              for (let i = nz[0]; i <= nz[nz.length - 1]; i++) {
                pts.push(`${(i + 0.5) * bw},${y(s.values[i] ?? 0)}`);
              }
              return (
                <polyline key={s.label} points={pts.join(" ")} className="bars-line" style={{ stroke: s.color }} vectorEffect="non-scaling-stroke" />
              );
            })}
            {labels.map((_, i) => (
              <rect
                key={`hit${i}`}
                className={`bars-hit${onBarClick ? " bars-hit-act" : ""}`}
                x={i * bw}
                y={0}
                width={bw}
                height={100}
                fill="transparent"
                role={onBarClick ? "button" : undefined}
                tabIndex={onBarClick ? 0 : undefined}
                focusable={onBarClick ? "true" : undefined}
                aria-label={
                  onBarClick
                    ? `${labels[i]}${clickHint ? ` — ${clickHint}` : ""}`
                    : undefined
                }
                onMouseEnter={() => setHover(i)}
                onFocus={() => setHover(i)}
                onBlur={() => setHover(null)}
                // touch has no hover: a tap shows the tooltip on charts
                // without a drill-down, and a second tap hides it again
                onClick={() =>
                  onBarClick ? onBarClick(i) : setHover((h) => (h === i ? null : i))
                }
                onKeyDown={(e) => {
                  if (!onBarClick) return;
                  if (e.key === "Enter" || e.key === " ") {
                    e.preventDefault();
                    onBarClick(i);
                  }
                }}
              />
            ))}
          </svg>
          {n <= 14 &&
            totals.map((t, i) =>
              t > 0 ? (
                <span key={i} className="bars-val mono" style={{ left: `${(i + 0.5) * bw}%`, bottom: `calc(${(t / top) * 100}% + 3px)` }}>
                  {fmt(t)}
                </span>
              ) : null
            )}
          {hover !== null && hover < labels.length && (
            <div className="bars-tip" style={{ left: `${tipLeft}%`, transform: `translateX(${tipShift})` }}>
              <div className="bars-tip-title">
                {labels[hover]}
                {onBarClick && clickHint ? ` — ${clickHint}` : ""}
              </div>
              {bars.map((s) => (
                <div key={s.label} className="bars-tip-row">
                  <i style={{ background: s.color }} />
                  <span>{s.label}</span>
                  <b className="mono">{fmt(s.values[hover] ?? 0)}</b>
                </div>
              ))}
              {lines.map((s) => (
                <div key={s.label} className="bars-tip-row">
                  <i className="bars-tip-line" style={{ background: s.color }} />
                  <span>{s.label}</span>
                  <b className="mono">{fmt(s.values[hover] ?? 0)}</b>
                </div>
              ))}
              {bars.length > 1 && (
                <div className="bars-tip-row bars-tip-sum">
                  <span>{t("bars.total")}</span>
                  <b className="mono">{fmt(totals[hover] ?? 0)}</b>
                </div>
              )}
              {extra?.(hover).map((row, k) => (
                <div key={k} className="bars-tip-extra">
                  {row}
                </div>
              ))}
            </div>
          )}
        </div>
      </div>
      <div className="bars-x mono">
        {labels.map((lab, i) => (
          <span key={i} className="bars-xi">{i % every === 0 ? lab : ""}</span>
        ))}
      </div>
      <div className="bars-legend">
        {series.map((s) => (
          <span key={s.label}>
            <i className={s.kind === "line" ? "bars-legend-line" : ""} style={{ background: s.color }} />
            {s.label}
          </span>
        ))}
        {avg > 0 && (
          <span>
            <i className="bars-legend-line" style={{ background: "var(--text-faint)" }} />
            {t("bars.avg", { value: fmt(avg) })}
          </span>
        )}
      </div>
    </div>
  );
}
