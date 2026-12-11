// ComfyUI tab: the image daemon's status, statistics and controls — the same
// role the Strata tab plays for the engine. ComfyUI 0.48 takes a comma-
// separated --cuda-device list: one instance then sees several cards and its
// nodes can place parts of a pipeline on gpu:0 / gpu:1 (--default-device picks
// the default). PARALLEL generations still need several instances — one queue
// per instance — so this panel is about one daemon and the cards it sees.
//
// The numbers are the official HTTP surface of ComfyUI (docs.comfy.org):
// /system_stats, /queue, /history, /models, /object_info, /extensions and
// /embeddings, plus the systemd unit's own counters. The full workflows never
// reach the browser: the backend reduces every prompt to model files, sampler
// knobs and sizes.

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ApiError,
  comfyAction,
  comfySetDevices,
  fetchComfyStatus,
  fmtClock,
  fmtNum,
  type ComfyRun,
  type ComfyStatus,
  type StateSnapshot,
} from "../api";
import { Badge, Card, Stats } from "../components/ui";
import { Chart } from "../components/Chart";
import { C } from "../palette";

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.message;
  return e instanceof Error ? e.message : String(e);
}

/** seconds as «2 ч 5 мин» / «12 мин» / «40 с» */
function fmtSec(sec: number | null | undefined): string {
  if (sec === null || sec === undefined || !Number.isFinite(sec) || sec < 0) return "—";
  const s = Math.round(sec);
  if (s < 60) return `${s} с`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} мин ${s % 60} с`;
  const h = Math.floor(m / 60);
  if (h < 24) return `${h} ч ${m % 60} мин`;
  return `${Math.floor(h / 24)} д ${h % 24} ч`;
}

function fmtMs(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms) || ms < 0) return "—";
  return fmtSec(ms / 1000);
}

function fmtSize(run: ComfyRun): string {
  const [w, h] = run.size ?? [null, null];
  return w && h ? `${w}×${h}` : "—";
}

/** one prompt line: «1328×1328 · 25 шагов · euler · cfg 3 · +1 LoRA» */
function promptLine(run: {
  size?: [number | null, number | null] | null;
  steps?: number | null;
  sampler?: string | null;
  cfg?: number | null;
  loras?: string[];
  nodes?: number;
}): string {
  const parts: string[] = [];
  const [w, h] = run.size ?? [null, null];
  if (w && h) parts.push(`${w}×${h}`);
  if (run.steps) parts.push(`${run.steps} шагов`);
  if (run.sampler) parts.push(run.sampler);
  if (run.cfg) parts.push(`cfg ${run.cfg}`);
  if (run.loras && run.loras.length) {
    parts.push(run.loras.length === 1 ? `LoRA: ${run.loras[0]}` : `+${run.loras.length} LoRA`);
  }
  return parts.length ? parts.join(" · ") : "нет данных о пайплайне";
}

const RUN_LABEL: Record<string, string> = {
  success: "готово",
  error: "ошибка",
  interrupted: "прервано",
  running: "идёт",
  pending: "ждёт",
};

function runTone(status: string): "ok" | "err" | "warn" | "info" | "dim" {
  if (status === "success") return "ok";
  if (status === "error") return "err";
  if (status === "interrupted") return "warn";
  if (status === "running") return "info";
  return "dim";
}

export function Comfy({
  latest,
  points,
}: {
  latest: StateSnapshot | null;
  /** the SSE history, for the live charts of the daemon's card */
  points: StateSnapshot[];
}) {
  const [st, setSt] = useState<ComfyStatus | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [armedRestart, setArmedRestart] = useState(false);
  // the daemon's card settings live in a modal (the card itself keeps the
  // live device table and the button that opens it)
  const [gpuOpen, setGpuOpen] = useState(false);
  // the card list being edited; the daemon's own list initializes it once
  const [sel, setSel] = useState<number[]>([]);
  const [def, setDef] = useState<number | null>(null);
  const inited = useRef(false);
  const armTimer = useRef(0);
  const gpus = latest?.gpus ?? [];
  const cfg = st?.devices_cfg ?? [];
  const devIdx = cfg[0] ?? null;

  const load = useCallback(async () => {
    try {
      const s = await fetchComfyStatus();
      setSt(s);
      setErr(null);
    } catch (e) {
      setErr(errText(e));
    }
  }, []);

  useEffect(() => {
    void load();
    const t = window.setInterval(() => void load(), 2000);
    return () => window.clearInterval(t);
  }, [load]);

  // initialize the editor from the unit once (a poll must not clobber the
  // user's half-made selection); a successful save re-syncs it
  useEffect(() => {
    if (!st || inited.current) return;
    inited.current = true;
    setSel(st.devices_cfg);
    setDef(st.default_device);
  }, [st]);

  useEffect(() => () => window.clearTimeout(armTimer.current), []);

  const doAction = async (action: "start" | "stop" | "restart") => {
    setBusy(true);
    setErr(null);
    try {
      await comfyAction(action);
      await load();
    } catch (e) {
      setErr(errText(e));
    } finally {
      setBusy(false);
    }
  };

  const restartClicked = () => {
    if (armedRestart) {
      window.clearTimeout(armTimer.current);
      setArmedRestart(false);
      void doAction("restart");
      return;
    }
    setArmedRestart(true);
    window.clearTimeout(armTimer.current);
    armTimer.current = window.setTimeout(() => setArmedRestart(false), 5000);
  };

  const toggleGpu = (idx: number) => {
    setSel((prev) => {
      const next = prev.includes(idx) ? prev.filter((x) => x !== idx) : [...prev, idx].sort((a, b) => a - b);
      if (def != null && !next.includes(def)) setDef(null);
      return next;
    });
  };

  const applyDevices = async () => {
    if (sel.length === 0) return;
    setBusy(true);
    setErr(null);
    try {
      await comfySetDevices(sel, def);
      inited.current = false; // re-sync from the unit on the next poll
      setGpuOpen(false);      // the unit restart is visible in the tab itself
      await load();
    } catch (e) {
      setErr(errText(e));
    } finally {
      setBusy(false);
    }
  };

  // live history for the charts: everything from the SSE points (500 ms) —
  // the daemon's card metrics and the run progress both ride the snapshot
  const devHist = useMemo(() => {
    const times: number[] = [];
    const util: (number | null)[] = [];
    const vram: (number | null)[] = [];
    for (const p of points) {
      if (!p.ts) continue;
      times.push(p.ts);
      const g = devIdx == null ? undefined : (p.gpus ?? []).find((x) => x.idx === devIdx);
      util.push(g?.util_pct ?? null);
      vram.push(g?.mem_used_mib != null ? g.mem_used_mib / 1024 : null);
    }
    return { times, util, vram };
  }, [points, devIdx]);
  // the progress bar follows the SSE snapshot; the 2 s status poll's copy is
  // only a fallback for the moment before the first frame arrives
  const prog = latest?.comfy?.progress ?? st?.progress ?? null;

  const active = st?.active ?? false;
  const cardsLabel = cfg.length === 0 ? "все карты" : cfg.map((d) => `GPU ${d}`).join(", ");
  const hist = st?.history;
  const inv = st?.inventory;
  const running = st?.running ?? [];
  const pending = st?.pending ?? [];
  const runs = st?.runs ?? [];
  const stateLabel = !st?.installed
    ? "не установлен"
    : active
      ? "работает"
      : ({ inactive: "остановлен", failed: "сбой", activating: "запускается", deactivating: "останавливается" }[
          st.state ?? ""
        ] ?? st.state ?? "остановлен");

  return (
    <div className="comfy-view">
      {err && <div className="alert alert-err">{err}</div>}
      <div className="dash-grid">
        <Card
          title="ComfyUI"
          badge={
            <Badge tone={active ? "ok" : st?.installed ? (st.state === "failed" ? "err" : "warn") : "dim"}>
              {stateLabel}
            </Badge>
          }
        >
          <Stats
            items={[
              { label: "версия", value: st?.version || "—" },
              { label: "uptime", value: fmtSec(st?.uptime_sec) },
              { label: "перезапуски", value: fmtNum(st?.restarts ?? 0, 0) },
              { label: "pid", value: st?.pid ? String(st.pid) : "—" },
            ]}
          />
          <Stats
            items={[
              { label: "CPU", value: st?.cpu_pct != null ? `${fmtNum(st.cpu_pct, 1)} %` : "—" },
              {
                label: "RSS",
                value: st?.rss_mib != null ? `${fmtNum(st.rss_mib / 1024, 1)} ГиБ` : "—",
              },
              { label: "потоки", value: st?.threads ? String(st.threads) : "—" },
              { label: "карты демона", value: cardsLabel },
            ]}
          />
          <Stats
            items={[
              { label: "в работе", value: fmtNum(st?.queue_running ?? 0, 0) },
              { label: "в очереди", value: fmtNum(st?.queue_pending ?? 0, 0) },
              { label: "осталось", value: st?.queue_remaining != null ? String(st.queue_remaining) : "—" },
              { label: "порт", value: String(st?.port ?? 8188) },
            ]}
          />
          <div className="comfy-actions">
            {!active && (
              <button type="button" className="btn btn-primary" disabled={busy} onClick={() => void doAction("start")}>
                запустить
              </button>
            )}
            {active && (
              <button type="button" className="btn" disabled={busy} onClick={() => void doAction("stop")}>
                остановить
              </button>
            )}
            <button
              type="button"
              className={`btn${armedRestart ? " btn-danger" : ""}`}
              disabled={busy}
              onClick={restartClicked}
            >
              {armedRestart ? "точно? ещё раз" : "перезапустить"}
            </button>
            <a className="btn" href={`http://${location.hostname}:8188`} target="_blank" rel="noreferrer">
              открыть ComfyUI
            </a>
          </div>
          <div className="hint">интерфейс ComfyUI — на порту 8188; здесь состояние и управление демоном</div>
          <div className="comfy-sec">система</div>
          <Stats
            items={[
              { label: "os", value: st?.os || "—" },
              { label: "python", value: st?.python?.split(" ")[0] || "—" },
              { label: "torch", value: st?.torch || "—" },
              {
                label: "embedded python",
                value: st?.embedded_python == null ? "—" : st.embedded_python ? "да" : "нет",
              },
            ]}
          />
          <Stats
            items={[
              {
                label: "RAM всего",
                value: st?.ram_total_gib != null ? `${fmtNum(st.ram_total_gib, 0)} ГиБ` : "—",
              },
              {
                label: "RAM свободно",
                value: st?.ram_free_gib != null ? `${fmtNum(st.ram_free_gib, 0)} ГиБ` : "—",
              },
              { label: "фронтенд", value: st?.frontend?.installed || "—" },
              { label: "шаблоны", value: st?.templates?.installed || "—" },
            ]}
          />
          {st?.frontend && st.frontend.required && st.frontend.installed !== st.frontend.required && (
            <div className="hint">фронтенд: установлен {st.frontend.installed}, требуется {st.frontend.required}</div>
          )}
          {st?.templates && st.templates.required && st.templates.installed !== st.templates.required && (
            <div className="hint">шаблоны: установлены {st.templates.installed}, требуются {st.templates.required}</div>
          )}
          {st?.packages && st.packages.length > 0 && (
            <div className="comfy-pkgs">
              {st.packages.map((p) => (
                <div className="comfy-pkg" key={p.name}>
                  <span className="comfy-pkg-name">{p.name}</span>
                  <span className="mono">
                    {p.installed}
                    {p.required && p.required !== p.installed ? ` → нужно ${p.required}` : ""}
                  </span>
                </div>
              ))}
            </div>
          )}
          {st?.argv && st.argv.length > 0 && (
            <div className="hint mono comfy-argv">{st.argv.join(" ")}</div>
          )}
          {st?.deploy_environment && <div className="hint">окружение: {st.deploy_environment}</div>}
        </Card>

        <Card
          title="Демон, живьём"
          badge={
            <Badge tone={devIdx != null ? "info" : "dim"}>
              {devIdx != null ? `GPU ${devIdx}` : "карта не выбрана"}
            </Badge>
          }
        >
          {prog && (
            <div className="comfy-progress">
              <div className="comfy-progress-bar">
                <i style={{ width: `${prog.pct ?? 0}%` }} />
              </div>
              <span className="mono">
                {prog.state === "running"
                  ? `генерация: ${prog.pct != null ? `${prog.pct} %` : "…"}${
                      prog.max ? ` · шаг ${prog.value}/${prog.max}` : ""
                    }`
                  : prog.state === "error"
                    ? "ошибка генерации"
                    : prog.state === "interrupted"
                      ? "прервано"
                      : "простой"}
              </span>
            </div>
          )}
          <div className="speed-mini-grid speed-mini-grid-2">
            <div className="speed-mini">
              <div className="speed-mini-title">загрузка, %</div>
              <Chart
                times={devHist.times}
                values={[devHist.util]}
                specs={[{ label: "загрузка, %", color: C.amber }]}
                height={110}
                windowSec={60}
                yRange={[0, 100]}
                fmt={(v) => fmtNum(v, 0)}
              />
            </div>
            <div className="speed-mini">
              <div className="speed-mini-title">VRAM, ГиБ</div>
              <Chart
                times={devHist.times}
                values={[devHist.vram]}
                specs={[{ label: "VRAM, ГиБ", color: C.violet }]}
                height={110}
                windowSec={60}
                fmt={(v) => fmtNum(v, 1)}
                yMinFixed={0}
              />
            </div>
          </div>
          <div className="hint">
            загрузка и VRAM — SSE-поток (0.5 с, окно 1 мин); прогресс — шаги
            текущей генерации (зеркало событий ComfyUI)
          </div>
        </Card>

        <Card
          title="Очередь"
          wide
          badge={<Badge tone={running.length ? "info" : "dim"}>{running.length + pending.length}</Badge>}
        >
          <Stats
            items={[
              { label: "в работе", value: fmtNum(st?.queue_running ?? 0, 0) },
              { label: "в очереди", value: fmtNum(st?.queue_pending ?? 0, 0) },
              { label: "средняя генерация", value: fmtMs(hist?.avg_ms) },
              {
                label: "с/шаг",
                value: hist?.sec_per_step != null ? `${fmtNum(hist.sec_per_step, 2)} с` : "—",
              },
              { label: "последняя", value: fmtMs(hist?.last_ms) },
              { label: "средний кэш узлов", value: hist?.cached_avg != null ? fmtNum(hist.cached_avg, 0) : "—" },
            ]}
          />
          {running.length === 0 && pending.length === 0 && (
            <div className="muted">очередь пуста{active ? "" : " — демон остановлен"}</div>
          )}
          {running.map((job) => (
            <div className="comfy-job" key={job.id}>
              <div className="comfy-job-head">
                <span className="mono comfy-job-model">{job.primary || job.id}</span>
                <span className="comfy-job-time">
                  {job.elapsed_sec != null ? `идёт ${fmtSec(job.elapsed_sec)}` : "в работе"}
                </span>
              </div>
              <div className="hint">{promptLine(job)}</div>
            </div>
          ))}
          {pending.map((job) => (
            <div className="comfy-job comfy-job-pending" key={job.id}>
              <div className="comfy-job-head">
                <span className="mono comfy-job-model">{job.primary || job.id}</span>
                <span className="comfy-job-time">ждёт очереди</span>
              </div>
              <div className="hint">{promptLine(job)}</div>
            </div>
          ))}
        </Card>

        <Card
          title="Запуски"
          wide
          badge={<Badge tone="dim">{hist?.total != null ? `${hist.total} в памяти` : "—"}</Badge>}
        >
          <Stats
            items={[
              { label: "всего", value: hist ? String(hist.total) : "—" },
              { label: "успешно", value: hist ? String(hist.ok) : "—" },
              { label: "с ошибкой", value: hist ? String(hist.err) : "—" },
              { label: "средняя", value: fmtMs(hist?.avg_ms) },
              { label: "последняя", value: fmtMs(hist?.last_ms) },
              { label: "последний запуск", value: hist?.last_at ? fmtClock(hist.last_at) : "—" },
            ]}
          />
          {runs.length === 0 ? (
            <div className="muted">
              история пуста — ComfyUI держит её в памяти и очищает при собственном перезапуске
            </div>
          ) : (
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>время</th>
                    <th>модель</th>
                    <th>размер</th>
                    <th className="num">шаги</th>
                    <th className="num">с/шаг</th>
                    <th>длительность</th>
                    <th>статус</th>
                    <th className="num">выходы</th>
                    <th className="num">кэш</th>
                  </tr>
                </thead>
                <tbody>
                  {runs.map((run) => (
                    <tr key={run.id}>
                      <td className="mono">{run.at ? fmtClock(run.at) : "—"}</td>
                      <td className="cmd" title={`${run.model || run.id} · ${run.id}`}>
                        {run.model || "—"}
                        {run.loras && run.loras.length > 1 ? ` +${run.loras.length - 1}` : ""}
                      </td>
                      <td className="mono">{fmtSize(run)}</td>
                      <td className="num">{run.steps ?? "—"}</td>
                      <td className="num">
                        {run.sec_per_step != null ? fmtNum(run.sec_per_step, 2) : "—"}
                      </td>
                      <td>{run.status === "running" ? "идёт" : fmtMs(run.ms)}</td>
                      <td>
                        <Badge tone={runTone(run.status)}>{RUN_LABEL[run.status] ?? run.status}</Badge>
                        {run.error ? <span className="hint"> {run.error}</span> : null}
                      </td>
                      <td className="num">{run.outputs || "—"}</td>
                      <td className="num">{run.cached || "—"}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          <div className="hint">
            время считается по сообщениям исполнителя (execution_start → execution_success); полная история
            хранится в памяти ComfyUI и обнуляется при его перезапуске
          </div>
        </Card>

        <Card
          title="Видеокарты демона"
          badge={<Badge tone={cfg.length ? "info" : "dim"}>{cardsLabel}</Badge>}
        >
          <div className="comfy-actions">
            <button type="button" className="btn" onClick={() => setGpuOpen(true)}>
              настроить…
            </button>
          </div>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>gpu</th>
                  <th>устройство</th>
                  <th className="num">vram</th>
                  <th className="num">свободно</th>
                  <th className="num">torch</th>
                  <th className="num">util</th>
                  <th className="num">тем.</th>
                  <th className="num">вт</th>
                </tr>
              </thead>
              <tbody>
                {(st?.devices ?? []).map((d, i) => {
                  const phys = cfg[i] ?? i;
                  const live = gpus.find((g) => g.idx === phys);
                  return (
                    <tr key={d.name + i}>
                      <td className="mono">GPU {phys}</td>
                      <td className="cmd" title={d.name}>
                        {d.name}
                      </td>
                      <td className="num mono">
                        {live
                          ? `${fmtNum((live.mem_used_mib ?? 0) / 1024, 1)} / ${fmtNum((live.mem_total_mib ?? 0) / 1024, 1)} ГиБ`
                          : d.vram_total_gib != null
                            ? `${fmtNum(d.vram_total_gib - (d.vram_free_gib ?? 0), 1)} / ${fmtNum(d.vram_total_gib, 1)} ГиБ`
                            : "—"}
                      </td>
                      <td className="num mono">{fmtNum(d.vram_free_gib, 1)} ГиБ</td>
                      <td className="num mono">{fmtNum(d.torch_total_gib, 1)} ГиБ</td>
                      <td className="num">{live?.util_pct != null ? `${fmtNum(live.util_pct, 0)} %` : "—"}</td>
                      <td className="num">{live?.temp_c != null ? `${fmtNum(live.temp_c, 0)} °C` : "—"}</td>
                      <td className="num">{live?.power_w != null ? `${fmtNum(live.power_w, 0)} Вт` : "—"}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          {(st?.devices ?? []).length === 0 && (
            <div className="muted">{active ? "демон не отдал список устройств" : "демон остановлен"}</div>
          )}
        </Card>

        <Card title="Модели и узлы">
          <Stats
            items={[
              { label: "файлов моделей", value: inv ? String(inv.files) : "—" },
              { label: "типы нод", value: inv?.nodes != null ? String(inv.nodes) : "—" },
              { label: "расширения", value: inv?.extensions != null ? String(inv.extensions) : "—" },
              { label: "эмбеддинги", value: inv?.embeddings != null ? String(inv.embeddings) : "—" },
            ]}
          />
          {inv && inv.folders.length > 0 ? (
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>папка</th>
                    <th className="num">файлов</th>
                  </tr>
                </thead>
                <tbody>
                  {inv.folders.map((f) => (
                    <tr key={f.key}>
                      <td className="mono">{f.key}</td>
                      <td className="num">{f.files}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : (
            <div className="muted">{active ? "список моделей ещё собирается" : "демон остановлен"}</div>
          )}
          <div className="hint">
            считаются только папки моделей с файлами (custom_nodes, datasets и configs отброшены);
            инвентарь обновляется раз в 5 минут
          </div>
        </Card>
      </div>

      {gpuOpen && (
        <div className="modal-backdrop" onClick={() => setGpuOpen(false)}>
          <div className="modal" onClick={(e) => e.stopPropagation()}>
            <div className="modal-head">
              <div className="modal-head-text">
                <div className="modal-title">Видеокарты демона</div>
                <div className="modal-sub mono">
                  сейчас: {cardsLabel}
                  {st?.default_device != null ? ` · по умолчанию GPU ${st.default_device}` : ""}
                </div>
              </div>
              <button type="button" className="btn btn-sm" onClick={() => setGpuOpen(false)}>
                закрыть
              </button>
            </div>
            <div className="hint">
              ComfyUI видит только отмеченные карты и раскладывает по ним части пайплайна
              (в нодах — выбор gpu:0/gpu:1); параллельные генерации — это несколько
              инстансов, очередь у каждой своя
            </div>
            <div className="comfy-gpus">
              {gpus.map((g) => (
                <label key={g.idx} className={`comfy-gpu${sel.includes(g.idx) ? " comfy-gpu-active" : ""}`}>
                  <input
                    type="checkbox"
                    checked={sel.includes(g.idx)}
                    onChange={() => toggleGpu(g.idx)}
                  />
                  <span className="mono">GPU {g.idx}</span>
                  <span className="comfy-gpu-name">{g.name}</span>
                  <span className="comfy-gpu-mem mono">
                    {fmtNum((g.mem_used_mib ?? 0) / 1024, 1)} / {fmtNum((g.mem_total_mib ?? 0) / 1024, 1)} ГиБ
                  </span>
                  {sel.length > 1 && (
                    <span className="comfy-def" title="карта по умолчанию (--default-device)">
                      <input
                        type="radio"
                        name="comfy-default"
                        checked={def === g.idx}
                        disabled={!sel.includes(g.idx)}
                        onChange={() => setDef(g.idx)}
                      />
                      <span>по умолчанию</span>
                    </span>
                  )}
                </label>
              ))}
              {gpus.length === 0 && <div className="muted">карты не обнаружены</div>}
            </div>
            {err && <div className="alert alert-err">{err}</div>}
            <div className="modal-actions">
              <button
                type="button"
                className="btn btn-primary"
                disabled={busy || sel.length === 0
                  || (sel.join(",") === cfg.join(",") && (def ?? -1) === (st?.default_device ?? -1))}
                onClick={() => void applyDevices()}
              >
                применить и перезапустить
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
