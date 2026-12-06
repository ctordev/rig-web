// Dashboard: live system metrics — CPU, per-GPU, RAM, disk (+ top processes),
// network. uPlot charts over a rolling window fed by the SSE snapshot stream.

import { useMemo, useState } from "react";
import type { StateSnapshot } from "../api";
import { fmtNum } from "../api";
import { Chart, type SeriesSpec } from "../components/Chart";
import { CpuCores } from "../components/CpuCores";
import { Badge, Card, Stats } from "../components/ui";
import { C, FILL } from "../palette";

const WINDOWS: { sec: number; label: string }[] = [
  { sec: 60, label: "1 мин" },
  { sec: 300, label: "5 мин" },
  { sec: 900, label: "15 мин" },
];

const PCT_RANGE: [number, number] = [0, 100];
const POWER_RANGE: [number, number] = [0, 350];

const CPU_SPECS: SeriesSpec[] = [
  { label: "загрузка, %", color: C.blue, fill: FILL.blue },
  { label: "load 1", color: C.cyan },
  { label: "load 5", color: C.violet, dash: [5, 3] },
  { label: "load 15", color: C.dim, dash: [2, 3] },
];

const GPU_WORK_SPECS: SeriesSpec[] = [
  { label: "util, %", color: C.green, fill: FILL.green },
  { label: "память, %", color: C.violet, fill: FILL.violet },
];

const GPU_TEMP_SPECS: SeriesSpec[] = [
  { label: "темп., °C", color: C.amber },
  { label: "мощн., Вт", color: C.pink, scale: "y2" },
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

const STRATA_ANSWER_SPEC: SeriesSpec[] = [{ label: "answer, tok/s", color: C.green, fill: FILL.green }];
const STRATA_PREFILL_SPEC: SeriesSpec[] = [{ label: "prefill, tok/s", color: C.cyan, fill: FILL.cyan }];
const STRATA_ACTIVE_SPEC: SeriesSpec[] = [{ label: "активных запросов", color: C.amber, fill: FILL.amber }];
const STRATA_DECODE_SPEC: SeriesSpec[] = [{ label: "decode, tok/s", color: C.green, fill: FILL.green }];
const STRATA_REQ_PREFILL_SPEC: SeriesSpec[] = [{ label: "prefill, tok/s", color: C.cyan, fill: FILL.cyan }];
const STRATA_TTFT_SPEC: SeriesSpec[] = [{ label: "TTFT, с", color: C.amber }];

function avg(arr: number[] | undefined): number | null {
  if (!arr || arr.length === 0) return null;
  let s = 0;
  for (const v of arr) s += v;
  return s / arr.length;
}

function windowed(points: StateSnapshot[], windowSec: number): StateSnapshot[] {
  if (points.length === 0) return points;
  const t0 = points[points.length - 1].ts - windowSec;
  let i = points.length - 1;
  while (i >= 0 && points[i].ts >= t0) i--;
  return points.slice(i + 1);
}

export function Dashboard({ points }: { points: StateSnapshot[] }) {
  const [windowSec, setWindowSec] = useState(300);
  const win = useMemo(() => windowed(points, windowSec), [points, windowSec]);
  const latest = win.length > 0 ? win[win.length - 1] : null;
  const times = useMemo(() => win.map((p) => p.ts), [win]);

  const d = useMemo(() => {
    const cpuAvg: (number | null)[] = [];
    const load1: (number | null)[] = [];
    const load5: (number | null)[] = [];
    const load15: (number | null)[] = [];
    const memUsed: (number | null)[] = [];
    const memAvail: (number | null)[] = [];
    const hugeGiB: (number | null)[] = [];
    const dRead: (number | null)[] = [];
    const dWrite: (number | null)[] = [];
    const dIo: (number | null)[] = [];
    const netRx: (number | null)[] = [];
    const netTx: (number | null)[] = [];
    const gpuUtil: (number | null)[][] = [];
    const gpuMem: (number | null)[][] = [];
    const gpuTemp: (number | null)[][] = [];
    const gpuPower: (number | null)[][] = [];

    for (const p of win) {
      cpuAvg.push(avg(p.cpu?.cores_pct));
      load1.push(p.cpu?.load1 ?? null);
      load5.push(p.cpu?.load5 ?? null);
      load15.push(p.cpu?.load15 ?? null);

      memUsed.push(p.mem?.used_gib ?? null);
      memAvail.push(p.mem?.avail_gib ?? null);
      hugeGiB.push(p.mem ? (p.mem.hugepages_mib ?? 0) / 1024 : null);

      dRead.push(p.disk?.read_mib_s ?? null);
      dWrite.push(p.disk?.write_mib_s ?? null);
      dIo.push(p.disk?.io_pct ?? null);

      netRx.push(p.net?.rx_mib_s ?? null);
      netTx.push(p.net?.tx_mib_s ?? null);

      const gpus = p.gpus ?? [];
      while (gpuUtil.length < gpus.length) {
        gpuUtil.push([]);
        gpuMem.push([]);
        gpuTemp.push([]);
        gpuPower.push([]);
      }
      gpus.forEach((g, i) => {
        gpuUtil[i].push(g.util_pct ?? null);
        const memPct = g.mem_total_mib > 0 ? ((g.mem_used_mib ?? 0) / g.mem_total_mib) * 100 : null;
        gpuMem[i].push(memPct);
        gpuTemp[i].push(g.temp_c ?? null);
        gpuPower[i].push(g.power_w ?? null);
      });
    }
    return {
      cpuAvg, load1, load5, load15,
      memUsed, memAvail, hugeGiB,
      dRead, dWrite, dIo,
      netRx, netTx,
      gpuUtil, gpuMem, gpuTemp, gpuPower,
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
    for (const p of points) {
      times.push(p.ts);
      const r = p.strata?.monitor?.rates ?? null;
      ans.push(r?.answer_tok_s ?? null);
      pre.push(r?.prefill_tok_s ?? null);
      act.push(p.strata?.monitor?.work?.active ?? null);
    }
    return { times, ans, pre, act };
  }, [points]);
  const lastFinite = (arr: (number | null)[]): number | null => {
    for (let i = arr.length - 1; i >= 0; i--) {
      const v = arr[i];
      if (v !== null && v !== undefined && !Number.isNaN(v)) return v;
    }
    return null;
  };
  const strataAns = lastFinite(strataHist.ans);
  const strataAct = lastFinite(strataHist.act) ?? 0;

  // per-request speeds from the finished-requests ring (chronological order)
  const strataReq = useMemo(() => {
    const rows = [...(latest?.strata?.monitor?.recent ?? [])].sort((a, b) => (a.time ?? 0) - (b.time ?? 0));
    const times: number[] = [];
    const dec: (number | null)[] = [];
    const pre: (number | null)[] = [];
    const ttft: (number | null)[] = [];
    for (const r of rows) {
      if (r.time == null) continue;
      times.push(r.time);
      dec.push(r.decode_ms ? ((r.output_tokens ?? 0) / r.decode_ms) * 1000 : null);
      const fresh = (r.prompt_tokens ?? 0) - (r.reused ?? 0);
      pre.push(r.prompt_ms && fresh > 0 ? (fresh / r.prompt_ms) * 1000 : null);
      ttft.push(r.first_engine_token_s ?? null);
    }
    return { times, dec, pre, ttft };
  }, [latest]);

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
          <div className="cpu-split">
            <div className="cpu-col">
              <Stats
                items={[
                  { label: "загрузка", value: `${fmtNum(cpuNow, 0)} %` },
                  { label: "load 1", value: fmtNum(latest?.cpu?.load1, 2) },
                  { label: "load 5", value: fmtNum(latest?.cpu?.load5, 2) },
                  { label: "load 15", value: fmtNum(latest?.cpu?.load15, 2) },
                ]}
              />
              <Chart times={times} values={[d.cpuAvg, d.load1, d.load5, d.load15]} specs={CPU_SPECS} height={140} windowSec={windowSec} yRange={PCT_RANGE} />
            </div>
            <div className="cpu-col">
              <CpuCores points={points} />
            </div>
          </div>
        </Card>

        <Card
          title="Strata · скорость"
          badge={
            <Badge tone={strataAns != null ? "ok" : "dim"}>
              {strataAns != null ? `ответ: ${fmtNum(strataAns, 0)} tok/s` : "движок простаивает"}
            </Badge>
          }
        >
          <Stats
            items={[
              { label: "answer, tok/s", value: fmtNum(strataAns, 1) },
              { label: "prefill, tok/s", value: fmtNum(lastFinite(strataHist.pre), 1) },
              { label: "активных запросов", value: fmtNum(strataAct, 0) },
              { label: "output всего", value: fmtNum(latest?.strata?.monitor?.rates?.output_tokens_server_counter) },
            ]}
          />
          <div className="speed-mini-grid">
            <div className="speed-mini">
              <div className="speed-mini-title">answer, tok/s</div>
              <Chart times={strataHist.times} values={[strataHist.ans]} specs={STRATA_ANSWER_SPEC} height={80} windowSec={windowSec} fmt={(v) => fmtNum(v, 1)} />
            </div>
            <div className="speed-mini">
              <div className="speed-mini-title">prefill, tok/s</div>
              <Chart times={strataHist.times} values={[strataHist.pre]} specs={STRATA_PREFILL_SPEC} height={80} windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} />
            </div>
            <div className="speed-mini">
              <div className="speed-mini-title">активных запросов</div>
              <Chart times={strataHist.times} values={[strataHist.act]} specs={STRATA_ACTIVE_SPEC} height={80} windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} />
            </div>
          </div>
          <div className="speed-mini-grid">
            <div className="speed-mini">
              <div className="speed-mini-title">decode, tok/s</div>
              <Chart times={strataReq.times} values={[strataReq.dec]} specs={STRATA_DECODE_SPEC} height={80} windowSec={windowSec} fmt={(v) => fmtNum(v, 1)} />
            </div>
            <div className="speed-mini">
              <div className="speed-mini-title">prefill, tok/s (новые токены)</div>
              <Chart times={strataReq.times} values={[strataReq.pre]} specs={STRATA_REQ_PREFILL_SPEC} height={80} windowSec={windowSec} fmt={(v) => fmtNum(v, 0)} />
            </div>
            <div className="speed-mini">
              <div className="speed-mini-title">TTFT, с</div>
              <Chart times={strataReq.times} values={[strataReq.ttft]} specs={STRATA_TTFT_SPEC} height={80} windowSec={windowSec} fmt={(v) => fmtNum(v, 2)} />
            </div>
          </div>
          <div className="hint">
            по завершённым запросам из кольца recent, окно 1 мин; prefill — только токены вне prompt cache
          </div>
          <div className="hint">
            дубль карточки «Скорость» со вкладки Strata · монитор движка обновляется раз в 1 с
          </div>
        </Card>

        {gpus.map((g, i) => (
          <Card
            key={g.idx}
            title={`GPU ${g.idx} · ${g.name}`}
            badge={<Badge tone={(g.util_pct ?? 0) > 50 ? "ok" : "dim"}>{fmtNum(g.util_pct, 0)} %</Badge>}
          >
            <Stats
              items={[
                { label: "память", value: `${fmtNum(g.mem_used_mib, 0)} / ${fmtNum(g.mem_total_mib, 0)} МиБ` },
                { label: "темп.", value: `${fmtNum(g.temp_c, 0)} °C` },
                { label: "мощн.", value: `${fmtNum(g.power_w, 0)} Вт` },
              ]}
            />
            <Chart times={times} values={[d.gpuUtil[i] ?? [], d.gpuMem[i] ?? []]} specs={GPU_WORK_SPECS} height={100} windowSec={windowSec} yRange={PCT_RANGE} />
            <Chart times={times} values={[d.gpuTemp[i] ?? [], d.gpuPower[i] ?? []]} specs={GPU_TEMP_SPECS} height={90} windowSec={windowSec} y2Range={POWER_RANGE} />
          </Card>
        ))}
        {gpus.length === 0 && (
          <Card title="GPU">
            <div className="muted">видеокарты не обнаружены</div>
          </Card>
        )}

        <Card title="RAM">
          <Stats
            items={[
              { label: "занято", value: `${fmtNum(latest?.mem?.used_gib, 1)} / ${fmtNum(latest?.mem?.total_gib, 0)} ГиБ` },
              { label: "доступно", value: `${fmtNum(latest?.mem?.avail_gib, 1)} ГиБ` },
              { label: "hugepages", value: `${fmtNum((latest?.mem?.hugepages_mib ?? 0) / 1024, 1)} ГиБ` },
              { label: "swap", value: `${fmtNum(latest?.mem?.swap_used_gib, 1)} ГиБ` },
            ]}
          />
          <Chart times={times} values={[d.memUsed, d.memAvail, d.hugeGiB]} specs={MEM_SPECS} height={120} windowSec={windowSec} />
        </Card>

        <Card title="Сеть">
          <Stats
            items={[
              { label: "rx", value: `${fmtNum(latest?.net?.rx_mib_s, 2)} МиБ/с` },
              { label: "tx", value: `${fmtNum(latest?.net?.tx_mib_s, 2)} МиБ/с` },
            ]}
          />
          <Chart times={times} values={[d.netRx, d.netTx]} specs={NET_SPECS} height={120} windowSec={windowSec} />
        </Card>

        <Card
          wide
          title="Диск"
          badge={
            <Badge tone={(latest?.disk?.read_mib_s ?? 0) > 50 ? "warn" : "dim"}>
              чтение {fmtNum(latest?.disk?.read_mib_s, 1)} · запись {fmtNum(latest?.disk?.write_mib_s, 1)} МиБ/с
            </Badge>
          }
        >
          <Stats
            items={[
              { label: "чтение", value: `${fmtNum(latest?.disk?.read_mib_s, 1)} МиБ/с` },
              { label: "запись", value: `${fmtNum(latest?.disk?.write_mib_s, 1)} МиБ/с` },
              { label: "%io", value: `${fmtNum(latest?.disk?.io_pct, 0)} %` },
            ]}
          />
          <Chart times={times} values={[d.dRead, d.dWrite, d.dIo]} specs={DISK_SPECS} height={120} windowSec={windowSec} y2Range={PCT_RANGE} />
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
  );
}
