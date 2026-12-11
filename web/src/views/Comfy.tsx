// ComfyUI tab: the image daemon's status and controls — the same role the
// Strata tab plays for the engine. ComfyUI 0.48 takes a comma-separated
// --cuda-device list: one instance then sees several cards and its nodes can
// place parts of a pipeline on gpu:0 / gpu:1 (--default-device picks the
// default). PARALLEL generations still need several instances — one queue
// per instance — so this panel is about one daemon and the cards it sees.

import { useCallback, useEffect, useRef, useState } from "react";
import {
  ApiError,
  comfyAction,
  comfySetDevices,
  fetchComfyStatus,
  fmtNum,
  type ComfyStatus,
  type StateSnapshot,
} from "../api";
import { Badge, Card, Stats } from "../components/ui";

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.message;
  return e instanceof Error ? e.message : String(e);
}

export function Comfy({ latest }: { latest: StateSnapshot | null }) {
  const [st, setSt] = useState<ComfyStatus | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [armedRestart, setArmedRestart] = useState(false);
  // the card list being edited; the daemon's own list initializes it once
  const [sel, setSel] = useState<number[]>([]);
  const [def, setDef] = useState<number | null>(null);
  const inited = useRef(false);
  const armTimer = useRef(0);
  const gpus = latest?.gpus ?? [];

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
    const t = window.setInterval(() => void load(), 4000);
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
      await load();
    } catch (e) {
      setErr(errText(e));
    } finally {
      setBusy(false);
    }
  };

  const active = st?.active ?? false;
  const cfg = st?.devices_cfg ?? [];
  const cardsLabel = cfg.length === 0 ? "все карты" : cfg.map((d) => `GPU ${d}`).join(", ");

  return (
    <div className="comfy-view">
      {err && <div className="alert alert-err">{err}</div>}
      <div className="dash-grid">
        <Card
          title="ComfyUI"
          badge={
            <Badge tone={active ? "ok" : st?.installed ? "warn" : "dim"}>
              {active ? "работает" : st?.installed ? "остановлен" : "не установлен"}
            </Badge>
          }
        >
          <Stats
            items={[
              { label: "версия", value: st?.version || "—" },
              { label: "python", value: st?.python?.split(" ")[0] || "—" },
              { label: "torch", value: st?.torch || "—" },
              { label: "RAM свободно", value: st?.ram_free_gib != null ? `${fmtNum(st.ram_free_gib, 0)} ГиБ` : "—" },
            ]}
          />
          <Stats
            items={[
              { label: "в работе", value: fmtNum(st?.queue_running ?? 0, 0) },
              { label: "в очереди", value: fmtNum(st?.queue_pending ?? 0, 0) },
              { label: "порт", value: "8188" },
              { label: "карты демона", value: cardsLabel },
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
        </Card>

        <Card title="Видеокарты демона">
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
          <div className="comfy-actions">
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
          {(st?.devices ?? []).map((d, i) => (
            <div className="hint" key={d.name + i}>
              {cfg[i] != null ? `GPU ${cfg[i]}` : `cuda:${i}`}: {d.name} · свободно{" "}
              {fmtNum(d.vram_free_gib, 1)} / {fmtNum(d.vram_total_gib, 1)} ГиБ VRAM
            </div>
          ))}
        </Card>
      </div>
    </div>
  );
}
