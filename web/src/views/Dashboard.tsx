// Dashboard: live system metrics — CPU, per-GPU, RAM, disk (+ top processes),
// network. uPlot charts over a rolling window fed by the SSE snapshot stream.

import { useMemo, useState, type ReactNode } from "react";
import type { DiskTopProc, HistoryPoint, StateSnapshot } from "../api";
import { fmtCount, fmtNum, lastValue, speedHist } from "../api";
import { Chart, type SeriesSpec } from "../components/Chart";
import { CtxBar } from "../components/CtxBar";
import { CpuCores } from "../components/CpuCores";
import {
  answerSpec,
  pcieAvgSpec,
  prefillSpec,
  useEngineActivity,
} from "../components/engineActivity";
import { TaskChips } from "../components/TaskChips";
import { heatGradient, tempColor } from "../components/heat";
import { t, tPlural, useLang } from "../i18n";
import { Badge, Card, Disclosure, Stats } from "../components/ui";
import { C, FILL } from "../palette";

// the window presets are value-keyed (sec); only the labels go through t()
const WINDOWS: { sec: number; labelKey: string }[] = [
  { sec: 60, labelKey: "dashboard.win1" },
  { sec: 300, labelKey: "dashboard.win5" },
  { sec: 900, labelKey: "dashboard.win15" },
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

// series-spec builders: the labels resolve through t() at call time, so a
// language switch hands the charts fresh arrays (the chart's structural
// fingerprint includes the labels, so the legends and lines repaint)
function cpuSpecs(): SeriesSpec[] {
  return [
    { label: t("chart.loadPct"), color: C.blue, fill: FILL.blue },
    // load1/5/15 live on their own axis: a busy box runs load past 100 and the
    // fixed 0-100 % axis clipped them flat against the ceiling
    { label: "load 1", color: C.cyan, scale: "y2" },
    { label: "load 5", color: C.violet, scale: "y2", dash: [5, 3] },
    { label: "load 15", color: C.dim, scale: "y2", dash: [2, 3] },
  ];
}

function cpuTempSpec(): SeriesSpec[] {
  return [
    { label: t("chart.tempC"), color: C.amber, colorAt: tempColor },
  ];
}

// Processes-table columns; the header click sorts, the ↓/↑ arrow shows the
// state. PID/CPU/RAM headers are universal tokens and stay literals.
type ProcSortKey = "pid" | "name" | "cpu_pct" | "mem_pct" | "rss_mib";

function memSpecs(): SeriesSpec[] {
  return [
    { label: t("dashboard.specMemUsed"), color: C.blue, fill: FILL.blue },
    { label: t("dashboard.specMemAvail"), color: C.green, fill: FILL.green },
    { label: t("dashboard.specHuge"), color: C.amber, dash: [5, 3] },
  ];
}

function netSpecs(): SeriesSpec[] {
  return [
    { label: t("dashboard.specRx"), color: C.green, fill: FILL.green },
    { label: t("dashboard.specTx"), color: C.blue, fill: FILL.blue },
  ];
}

// the two rig daemons light up their row in both process tables: the command
// line tells them apart (the image daemon's path carries «comfyui»)
function isHotProc(p: { name?: string; cmd: string }): boolean {
  const hay = `${p.name ?? ""} ${p.cmd}`.toLowerCase();
  return hay.includes("strata") || hay.includes("comfyui");
}

const PROC_COLS: { key: ProcSortKey; labelKey?: string; literal?: string; num: boolean }[] = [
  { key: "pid", literal: "PID", num: false },
  { key: "name", labelKey: "dashboard.colProc", num: false },
  { key: "cpu_pct", literal: "CPU, %", num: true },
  { key: "mem_pct", literal: "RAM, %", num: true },
  { key: "rss_mib", labelKey: "dashboard.colRss", num: true },
];

function diskSpecs(): SeriesSpec[] {
  return [
    { label: t("dashboard.specRead"), color: C.cyan, fill: FILL.cyan },
    { label: t("dashboard.specWrite"), color: C.pink, fill: FILL.pink },
    { label: "%io", color: C.amber, scale: "y2", dash: [4, 3] },
  ];
}

// PCIe link traffic as a single aggregate line: the rx+tx sum — the load of
// the link, like %io on the disk card. A card without NVML counters keeps
// nulls — a gap, not zero traffic. The per-GPU charts stay single-series;
// the speed block's two-series copy (with the averaged line) is the shared
// pcieAvgSpec() from engineActivity.ts
function pcieSpecs(): SeriesSpec[] {
  return [
    { label: t("chart.pcieIo"), color: C.cyan, fill: FILL.cyan },
  ];
}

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
  // language subscription: every label/badge/spec below resolves t() at
  // render time, so a language switch re-renders the whole view
  useLang();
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

  // Processes block: the backend publishes the CPU and memory top lists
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
  // engine state chips: the shared useEngineActivity hook — the same
  // derivation the Strata tab runs — and the shared TaskChips row; a slot-less
  // (parallel=0) model names its phase in the /metrics `live` block
  const act = useEngineActivity(latest);
  const liveRates = act.engineUp ? (act.monitor?.rates ?? null) : null;
  const strataAns = liveRates?.answer_tok_s ?? null;
  const prefillRate = liveRates?.prefill_tok_s ?? null;

  // speed-card badge: engine down (red) or state UNKNOWN (amber — a known=false
  // poll is not a confirmed stop), idle (dim), otherwise ok with the
  // rate the engine reports right now. latest===null reads neutral — a fresh
  // page must not flash "stopped" while connecting. Tone follows the state:
  // grey at rest, cyan while reading, green while answering, red when down,
  // amber when the engine cannot say
  const speedBadge: { tone: "ok" | "warn" | "err" | "info" | "dim"; text: string } =
    latest == null
      ? { tone: "dim", text: t("dashboard.bdConnecting") }
      : act.known === false
        ? { tone: "warn", text: t("dashboard.bdUnknown") }
        : !act.engineUp
          ? { tone: "err", text: t("dashboard.bdStopped") }
          : act.monitor == null
            ? { tone: "warn", text: t("dashboard.bdMonitor") }
            : act.idle
              ? { tone: "dim", text: t("dashboard.bdIdle") }
              : strataAns != null
                ? { tone: "ok", text: t("dashboard.bdAnswer", { rate: fmtNum(strataAns, 1) }) }
                : prefillRate != null
                  ? { tone: "info", text: t("dashboard.bdPrefill", { rate: fmtNum(prefillRate, 0) }) }
                  : { tone: "ok", text: t("dashboard.bdInflight", { n: act.inflight }) };

  // engine status row (moved here from the topbar): the same four-branch
  // derivation the topbar pill used — latest==null reads neutral "connecting"
  // so a fresh page never flashes "stopped"; known=false means the engine is
  // not responding. The full text goes into data-tip; the name ellipsises on
  // narrow screens (.dash-engine keeps the .engine-pill truncation styles).
  const engine = latest?.strata?.engine;
  const engineUp = engine?.up ?? false;
  const enginePillText =
    latest == null
      ? t("status.connecting")
      : engine?.known === false
        ? t("status.engineNoResponse")
        : engineUp
          ? t("status.engineModel", { model: engine?.model_id ?? "—" })
          : t("status.engineStopped");

  return (
    <div className="dash">
      <div className="dash-toolbar">
        <span className="dash-toolbar-label">{t("dashboard.window")}</span>
        {WINDOWS.map((w) => (
          <button
            key={w.sec}
            type="button"
            className={`chip${windowSec === w.sec ? " chip-active" : ""}`}
            onClick={() => setWindowSec(w.sec)}
          >
            {t(w.labelKey)}
          </button>
        ))}
        {/* engine status moved out of the topbar into this row: right-aligned
            (.dash-engine pushes it with margin-left:auto) and kept in the pill
            look, so it never reads as one of the time-window chips beside it;
            neutral until the first live frame arrives */}
        <span
          className={`engine-pill dash-engine${latest == null ? "" : engineUp ? " engine-on" : " engine-off"}`}
          data-tip={enginePillText}
        >
          <span className="dot" />
          {enginePillText}
        </span>
      </div>

      <div className="dash-grid">
        <Card title={t("dashboard.titleCpu")} badge={<Badge tone={cores ? "info" : "dim"}>{tPlural("dashboard.coreCount", cores, { n: cores })}</Badge>}>
          {/* two columns: left = load stats + package temperature + aggregate
              chart, right = the per-core grid; the temperature graph never
              sits over the cores */}
          <div className="cpu-split">
            <div className="cpu-col cpu-col-fill">
              <div className="cpu-toprow">
                <Stats
                  items={[
                    { label: t("dashboard.statLoad"), value: cpuNow != null ? `${fmtNum(cpuNow, 0)} %` : "—" },
                    { label: "load 1", value: fmtNum(latest?.cpu?.load1, 2) },
                    { label: "load 5", value: fmtNum(latest?.cpu?.load5, 2) },
                    { label: "load 15", value: fmtNum(latest?.cpu?.load15, 2) },
                  ]}
                />
                {/* temperature: no caption (the label is a tooltip), the value
                    sits on the graph; same y-bounds as the GPU temp charts */}
                <div className="cpu-temp" data-tip={t("dashboard.cpuTempTip")}>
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
                      specs={cpuTempSpec()}
                      height={40}
                      windowSec={windowSec}
                      yMaxAtLeast={75}
                      yLowerAt={20}
                      compact
                    />
                  </div>
                </div>
              </div>
              <Chart times={times} values={[d.cpuAvg, d.load1, d.load5, d.load15]} specs={cpuSpecs()} height={140} fill windowSec={windowSec} yRange={PCT_RANGE} legend={false} />
            </div>
            <div className="cpu-col">
              <CpuCores points={points} />
            </div>
          </div>
        </Card>

        <Card
          className="speed-card dash-speed"
          title={t("dashboard.titleSpeed")}
          badge={
            <Badge tone={speedBadge.tone}>{speedBadge.text}</Badge>
          }
        >
          <CtxBar snapshot={latest} />
          {/* the in-flight lamp hides on a one-slot engine, where nothing can
              run in parallel (the same rule as the Strata tab's slots grid) */}
          <TaskChips
            idle={act.idle}
            queued={act.queued}
            reading={act.reading}
            generating={act.generating}
            thinking={act.thinkingShown}
            thinkSlot={act.thinkHold.slot}
            error={act.errors120}
            live={act.solo ? undefined : act.inflight}
          />
          {/* the engine IO ledger: every counter the monitor reports on one
              line; the same numbers plus a plain-language gloss ride in the
              hover bubble (data-tip) */}
          <div
            className="hint tok-hints"
            data-tip={[
              t("dashboard.tipOutput", { value: fmtCount(latest?.strata?.monitor?.rates?.output_tokens_server_counter) }),
              t("dashboard.tipInput", { value: fmtCount(tokTotals.prompt_tokens ?? null) }),
              t("dashboard.tipCache", { value: fmtCount(tokCache) }),
              t("dashboard.tipRequests", { value: fmtCount(tokTotals.requests ?? null) }),
              "",
              t("dashboard.glossOutput"),
              t("dashboard.glossInput"),
              t("dashboard.glossCache"),
              t("dashboard.glossRequests"),
            ].join("\n")}
          >
            <span className="tok">{t("dashboard.tokOutput")}</span>{" "}
            {fmtCount(latest?.strata?.monitor?.rates?.output_tokens_server_counter)} ·{" "}
            <span className="tok">input</span>{" "}
            {fmtCount(tokTotals.prompt_tokens ?? null)} ·{" "}
            <span className="tok">cache</span>{" "}
            {fmtCount(tokCache)} ·{" "}
            <span className="tok">{t("dashboard.tokRequests")}</span>{" "}
            {fmtCount(tokTotals.requests ?? null)}
          </div>
          {/* The CPU card anchors the row height; the speed block does not
              anchor it back: its charts are fill-mode with a low shrink floor
              in the two-column row, so they stretch into the CPU's height */}
          <div className={`speed-mini-grid${pcieOk ? " speed-mini-grid-3" : " speed-mini-grid-2"}`}>
            <Chart times={strataHist.times} values={[strataHist.ans0, strataHist.ansMean]} specs={answerSpec()} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 1)} yMinFixed={0} />
            <Chart times={strataHist.times} values={[strataHist.pre0]} specs={prefillSpec()} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
            {pcieOk && (
              <Chart times={strataHist.times} values={[strataHist.pcieTotal, strataHist.pcieMean]} specs={pcieAvgSpec()} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} />
            )}
          </div>
        </Card>

        {gpus.length > 0 && (
          <div
            className="dash-gpus"
            // up to three cards read as one row; more than three go two per
            // row (each card needs room for two charts), so the column count
            // is set here from the actual number of cards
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
                ? t("dashboard.memNoData")
                : t("dashboard.memTitle", {
                    used: fmtNum(memUsed / 1024, 1),
                    total: fmtNum(memTotal / 1024, 1),
                    pct: fmtNum(memPct, 0),
                  });
              const powTitle = g.power_w == null
                ? t("dashboard.powNoData")
                : powLimit > 0
                  ? t("dashboard.powTitle", {
                      used: fmtNum(g.power_w, 0),
                      limit: fmtNum(powLimit, 0),
                      pct: fmtNum(powPct, 0),
                    })
                  : t("dashboard.powNoLimit", { used: fmtNum(g.power_w, 0) });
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
                      {/* utilization — the line colour follows the value
                          (green->red); the GPU card has no Stats row of its
                          own, so the current value is read from the chart
                          legend */}
                      <Chart
                        times={times}
                        values={[d.gpuUtil[i] ?? []]}
                        specs={[{ label: t("chart.loadPct"), color: heatGradient(), heat: true }]}
                        height={130}
                        windowSec={windowSec}
                        yRange={PCT_RANGE}
                        fmt={(v) => fmtNum(v, 0)}
                      />
                      {/* row 2: temperature | PCIe I/O — the PCIe chart only
                          where the card has a throughput source */}
                      <div className={`gpu-grid${g.pcie_counters ? "" : " gpu-grid-1"}`}>
                        <Chart
                          times={times}
                          values={[d.gpuTemp[i] ?? []]}
                          specs={[{ label: t("chart.tempC"), color: C.amber, colorAt: tempColor }]}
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
                            specs={pcieSpecs()}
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
            <div className="muted">{t("dashboard.noGpus")}</div>
          </Card>
        )}

        {/* RAM and network share one card: the chart legends carry the
            captions; Disk keeps the third column, Processes the middle one */}
        <div className="dash-row3">
          <Card
            className="ram-card"
            title={t("dashboard.titleRamNet")}
            badge={
              (latest?.mem?.swap_used_gib ?? 0) > 0.1 ? (
                <Badge tone="warn">{t("dashboard.swapBadge", { v: fmtNum(latest?.mem?.swap_used_gib, 1) })}</Badge>
              ) : (
                <Badge tone="dim">{t("dashboard.totalBadge", { v: fmtNum(latest?.mem?.total_gib, 0) })}</Badge>
              )
            }
          >
            <div className="duo-grid">
              <div>
                <Chart times={times} values={[d.memUsed, d.memAvail, d.hugeGiB]} specs={memSpecs()} height={110} windowSec={windowSec} fmt={(v) => fmtNum(v, 1)} fill yMaxFixed={latest?.mem?.total_gib ?? null} />
              </div>
              <div>
                <Chart times={times} values={[d.netRx, d.netTx]} specs={netSpecs()} height={110} windowSec={windowSec} fmt={(v) => fmtNum(v, 2)} fill />
              </div>
            </div>
          </Card>

          {/* Processes: the backend's CPU+memory top lists, filtered and
              sorted in the browser; ten rows of the filtered set */}
          <Card
            title={t("dashboard.titleProcs")}
            badge={<Badge tone="dim">{t("dashboard.procsBadge", { shown: procsShown.length, filtered: procsFiltered.length, total: procsTotal })}</Badge>}
          >
            <div className="procs-toolbar">
              <input
                type="search"
                className="procs-filter"
                placeholder={t("dashboard.procsFilter")}
                value={procFilter}
                onChange={(e) => setProcFilter(e.target.value)}
              />
              <span className="hint">{t("dashboard.procsSortHint")}</span>
            </div>
            <div className="table-wrap">
              <table className="table procs-table">
                <thead>
                  <tr>
                    {PROC_COLS.map((c) => (
                      <th
                        key={c.key}
                        className={`procs-sort${c.num ? " num" : ""}`}
                        aria-sort={
                          procSort === c.key
                            ? procDesc
                              ? "descending"
                              : "ascending"
                            : "none"
                        }
                      >
                        <button
                          type="button"
                          className="procs-sort-btn"
                          onClick={() => toggleProcSort(c.key)}
                          data-tip={t("dashboard.procsSortTip")}
                        >
                          {c.labelKey ? t(c.labelKey) : c.literal}
                          {procSort === c.key ? (procDesc ? " ↓" : " ↑") : ""}
                        </button>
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
                        {procFilter.trim() ? t("dashboard.procsNone") : t("dashboard.noProcData")}
                      </td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
          </Card>

          {/* read/write/%io all have a legend series; the per-process table
              below stays — it shows what no legend can */}
          <Card title={t("dashboard.titleDisk")}>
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
                    <span className="fs-space mono" data-tip={t("dashboard.fsFreeTotal")}>
                      {fmtNum(f.free_gib, 1)} / {fmtNum(f.total_gib, 1)} {t("unit.gib")}
                    </span>
                    <span className="fs-pct mono">{f.pct} %</span>
                  </div>
                ))}
              </div>
            )}
            <Chart times={times} values={[d.dRead, d.dWrite, d.dIo]} specs={diskSpecs()} height={110} windowSec={windowSec} y2Range={PCT_RANGE} fmt={(v) => fmtNum(v, 1)} />
            <Disclosure summary={t("dashboard.topProcs", { n: topProcs.length })}>
              <div className="table-wrap">
                <table className="table">
                  <thead>
                    <tr>
                      <th>PID</th>
                      <th>{t("dashboard.colProc")}</th>
                      <th className="num">{t("dashboard.specRead")}</th>
                      <th className="num">{t("dashboard.specWrite")}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {topProcs.length === 0 && (
                      <tr>
                        <td colSpan={4} className="muted">{t("dashboard.noIoProcs")}</td>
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
