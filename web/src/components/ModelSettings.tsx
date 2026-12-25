// Model settings modal: a FORM over the starter knobs — GPUs and roles,
// context, slot count, prefill, VRAM reserve. The server rewrites only those
// keys of the run config and keeps the previous config as <name>.bak.
// Nothing restarts: the engine reads the config at start.

import { useEffect, useState } from "react";
import {
  errorText,
  fetchModelSettings,
  saveModelSettings,
  type ModelGpu,
  type ModelGpuRole,
  type ModelSettings,
  type ModelSettingsPatch,
} from "../api";
import { t, useLang } from "../i18n";
import { useDialog } from "./ui";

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
  // language subscription: the modal chrome re-renders on a switch
  useLang();
  // Escape / focus trap / focus restore on the dialog panel
  const dlgRef = useDialog(onClose);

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
  // ling32 is single-device and plans its expert pool itself: a written
  // --parallel makes it refuse to start, and a helper card would only shift
  // the whole engine onto itself
  const isLing = (data?.family ?? "") === "ling";
  const rolesLocked = isLing && gpus.filter((g) => g.role !== "off").length > 1;
  // the server accepts prefill ≤ context: the spinner's bound follows the
  // context field; an emptied/zero context leaves no bound
  const ctxNum = Number(context);
  const prefillMax = Number.isFinite(ctxNum) && ctxNum > 0 ? ctxNum : undefined;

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

  // Only filled-in, valid numbers go into the patch: Number("") is 0, and 0
  // is a legal value with another meaning (the engine default), so an emptied
  // field is left out and the server keeps the knob as it is. Non-finite
  // values are refused by save() before the patch; the server's own 400/422
  // detail is the error UI for everything else.
  const numField = (raw: string): number | undefined => {
    const v = Number(raw);
    return raw.trim() !== "" && Number.isFinite(v) ? v : undefined;
  };

  const save = async () => {
    if (data == null) return;
    // validate before the patch: an emptied field stays out of it by design
    // (the server keeps the knob), but a NON-FINITE value (1e400 reads as
    // Infinity) must not be dropped silently — a "saved" confirmation over an
    // unchanged knob would lie. The field names are dictionary keys, resolved
    // at save time so the message prints in the language the user sees.
    const fields: [string, string][] = [[context, t("modelSettings.nameContext")]];
    if (!isLing) {
      fields.push(
        [parallel, t("modelSettings.labelParallel")],
        [prefill, t("modelSettings.labelPrefill")],
        [vram, t("modelSettings.labelVram")],
      );
    }
    const bad = fields.find(([raw]) => raw.trim() !== "" && !Number.isFinite(Number(raw)));
    if (bad) {
      setErr(t("modelSettings.badField", { field: bad[1] }));
      return;
    }
    setBusy(true);
    setErr(null);
    try {
      const patch: ModelSettingsPatch = {
        gpus: gpus.map((g) => ({ index: g.index, role: g.role })),
      };
      const ctx = numField(context);
      if (ctx !== undefined) patch.context = ctx;
      // ling manages parallel/prefill/VRAM itself and the inputs are
      // disabled: sending their stale values would write knobs the engine
      // refuses to start with
      if (!isLing) {
        const par = numField(parallel);
        const pre = numField(prefill);
        const vramMib = numField(vram);
        if (par !== undefined) patch.parallel = par;
        if (pre !== undefined) patch.prefill = pre;
        if (vramMib !== undefined) patch.vram_reserve_mib = vramMib;
      }
      await saveModelSettings(modelId, patch);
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
      <div
        className="modal"
        ref={dlgRef}
        role="dialog"
        aria-modal="true"
        aria-label={t("modelSettings.title")}
        onClick={(e) => e.stopPropagation()}
      >
        <div className="modal-head">
          <div className="modal-head-text">
            <div className="modal-title">{t("modelSettings.title")}</div>
            <div className="modal-sub mono">
              {data ? `${data.starter} · ${data.config}` : modelId}
            </div>
          </div>
          <button type="button" className="btn btn-sm" onClick={onClose}>
            {t("modelSettings.close")}
          </button>
        </div>

        {err && <div className="alert alert-err">{err}</div>}
        {data == null && !err && <div className="muted">{t("modelSettings.loading")}</div>}

        {data && (
          <div className="settings-form">
            <div className="settings-section">
              <div className="settings-section-title">{t("modelSettings.gpusSection")}</div>
              {gpus.length === 0 && <div className="muted">{t("modelSettings.noGpus")}</div>}
              {gpus.map((g) => (
                <div key={g.index} className="settings-gpu">
                  <span className="settings-gpu-name">
                    <b className="mono">GPU {g.index}</b> · {g.name}
                  </span>
                  <div className="segmented" role="group" aria-label={t("modelSettings.gpuRoleAria", { index: g.index })}>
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
                <div className="settings-warn">{t("modelSettings.oneMainWarn")}</div>
              )}
              {rolesLocked && (
                <div className="settings-warn">
                  {t("modelSettings.lingLockedWarn")}
                </div>
              )}
            </div>

            <div className="settings-grid">
              <label className="settings-field">
                <span>{t("modelSettings.labelContext")}</span>
                <input
                  type="number"
                  min={0}
                  value={context}
                  onChange={(e) => {
                    setContext(e.target.value);
                    setSaved(false);
                  }}
                />
              </label>
              <label className="settings-field">
                <span>{t("modelSettings.labelParallel")}</span>
                <input
                  type="number"
                  /* 0 is legal: the engine default (the hint below says so,
                     and the server validates 0…256) */
                  min={0}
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
                <span>{t("modelSettings.labelPrefill")}</span>
                <input
                  type="number"
                  /* 0 is legal too (the server allows prefill ≤ context) */
                  min={0}
                  max={prefillMax}
                  disabled={isLing}
                  value={prefill}
                  onChange={(e) => {
                    setPrefill(e.target.value);
                    setSaved(false);
                  }}
                />
              </label>
              <label className="settings-field">
                <span>{t("modelSettings.labelVram")}</span>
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
                {t("modelSettings.lingHint")}
              </div>
            )}

            <div className="modal-actions">
              <button type="button" className="btn" onClick={onClose}>
                {t("modelSettings.cancel")}
              </button>
              <button
                type="button"
                className="btn btn-primary"
                disabled={busy || mains !== 1 || rolesLocked}
                onClick={() => void save()}
              >
                {busy ? t("modelSettings.saving") : t("modelSettings.save")}
              </button>
            </div>
            <div className="hint">
              {t("modelSettings.hint")}{" "}
              <span className="mono">.bak</span>
              {saved ? t("modelSettings.savedSuffix") : ""}
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
