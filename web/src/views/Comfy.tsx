// ComfyUI tab: the image daemon's status, statistics and controls. ComfyUI
// 0.48 takes a comma-separated --cuda-device list (one instance sees several
// cards); PARALLEL generations still need several instances, one queue per
// instance. Numbers are ComfyUI's official HTTP surface (/system_stats,
// /queue, /history, /models, /object_info, /extensions, /embeddings) plus the
// systemd unit's counters; full workflows never reach the browser — the
// backend reduces every prompt to model files, sampler knobs and sizes.

import { useEffect, useMemo, useRef, useState } from "react";
import {
  comfyAction,
  comfyResetStages,
  comfySetDevices,
  errorText,
  fetchComfyStatus,
  fmtClock,
  fmtDuration,
  fmtNum,
  pcieSum,
  storageGet,
  storageSet,
  trailingMean,
  usePoll,
  type ComfyRun,
  type ComfyStageTime,
  type ComfyStatus,
  type GpuState,
  type HistoryPoint,
  type StateSnapshot,
} from "../api";
import { Badge, Card, Stats, useDialog } from "../components/ui";
import { Chart } from "../components/Chart";
import { pcieAvgSpec } from "../components/engineActivity";
import { useArmConfirm } from "../components/useArmConfirm";
import { useGuardedFetch } from "../components/useGuardedFetch";
import { tempColor } from "../components/heat";
import { t, useLang } from "../i18n";
import { C } from "../palette";
import { dedupeRuns, focusModelOf } from "./comfyUtils";

/** milliseconds as a duration (the shared fmtDuration's units) */
function fmtMs(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms) || ms < 0) return "—";
  return fmtDuration(ms / 1000);
}

function fmtSize(run: ComfyRun): string {
  const [w, h] = run.size ?? [null, null];
  return w && h ? `${w}×${h}` : "—";
}

/** one prompt line joining size, step count, sampler, cfg and LoRA info
 *  (the labels resolve through t() at call time — called from the render) */
function promptLine(run: {
  size?: [number | null, number | null] | null;
  steps?: number | null;
  sampler?: string | null;
  cfg?: number | null;
  loras?: string[];
}): string {
  const parts: string[] = [];
  const [w, h] = run.size ?? [null, null];
  if (w && h) parts.push(`${w}×${h}`);
  if (run.steps) parts.push(t("comfy.steps", { n: run.steps }));
  if (run.sampler) parts.push(run.sampler);
  if (run.cfg) parts.push(`cfg ${run.cfg}`);
  if (run.loras && run.loras.length) {
    parts.push(run.loras.length === 1 ? `LoRA: ${run.loras[0]}` : `+${run.loras.length} LoRA`);
  }
  return parts.length ? parts.join(" · ") : t("comfy.noPipeline");
}

// run status badge: a key lookup, so the label follows the UI language; an
// unknown status still passes through as-is (the engine's own vocabulary)
const RUN_STATUS_KEYS: Record<string, string> = {
  success: "comfy.stSuccess",
  error: "comfy.stError",
  interrupted: "comfy.stInterrupted",
  running: "comfy.stRunning",
  pending: "comfy.stPending",
};

// one table for the run's current node class: the human label and the
// one-line explanation must stay in sync, so they live in the same row.
// Unknown classes pass through as-is (a node type name reads fine).
const STAGE_TABLE: { test: (cls: string) => boolean; labelKey: string; hintKey: string }[] = [
  { test: (c) => c.includes("Loader"), labelKey: "comfy.stageLoad", hintKey: "comfy.stageLoadHint" },
  { test: (c) => /sampler/i.test(c), labelKey: "comfy.stageDiffusion", hintKey: "comfy.stageDiffusionHint" },
  { test: (c) => c === "VAEEncode", labelKey: "comfy.stageVaeEnc", hintKey: "comfy.stageVaeEncHint" },
  { test: (c) => c === "VAEDecode", labelKey: "comfy.stageVaeDec", hintKey: "comfy.stageVaeDecHint" },
  { test: (c) => /^Save|^Preview/.test(c), labelKey: "comfy.stageSave", hintKey: "comfy.stageSaveHint" },
  { test: (c) => c === "CLIPTextEncode", labelKey: "comfy.stageTextEnc", hintKey: "comfy.stageTextEncHint" },
  { test: (c) => /^Empty.*Latent/.test(c), labelKey: "comfy.stageLatent", hintKey: "comfy.stageLatentHint" },
];

function stageInfo(cls: string): (typeof STAGE_TABLE)[number] | null {
  return STAGE_TABLE.find((s) => s.test(cls)) ?? null;
}

function stageLabel(cls: string | null | undefined): string | null {
  if (!cls) return null;
  const row = stageInfo(cls);
  return row ? t(row.labelKey) : cls;
}

// what each operation does, in one line: the hint follows the run's stage
function stageHint(cls: string | null | undefined): string | null {
  if (!cls) return null;
  const row = stageInfo(cls);
  return row ? t(row.hintKey) : null;
}

// per-card line colors for the temperature chart of the process's active
// cards (one series per card, the palette cycles when there are more)
const GPU_COLORS = [C.blue, C.green, C.cyan, C.pink, C.violet, C.amber, C.red];

function runTone(status: string): "ok" | "err" | "warn" | "info" | "dim" {
  if (status === "success") return "ok";
  if (status === "error") return "err";
  if (status === "interrupted") return "warn";
  if (status === "running") return "info";
  return "dim";
}

/** one series per involved card for a single GPU field; `field` returns
 *  null for a card that did not report the value — a gap, not zero. */
function histByField(
  points: HistoryPoint[],
  activeIdxs: number[],
  field: (g: GpuState) => number | null,
): { times: number[]; series: (number | null)[][] } {
  // no active card → no series at all, so the chart's placeholder shows
  // (a non-empty times with zero series would draw a bare empty axis)
  if (activeIdxs.length === 0) return { times: [], series: [] };
  const times: number[] = [];
  const perIdx = new Map<number, (number | null)[]>();
  for (const idx of activeIdxs) perIdx.set(idx, []);
  for (const p of points) {
    if (!p.ts) continue;
    times.push(p.ts);
    for (const idx of activeIdxs) {
      const g = (p.gpus ?? []).find((x) => x.idx === idx);
      perIdx.get(idx)!.push(g ? field(g) : null);
    }
  }
  return { times, series: activeIdxs.map((idx) => perIdx.get(idx)!) };
}

export function Comfy({
  latest,
  points,
}: {
  latest: StateSnapshot | null;
  /** the SSE history, for the live charts of the daemon's card */
  points: HistoryPoint[];
}) {
  // language subscription: every label below resolves t() at render time
  useLang();
  const [st, setSt] = useState<ComfyStatus | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // the daemon restart and the stage-window reset each arm on the first
  // click and fire on the second within 5 s; the hook keeps one timer per
  // action, so arming one never cancels the other's window
  const restartArm = useArmConfirm<string>();
  const stagesArm = useArmConfirm<string>();
  // the daemon's card settings live in a modal (the card itself keeps the
  // live device table and the button that opens it)
  const [gpuOpen, setGpuOpen] = useState(false);
  // the stage window: a small panel under the progress bar, hidden by its
  // button; the choice persists across reloads. Hidden by default — stage
  // timings are reference data, the live view is the progress bar above.
  const [stagesOpen, setStagesOpen] = useState(
    () => storageGet("comfy-stages-open") === "1",
  );
  const toggleStages = () =>
    setStagesOpen((v) => {
      storageSet("comfy-stages-open", v ? "0" : "1");
      return !v;
    });
  // the card list being edited; the daemon's own list initializes it once
  const [sel, setSel] = useState<number[]>([]);
  const [def, setDef] = useState<number | null>(null);
  const inited = useRef(false);
  // Escape / focus trap / focus restore on the GPU dialog panel
  const gpuDlgRef = useDialog(() => setGpuOpen(false));
  const gpus = latest?.gpus ?? [];
  const cfg = st?.devices_cfg ?? [];
  // the armed flags the buttons render
  const armedRestart = restartArm.armed === "restart";

  // latest answer wins; the shared guard adds the in-flight guard, the
  // unmount abort and the sequence for the interval, while `load()` is also
  // called by the action buttons
  const { load } = useGuardedFetch(async (signal, isCurrent) => {
    try {
      const s = await fetchComfyStatus({ signal });
      if (!isCurrent()) return;
      setSt(s);
      setErr(null);
    } catch (e) {
      if (!isCurrent()) return;
      setErr(errorText(e));
    }
  });

  usePoll((signal, isCurrent) => load(signal, isCurrent), 2000);

  // initialize the editor from the unit once (a poll must not clobber the
  // user's half-made selection); a successful save re-syncs it
  useEffect(() => {
    if (!st || inited.current) return;
    inited.current = true;
    setSel(st.devices_cfg);
    setDef(st.default_device);
  }, [st]);

  const doAction = async (action: "start" | "stop" | "restart") => {
    setBusy(true);
    setErr(null);
    try {
      await comfyAction(action);
      await load();
    } catch (e) {
      setErr(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  const restartClicked = () => {
    // second press within 5 s fires the restart
    if (restartArm.press("restart")) void doAction("restart");
  };

  const doResetStages = async (model: string) => {
    setBusy(true);
    setErr(null);
    try {
      await comfyResetStages(model);
      await load();
    } catch (e) {
      setErr(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  const resetStagesClicked = (model: string) => {
    // the key carries the model: arming one model's reset must not fire on a
    // different model after the focus changes
    if (stagesArm.press(`stages:${model}`)) void doResetStages(model);
  };

  const toggleGpu = (idx: number) => {
    // no side effects inside the state updater: compute the next selection
    // from the current render value, then update the default card separately
    const next = sel.includes(idx)
      ? sel.filter((x) => x !== idx)
      : [...sel, idx].sort((a, b) => a - b);
    setSel(next);
    // a single card is its own default (the pin's first card, cuda:0); with
    // several selected, drop a default that is no longer among them
    if (next.length === 1) setDef(next[0]);
    else if (def != null && !next.includes(def)) setDef(null);
  };

  const applyDevices = async () => {
    setBusy(true);
    setErr(null);
    try {
      await comfySetDevices(sel, def);
      inited.current = false; // re-sync from the unit on the next poll
      setGpuOpen(false);      // the unit restart is visible in the tab itself
      await load();
    } catch (e) {
      setErr(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  // the cards the process actually involves: the unit's --cuda-device list,
  // or — when the unit names none («all» cards visible, the device picked in
  // the GUI) — the cards that showed any activity inside the SSE window
  const activeIdxs = useMemo(() => {
    if (cfg.length > 0) return cfg;
    // the newest sample of each card decides; unknown sensors are not proof
    // of inactivity, so a card with null readings stays visible
    const seen = new Map<number, GpuState>();
    for (const p of points) {
      for (const g of p.gpus ?? []) seen.set(g.idx, g);
    }
    for (const g of gpus) seen.set(g.idx, g);
    const set = new Set<number>();
    for (const g of seen.values()) {
      if (g.util_pct == null || g.mem_used_mib == null || g.util_pct > 0 || g.mem_used_mib > 0) {
        set.add(g.idx);
      }
    }
    return [...set].sort((a, b) => a - b);
  }, [cfg, points, gpus]);
  // temperature history of those cards: one series per card
  const tempHist = useMemo(
    () => histByField(points, activeIdxs, (g) => g.temp_c ?? null),
    [points, activeIdxs],
  );
  const tempSpecs = useMemo(
    () => activeIdxs.map((idx, i) => ({
      label: `GPU ${idx}`,
      color: GPU_COLORS[i % GPU_COLORS.length],
      // the line (and its area fill) is coloured by the value, like the
      // dashboard's temperature charts: cool green → warm amber → hot red
      colorAt: tempColor,
    })),
    [activeIdxs],
  );
  // utilisation, one series per involved card — the temperature chart's shape
  const utilHist = useMemo(
    () => histByField(points, activeIdxs, (g) => g.util_pct ?? null),
    [points, activeIdxs],
  );
  const utilSpecs = useMemo(
    () => activeIdxs.map((idx, i) => ({
      label: `GPU ${idx}`,
      color: GPU_COLORS[i % GPU_COLORS.length],
    })),
    [activeIdxs],
  );
  // VRAM, one series per involved card — the same shape as utilisation
  const vramHist = useMemo(
    () => histByField(points, activeIdxs, (g) => (g.mem_used_mib != null ? g.mem_used_mib / 1024 : null)),
    [points, activeIdxs],
  );
  const vramSpecs = useMemo(
    () => activeIdxs.map((idx, i) => ({
      label: `GPU ${idx}`,
      color: GPU_COLORS[i % GPU_COLORS.length],
    })),
    [activeIdxs],
  );
  // VRAM axis with a fixed maximum: the card's memory capacity, not a
  // data-driven range (like the dashboard RAM chart): the fill height always
  // reads as a share of the whole card's memory. When the cards in use have
  // different capacities one axis serves all of them, so take the largest.
  const vramMaxGiB = useMemo(() => {
    let max: number | null = null;
    for (const idx of activeIdxs) {
      const g = gpus.find((x) => x.idx === idx);
      const cap = g?.mem_total_mib != null ? g.mem_total_mib / 1024 : null;
      if (cap != null && (max == null || cap > max)) max = cap;
    }
    return max;
  }, [gpus, activeIdxs]);
  // PCIe throughput of the cards the process involves, summed the way the
  // Strata tab sums its engine devices. If any of them has no throughput
  // source (AMD without RSMI counters), the whole chart is hidden — a
  // partial sum would understate the link.
  const pcieHist = useMemo(() => {
    const used = new Set(activeIdxs);
    const ok = activeIdxs.length > 0 && activeIdxs.every((idx) => {
      const g = gpus.find((x) => x.idx === idx);
      return g?.pcie_counters === true;
    });
    if (!ok) {
      return { ok: false, times: [] as number[], vals: [] as (number | null)[] };
    }
    const times: number[] = [];
    const vals: (number | null)[] = [];
    for (const p of points) {
      if (!p.ts) continue;
      times.push(p.ts);
      const { rx, tx } = pcieSum(p.gpus, used);
      vals.push(rx != null || tx != null ? (rx ?? 0) + (tx ?? 0) : null);
    }
    return { ok: true, times, vals };
  }, [points, activeIdxs, gpus]);
  // the 30 s trailing mean of the sum line — the Strata tab's PCIe chart
  // carries the same second series (the trailing mean)
  const pcieMean = useMemo(
    () => trailingMean(pcieHist.times, pcieHist.vals, 30),
    [pcieHist],
  );
  // the progress bar follows the SSE snapshot; the 2 s status poll's copy is
  // only a fallback for the moment before the first frame arrives
  const prog = latest?.comfy?.progress ?? st?.progress ?? null;
  // the stage estimates are keyed per model: the window shows the model the
  // daemon runs on now — the run in flight, else the most recently finished
  // one. Another model's numbers are never shown in its place.
  const stageGroups = useMemo(() => {
    const map = new Map<string, ComfyStageTime[]>();
    for (const row of st?.stage_times ?? []) {
      const arr = map.get(row.model) ?? [];
      arr.push(row);
      map.set(row.model, arr);
    }
    return map;
  }, [st?.stage_times]);
  const focusModel = focusModelOf(st);
  // the armed reset belongs to the model it was armed for; a focus change
  // disarms it instead of offering to wipe another model's timings
  const armedStagesReset = focusModel != null && stagesArm.armed === `stages:${focusModel}`;
  const stageRows = useMemo(
    () => (focusModel ? stageGroups.get(focusModel) ?? [] : []),
    [stageGroups, focusModel],
  );
  const stageGroupTotal = stageRows.reduce((sum, row) => sum + row.avg_sec, 0);

  const active = st?.active ?? false;
  const cardsLabel = cfg.length === 0 ? t("comfy.allCards") : cfg.map((d) => `GPU ${d}`).join(", ");
  const hist = st?.history;
  const running = st?.running ?? [];
  const pending = st?.pending ?? [];
  // a queue/history race can list the same prompt twice; render one row per
  // run id (and keep React keys unique)
  const runs = useMemo(() => dedupeRuns(st?.runs ?? []), [st?.runs]);
  // the systemd unit's own state names pass through unknown values as-is
  const STATE_KEYS: Record<string, string> = {
    inactive: "comfy.stateInactive",
    failed: "comfy.stateFailed",
    activating: "comfy.stateActivating",
    deactivating: "comfy.stateDeactivating",
  };
  const stateLabel = st == null
    ? err
      ? t("comfy.noData")
      : t("common.loading")
    : !st.installed
      ? t("comfy.stateNotInstalled")
      : active
        ? t("comfy.stateActive")
        : (STATE_KEYS[st.state ?? ""] ? t(STATE_KEYS[st.state ?? ""]) : st.state ?? t("comfy.stateInactive"));
  const stateTone: "ok" | "warn" | "err" | "dim" = st == null
    ? err ? "warn" : "dim"
    : active
      ? "ok"
      : st.installed
        ? st.state === "failed" ? "err" : "warn"
        : "dim";
  // the daemon's own port, always http: the daemon listens on plain http
  // only (navigating from an https page to http is allowed — mixed-content
  // blocking applies to subresource fetches, not navigations)
  const comfyUrl = `http://${window.location.hostname}:${st?.port ?? 8188}/`;

  return (
    <div className="comfy-view">
      {/* the GPU modal carries the error itself while it is open (applyDevices
          failures happen there); the top alert yields to the modal */}
      {err && !gpuOpen && <div className="alert alert-err">{err}</div>}
      <div className="dash-grid comfy-grid">
        <Card
          title="ComfyUI"
          badge={
            <Badge tone={stateTone}>{stateLabel}</Badge>
          }
        >
          <Stats
            items={[
              { label: t("comfy.version"), value: st?.version || "—" },
              { label: "uptime", value: fmtDuration(st?.uptime_sec) },
              { label: "pid", value: st?.pid ? String(st.pid) : "—" },
              { label: "CPU", value: st?.cpu_pct != null ? `${fmtNum(st.cpu_pct, 1)} %` : "—" },
            ]}
          />
          <Stats
            items={[
              {
                label: "RSS",
                value: st?.rss_mib != null ? `${fmtNum(st.rss_mib / 1024, 1)} ${t("unit.gib")}` : "—",
              },
              { label: t("comfy.threads"), value: st?.threads ? String(st.threads) : "—" },
              { label: t("comfy.port"), value: String(st?.port ?? 8188) },
              { label: t("comfy.restarts"), value: fmtNum(st?.restarts ?? 0, 0) },
            ]}
          />
          <div className="comfy-actions">
            {st != null && !active && (
              <button type="button" className="btn btn-primary" disabled={busy} onClick={() => void doAction("start")}>
                {t("comfy.start")}
              </button>
            )}
            {st != null && active && (
              <button type="button" className="btn" disabled={busy} onClick={() => void doAction("stop")}>
                {t("comfy.stop")}
              </button>
            )}
            <button
              type="button"
              className={`btn${armedRestart ? " btn-danger" : ""}`}
              disabled={busy || st == null}
              onClick={restartClicked}
            >
              {armedRestart ? t("comfy.confirmAgain") : t("comfy.restart")}
            </button>
            <a className="btn" href={comfyUrl} target="_blank" rel="noreferrer">
              {t("comfy.open")}
            </a>
          </div>
          <div className="comfy-sec comfy-sec-row">
            <span>{t("comfy.gpusSection")}</span>
            <button type="button" className="btn btn-sm" onClick={() => setGpuOpen(true)}>
              {t("comfy.configure")}
            </button>
          </div>
          <div className="comfy-devs">
            {(st?.devices ?? []).map((d, i) => {
              // host idx: the pin maps the daemon's own index through
              // devices_cfg; unpinned (all-cards) the backend matched the
              // card by name — position in the array is not the index
              const devIndex = typeof d.index === "number" ? d.index : i;
              const phys = d.host_idx ?? cfg[devIndex] ?? devIndex;
              const live = gpus.find((g) => g.idx === phys);
              const usedGiB = live?.mem_used_mib != null
                ? live.mem_used_mib / 1024
                : d.vram_total_gib != null && d.vram_free_gib != null
                  ? d.vram_total_gib - d.vram_free_gib
                  : null;
              const totalGiB = live?.mem_total_mib != null
                ? live.mem_total_mib / 1024
                : d.vram_total_gib ?? null;
              const pct = usedGiB != null && totalGiB != null && totalGiB > 0
                ? Math.min(100, (usedGiB / totalGiB) * 100)
                : null;
              return (
                <div className="comfy-dev" key={`${d.index ?? i}-${phys}`}>
                  <span className="comfy-dev-idx mono">GPU {phys}</span>
                  <span className="comfy-dev-name" data-tip={d.name}>{d.name}</span>
                  <span className="comfy-dev-mem mono">
                    {usedGiB != null && totalGiB != null
                      ? `${fmtNum(usedGiB, 1)} / ${fmtNum(totalGiB, 1)} ${t("unit.gib")}`
                      : "—"}
                  </span>
                  <span className="comfy-dev-bar" data-tip="VRAM">
                    {pct != null && <i style={{ width: `${pct}%` }} />}
                  </span>
                  <span className="comfy-dev-num mono">
                    {live?.util_pct != null ? `${fmtNum(live.util_pct, 0)} %` : "—"}
                  </span>
                  <span className="comfy-dev-num mono">
                    {live?.temp_c != null ? `${fmtNum(live.temp_c, 0)} °C` : "—"}
                  </span>
                  <span className="comfy-dev-num mono">
                    {live?.power_w != null ? `${fmtNum(live.power_w, 0)} ${t("unit.w")}` : "—"}
                  </span>
                </div>
              );
            })}
            {(st?.devices ?? []).length === 0 && (
              <div className="muted">{active ? t("comfy.noDeviceList") : t("comfy.daemonStopped")}</div>
            )}
          </div>
        </Card>

        <Card
          title={t("comfy.daemonLive")}
          className="comfy-daemon speed-card"
          badge={
            // the FULL device list (cardsLabel): a pin of several cards is
            // not «GPU 0», and an empty list means all cards
            <Badge tone={cfg.length > 0 ? "info" : "dim"}>{cardsLabel}</Badge>
          }
        >
          {prog && (
            <div className="comfy-progress">
              <div className="comfy-progress-bar">
                <i style={{ width: `${prog.pct ?? 0}%` }} />
              </div>
              <span className="mono">
                {prog.state === "running"
                  ? prog.pct != null
                    ? t("comfy.progressRun", { pct: prog.pct, value: prog.value, max: prog.max })
                    : // before the sampler reports steps (model load,
                      // pre-processing) the bar would sit at «…» forever; the
                      // stage and elapsed time are the honest feedback
                      t("comfy.progressStage", { stage: stageLabel(prog.node_class) ?? "…" }) + (
                        st?.running?.[0]?.elapsed_sec != null
                          ? ` · ${fmtDuration(st.running[0].elapsed_sec)}`
                          : ""
                      )
                  : prog.state === "error"
                    ? t("comfy.progressError")
                    : prog.state === "interrupted"
                      ? t("comfy.progressInterrupted")
                      : t("comfy.progressIdle")}
              </span>
            </div>
          )}
          {prog?.state === "running" && stageHint(prog.node_class) && (
            <div className="hint comfy-stage-hint">{stageHint(prog.node_class)}</div>
          )}
          <div className="comfy-stages">
            <div className="comfy-stages-head">
              <span data-tip={t("comfy.stagesTip")}>
                {t("comfy.stages")}
              </span>
              {stageRows.length > 0 && focusModel && (
                <button
                  type="button"
                  className={`btn btn-sm${armedStagesReset ? " btn-danger" : ""}`}
                  data-tip={t("comfy.stagesResetTip", { model: focusModel })}
                  onClick={() => resetStagesClicked(focusModel)}
                >
                  {armedStagesReset ? t("comfy.confirmAgain") : t("comfy.stagesReset")}
                </button>
              )}
              <button type="button" className="btn btn-sm" onClick={toggleStages}>
                {stagesOpen ? t("comfy.hide") : t("comfy.show")}
              </button>
            </div>
            {stagesOpen && (
              <div className="comfy-stages-body">
                {stageRows.length === 0 && (
                  <div className="muted">
                    {t("comfy.stagesEmpty")}
                  </div>
                )}
                {stageRows.map((row) => (
                  <div
                    className="comfy-stage-row"
                    key={row.stage}
                    data-tip={stageHint(row.stage) ?? undefined}
                  >
                    <span className="comfy-stage-label">{stageLabel(row.stage)}</span>
                    <span className="comfy-stage-cls mono">{row.stage}</span>
                    <span className="comfy-stage-num mono">
                      ~{fmtDuration(row.avg_sec)}
                    </span>
                    <span className="comfy-stage-runs mono">{row.runs}×</span>
                  </div>
                ))}
                {stageGroupTotal > 0 && (
                  <div className="comfy-stage-total mono">{t("comfy.stagesTotal", { value: fmtDuration(stageGroupTotal) })}</div>
                )}
              </div>
            )}
          </div>
          <div className={`speed-mini-grid${pcieHist.ok ? "" : " speed-mini-grid-3"}`}>
            {/* per-card legends list only «GPU N», so each plot gets a one-line
                caption naming the metric; the PCIe plot carries a trailing-mean
                second series, like the Strata tab. fill stretches the plots
                into the free height the stretched card leaves */}
            <div className="speed-mini">
              <div className="mini-cap">{t("chart.loadPct")}</div>
              <Chart
                times={utilHist.times}
                values={utilHist.series}
                specs={utilSpecs}
                height={110}
                fill
                windowSec={60}
                yRange={[0, 100]}
                fmt={(v) => fmtNum(v, 0)}
              />
            </div>
            <div className="speed-mini">
              <div className="mini-cap">{t("comfy.capVram")}</div>
              <Chart
                times={vramHist.times}
                values={vramHist.series}
                specs={vramSpecs}
                height={110}
                fill
                windowSec={60}
                fmt={(v) => fmtNum(v, 1)}
                yMinFixed={0}
                yMaxFixed={vramMaxGiB}
              />
            </div>
            <div className="speed-mini">
              <div className="mini-cap">{t("comfy.capTemp")}</div>
              <Chart
                times={tempHist.times}
                values={tempHist.series}
                specs={tempSpecs}
                height={110}
                fill
                windowSec={60}
                yLowerAt={20}
                yMaxAtLeast={75}
                fmt={(v) => (v != null ? `${fmtNum(v, 0)} °C` : "—")}
                emptyHint={t("comfy.noCards")}
              />
            </div>
            {pcieHist.ok && (
              <div className="speed-mini">
                <div className="mini-cap">{t("comfy.capPcie")}</div>
                <Chart
                  times={pcieHist.times}
                  values={[pcieHist.vals, pcieMean]}
                  specs={pcieAvgSpec()}
                  height={110}
                  fill
                  windowSec={60}
                  fmt={(v) => fmtNum(v, 0)}
                  yMinFixed={0}
                />
              </div>
            )}
          </div>
        </Card>

        <Card
          title={t("comfy.cardQueue")}
          badge={<Badge tone={running.length ? "info" : "dim"}>{running.length + pending.length}</Badge>}
        >
          <Stats
            items={[
              { label: t("comfy.qRunning"), value: fmtNum(st?.queue_running ?? 0, 0) },
              { label: t("comfy.qPending"), value: fmtNum(st?.queue_pending ?? 0, 0) },
              { label: t("comfy.qAvgGen"), value: fmtMs(hist?.avg_ms) },
              {
                label: t("comfy.unitSecPerStep"),
                value: hist?.sec_per_step != null ? `${fmtNum(hist.sec_per_step, 2)} ${t("unit.s")}` : "—",
              },
              { label: t("comfy.qLast"), value: fmtMs(hist?.last_ms) },
              { label: t("comfy.qCached"), value: hist?.cached_avg != null ? fmtNum(hist.cached_avg, 0) : "—" },
            ]}
          />
          {running.length === 0 && pending.length === 0 && (
            <div className="muted">{active ? t("comfy.queueEmpty") : t("comfy.queueEmptyDown")}</div>
          )}
          {running.map((job) => (
            <div className="comfy-job" key={job.id}>
              <div className="comfy-job-head">
                <span className="mono comfy-job-model">{job.primary || job.id}</span>
                <span className="comfy-job-time">
                  {job.elapsed_sec != null ? t("comfy.jobElapsed", { duration: fmtDuration(job.elapsed_sec) }) : t("comfy.qRunning")}
                </span>
              </div>
              <div className="hint">{promptLine(job)}</div>
            </div>
          ))}
          {pending.map((job) => (
            <div className="comfy-job comfy-job-pending" key={job.id}>
              <div className="comfy-job-head">
                <span className="mono comfy-job-model">{job.primary || job.id}</span>
                <span className="comfy-job-time">{t("comfy.jobPending")}</span>
              </div>
              <div className="hint">{promptLine(job)}</div>
            </div>
          ))}
        </Card>

        <Card
          title={t("comfy.cardRuns")}
          wide
          badge={<Badge tone="dim">{hist?.total != null ? t("comfy.inMemory", { n: hist.total }) : "—"}</Badge>}
        >
          <Stats
            items={[
              { label: t("comfy.total"), value: hist ? String(hist.total) : "—" },
              { label: t("comfy.ok"), value: hist ? String(hist.ok) : "—" },
              { label: t("comfy.err"), value: hist ? String(hist.err) : "—" },
              { label: t("comfy.avg"), value: fmtMs(hist?.avg_ms) },
              { label: t("comfy.qLast"), value: fmtMs(hist?.last_ms) },
              { label: t("comfy.lastRun"), value: hist?.last_at ? fmtClock(hist.last_at) : "—" },
            ]}
          />
          {runs.length === 0 ? (
            <div className="muted">
              {t("comfy.historyEmpty")}
            </div>
          ) : (
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>{t("comfy.colTime")}</th>
                    <th>{t("comfy.colModel")}</th>
                    <th>{t("comfy.colSize")}</th>
                    <th className="num">{t("comfy.colSteps")}</th>
                    <th className="num">{t("comfy.unitSecPerStep")}</th>
                    <th>{t("comfy.colDuration")}</th>
                    <th>{t("comfy.colStatus")}</th>
                    <th className="num">{t("comfy.colOutputs")}</th>
                    <th className="num">{t("comfy.colCache")}</th>
                  </tr>
                </thead>
                <tbody>
                  {runs.map((run, i) => (
                    <tr key={run.id || `run-${i}`}>
                      <td className="mono">{run.at ? fmtClock(run.at) : "—"}</td>
                      <td className="cmd" data-tip={`${run.model || run.id} · ${run.id}`}>
                        {run.model || "—"}
                        {run.loras && run.loras.length > 1 ? ` +${run.loras.length - 1}` : ""}
                      </td>
                      <td className="mono">{fmtSize(run)}</td>
                      <td className="num">{run.steps ?? "—"}</td>
                      <td className="num">
                        {run.sec_per_step != null ? fmtNum(run.sec_per_step, 2) : "—"}
                      </td>
                      <td>{run.status === "running" ? t("comfy.stRunning") : fmtMs(run.ms)}</td>
                      <td>
                        <Badge tone={runTone(run.status)}>{RUN_STATUS_KEYS[run.status] ? t(RUN_STATUS_KEYS[run.status]) : run.status}</Badge>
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
            {t("comfy.runsHint")}
          </div>
        </Card>

      </div>

      {gpuOpen && (
        <div className="modal-backdrop" onClick={() => setGpuOpen(false)}>
          <div
            className="modal"
            ref={gpuDlgRef}
            role="dialog"
            aria-modal="true"
            aria-label={t("comfy.gpusTitle")}
            onClick={(e) => e.stopPropagation()}
          >
            <div className="modal-head">
              <div className="modal-head-text">
                <div className="modal-title">{t("comfy.gpusTitle")}</div>
                <div className="modal-sub mono">
                  {t("comfy.currentCards", { cards: cardsLabel })}
                  {st?.default_device != null ? ` · ${t("comfy.defaultDevice", { device: st.default_device })}` : ""}
                </div>
              </div>
              <button type="button" className="btn btn-sm" onClick={() => setGpuOpen(false)}>
                {t("comfy.close")}
              </button>
            </div>
            <div className="hint">
              {t("comfy.gpusHint")}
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
                    {g.mem_used_mib != null && g.mem_total_mib != null
                      ? `${fmtNum(g.mem_used_mib / 1024, 1)} / ${fmtNum(g.mem_total_mib / 1024, 1)} ${t("unit.gib")}`
                      : "—"}
                  </span>
                  {sel.length > 1 && (
                    <span className="comfy-def" data-tip={t("comfy.defaultTip")}>
                      <input
                        type="radio"
                        name="comfy-default"
                        checked={def === g.idx}
                        disabled={!sel.includes(g.idx)}
                        onChange={() => setDef(g.idx)}
                      />
                      <span>{t("comfy.default")}</span>
                    </span>
                  )}
                </label>
              ))}
              {gpus.length === 0 && <div className="muted">{t("comfy.noGpus")}</div>}
            </div>
            {err && <div className="alert alert-err">{err}</div>}
            <div className="modal-actions">
              <button
                type="button"
                className="btn btn-primary"
                disabled={busy
                  || (sel.slice().sort((a, b) => a - b).join(",")
                    === cfg.slice().sort((a, b) => a - b).join(",")
                    && (def ?? -1) === (st?.default_device ?? -1))}
                onClick={() => void applyDevices()}
              >
                {sel.length === 0 ? t("comfy.applyAll") : t("comfy.applyRestart")}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
