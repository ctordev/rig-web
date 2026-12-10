// Dashboard: live system metrics — CPU, per-GPU, RAM, disk (+ top processes),
// network. uPlot charts over a rolling window fed by the SSE snapshot stream.

import { useEffect, useMemo, useState, type ReactNode } from "react";
import type { MonitorRequest, StateSnapshot } from "../api";
import { effRequestState, engineDeviceIndices, fmtNum, liveActive, pcieSum } from "../api";
import { Chart, trailingMean, type SeriesSpec } from "../components/Chart";
import { CpuCores } from "../components/CpuCores";
import { heatGradient } from "../components/heat";
import { Badge, Card, Disclosure, Stats } from "../components/ui";
import { C, FILL } from "../palette";

const WINDOWS: { sec: number; label: string }[] = [
  { sec: 60, label: "1 мин" },
  { sec: 300, label: "5 мин" },
  { sec: 900, label: "15 мин" },
];

const PCT_RANGE: [number, number] = [0, 100];

// the util line is coloured by load (heat); the legend chip gradient is
// derived from the same stops (heat.ts) so the two cannot drift apart
const HEAT_GRADIENT = heatGradient();

// temperature line colour: green below 40 °C, amber around 60, red at 80+
const TEMP_STOPS: [number, [number, number, number]][] = [
  [40, [74, 222, 128]],
  [60, [251, 191, 36]],
  [80, [239, 68, 68]],
];
function tempColor(v: number): string {
  const c = Math.max(TEMP_STOPS[0][0], Math.min(TEMP_STOPS[TEMP_STOPS.length - 1][0], v));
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

// ------------------------------------------------------------- gpu side bars
// Memory and power as vertical bars on the card's right edge, full height:
// an icon instead of a text label, the exact numbers in the bar's tooltip.
// The fill rises from the bottom like a level gauge; a missing sensor reads
// as an empty track, never as a zero fill pretending to be data.
const CHIP_ICON = (
  <svg viewBox="0 0 16 16" width="13" height="13" aria-hidden="true">
    <rect x="4.5" y="4.5" width="7" height="7" rx="1" fill="none" stroke="currentColor" strokeWidth="1.3" />
    <path d="M6.5 1.5v3M9.5 1.5v3M6.5 11.5v3M9.5 11.5v3M1.5 6.5h3M1.5 9.5h3M11.5 6.5h3M11.5 9.5h3"
      stroke="currentColor" strokeWidth="1.1" />
  </svg>
);
const BOLT_ICON = (
  <svg viewBox="0 0 16 16" width="13" height="13" aria-hidden="true">
    <path d="M9.5 1 3.5 9h3.5l-1 6 6.5-8.5H9z" fill="currentColor" />
  </svg>
);

function GpuBar({
  icon,
  color,
  pct,
  title,
  value,
}: {
  icon: ReactNode;
  color: string;
  pct: number | null;
  title: string;
  /** compact number printed under the icon on narrow screens, where the
   *  tooltip is unreachable; the exact figures stay in `title` */
  value?: string | null;
}) {
  return (
    <div className="gpu-bar" title={title}>
      <span className="gpu-bar-icon" style={{ color }}>{icon}</span>
      {value != null && <span className="gpu-bar-val">{value}</span>}
      <span className="gpu-bar-track">
        <span
          className="gpu-bar-fill"
          style={{
            height: pct == null ? "0%" : `${Math.max(0, Math.min(100, pct))}%`,
            background: color,
          }}
        />
      </span>
    </div>
  );
}

const CPU_SPECS: SeriesSpec[] = [
  { label: "загрузка, %", color: C.blue, fill: FILL.blue },
  { label: "load 1", color: C.cyan },
  { label: "load 5", color: C.violet, dash: [5, 3] },
  { label: "load 15", color: C.dim, dash: [2, 3] },
];

const CPU_TEMP_SPEC: SeriesSpec[] = [
  { label: "темп., °C", color: C.amber, colorAt: tempColor },
];

const MEM_SPECS: SeriesSpec[] = [
  { label: "занято, ГиБ", color: C.blue, fill: FILL.blue },
  { label: "доступно, ГиБ", color: C.green, fill: FILL.green },
  { label: "hugepages, ГиБ", color: C.amber, dash: [5, 3] },
];

const DISK_SPECS: SeriesSpec[] = [
  { label: "чтение, МиБ/с", color: C.cyan, fill: FILL.cyan },
  { label: "запись, МиБ/с", color: C.pink, fill: FILL.pink },
  { label: "%io", color: C.amber, scale: "y2", dash: [4, 3] },
];

const NET_SPECS: SeriesSpec[] = [
  { label: "rx, МиБ/с", color: C.green, fill: FILL.green },
  { label: "tx, МиБ/с", color: C.blue, fill: FILL.blue },
];

const STRATA_ANSWER_SPEC: SeriesSpec[] = [
  { label: "answer, tok/s", color: C.green, fill: FILL.green },
  // the averaged line the bouncing per-request rate is read against: the
  // trailing 30 s mean of the plotted series, in the same tok/s
  { label: "среднее, tok/s", color: C.amber },
];
const STRATA_PREFILL_SPEC: SeriesSpec[] = [{ label: "prefill, tok/s", color: C.cyan, fill: FILL.cyan }];
const STRATA_ACTIVE_SPEC: SeriesSpec[] = [{ label: "активных запросов", color: C.amber, fill: FILL.amber }];
// PCIe link traffic as a single aggregate line: the rx+tx sum — the load
// of the link, the way %io on the disk card is the load of the disk. The
// separate rx/tx numbers are deliberately not shown; a card without NVML
// counters keeps nulls — a gap, not zero traffic
const PCIE_SPECS: SeriesSpec[] = [
  { label: "pcie io, МиБ/с", color: C.cyan, fill: FILL.cyan },
];
// the speed block's copy carries the averaged line too (as on the Strata
// tab); the per-GPU charts stay single-series
const PCIE_AVG_SPECS: SeriesSpec[] = [
  { label: "pcie io, МиБ/с", color: C.cyan, fill: FILL.cyan },
  { label: "среднее, МиБ/с", color: C.amber },
];

// a counter, not a rate: no fraction, and digit separators like the Strata
// tab's «output всего» (the old fmtNum(..., 1) printed "12345.0")
function fmtCount(v: number | null | undefined): string {
  return v == null ? "—" : Math.round(v).toLocaleString("ru-RU");
}

function avg(arr: number[] | undefined): number | null {
  if (!arr || arr.length === 0) return null;
  let s = 0;
  for (const v of arr) s += v;
  return s / arr.length;
}

// extra history kept to the LEFT of the window: the scrolling viewport edge
// runs ahead of the newest sample (it is capped at t1 - VIEW_DELAY), so a
// slice cut exactly at windowSec leaves a bare strip at the left edge whose
// width stutters as the slice boundary steps with each sample — the line
// looked torn off on the left
const LEAD_SEC = 6;

function windowed(points: StateSnapshot[], windowSec: number): StateSnapshot[] {
  if (points.length === 0) return points;
  const t0 = points[points.length - 1].ts - windowSec - LEAD_SEC;
  let i = points.length - 1;
  while (i >= 0 && points[i].ts >= t0) i--;
  return points.slice(i + 1);
}

export function Dashboard({
  points,
  latest,
}: {
  points: StateSnapshot[];
  /** newest LIVE SSE frame (the useSSE hook keeps it separate from the
   *  history-seeded buffer): TASK.md requires `latest` to be formed from
   *  live frames only — the /api/history projection is compact (no
   *  disk.top, no work.queued/live), so reading it as "current state" lied
   *  for the first second after page open */
  latest: StateSnapshot | null;
}) {
  const [windowSec, setWindowSec] = useState(60); // default window: 1 min
  const win = useMemo(() => windowed(points, windowSec), [points, windowSec]);
  const times = useMemo(() => win.map((p) => p.ts), [win]);

  const d = useMemo(() => {
    const cpuAvg: (number | null)[] = [];
    const load1: (number | null)[] = [];
    const load5: (number | null)[] = [];
    const load15: (number | null)[] = [];
    const cpuTemp: (number | null)[] = [];
    const memUsed: (number | null)[] = [];
    const memAvail: (number | null)[] = [];
    const hugeGiB: (number | null)[] = [];
    const dRead: (number | null)[] = [];
    const dWrite: (number | null)[] = [];
    const dIo: (number | null)[] = [];
    const netRx: (number | null)[] = [];
    const netTx: (number | null)[] = [];
    // per-GPU series are pre-sized to the window's max GPU count and kept
    // index-aligned with `times` (same rule as the per-core NaN padding in
    // CpuCores): a snapshot whose collector failed (nvidia-smi error ->
    // honest []) reports fewer GPUs, and uPlot aligns series by index —
    // a short array shifts every later sample one slot left and silently
    // drops the newest one; pre-sizing also covers the recovery direction,
    // where the series would otherwise start only at the first snapshot
    // that lists GPUs again
    const nGpu = win.reduce((m, p) => Math.max(m, p.gpus?.length ?? 0), 0);
    const gpuUtil: (number | null)[][] = Array.from({ length: nGpu }, () => []);
    const gpuTemp: (number | null)[][] = Array.from({ length: nGpu }, () => []);
    const gpuPcieSum: (number | null)[][] = Array.from({ length: nGpu }, () => []);

    for (const p of win) {
      cpuAvg.push(avg(p.cpu?.cores_pct));
      load1.push(p.cpu?.load1 ?? null);
      load5.push(p.cpu?.load5 ?? null);
      load15.push(p.cpu?.load15 ?? null);
      cpuTemp.push(p.cpu?.temp_c ?? null);

      memUsed.push(p.mem?.used_gib ?? null);
      memAvail.push(p.mem?.avail_gib ?? null);
      hugeGiB.push(p.mem ? (p.mem.hugepages_mib ?? 0) / 1024 : null);

      dRead.push(p.disk?.read_mib_s ?? null);
      dWrite.push(p.disk?.write_mib_s ?? null);
      dIo.push(p.disk?.io_pct ?? null);

      netRx.push(p.net?.rx_mib_s ?? null);
      netTx.push(p.net?.tx_mib_s ?? null);

      const gpus = p.gpus ?? [];
      for (let i = 0; i < nGpu; i++) {
        const g = gpus[i];
        gpuUtil[i].push(g ? (g.util_pct ?? null) : null);
        gpuTemp[i].push(g ? (g.temp_c ?? null) : null);
        gpuPcieSum[i].push(
          g && (g.pcie_rx_mib_s != null || g.pcie_tx_mib_s != null)
            ? (g.pcie_rx_mib_s ?? 0) + (g.pcie_tx_mib_s ?? 0)
            : null,
        );
      }
    }
    return {
      cpuAvg, load1, load5, load15, cpuTemp,
      memUsed, memAvail, hugeGiB,
      dRead, dWrite, dIo,
      netRx, netTx,
      gpuUtil, gpuTemp, gpuPcieSum,
    };
  }, [win]);

  const gpus = latest?.gpus ?? [];
  const topProcs = useMemo(() => {
    const top = [...(latest?.disk?.top ?? [])];
    top.sort((a, b) => b.read_mib_s + b.write_mib_s - (a.read_mib_s + a.write_mib_s));
    return top.slice(0, 8);
  }, [latest]);

  const cores = latest?.cpu?.cores_pct?.length ?? 0;
  const cpuNow = avg(latest?.cpu?.cores_pct);

  // Strata rates duplicated from the Strata tab (same SSE stream, 1 Hz cache)
  const strataHist = useMemo(() => {
    const times: number[] = [];
    const ans: (number | null)[] = [];
    const pre: (number | null)[] = [];
    const act: (number | null)[] = [];
    const pcieTotal: (number | null)[] = [];
    for (const p of points) {
      times.push(p.ts);
      const r = p.strata?.monitor?.rates ?? null;
      ans.push(r?.answer_tok_s ?? null);
      pre.push(r?.prefill_tok_s ?? null);
      act.push(p.strata?.monitor?.work?.active ?? null);
      // PCIe link traffic over the GPUs the engine runs (the «Устройства
      // движка» set) — the same series the Strata tab's «Скорость» block
      // charts; no monitor data at all falls back to the whole host
      const pc = pcieSum(p.gpus, engineDeviceIndices(p.strata?.monitor));
      pcieTotal.push(pc.rx == null && pc.tx == null ? null : (pc.rx ?? 0) + (pc.tx ?? 0));
    }
    const ans0 = ans.map((v) => v ?? 0);
    return {
      times,
      ans,
      pre,
      act,
      // charts plot 0 where the monitor has no rate, so an idle period reads
      // as a line at the bottom instead of an empty graph; the badge/tiles
      // keep the nulls and NAME the state instead — "движок простаивает"
      // while the engine is up, "движок остановлен" when it is down
      ans0,
      // the mean of the PLOTTED series: idle periods (zero-filled) drag it
      // down — the average of what the chart shows, not of active samples
      ansMean: trailingMean(times, ans0, 30),
      pre0: pre.map((v) => v ?? 0),
      act0: act.map((v) => v ?? 0),
      // rx+tx sum: the one number the PCI chart shows (both null = gap);
      // the mean skips the gaps (nulls are missing readings, not zeroes)
      pcieTotal,
      pcieMean: trailingMean(times, pcieTotal, 30),
    };
  }, [points]);
  const lastFinite = (arr: (number | null)[]): number | null => {
    for (let i = arr.length - 1; i >= 0; i--) {
      const v = arr[i];
      if (v !== null && v !== undefined && !Number.isNaN(v)) return v;
    }
    return null;
  };
  const cpuTempNow = lastFinite(d.cpuTemp);

  // The speed tiles read the newest live frame only. Once the engine stops,
  // every new snapshot carries monitor=null (rates=null), but the old
  // buffer-wide lastFinite kept the last pre-stop tok/s on screen for up to
  // 20 minutes of ring buffer, so a stopped engine read as a busy one.
  // Down -> "движок остановлен"; up + null rates -> "простаивает".
  const engineUp = latest?.strata?.engine?.up ?? false;
  const liveRates = engineUp ? (latest?.strata?.monitor?.rates ?? null) : null;
  const strataAns = liveRates?.answer_tok_s ?? null;

  // engine state chips, duplicated from the Strata tab's progress card; a
  // slot-less (parallel=0) model names its phase in the /metrics `live` block
  const mon = latest?.strata?.monitor ?? null;
  const dashLive = mon?.work?.requests ?? [];
  const dashLiveOp = mon?.live ?? null;
  const dashOp = liveActive(dashLiveOp);
  /* the same effective state the Strata tab's chips and rows use — the rules
     live in effRequestState (api.ts); the hand-copied version this replaced
     lacked the queued guard and lent the live block's state to every
     slot-less row, so the two blocks' chips disagreed on the same snapshot */
  const dashNewest =
    dashLive.length > 0
      ? dashLive.reduce((best, r) => ((r.admitted_at ?? 0) > (best.admitted_at ?? -1) ? r : best))
      : null;
  const dashTrackedId = dashNewest?.id ?? null;
  const dashEff = (r: MonitorRequest): string => effRequestState(r, dashTrackedId, dashLiveOp);
  /* the thinking phase can be shorter than the 1 Hz monitor: the chip holds
     the state for two seconds after the last thinking sample, as on the
     Strata tab */
  const dashPhaseThinking = (dashLiveOp?.phase ?? "") === "thinking";
  const [dashThinkSeenAt, setDashThinkSeenAt] = useState(0);
  useEffect(() => {
    if (dashPhaseThinking) setDashThinkSeenAt(Date.now());
  }, [dashPhaseThinking]);
  const dashThinkingShown = dashPhaseThinking || Date.now() - dashThinkSeenAt < 2000;
  const dashReading = dashLive.filter((r) => dashEff(r) === "reading").length;
  const dashGenerating = dashLive.filter((r) => {
    const s = dashEff(r);
    return s === "decoding" || s === "generating";
  }).length;
  const dashQueued = mon?.work?.queued ?? 0;
  const dashErr = (mon?.recent ?? []).filter(
    (r) => r.finish === "error" && (latest?.ts ?? 0) - (r.time ?? 0) < 120,
  ).length;
  // "stopped" is not "idle": with the engine down the Idle chip must stay
  // dark — the card names the stop through its badge instead of imitating
  // an idle-but-running engine
  const dashIdle = engineUp && !dashOp && dashLive.length === 0 && dashQueued === 0;

  // speed-card badge, three states: engine down (warn), up and producing
  // (ok), up and idle (dim). latest===null (the first ~500 ms after page
  // open, before the first live frame) reads neutral — a fresh page must
  // not flash "stopped" while connecting
  const speedBadge: { tone: "ok" | "warn" | "dim"; text: string } =
    latest == null
      ? { tone: "dim", text: "подключение…" }
      : !engineUp
        ? { tone: "warn", text: "движок остановлен" }
        : strataAns != null
          ? { tone: "ok", text: `ответ: ${fmtNum(strataAns, 1)} tok/s` }
          : { tone: "dim", text: "движок простаивает" };

  return (
    <div className="dash">
      <div className="dash-toolbar">
        <span className="dash-toolbar-label">окно</span>
        {WINDOWS.map((w) => (
          <button
            key={w.sec}
            type="button"
            className={`chip${windowSec === w.sec ? " chip-active" : ""}`}
            onClick={() => setWindowSec(w.sec)}
          >
            {w.label}
          </button>
        ))}
      </div>

      <div className="dash-grid">
        <Card title="ЦП" badge={<Badge tone={cores ? "info" : "dim"}>{cores} ядер</Badge>}>
          {/* two columns: left = everything else (load stats + the small
              package-temperature graph on one row, then the aggregate chart),
              right = the per-core grid. The temperature graph never sits over
              the cores */}
          <div className="cpu-split">
            <div className="cpu-col cpu-col-fill">
              <div className="cpu-toprow">
                <Stats
                  items={[
                    { label: "загрузка", value: `${fmtNum(cpuNow, 0)} %` },
                    { label: "load 1", value: fmtNum(latest?.cpu?.load1, 2) },
                    { label: "load 5", value: fmtNum(latest?.cpu?.load5, 2) },
                    { label: "load 15", value: fmtNum(latest?.cpu?.load15, 2) },
                  ]}
                />
                {/* temperature: no caption text (the label is a tooltip), the
                    value sits on the graph, the graph is squeezed into a small
                    frame; same y-bounds as the GPU temperature charts */}
                <div className="cpu-temp" title="температура процессора (пакет)">
                  <div className="cpu-temp-frame">
                    <span
                      className="cpu-temp-val"
                      style={cpuTempNow != null ? { color: tempColor(cpuTempNow) } : undefined}
                    >
                      {cpuTempNow != null ? `${fmtNum(cpuTempNow, 0)} °C` : "—"}
                    </span>
                    <Chart
                      times={times}
                      values={[d.cpuTemp]}
                      specs={CPU_TEMP_SPEC}
                      height={40}
                      windowSec={windowSec}
                      yMaxAtLeast={75}
                      yLowerAt={20}
                      compact
                    />
                  </div>
                </div>
              </div>
              <Chart times={times} values={[d.cpuAvg, d.load1, d.load5, d.load15]} specs={CPU_SPECS} height={140} fill windowSec={windowSec} yRange={PCT_RANGE} legend={false} />
            </div>
            <div className="cpu-col">
              <CpuCores points={points} />
            </div>
          </div>
        </Card>

        <Card
          className="speed-card dash-speed"
          title="Strata · скорость"
          badge={
            <Badge tone={speedBadge.tone}>{speedBadge.text}</Badge>
          }
        >
          <div className="task-chips">
            <span className={`state-chip idle${dashIdle ? " on" : ""}`}><i />Idle</span>
            <span className={`state-chip queued${dashQueued > 0 ? " on" : ""}`}>
              <i />Queued{dashQueued > 0 ? ` ×${dashQueued}` : ""}
            </span>
            <span className={`state-chip reading${dashReading > 0 ? " on" : ""}`}>
              <i />Reading{dashReading > 1 ? ` ×${dashReading}` : ""}
            </span>
            <span className={`state-chip thinking${dashThinkingShown ? " on" : ""}`}>
              <i />Thinking
            </span>
            <span className={`state-chip generating${dashGenerating > 0 ? " on" : ""}`}>
              <i />Generating{dashGenerating > 1 ? ` ×${dashGenerating}` : ""}
            </span>
            <span className={`state-chip error${dashErr > 0 ? " on" : ""}`}><i />Error</span>
          </div>
          {/* the live values live in the chart legends now (every chip of
              the block carries them); the row keeps the one number no
              chart draws */}
          <Stats
            items={[
              { label: "output всего", value: fmtCount(latest?.strata?.monitor?.rates?.output_tokens_server_counter) },
            ]}
          />
          {/* The CPU card anchors the row height. The speed block no longer
              anchors it back: its charts are fill-mode with a low shrink
              floor in the two-column row (.dash-speed), so the row stays at
              the CPU's natural height and the charts stretch into it instead
              of stretching the CPU */}
          <div className="speed-mini-grid">
            <Chart times={strataHist.times} values={[strataHist.ans0, strataHist.ansMean]} specs={STRATA_ANSWER_SPEC} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 1)} yMinFixed={0} />
            <Chart times={strataHist.times} values={[strataHist.pre0]} specs={STRATA_PREFILL_SPEC} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
            <Chart times={strataHist.times} values={[strataHist.act0]} specs={STRATA_ACTIVE_SPEC} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
            <Chart times={strataHist.times} values={[strataHist.pcieTotal, strataHist.pcieMean]} specs={PCIE_AVG_SPECS} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
          </div>
        </Card>

        {gpus.map((g, i) => {
          const memUsed = g.mem_used_mib;
          const memTotal = g.mem_total_mib;
          const memPct = memTotal ? ((memUsed ?? 0) / memTotal) * 100 : null;
          const powLimit = g.power_limit ?? 0;
          const powPct = powLimit > 0 ? ((g.power_w ?? 0) / powLimit) * 100 : null;
          const memTitle = memUsed == null || memTotal == null
            ? "память: нет данных"
            : `память: ${fmtNum(memUsed / 1024, 1)} / ${fmtNum(memTotal / 1024, 1)} ГиБ (${fmtNum(memPct, 0)} %)`;
          const powTitle = g.power_w == null
            ? "мощность: нет данных"
            : powLimit > 0
              ? `мощность: ${fmtNum(g.power_w, 0)} / ${fmtNum(powLimit, 0)} Вт (${fmtNum(powPct, 0)} %)`
              : `мощность: ${fmtNum(g.power_w, 0)} Вт (предел неизвестен)`;
          const memVal = memUsed == null || memTotal == null
            ? null
            : `${fmtNum(memUsed / 1024, 0)}/${fmtNum(memTotal / 1024, 0)}`;
          const powVal = g.power_w == null
            ? null
            : powLimit > 0
              ? `${fmtNum(g.power_w, 0)}/${fmtNum(powLimit, 0)}`
              : `${fmtNum(g.power_w, 0)}`;
          return (
            <Card
              key={g.idx}
              title={`GPU ${g.idx} · ${g.name}`}
              badge={<Badge tone={(g.util_pct ?? 0) > 50 ? "ok" : "dim"}>{fmtNum(g.util_pct, 0)} %</Badge>}
            >
              {/* charts on the left, memory/power as full-height side bars on
                  the right edge: bars instead of charts, icons instead of
                  text labels, exact numbers in the bar's tooltip */}
              <div className="gpu-card-body">
                <div className="gpu-charts">
                  {/* загрузка — цвет линии зависит от значения (зелёный->красный);
                      у GPU-карточки нет своей строки Stats, так что текущее
                      значение читается прямо в легенде графика */}
                  <Chart
                    times={times}
                    values={[d.gpuUtil[i] ?? []]}
                    specs={[{ label: "загрузка, %", color: HEAT_GRADIENT, heat: true }]}
                    height={130}
                    windowSec={windowSec}
                    yRange={PCT_RANGE}
                    fmt={(v) => fmtNum(v, 0)}
                  />
                  {/* row 2: температура | PCI-обмен */}
                  <div className="gpu-grid">
                    <Chart
                      times={times}
                      values={[d.gpuTemp[i] ?? []]}
                      specs={[{ label: "темп., °C", color: C.amber, colorAt: tempColor }]}
                      height={100}
                      windowSec={windowSec}
                      yMaxAtLeast={75}
                      yLowerAt={20}
                      fmt={(v) => fmtNum(v, 0)}
                    />
                    <Chart
                      times={times}
                      values={[d.gpuPcieSum[i] ?? []]}
                      specs={PCIE_SPECS}
                      height={100}
                      windowSec={windowSec}
                      fmt={(v) => fmtNum(v, 0)}
                      yMinFixed={0}
                    />
                  </div>
                </div>
                <div className="gpu-bars">
                  <GpuBar icon={CHIP_ICON} color={C.violet} pct={memPct} title={memTitle} value={memVal} />
                  <GpuBar icon={BOLT_ICON} color={C.pink} pct={powPct} title={powTitle} value={powVal} />
                </div>
              </div>
            </Card>
          );
        })}
        {gpus.length === 0 && (
          <Card title="GPU">
            <div className="muted">видеокарты не обнаружены</div>
          </Card>
        )}

        {/* RAM | Сеть | Диск share one row to save vertical space */}
        <div className="dash-row3">
          {/* the live numbers live in the chart legends only; the badge keeps
              what no legend shows — the total (the scale for the used/avail
              values), and the swap, which surfaces only when actually used */}
          <Card
            title="RAM"
            badge={
              (latest?.mem?.swap_used_gib ?? 0) > 0.1 ? (
                <Badge tone="warn">swap {fmtNum(latest?.mem?.swap_used_gib, 1)} ГиБ</Badge>
              ) : (
                <Badge tone="dim">всего {fmtNum(latest?.mem?.total_gib, 0)} ГиБ</Badge>
              )
            }
          >
            <Chart times={times} values={[d.memUsed, d.memAvail, d.hugeGiB]} specs={MEM_SPECS} height={110} windowSec={windowSec} fmt={(v) => fmtNum(v, 1)} />
          </Card>

          {/* the numbers live in the chart legend only; the Stats row was
              its exact duplicate (rx/tx) */}
          <Card title="Сеть">
            <Chart times={times} values={[d.netRx, d.netTx]} specs={NET_SPECS} height={110} windowSec={windowSec} fmt={(v) => fmtNum(v, 2)} />
          </Card>

          {/* same story: чтение/запись/%io all have a legend series, so the
              Stats row and the rates badge were duplicates; the per-process
              table below stays — it shows what no legend can */}
          <Card title="Диск">
            <Chart times={times} values={[d.dRead, d.dWrite, d.dIo]} specs={DISK_SPECS} height={110} windowSec={windowSec} y2Range={PCT_RANGE} fmt={(v) => fmtNum(v, 1)} />
            <Disclosure summary={`топ процессов · ${topProcs.length}`}>
              <div className="table-wrap">
                <table className="table">
                  <thead>
                    <tr>
                      <th>PID</th>
                      <th>процесс</th>
                      <th className="num">чтение, МиБ/с</th>
                      <th className="num">запись, МиБ/с</th>
                    </tr>
                  </thead>
                  <tbody>
                    {topProcs.length === 0 && (
                      <tr>
                        <td colSpan={4} className="muted">нет активных читателей/писателей</td>
                      </tr>
                    )}
                    {topProcs.map((p) => (
                      <tr key={p.pid} className={p.cmd.toLowerCase().includes("strata") ? "hot" : ""}>
                        <td className="mono">{p.pid}</td>
                        <td className="mono cmd" title={p.cmd}>{p.cmd}</td>
                        <td className="num">{fmtNum(p.read_mib_s, 1)}</td>
                        <td className="num">{fmtNum(p.write_mib_s, 1)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </Disclosure>
            <div className="hint">скорость чтения процессов strata — это скорость загрузки модели</div>
          </Card>
        </div>
      </div>
    </div>
  );
}
