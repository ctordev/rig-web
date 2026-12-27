// Pure telemetry derivations for the Strata grid: slot-number sanitising (a
// malformed value must not make the UI allocate millions of columns/cells)
// and the conversation-cache token totals the cards show.

import type { MonitorSlot } from "../api/types";

/** The server validates parallel in 0..256; leave generous headroom. */
export const MAX_SLOT_INDEX = 512;

/**
 * A slot's grid column. Missing slot numbers fall back to the array index
 * (the historical behaviour); a present but out-of-range number is rejected
 * instead of being allowed to size the grid.
 */
export function slotColumn(raw: unknown, fallbackIndex: number): number | null {
  if (raw == null) {
    return Number.isInteger(fallbackIndex) && fallbackIndex >= 0 && fallbackIndex <= MAX_SLOT_INDEX
      ? fallbackIndex
      : null;
  }
  return typeof raw === "number" && Number.isInteger(raw) && raw >= 0 && raw <= MAX_SLOT_INDEX
    ? raw
    : null;
}

/**
 * The conversation-cache tokens held across the slots, for the speed-card
 * hint. Summed ONLY when every slot reports its held_tokens: a slot that did
 * not report makes the total unknown — a partial sum must not read as the
 * whole. Empty slot list → null.
 */
export function cacheTokensOf(slots: MonitorSlot[]): number | null {
  if (slots.length === 0) return null;
  let sum = 0;
  for (const s of slots) {
    if (s.held_tokens == null) return null;
    sum += s.held_tokens;
  }
  return sum;
}