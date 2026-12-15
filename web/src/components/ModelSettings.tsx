// Model settings modal: a FORM over the starter knobs — the GPUs and their
// roles, the context, the slot count, the prefill and the VRAM reserve. The
// server rewrites only those keys of the run config (everything else — paths,
// vision, kv, mtp — stays as the engine's setup wrote it) and keeps the
// previous config as <name>.bak. Nothing restarts: the engine reads the
// config at start.

import { useEffect, useState } from "react";
import {
  errorText,
  fetchModelSettings,
  saveModelSettings,
  type ModelGpu,
  type ModelGpuRole,
  type ModelSettings,
} from "../api";

const ROLES: ModelGpuRole[] = ["main", "helper", "off"];

export function ModelSettingsPanel({
  modelId,
  onClose,
  onSaved,
}: {
  modelId: string;
  onClose: () => void;
  onSaved: (id: string) => void;
}) {
  const [data, setData] = useState<ModelSettings | null>(null);
  const [gpus, setGpus] = useState<ModelGpu[]>([]);
  const [context, setContext] = useState("");
  const [parallel, setParallel] = useState("");
  const [prefill, setPrefill] = useState("");
  const [vram, setVram] = useState("");
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [saved, setSaved] = useState(false);

  useEffect(() => {
    let stop = false;
    (async () => {
      try {
        const d = await fetchModelSettings(modelId);
        if (stop) return;
        setData(d);
        setGpus(d.gpus);
        setContext(String(d.context));
        setParallel(String(d.parallel));
        setPrefill(String(d.prefill));
        setVram(String(d.vram_reserve_mib));
      } catch (e) {
        if (!stop) setErr(errorText(e));
      }
    })();
    return () => {
      stop = true;
    };
  }, [modelId]);

  const mains = gpus.filter((g) => g.role === "main").length;
  // The ling32 engine is single-device and plans its expert pool itself:
  // it knows --ctx but none of the qwen4 knob flags (a written --parallel
  // makes it refuse to start), and a helper card beside the Main would only
  // shift the whole engine onto itself (it is first in the visibility list).
  const isLing = (data?.family ?? "") === "ling";
  const rolesLocked = isLing && gpus.filter((g) => g.role !== "off").length > 1;

  // one Main, by construction: giving the role to a card turns the previous
  // Main into a helper (the server still refuses two Mains — belt and braces)
  const setRole = (index: number, role: ModelGpuRole) => {
    setGpus((prev) =>
      prev.map((g) => {
        if (g.index === index) return { ...g, role };
        if (role === "main" && g.role === "main") return { ...g, role: "helper" };
        return g;
      }),
    );
    setSaved(false);
  };

  const save = async () => {
    if (data == null) return;
    setBusy(true);
    setErr(null);
    try {
      await saveModelSettings(modelId, {
        context: Number(context),
        parallel: Number(parallel),
        prefill: Number(prefill),
        vram_reserve_mib: Number(vram),
        gpus: gpus.map((g) => ({ index: g.index, role: g.role })),
      });
      setSaved(true);
      onSaved(modelId);
    } catch (e) {
      setErr(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal" onClick={(e) => e.stopPropagation()}>
        <div className="modal-head">
          <div className="modal-head-text">
            <div className="modal-title">Настройки модели</div>
            <div className="modal-sub mono">
              {data ? `${data.starter} · ${data.config}` : modelId}
            </div>
          </div>
          <button type="button" className="btn btn-sm" onClick={onClose}>
            закрыть
          </button>
        </div>

        {err && <div className="alert alert-err">{err}</div>}
        {data == null && !err && <div className="muted">загрузка…</div>}

        {data && (
          <div className="settings-form">
            <div className="settings-section">
              <div className="settings-section-title">Видеокарты и роли</div>
              {gpus.length === 0 && <div className="muted">карты не обнаружены</div>}
              {gpus.map((g) => (
                <div key={g.index} className="settings-gpu">
                  <span className="settings-gpu-name">
                    <b className="mono">GPU {g.index}</b> · {g.name}
                  </span>
                  <div className="segmented" role="group" aria-label={`роль GPU ${g.index}`}>
                    {ROLES.map((r) => (
                      <button
                        key={r}
                        type="button"
                        className={`seg-btn${g.role === r ? " seg-btn-active" : ""}`}
                        onClick={() => setRole(g.index, r)}
                      >
                        {r}
                      </button>
                    ))}
                  </div>
                </div>
              ))}
              {mains !== 1 && (
                <div className="settings-warn">ровно одна карта должна быть main</div>
              )}
              {rolesLocked && (
                <div className="settings-warn">
                  ling32 однодевайсный: включите одну карту, остальные off
                </div>
              )}
            </div>

            <div className="settings-grid">
              <label className="settings-field">
                <span>контекст, токенов</span>
                <input
                  type="number"
                  min={1}
                  value={context}
                  onChange={(e) => {
                    setContext(e.target.value);
                    setSaved(false);
                  }}
                />
              </label>
              <label className="settings-field">
                <span>слотов (parallel)</span>
                <input
                  type="number"
                  min={1}
                  max={256}
                  disabled={isLing}
                  value={parallel}
                  onChange={(e) => {
                    setParallel(e.target.value);
                    setSaved(false);
                  }}
                />
              </label>
              <label className="settings-field">
                <span>prefill, токенов</span>
                <input
                  type="number"
                  min={1}
                  disabled={isLing}
                  value={prefill}
                  onChange={(e) => {
                    setPrefill(e.target.value);
                    setSaved(false);
                  }}
                />
              </label>
              <label className="settings-field">
                <span>VRAM reserve, МиБ</span>
                <input
                  type="number"
                  min={0}
                  disabled={isLing}
                  value={vram}
                  onChange={(e) => {
                    setVram(e.target.value);
                    setSaved(false);
                  }}
                />
              </label>
            </div>
            {isLing && (
              <div className="hint">
                ling32 — однодевайсный движок: пул экспертов и слоты он планирует
                сам (parallel / prefill / VRAM reserve недоступны)
              </div>
            )}

            <div className="modal-actions">
              <button type="button" className="btn" onClick={onClose}>
                отмена
              </button>
              <button
                type="button"
                className="btn btn-primary"
                disabled={busy || mains !== 1 || rolesLocked}
                onClick={() => void save()}
              >
                {busy ? "сохраняю…" : "сохранить"}
              </button>
            </div>
            <div className="hint">
              правки применяются со следующего запуска модели (движок читает конфиг
              при старте); 0 в поле — умолчание движка (флаг в конфиг не пишется);
              прошлая версия конфига остаётся рядом как{" "}
              <span className="mono">.bak</span>
              {saved ? " · сохранено" : ""}
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
