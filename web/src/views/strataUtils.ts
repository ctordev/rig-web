// Slot-number sanitising for the Strata grid. A malformed telemetry value
// must not make the UI allocate millions of columns/cells.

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