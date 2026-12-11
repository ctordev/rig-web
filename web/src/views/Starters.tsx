// Starters tab: edit the rig's run-*.sh scripts and strata-*.json configs in
// place. The server exposes only those two families (directly inside the
// starters directory), validates JSON before a save lands on disk and keeps
// the previous version as <name>.bak — a save never restarts the engine: the
// config takes effect on the next start.

import { useCallback, useEffect, useRef, useState } from "react";
import { Badge, Card } from "../components/ui";
import {
  ApiError,
  fetchStarterText,
  fetchStarters,
  saveStarterText,
  type StarterInfo,
} from "../api";

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.message;
  return e instanceof Error ? e.message : String(e);
}

export function Starters() {
  const [items, setItems] = useState<StarterInfo[] | null>(null);
  const [dir, setDir] = useState("");
  const [selected, setSelected] = useState<string | null>(null);
  const [text, setText] = useState("");
  const [savedText, setSavedText] = useState("");
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<{ tone: "ok" | "err"; text: string } | null>(null);
  const [loadErr, setLoadErr] = useState<string | null>(null);
  const areaRef = useRef<HTMLTextAreaElement>(null);
  const dirty = selected != null && text !== savedText;

  const load = useCallback(async () => {
    try {
      const d = await fetchStarters();
      setItems(d.items);
      setDir(d.dir);
      setLoadErr(null);
    } catch (e) {
      setLoadErr(errText(e));
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  const open = async (name: string) => {
    if (name === selected) return;
    // switching files drops the buffer: say so instead of silently losing it
    if (dirty && !window.confirm(`в «${selected}» есть несохранённые изменения — перейти?`)) return;
    setBusy(true);
    setStatus(null);
    try {
      const d = await fetchStarterText(name);
      setSelected(name);
      setText(d.text);
      setSavedText(d.text);
      requestAnimationFrame(() => {
        areaRef.current?.focus();
        areaRef.current?.setSelectionRange(0, 0);
      });
    } catch (e) {
      setStatus({ tone: "err", text: errText(e) });
    } finally {
      setBusy(false);
    }
  };

  const save = useCallback(async () => {
    if (selected == null || text === savedText) return;
    setBusy(true);
    try {
      await saveStarterText(selected, text);
      setSavedText(text);
      setStatus({ tone: "ok", text: `сохранено ${new Date().toLocaleTimeString("ru-RU")}` });
      void load(); // refresh size/mtime in the list
    } catch (e) {
      setStatus({ tone: "err", text: errText(e) });
    } finally {
      setBusy(false);
    }
  }, [selected, text, savedText, load]);

  const onKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "s") {
      e.preventDefault();
      void save();
      return;
    }
    // Tab belongs to the editor here, not to the form navigation: two spaces
    // at the cursor keep the indentation the starters already use
    if (e.key === "Tab") {
      e.preventDefault();
      const ta = e.currentTarget;
      const start = ta.selectionStart;
      const next = text.slice(0, start) + "  " + text.slice(ta.selectionEnd);
      setText(next);
      requestAnimationFrame(() => {
        ta.selectionStart = ta.selectionEnd = start + 2;
      });
    }
  };

  const badge = dirty ? (
    <Badge tone="warn">не сохранено</Badge>
  ) : (
    <Badge tone={selected ? "ok" : "dim"}>{selected ? "сохранено" : "не выбран файл"}</Badge>
  );

  return (
    <div className="starters-view">
      <Card className="starters-card" title="Редактор стартеров" badge={badge}>
        <div className="starters-layout">
          <div className="starters-list">
            <div className="starters-dir mono" title={dir}>
              {dir || "—"}
            </div>
            {loadErr && <div className="starters-err">{loadErr}</div>}
            {items == null && !loadErr && <div className="muted">загрузка…</div>}
            {items != null && items.length === 0 && (
              <div className="muted">файлов не найдено (RIG_WEB_STRATA_DIR)</div>
            )}
            {(items ?? []).map((f) => (
              <button
                key={f.name}
                type="button"
                className={`starter-item${f.name === selected ? " starter-item-active" : ""}`}
                onClick={() => void open(f.name)}
                title={`${f.name} · ${Math.max(1, Math.round(f.size / 1024))} КиБ`}
              >
                <span className="starter-kind">{f.kind === "starter" ? "sh" : "json"}</span>
                <span className="starter-name mono">{f.name}</span>
              </button>
            ))}
          </div>

          <div className="starters-editor">
            {status && <div className={`starters-status starters-${status.tone}`}>{status.text}</div>}
            {selected == null ? (
              <div className="muted">выберите файл слева</div>
            ) : (
              <>
                <div className="starters-toolbar">
                  <span className="mono starters-file">{selected}</span>
                  <span className="hint">Ctrl+S — сохранить</span>
                  <button
                    type="button"
                    className="btn btn-primary"
                    disabled={!dirty || busy}
                    onClick={() => void save()}
                  >
                    сохранить
                  </button>
                </div>
                <textarea
                  ref={areaRef}
                  className="starter-textarea mono"
                  spellCheck={false}
                  value={text}
                  onChange={(e) => setText(e.target.value)}
                  onKeyDown={onKeyDown}
                />
              </>
            )}
          </div>
        </div>
        <div className="hint">
          правки применяются со следующего запуска модели (движок читает конфиг при старте);
          прошлая версия файла остаётся рядом как{" "}
          <span className="mono">{"<имя>.bak"}</span>
        </div>
      </Card>
    </div>
  );
}
