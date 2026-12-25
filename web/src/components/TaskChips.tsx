// The state-lamp row of the engine's live work: shared by the dashboard's
// speed card and the Strata tab's progress card, so a lamp can never disagree
// between the two views. The chip words stay the engine's own (Idle/Queued/
// Reading/Thinking/Generating/Error).

import { useEffect, useRef, useState } from "react";
import { t, useLang } from "../i18n";

export function TaskChips({
  idle,
  queued,
  reading,
  generating,
  thinking,
  thinkSlot,
  error,
  live,
}: {
  idle: boolean;
  /** queue depth; the chip counts it when positive */
  queued: number;
  reading: number;
  generating: number;
  thinking: boolean;
  /** the concrete thinking request's slot, printed next to Thinking when
   *  known (both tabs pass the same value from useEngineActivity) */
  thinkSlot?: number | null;
  /** finished-with-error requests of the last two minutes */
  error: number;
  /** in-flight count lamp; omitted hides it (a one-slot engine cannot
   *  parallelise, the same rule as the Strata tab's slots grid) */
  live?: number | null;
}) {
  // language subscription: the lamp tooltip re-renders on a switch (the chip
  // words themselves are the engine's own, they stay English in both)
  useLang();
  return (
    <div className="task-chips">
      <span className={`state-chip idle${idle ? " on" : ""}`}><i />Idle</span>
      <span className={`state-chip queued${queued > 0 ? " on" : ""}`}>
        <i />Queued{queued > 0 ? ` ×${queued}` : ""}
      </span>
      <span className={`state-chip reading${reading > 0 ? " on" : ""}`}>
        <i />Reading{reading > 1 ? ` ×${reading}` : ""}
      </span>
      <span className={`state-chip thinking${thinking ? " on" : ""}`}>
        <i />Thinking{thinking && thinkSlot != null ? ` · S${thinkSlot}` : ""}
      </span>
      <span className={`state-chip generating${generating > 0 ? " on" : ""}`}>
        <i />Generating{generating > 1 ? ` ×${generating}` : ""}
      </span>
      <span className={`state-chip error${error > 0 ? " on" : ""}`}><i />Error</span>
      {/* the in-flight count, apart from the state lamps: a count, not a
          state; amber while something runs, grey at rest */}
      {live != null && (
        <span
          className={`state-chip live${live > 0 ? " on" : ""}`}
          data-tip={t("task.liveTip")}
        >
          <i />Live: {live}
        </span>
      )}
    </div>
  );
}

/**
 * The thinking phase can be shorter than the monitor's 1 Hz sampling, so a
 * sample that does catch it renders a flash no human sees. The hook holds the
 * lamp for two seconds after the last thinking sample. `slot` (when given) is
 * held alongside, so the «· S N» suffix names the stream it was seen on.
 */
export function useThinkHold(
  thinking: boolean,
  slot?: number | null,
): { shown: boolean; slot: number | null } {
  const [held, setHeld] = useState<{ shown: boolean; slot: number | null }>({
    shown: false,
    slot: null,
  });
  const timer = useRef(0);

  useEffect(() => {
    if (!thinking) return;
    // a fresh thinking sample re-arms the hold and refreshes the slot
    setHeld({ shown: true, slot: slot ?? null });
    window.clearTimeout(timer.current);
    // the hold must expire on its own: an SSE stall must not leave the lamp
    // lit forever (the old render-time Date.now() check needed a re-render)
    timer.current = window.setTimeout(() => {
      setHeld((h) => ({ shown: false, slot: h.slot }));
    }, 2000);
  }, [thinking, slot]);

  useEffect(() => () => window.clearTimeout(timer.current), []);

  // while the phase is active the lamp is on even before the effect runs; the
  // held slot is only for the afterglow, never a previous request's slot
  return thinking ? { shown: true, slot: slot ?? null } : held;
}
