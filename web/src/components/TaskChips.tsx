// The state-lamp row of the engine's live work: shared by the dashboard's
// speed card and the Strata tab's progress card, so a lamp can never
// disagree between the two views (the JSX was hand-copied and drifted).
// The chip words stay the engine's own (Idle/Queued/Reading/Thinking/
// Generating/Error) — they name the engine's states, like the cap(state)
// badges in the request rows do.

import { useEffect, useState } from "react";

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
  /** the tracked request's slot, printed next to Thinking when known —
   *  the live block follows the newest admitted request only, so the chip
   *  can name the one stream it actually tracks (the dashboard has no slot
   *  concept and passes nothing) */
  thinkSlot?: number | null;
  /** finished-with-error requests of the last two minutes */
  error: number;
  /** in-flight count lamp; omitted hides it (a one-slot engine cannot
   *  parallelise, the same rule as the Strata tab's slots grid) */
  live?: number | null;
}) {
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
          state, so it keeps the pill but a gap before it; amber while
          something runs, grey at rest */}
      {live != null && (
        <span
          className={`state-chip live${live > 0 ? " on" : ""}`}
          data-tip="запросов в работе движком: слоты плюс solo-путь"
        >
          <i />Live: {live}
        </span>
      )}
    </div>
  );
}

/**
 * The thinking phase can be shorter than the monitor's 1 Hz sampling
 * (measured on the rig: thinking lasted ~1.1 s between reading and
 * answering), so a sample that does catch it renders a flash no human sees.
 * The hook holds the lamp for two seconds after the last thinking sample —
 * the hold both views' chips use. `slot` (when given) is held alongside, so
 * the «· S N» suffix names the stream the phase was last seen on.
 */
export function useThinkHold(
  phaseThinking: boolean,
  slot?: number | null,
): { shown: boolean; slot: number | null } {
  const [seenAt, setSeenAt] = useState(0);
  const [heldSlot, setHeldSlot] = useState<number | null>(null);
  useEffect(() => {
    if (phaseThinking) {
      setSeenAt(Date.now());
      if (slot !== undefined) setHeldSlot(slot ?? null);
    }
  }, [phaseThinking, slot]);
  // Date.now() at render: the hold expires without a timer (the SSE tick
  // re-renders twice a second anyway) — the hand-rolled copies read it the
  // same way
  const shown = phaseThinking || Date.now() - seenAt < 2000;
  return { shown, slot: heldSlot };
}
