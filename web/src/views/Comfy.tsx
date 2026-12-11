// ComfyUI tab: the image daemon's status and controls — the same role the
// Strata tab plays for the engine. ComfyUI fixes its CUDA device at launch
// (the GUI cannot move it), so the device switch rewrites the unit's
// --cuda-device and restarts the daemon; the restart asks for a second
// click, like the power buttons.

import { useCallback, useEffect, useRef, useState } from "react";
import {
  ApiError,
  comfyAction,
  comfySetDevice,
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
  const [device, setDevice] = useState<number | null>(null);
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

  // the unit's own device is the default in the radio list
  useEffect(() => {
    if (st?.device != null) setDevice(st.device);
  }, [st?.device]);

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

  const applyDevice = async () => {
    if (device == null) return;
    setBusy(true);
    setErr(null);
    try {
      await comfySetDevice(device);
      await load();
    } catch (e) {
      setErr(errText(e));
    } finally {
      setBusy(false);
    }
  };

  const active = st?.active ?? false;
  const dev = st?.devices?.[0];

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
              { label: "карта демона", value: st?.device != null ? `GPU ${st.device}` : "—" },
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

        <Card title="Видеокарта демона">
          <div className="hint">ComfyUI выбирает карту при запуске: смена карты переписывает юнит и перезапускает демон</div>
          <div className="comfy-gpus">
            {gpus.map((g) => (
              <label key={g.idx} className={`comfy-gpu${device === g.idx ? " comfy-gpu-active" : ""}`}>
                <input
                  type="radio"
                  name="comfy-gpu"
                  checked={device === g.idx}
                  onChange={() => setDevice(g.idx)}
                />
                <span className="mono">GPU {g.idx}</span>
                <span className="comfy-gpu-name">{g.name}</span>
                <span className="comfy-gpu-mem mono">
                  {fmtNum((g.mem_used_mib ?? 0) / 1024, 1)} / {fmtNum((g.mem_total_mib ?? 0) / 1024, 1)} ГиБ
                </span>
              </label>
            ))}
            {gpus.length === 0 && <div className="muted">карты не обнаружены</div>}
          </div>
          <div className="comfy-actions">
            <button
              type="button"
              className="btn btn-primary"
              disabled={busy || device == null || device === st?.device}
              onClick={() => void applyDevice()}
            >
              применить и перезапустить
            </button>
          </div>
          {dev && (
            <div className="hint">
              демон видит: {dev.name} · свободно {fmtNum(dev.vram_free_gib, 1)} / {fmtNum(dev.vram_total_gib, 1)} ГиБ VRAM
            </div>
          )}
        </Card>
      </div>
    </div>
  );
}
