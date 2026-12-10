// Dashboard: live system metrics — CPU, per-GPU, RAM, disk (+ top processes),
// network. uPlot charts over a rolling window fed by the SSE snapshot stream.

import { useEffect, useMemo, useState } from "react";
import type { MonitorRequest, StateSnapshot } from "../api";
import { fmtNum, liveActive, pcieSum } from "../api";
import { Chart, trailingMean, type SeriesSpec } from "../components/Chart";
import { CpuCores } from "../components/CpuCores";
import { heatGradient } from "../components/heat";
import { Badge, Card, Stats } from "../components/ui";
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
  // trailing 30 s mean of the plotted series, in the same tok/s; it has no
  // Stats-row twin, so its number lives in the chip
  { label: "среднее, tok/s", color: C.amber, legendValue: true },
];
const STRATA_PREFILL_SPEC: SeriesSpec[] = [{ label: "prefill, tok/s", color: C.cyan, fill: FILL.cyan }];
const STRATA_ACTIVE_SPEC: SeriesSpec[] = [{ label: "активных запросов", color: C.amber, fill: FILL.amber }];
// per-GPU PCIe link traffic: rx = host -> GPU (the expert streaming
// direction), tx = GPU -> host; a card without NVML counters keeps nulls —
// a gap, not zero traffic
const PCIE_SPECS: SeriesSpec[] = [
  { label: "rx, МиБ/с", color: C.cyan, fill: FILL.cyan },
  { label: "tx, МиБ/с", color: C.pink, fill: FILL.pink },
];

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
    const gpuMem: (number | null)[][] = Array.from({ length: nGpu }, () => []);
    const gpuTemp: (number | null)[][] = Array.from({ length: nGpu }, () => []);
    const gpuPower: (number | null)[][] = Array.from({ length: nGpu }, () => []);
    const gpuPcieRx: (number | null)[][] = Array.from({ length: nGpu }, () => []);
    const gpuPcieTx: (number | null)[][] = Array.from({ length: nGpu }, () => []);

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
        gpuMem[i].push(g && (g.mem_total_mib ?? 0) > 0 ? ((g.mem_used_mib ?? 0) / (g.mem_total_mib as number)) * 100 : null);
        gpuTemp[i].push(g ? (g.temp_c ?? null) : null);
        gpuPower[i].push(g ? (g.power_w ?? null) : null);
        gpuPcieRx[i].push(g ? (g.pcie_rx_mib_s ?? null) : null);
        gpuPcieTx[i].push(g ? (g.pcie_tx_mib_s ?? null) : null);
      }
    }
    return {
      cpuAvg, load1, load5, load15, cpuTemp,
      memUsed, memAvail, hugeGiB,
      dRead, dWrite, dIo,
      netRx, netTx,
      gpuUtil, gpuMem, gpuTemp, gpuPower, gpuPcieRx, gpuPcieTx,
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
    const pcieRx: (number | null)[] = [];
    const pcieTx: (number | null)[] = [];
    for (const p of points) {
      times.push(p.ts);
      const r = p.strata?.monitor?.rates ?? null;
      ans.push(r?.answer_tok_s ?? null);
      pre.push(r?.prefill_tok_s ?? null);
      act.push(p.strata?.monitor?.work?.active ?? null);
      // host-wide PCIe link traffic (all GPUs summed), the same series the
      // Strata tab's «Скорость» block charts
      const pc = pcieSum(p.gpus);
      pcieRx.push(pc.rx);
      pcieTx.push(pc.tx);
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
      ansMean: trailingMean(times, ans0, 30),
      pre0: pre.map((v) => v ?? 0),
      act0: act.map((v) => v ?? 0),
      pcieRx,
      pcieTx,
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
  const strataPref = liveRates?.prefill_tok_s ?? null;
  const strataAct = engineUp ? (latest?.strata?.monitor?.work?.active ?? 0) : 0;
  // host-wide PCIe link traffic for the Stats row: the speed block's charts
  // hide their legend values, so the row is the block's place for numbers
  const pcieNow = pcieSum(latest?.gpus);

  // engine state chips, duplicated from the Strata tab's progress card; a
  // slot-less (parallel=0) model names its phase in the /metrics `live` block
  const mon = latest?.strata?.monitor ?? null;
  const dashLive = mon?.work?.requests ?? [];
  const dashLiveOp = mon?.live ?? null;
  const dashOp = liveActive(dashLiveOp);
  /* the same effective state the Strata tab's chips and rows use: the tracked
     request (the one the /metrics `live` block describes — the newest admitted)
     reads the engine's own phase, «thinking» while it reasons although
     live.state stays «generating»; a slot-less request reads the live block's
     coarse state instead of telemetry's stale «reading»; every other stream
     keeps its telemetry state */
  const dashNewest =
    dashLive.length > 0
      ? dashLive.reduce((best, r) => ((r.admitted_at ?? 0) > (best.admitted_at ?? -1) ? r : best))
      : null;
  const dashTrackedId = dashNewest?.id ?? null;
  const dashEff = (r: MonitorRequest): string => {
    if (dashTrackedId != null && r.id === dashTrackedId && (dashLiveOp?.phase ?? "") === "thinking") return "thinking";
    if (r.slot == null && dashOp) return dashLiveOp?.state ?? r.state ?? "";
    return r.state ?? "";
  };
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
          ? { tone: "ok", text: `ответ: ${fmtNum(strataAns, 0)} tok/s` }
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
          <Stats
            items={[
              { label: "answer, tok/s", value: fmtNum(strataAns, 1) },
              { label: "prefill, tok/s", value: fmtNum(strataPref, 1) },
              { label: "активных запросов", value: fmtNum(strataAct, 0) },
              { label: "output всего", value: fmtNum(latest?.strata?.monitor?.rates?.output_tokens_server_counter) },
              { label: "PCI rx/tx, МиБ/с", value: `${fmtNum(pcieNow.rx, 0)} / ${fmtNum(pcieNow.tx, 0)}` },
            ]}
          />
          {/* The CPU card anchors the row height. The speed block no longer
              anchors it back: its charts are fill-mode with a low shrink
              floor in the two-column row (.dash-speed), so the row stays at
              the CPU's natural height and the charts stretch into it instead
              of stretching the CPU */}
          <div className="speed-mini-grid">
            <Chart times={strataHist.times} values={[strataHist.ans0, strataHist.ansMean]} specs={STRATA_ANSWER_SPEC} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 1)} yMinFixed={0} legendValues={false} />
            <Chart times={strataHist.times} values={[strataHist.pre0]} specs={STRATA_PREFILL_SPEC} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} legendValues={false} />
            <Chart times={strataHist.times} values={[strataHist.act0]} specs={STRATA_ACTIVE_SPEC} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} legendValues={false} />
            <Chart times={strataHist.times} values={[strataHist.pcieRx, strataHist.pcieTx]} specs={PCIE_SPECS} height={235} fill windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} yMinFixed={0} legendValues={false} />
          </div>
        </Card>

        {gpus.map((g, i) => (
          <Card
            key={g.idx}
            title={`GPU ${g.idx} · ${g.name}`}
            badge={<Badge tone={(g.util_pct ?? 0) > 50 ? "ok" : "dim"}>{fmtNum(g.util_pct, 0)} %</Badge>}
          >
            {/* row 1: загрузка — цвет линии зависит от значения (зелёный->красный).
                legendValues: у GPU-карточки нет своей строки Stats, так что
                текущее значение читается прямо в легенде графика */}
            <Chart
              times={times}
              values={[d.gpuUtil[i] ?? []]}
              specs={[{ label: "загрузка, %", color: HEAT_GRADIENT, heat: true }]}
              height={130}
              windowSec={windowSec}
              yRange={PCT_RANGE}
              fmt={(v) => fmtNum(v, 0)}
            />
            {/* row 2: температура | мощность | память | PCI-обмен */}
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
                values={[d.gpuPower[i] ?? []]}
                specs={[{ label: "мощн., Вт", color: C.pink, fillAuto: true }]}
                height={100}
                windowSec={windowSec}
                yRange={(g.power_limit ?? 0) > 0 ? [0, g.power_limit as number] : null}
                fmt={(v) => fmtNum(v, 0)}
              />
              <Chart
                times={times}
                values={[d.gpuMem[i] ?? []]}
                specs={[{ label: "память, %", color: C.violet, fillAuto: true }]}
                height={100}
                windowSec={windowSec}
                yRange={PCT_RANGE}
                fmt={(v) => fmtNum(v, 0)}
                legendNote={() => {
                  // narrowing must happen on locals: `g` is a closure
                  // variable, TS will not keep the null-check narrowing
                  const used = g.mem_used_mib;
                  const total = g.mem_total_mib;
                  if (used == null || total == null) return null;
                  return `занято ${fmtNum(used / 1024, 1)} / свободно ${fmtNum(Math.max(0, total - used) / 1024, 1)} ГиБ`;
                }}
              />
              <Chart
                times={times}
                values={[d.gpuPcieRx[i] ?? [], d.gpuPcieTx[i] ?? []]}
                specs={PCIE_SPECS}
                height={100}
                windowSec={windowSec}
                fmt={(v) => fmtNum(v, 0)}
                yMinFixed={0}
              />
            </div>
          </Card>
        ))}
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
            <div className="hint">скорость чтения процессов strata — это скорость загрузки модели</div>
          </Card>
        </div>
      </div>
    </div>
  );
}
