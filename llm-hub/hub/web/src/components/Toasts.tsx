// The toast layer (base.css .toast recipe): a module-level store any
// module can push into, rendered by <Toasts/> at the app root. A toast
// removes itself after 6 s (the vanilla lifetime). toastErr carries the
// humanized form via humanError: the known envelope codes read as Russian
// sentences, everything else keeps the vanilla «code: message» format.
// The public views' polling loops never toast at all (api/pollState.ts).

import { useSyncExternalStore } from "react";
import { humanError } from "../api/client";

export interface Toast {
  id: number;
  text: string;
  kind: "ok" | "err" | "";
}

const TOAST_MS = 6000;

let toasts: Toast[] = [];
let nextId = 1;
const listeners = new Set<() => void>();

function emit() {
  toasts = [...toasts];
  listeners.forEach((l) => l());
}

function subscribe(l: () => void) {
  listeners.add(l);
  return () => {
    listeners.delete(l);
  };
}

function snapshot(): Toast[] {
  return toasts;
}

/** show a toast; kind: "ok" (green edge) / "err" (red edge) / "" (accent) */
export function toast(text: string, kind: Toast["kind"] = "") {
  const id = nextId++;
  toasts = [...toasts, { id, text, kind }];
  emit();
  window.setTimeout(() => {
    toasts = toasts.filter((t) => t.id !== id);
    emit();
  }, TOAST_MS);
}

/** the user-action error toast: known envelope codes map to human Russian
 *  messages, unknown ones keep the «code: message» format */
export function toastErr(err: unknown) {
  toast(humanError(err), "err");
}

export function Toasts() {
  const list = useSyncExternalStore(subscribe, snapshot, snapshot);
  if (list.length === 0) return null;
  return (
    <div className="toast-box" role="status" aria-live="polite">
      {list.map((t) => (
        <div key={t.id} className={"toast" + (t.kind ? " " + t.kind : "")}>
          {t.text}
        </div>
      ))}
    </div>
  );
}
