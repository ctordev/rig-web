// Dashboard: live system metrics — CPU, per-GPU, RAM, disk (+ top processes),
// network. uPlot charts over a rolling window fed by the SSE snapshot stream.

import { useMemo, useState, type ReactNode } from "react";
import type { DiskTopProc, HistoryPoint, MonitorRequest, StateSnapshot } from "../api";
import { effRequestState, fmtCount, fmtNum, lastValue, liveActive, speedHist } from "../api";
import { Chart, type SeriesSpec } from "../components/Chart";
import { CtxBar } from "../components/CtxBar";
import { CpuCores } from "../components/CpuCores";
import { TaskChips, useThinkHold } from "../components/TaskChips";
import { heatGradient, tempColor } from "../components/heat";
import { Badge, Card, Disclosure, Stats } from "../components/ui";
import { C, FILL } from "../palette";

const WINDOWS: { sec: number; label: string }[] = [
  { sec: 60, label: "1 мин" },
  { sec: 300, label: "5 мин" },
  { sec: 900, label: "15 мин" },
];

const PCT_RANGE: [number, number] = [0, 100];

// The util line is coloured by load (heat); the legend chip gradient comes
// from the same stops (heat.ts), derived at render time so a theme swap
// re-colours it.

// ------------------------------------------------------------- gpu side bars
// Memory and power as vertical bars on the card's right edge: an icon
// instead of a label, exact numbers in the tooltip. A missing sensor reads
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
    <div className="gpu-bar" data-tip={title}>
      <span className="gpu-bar-icon" style={{ color }}>{icon}</span>
      {value != null && <span className="gpu-bar-val">{value}</span>}
      <span className="gpu-bar-track">
        {/* no reading -> no fill at all; a 0% bar would claim the sensor
            measured zero */}
        {pct != null && (
          <span
            className="gpu-bar-fill"
            style={{
              height: `${Math.max(0, Math.min(100, pct))}%`,
              background: color,
            }}
          />
        )}
      </span>
    </div>
  );
}

const CPU_SPECS: SeriesSpec[] = [
  { label: "загрузка, %", color: C.blue, fill: FILL.blue },
  // load1/5/15 live on their own axis: a busy box runs load past 100 and the
  // fixed 0-100 % axis clipped them flat against the ceiling
  { label: "load 1", color: C.cyan, scale: "y2" },
  { label: "load 5", color: C.violet, scale: "y2", dash: [5, 3] },
  { label: "load 15", color: C.dim, scale: "y2", dash: [2, 3] },
];

const CPU_TEMP_SPEC: SeriesSpec[] = [
  { label: "темп., °C", color: C.amber, colorAt: tempColor },
];

// «Процессы» table columns; the header click sorts, «↓/↑» shows the state
type ProcSortKey = "pid" | "name" | "cpu_pct" | "mem_pct" | "rss_mib";

const MEM_SPECS: SeriesSpec[] = [
  { label: "занято, ГиБ", color: C.blue, fill: FILL.blue },
  { label: "доступно, ГиБ", color: C.green, fill: FILL.green },
  { label: "hugepages, ГиБ", color: C.amber, dash: [5, 3] },
];

const NET_SPECS: SeriesSpec[] = [
  { label: "rx, МиБ/с", color: C.green, fill: FILL.green },
  { label: "tx, МиБ/с", color: C.blue, fill: FILL.blue },
];

// the two rig daemons light up their row in both process tables: the command
// line tells them apart (the image daemon's path carries «comfyui»)
function isHotProc(p: { name?: string; cmd: string }): boolean {
  const hay = `${p.name ?? ""} ${p.cmd}`.toLowerCase();
  return hay.includes("strata") || hay.includes("comfyui");
}

const PROC_COLS: { key: ProcSortKey; label: string; num: boolean }[] = [
  { key: "pid", label: "PID", num: false },
  { key: "name", label: "процесс", num: false },
  { key: "cpu_pct", label: "CPU, %", num: true },
  { key: "mem_pct", label: "RAM, %", num: true },
  { key: "rss_mib", label: "RSS, МиБ", num: true },
];

const DISK_SPECS: SeriesSpec[] = [
  { label: "чтение, МиБ/с", color: C.cyan, fill: FILL.cyan },
  { label: "запись, МиБ/с", color: C.pink, fill: FILL.pink },
  { label: "%io", color: C.amber, scale: "y2", dash: [4, 3] },
];

const STRATA_ANSWER_SPEC: SeriesSpec[] = [
  { label: "answer, tok/s", color: C.green, fill: FILL.green },
  // the averaged line the bouncing per-request rate is read against: the
  // trailing 30 s mean of the plotted series, in the same tok/s
  { label: "среднее, tok/s", color: C.amber },
];
const STRATA_PREFILL_SPEC: SeriesSpec[] = [{ label: "prefill, tok/s", color: C.cyan, fill: FILL.cyan }];

// PCIe link traffic as a single aggregate line: the rx+tx sum — the load of
// the link, like %io on the disk card. A card without NVML counters keeps
// nulls — a gap, not zero traffic
const PCIE_SPECS: SeriesSpec[] = [
  { label: "pcie io, МиБ/с", color: C.cyan, fill: FILL.cyan },
];
// the speed block's copy carries the averaged line too (as on the Strata
// tab); the per-GPU charts stay single-series
const PCIE_AVG_SPECS: SeriesSpec[] = [
  { label: "pcie io, МиБ/с", color: C.cyan, fill: FILL.cyan },
  { label: "среднее, МиБ/с", color: C.amber },
];

function avg(arr: readonly (number | null | undefined)[] | undefined): number | null {
  if (!arr || arr.length === 0) return null;
  // a broken sensor must not poison the mean: NaN/Infinity/null are gaps,
  // not zero and not part of the divisor
  let s = 0;
  let n = 0;
  for (const v of arr) {
    if (typeof v === "number" && Number.isFinite(v)) {
      s += v;
      n++;
    }
  }
  return n > 0 ? s / n : null;
}

// extra history kept to the LEFT of the window: the scrolling viewport edge
// runs ahead of the newest sample, so a slice cut exactly at windowSec would
// leave a stuttering bare strip at the left edge
const LEAD_SEC = 6;

function windowed(points: HistoryPoint[], windowSec: number): HistoryPoint[] {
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
  points: HistoryPoint[];
  /** newest LIVE SSE frame (the useSSE hook keeps it separate from the
   *  history-seeded buffer): `latest` must be formed from live frames only —
   *  the /api/history projection is compact, it would lie as "current state" */
  latest: StateSnapshot | null;
}) {
  const [windowSec, setWindowSec] = useState(60); // default window: 1 min

  const win = useMemo(() => windowed(points, windowSec), [points, windowSec]);
  const times = useMemo(() => win.map((p) => p.ts), [win]);

  // A transient collector failure publishes `gpus: []`; keep the topology from
  // the newest non-empty snapshot so the cards do not vanish for one bad tick.
  const gpus = useMemo(() => {
    if (latest?.gpus && latest.gpus.length > 0) return latest.gpus;
    for (let i = points.length - 1; i >= 0; i--) {
      const g = points[i].gpus;
      if (g && g.length > 0) return g;
    }
    return [];
  }, [latest, points]);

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
    // index-aligned with `times`: a snapshot whose collector failed reports
    // fewer GPUs, and uPlot aligns series by index — a short array shifts
    // every later sample one slot left and drops the newest one; pre-sizing
    // also covers the recovery direction
    // columns are keyed by the card's host idx, not position: a driver re-init
    // reorders p.gpus between ticks and position-keyed history would slide
    // between cards
    const cols = gpus.map((g) => g.idx);
    const gpuUtil: (number | null)[][] = Array.from({ length: cols.length }, () => []);
    const gpuTemp: (number | null)[][] = Array.from({ length: cols.length }, () => []);
    const gpuPcieSum: (number | null)[][] = Array.from({ length: cols.length }, () => []);

    for (const p of win) {
      cpuAvg.push(avg(p.cpu?.cores_pct));
      load1.push(p.cpu?.load1 ?? null);
      load5.push(p.cpu?.load5 ?? null);
      load15.push(p.cpu?.load15 ?? null);
      cpuTemp.push(p.cpu?.temp_c ?? null);

      memUsed.push(p.mem?.used_gib ?? null);
      memAvail.push(p.mem?.avail_gib ?? null);
      // null stays a gap: missing hugepages is no reading, not zero
      hugeGiB.push(p.mem?.hugepages_mib != null ? p.mem.hugepages_mib / 1024 : null);

      dRead.push(p.disk?.read_mib_s ?? null);
      dWrite.push(p.disk?.write_mib_s ?? null);
      dIo.push(p.disk?.io_pct ?? null);

      netRx.push(p.net?.rx_mib_s ?? null);
      netTx.push(p.net?.tx_mib_s ?? null);

      const byIdx = new Map((p.gpus ?? []).map((g) => [g.idx, g]));
      for (let i = 0; i < cols.length; i++) {
        const g = byIdx.get(cols[i]);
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
  }, [win, gpus]);

  const topProcs = useMemo(() => {
    const top = [...(latest?.disk?.top ?? [])];
    // a null rate would poison the comparator with NaN: rows missing a rate
    // sink to the bottom instead
    const ioSum = (p: DiskTopProc): number => (p.read_mib_s ?? 0) + (p.write_mib_s ?? 0);
    top.sort((a, b) => {
      const aGap = a.read_mib_s == null || a.write_mib_s == null;
      const bGap = b.read_mib_s == null || b.write_mib_s == null;
      if (aGap !== bGap) return aGap ? 1 : -1;
      return ioSum(b) - ioSum(a);
    });
    return top.slice(0, 8);
  }, [latest]);
  const fss = latest?.disk?.fs ?? [];
  // the PCIe charts exist only where a card has a throughput source (NVML
  // on NVIDIA, RSMI on AMD); a host without one hides them
  const pcieOk = gpus.some((g) => g.pcie_counters === true);

  // engine IO ledger for the speed-card hint: cache is summed only when every
  // slot reports it — a partial sum must not read as the whole
  const tokSlots = latest?.strata?.monitor?.work?.slots ?? [];
  const tokHeld = tokSlots
    .map((c) => c.held_tokens)
    .filter((v): v is number => v != null);
  const tokCache = tokSlots.length > 0 && tokHeld.length === tokSlots.length
    ? tokHeld.reduce((s, v) => s + v, 0)
    : null;
  const tokTotals = latest?.strata?.monitor?.totals ?? {};

  // «Процессы» block: the backend publishes the CPU and memory top lists
  // (union, ~80 rows); filtering and sorting happen here, seven rows shown
  const procs = latest?.procs?.top ?? [];
  const procsTotal = latest?.procs?.total ?? 0;
  const [procFilter, setProcFilter] = useState("");
  const [procSort, setProcSort] = useState<ProcSortKey>("cpu_pct");
  const [procDesc, setProcDesc] = useState(true);
  const procsFiltered = useMemo(() => {
    const q = procFilter.trim().toLowerCase();
    const rows = q
      ? procs.filter((p) => p.name.toLowerCase().includes(q)
          || String(p.pid).includes(q)
          || p.cmd.toLowerCase().includes(q))
      : procs;
    const dir = procDesc ? -1 : 1;
    return [...rows].sort((a, b) => {
      if (procSort === "name") return dir * a.name.localeCompare(b.name);
      return dir * ((a[procSort] as number) - (b[procSort] as number));
    });
  }, [procs, procFilter, procSort, procDesc]);
  const procsShown = procsFiltered.slice(0, 7);
  const toggleProcSort = (k: ProcSortKey) => {
    if (k === procSort) {
      setProcDesc((v) => !v);
    } else {
      setProcSort(k);
      setProcDesc(k !== "name");
    }
  };

  const cores = latest?.cpu?.cores_pct?.length ?? 0;
  const cpuNow = avg(latest?.cpu?.cores_pct);

  // rates/active/PCIe history via speedHist (api.ts): the zero-filled rate
  // series — a KNOWN engine state is verifiably not generating, so idle
  // stretches draw a flat zero; only an unproven state (timed out) keeps the
  // gap. The mean follows the plotted series; PCIe stays raw.
  const strataHist = useMemo(() => speedHist(points), [points]);
  const cpuTempNow = lastValue(d.cpuTemp);

  // The speed tiles read the newest live frame only: a buffer-wide lastValue
  // kept the last pre-stop tok/s on screen for up to 20 minutes, so a stopped
  // engine read as a busy one.
  const engineUp = latest?.strata?.engine?.up ?? false;
  const liveRates = engineUp ? (latest?.strata?.monitor?.rates ?? null) : null;
  const strataAns = liveRates?.answer_tok_s ?? null;

  // engine state chips: the shared TaskChips row; a slot-less (parallel=0)
  // model names its phase in the /metrics `live` block
  const mon = latest?.strata?.monitor ?? null;
  const dashLive = mon?.work?.requests ?? [];
  const dashLiveOp = mon?.live ?? null;
  const dashOp = liveActive(dashLiveOp);
  /* the same effective state the Strata tab uses — the rules live in
     effRequestState (api.ts) */
  const dashNewest =
    dashLive.length > 0
      ? dashLive.reduce((best, r) => ((r.admitted_at ?? 0) > (best.admitted_at ?? -1) ? r : best))
      : null;
  const dashTrackedId = dashNewest?.id ?? null;
  const dashEff = (r: MonitorRequest): string => effRequestState(r, dashTrackedId, dashLiveOp);
  /* the thinking phase can be shorter than the 1 Hz monitor: the shared hold
     hook keeps the chip lit for two seconds after the last sample */
  const dashPhaseThinking = (dashLiveOp?.phase ?? "") === "thinking";
  const dashThinkHold = useThinkHold(dashPhaseThinking);
  const dashThinkingShown = dashThinkHold.shown;
  const dashReading = dashLive.filter((r) => dashEff(r) === "reading").length;
  const dashGenerating = dashLive.filter((r) => {
    const s = dashEff(r);
    return s === "decoding" || s === "generating";
  }).length;
  const dashQueued = mon?.work?.queued ?? 0;
  /* requests in flight: a lamp beside the state chips */
  const dashInflight = mon?.work?.active ?? dashLive.length;
  const prefillRate = liveRates?.prefill_tok_s ?? null;
  /* a one-slot engine cannot parallelise: the Live lamp would sit at 0/1
     forever, so it is hidden there */
  const dashSlotCount =
    mon?.work?.slots_effective ?? latest?.strata?.engine?.parallel ?? (mon?.work?.slots?.length ?? 0);
  const dashSolo = dashSlotCount <= 1;
  const dashErr = (mon?.recent ?? []).filter(
    (r) => r.finish === "error" && (latest?.ts ?? 0) - (r.time ?? 0) < 120,
  ).length;
  // "stopped" is not "idle", and a dead monitor is not "idle" either: with the
  // engine down the Idle chip stays dark; with the monitor silent every
  // counter is empty (the Strata tab says «Монитор недоступен»)
  const dashIdle =
    engineUp && mon != null && !dashOp && dashLive.length === 0 && dashQueued === 0;

  // speed-card badge: engine down (warn), idle (dim), otherwise ok with the
  // rate the engine reports right now. latest===null reads neutral — a fresh
  // page must not flash "stopped" while connecting. Tone follows the state:
  // grey at rest, cyan while reading, green while answering, red when down,
  // amber when the monitor cannot say
  const speedBadge: { tone: "ok" | "warn" | "err" | "info" | "dim"; text: string } =
    latest == null
      ? { tone: "dim", text: "Connecting…" }
      : !engineUp
        ? { tone: "err", text: "Engine stopped" }
        : mon == null
          ? { tone: "warn", text: "Monitor unavailable" }
          : dashIdle
            ? { tone: "dim", text: "Engine idle" }
            : strataAns != null
              ? { tone: "ok", text: `Answer: ${fmtNum(strataAns, 1)} tok/s` }
              : prefillRate != null
                ? { tone: "info", text: `Prefill: ${fmtNum(prefillRate, 0)} tok/s` }
                : { tone: "ok", text: `${dashInflight} in flight` };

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
          {/* two columns: left = load stats + package temperature + aggregate
              chart, right = the per-core grid; the temperature graph never
              sits over the cores */}
          <div className="cpu-split">
            <div className="cpu-col cpu-col-fill">
              <div className="cpu-toprow">
                <Stats
                  items={[
                    { label: "загрузка", value: cpuNow != null ? `${fmtNum(cpuNow, 0)} %` : "—" },
                    { label: "load 1", value: fmtNum(latest?.cpu?.load1, 2) },
                    { label: "load 5", value: fmtNum(latest?.cpu?.load5, 2) },
                    { label: "load 15", value: fmtNum(latest?.cpu?.load15, 2) },
                  ]}
                />
                {/* temperature: no caption (the label is a tooltip), the value
                    sits on the graph; same y-bounds as the GPU temp charts */}
                <div className="cpu-temp" data-tip="температура процессора (пакет)">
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
          <CtxBar snapshot={latest} />
          {/* the in-flight lamp hides on a one-slot engine, where nothing can
              run in parallel (the same rule as the Strata tab's slots grid) */}
          <TaskChips
            idle={dashIdle}
            queued={dashQueued}
            reading={dashReading}
            generating={dashGenerating}
            thinking={dashThinkingShown}
            error={dashErr}
            live={dashSolo ? undefined : dashInflight}
          />
          {/* the engine IO ledger: every counter the monitor reports on one
              line; the same numbers plus a plain-language gloss ride in the
              hover bubble (data-tip) */}
          <div
            className="hint tok-hints"
            data-tip={[
              `output всего: ${fmtCount(latest?.strata?.monitor?.rates?.output_tokens_server_counter)}`,
              `input: ${fmtCount(tokTotals.prompt_tokens ?? null)}`,
              `cache: ${fmtCount(tokCache)}`,
              `запросов: ${fmtCount(tokTotals.requests ?? null)}`,
              "",
              "output — токены генерации с загрузки движка",
              "input — prompt-токены",
              "cache — prompt-токены, удержанные слотами между запросами",
              "запросов — запросов принято с загрузки",
            ].join("\n")}
          >
            <span className="tok">output всего</span>{" "}
            {fmtCount(latest?.strata?.monitor?.rates?.output_tokens_server_counter)} ·{" "}
            <span className="tok">input</span>{" "}
            {fmtCount(tokTotals.prompt_tokens ?? null)} ·{" "}
            <span className="tok">cache</span>{" "}
            {fmtCount(tokCache)} ·{" "}
            <span className="tok">запросов</span>{" "}
            {fmtCount(tokTotals.requests ?? null)}
          </div>
          {/* The CPU card anchors the row height; the speed block does not
              anchor it back: its charts are fill-mode with a low shrink floor
              in the two-column row, so they stretch into the CPU's height */}
          <div className={`speed-mini-grid${pcieOk ? " speed-mini-grid-3" : " speed-mini-grid-2"}`}>
            <Chart times={strataHist.times} values={[strataHist.ans0, strataHist.ansMean]} specs={STRATA_ANSWER_SPEC} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 1)} yMinFixed={0} />
            <Chart times={strataHist.times} values={[strataHist.pre0]} specs={STRATA_PREFILL_SPEC} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
            {pcieOk && (
              <Chart times={strataHist.times} values={[strataHist.pcieTotal, strataHist.pcieMean]} specs={PCIE_AVG_SPECS} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
            )}
          </div>
        </Card>

        {gpus.length > 0 && (
          <div
            className="dash-gpus"
            // до трёх карт — один ряд; больше трёх читаются по две в ряд
            // (каждой карте нужно место для двух графиков), поэтому узкий
            // ряд задаётся здесь по фактическому числу карт
            style={{ gridTemplateColumns: `repeat(${gpus.length <= 3 ? gpus.length : 2}, minmax(0, 1fr))` }}
          >
            {gpus.map((g, i) => {
              const memUsed = g.mem_used_mib;
              const memTotal = g.mem_total_mib;
              const memPct = memUsed != null && memTotal != null && memTotal > 0
                ? (memUsed / memTotal) * 100
                : null;
              const powLimit = g.power_limit ?? 0;
              const powPct = g.power_w != null && powLimit > 0
                ? (g.power_w / powLimit) * 100
                : null;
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
                  badge={(
                    <Badge tone={g.util_pct != null && g.util_pct > 50 ? "ok" : "dim"}>
                      {g.util_pct != null ? `${fmtNum(g.util_pct, 0)} %` : "—"}
                    </Badge>
                  )}
                >
                  {/* charts on the left, memory/power as full-height side bars
                      on the right; exact numbers in the bar's tooltip */}
                  <div className="gpu-card-body">
                    <div className="gpu-charts">
                      {/* загрузка — цвет линии зависит от значения (зелёный->красный);
                          у GPU-карточки нет своей строки Stats, так что текущее
                          значение читается прямо в легенде графика */}
                      <Chart
                        times={times}
                        values={[d.gpuUtil[i] ?? []]}
                        specs={[{ label: "загрузка, %", color: heatGradient(), heat: true }]}
                        height={130}
                        windowSec={windowSec}
                        yRange={PCT_RANGE}
                        fmt={(v) => fmtNum(v, 0)}
                      />
                      {/* row 2: температура | PCI-обмен — the PCIe chart only
                          where the card has a throughput source */}
                      <div className={`gpu-grid${g.pcie_counters ? "" : " gpu-grid-1"}`}>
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
                        {g.pcie_counters && (
                          <Chart
                            times={times}
                            values={[d.gpuPcieSum[i] ?? []]}
                            specs={PCIE_SPECS}
                            height={100}
                            windowSec={windowSec}
                            fmt={(v) => fmtNum(v, 0)}
                            yMinFixed={0}
                          />
                        )}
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
          </div>
        )}
        {gpus.length === 0 && (
          <Card title="GPU">
            <div className="muted">видеокарты не обнаружены</div>
          </Card>
        )}

        {/* RAM + сеть share one card: the chart legends carry the captions;
            Диск keeps the third column, «Процессы» the middle one */}
        <div className="dash-row3">
          <Card
            className="ram-card"
            title="RAM · сеть"
            badge={
              (latest?.mem?.swap_used_gib ?? 0) > 0.1 ? (
                <Badge tone="warn">swap {fmtNum(latest?.mem?.swap_used_gib, 1)} ГиБ</Badge>
              ) : (
                <Badge tone="dim">всего {fmtNum(latest?.mem?.total_gib, 0)} ГиБ</Badge>
              )
            }
          >
            <div className="duo-grid">
              <div>
                <Chart times={times} values={[d.memUsed, d.memAvail, d.hugeGiB]} specs={MEM_SPECS} height={110} windowSec={windowSec} fmt={(v) => fmtNum(v, 1)} fill yMaxFixed={latest?.mem?.total_gib ?? null} />
              </div>
              <div>
                <Chart times={times} values={[d.netRx, d.netTx]} specs={NET_SPECS} height={110} windowSec={windowSec} fmt={(v) => fmtNum(v, 2)} fill />
              </div>
            </div>
          </Card>

          {/* «Процессы»: the backend's CPU+memory top lists, filtered and
              sorted in the browser; ten rows of the filtered set */}
          <Card
            title="Процессы"
            badge={<Badge tone="dim">показано {procsShown.length} из {procsFiltered.length} (всего {procsTotal})</Badge>}
          >
            <div className="procs-toolbar">
              <input
                type="search"
                className="procs-filter"
                placeholder="фильтр: имя, PID, команда"
                value={procFilter}
                onChange={(e) => setProcFilter(e.target.value)}
              />
              <span className="hint">клик по заголовку — сортировка</span>
            </div>
            <div className="table-wrap">
              <table className="table procs-table">
                <thead>
                  <tr>
                    {PROC_COLS.map((c) => (
                      <th
                        key={c.key}
                        className={`procs-sort${c.num ? " num" : ""}`}
                        onClick={() => toggleProcSort(c.key)}
                        data-tip="сортировать"
                      >
                        {c.label}
                        {procSort === c.key ? (procDesc ? " ↓" : " ↑") : ""}
                      </th>
                    ))}
                  </tr>
                </thead>
                <tbody>
                  {procsShown.map((p) => (
                    <tr key={p.pid} className={isHotProc(p) ? "hot" : ""}>
                      <td className="mono">{p.pid}</td>
                      <td className="mono cmd" data-tip={p.cmd}>{p.name}</td>
                      <td className="num">{fmtNum(p.cpu_pct, 1)}</td>
                      <td className="num">{fmtNum(p.mem_pct, 1)}</td>
                      <td className="num">{fmtNum(p.rss_mib, 1)}</td>
                    </tr>
                  ))}
                  {procsShown.length === 0 && (
                    <tr>
                      <td colSpan={5} className="muted">
                        {procFilter.trim() ? "ничего не найдено" : "нет данных о процессах"}
                      </td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
          </Card>

          {/* чтение/запись/%io all have a legend series; the per-process table
              below stays — it shows what no legend can */}
          <Card title="Диск">
            {fss.length > 0 && (
              <div className="fs-list">
                {fss.map((f) => (
                  <div
                    key={f.mount}
                    className={`fs-row${f.pct >= 90 ? " crit" : f.pct >= 75 ? " warn" : ""}`}
                    data-tip={`${f.device} · ${f.fstype}`}
                  >
                    <span className="fs-mount mono" data-tip={f.mount}>{f.mount}</span>
                    <span className="fs-bar">
                      <i style={{ width: `${Math.min(100, f.pct)}%` }} />
                    </span>
                    <span className="fs-space mono" data-tip="свободно / всего">
                      {fmtNum(f.free_gib, 1)} / {fmtNum(f.total_gib, 1)} ГиБ
                    </span>
                    <span className="fs-pct mono">{f.pct} %</span>
                  </div>
                ))}
              </div>
            )}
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
                      <tr key={p.pid} className={isHotProc(p) ? "hot" : ""}>
                        <td className="mono">{p.pid}</td>
                        <td className="mono cmd" data-tip={p.cmd}>{p.cmd}</td>
                        <td className="num">{fmtNum(p.read_mib_s, 1)}</td>
                        <td className="num">{fmtNum(p.write_mib_s, 1)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </Disclosure>
          </Card>
        </div>

      </div>
    </div>
  );
}
