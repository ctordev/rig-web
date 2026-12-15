// The context-fill bar: how much of the model's context window the busiest
// request holds. Two cards use it — «Скорость» in the Strata tab and
// «Strata · скорость» on the dashboard — and both read the same numbers
// (ctxFill in api.ts): the fullest slot in multi mode, the engine's live
// operation when no request sits in a slot.

import { ctxFill, type StateSnapshot } from "../api";

const fmt = (v: number | null | undefined): string =>
  v == null || !Number.isFinite(v) ? "—" : Math.round(v).toLocaleString("ru-RU");

/** Above this share the bar turns red: a context that close leaves no room
 *  for the next turn's prompt and the engine starts evicting. */
const FULL = 90;

export function CtxBar({ snapshot }: { snapshot: StateSnapshot | null }) {
  const { used, max } = ctxFill(snapshot);
  const pct = used != null && max != null && max > 0 ? (used / max) * 100 : null;
  const over = pct != null && pct >= FULL;
  const tip =
    pct == null
      ? "движок не сообщает, что занято в контексте (нет ни слота, ни живой операции)"
      : `доля контекстного окна, занятая запросом · мультирежим: самый полный слот, solo — live-операция движка`;
  return (
    <div className={`ctx-fill${over ? " over" : ""}`} data-tip={tip}>
      <div className="ctx-fill-head">
        <span className="ctx-fill-label">контекст</span>
        <span className="ctx-fill-val mono">
          {used == null ? "—" : `${fmt(used)} / ${fmt(max)}`}
          {pct != null && <span className="ctx-fill-pct"> ({pct.toFixed(1)} %)</span>}
        </span>
      </div>
      <div className="progress ctx-fill-bar">
        {pct != null && <i style={{ width: `${Math.min(100, Math.max(0, pct))}%` }} />}
      </div>
    </div>
  );
}
