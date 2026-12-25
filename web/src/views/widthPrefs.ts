// Content-width presets for the tabs other than Settings: the «Интерфейс»
// section at the top of the settings tab. Client-side only. The storage is
// one JSON document under "rig-web.widths": a "global" default plus optional
// per-tab overrides ({"global":"1440","dashboard":"2560"}). The legacy F7
// key "rig-web.width" stays as a read-only fallback: while the new key is
// absent its value resolves as the global default; once the new key exists
// the legacy one is ignored (never deleted). All writes go to the new key.
// The inline script in index.html applies the effective width of the app's
// INITIAL tab before first paint (its inline whitelist mirrors
// WIDTH_PRESETS below); applyWidthForTab keeps <html data-width> in sync
// with the ACTIVE tab at runtime, so the attribute always carries
// override[activeTab] ?? global ?? "full". The applied value reaches the
// DOM as a data-width attribute only after whitelist resolution, so no raw
// stored string ever reaches CSS. The ladder spans phones→4K (960–2560) and
// the ultrawide natives (3440, 3840); "full" (the default) preserves
// today's unconstrained layout and leaves the attribute absent. The Settings
// tab itself always renders at a fixed reading width, so the presets never
// affect it — it has no override row and stays outside the user control.

export type WidthPref =
  | "960"
  | "1200"
  | "1440"
  | "1920"
  | "2560"
  | "3440"
  | "3840"
  | "full";

/** the whitelist, in display order: the segmented control iterates it */
export const WIDTH_PRESETS: readonly WidthPref[] = [
  "960",
  "1200",
  "1440",
  "1920",
  "2560",
  "3440",
  "3840",
  "full",
];

// the two storage keys: the new JSON document and the read-only F7 fallback
const KEY_WIDTHS = "rig-web.widths";
const KEY_LEGACY = "rig-web.width";

/** the default keeps today's behavior for existing users: they opt in by
 *  choosing a preset */
export const DEFAULT_WIDTH: WidthPref = "full";

/** the resolved storage document: the global default plus the per-tab
 *  overrides, both whitelist-clean (loadWidths/saveWidths guarantee it) */
export interface WidthsState {
  /** the global default; "full" when the key or the entry is missing */
  global: WidthPref;
  /** tab id → preset; a tab missing from the map inherits the global */
  overrides: Record<string, WidthPref>;
}

/** whitelist resolution: anything else (garbage, null, unknown) is "full" */
export function resolveWidth(stored: unknown): WidthPref {
  // derived from the whitelist itself — no second encoding to drift
  return WIDTH_PRESETS.find((p) => p === stored) ?? DEFAULT_WIDTH;
}

/** the effective width of one tab: its override when present, else the
 *  global default (itself "full" when nothing is stored). The result goes
 *  through the whitelist once more, so even a pathological map (a
 *  prototype key as the tab id) can never leak a foreign value */
export function resolveEffective(widths: WidthsState, tabId: string): WidthPref {
  return resolveWidth(widths.overrides[tabId] ?? widths.global);
}

/** the stored document as a plain object, or null when the key is absent
 *  or its content is not a plain object (corrupt JSON, a number, an array):
 *  callers fall back to the legacy key instead of losing the choice */
function readDocument(): Record<string, unknown> | null {
  // guarded: a blocked or absent localStorage throws (private windows,
  // blocked site data, node without a stub) — the default takes over
  try {
    const raw = localStorage.getItem(KEY_WIDTHS);
    if (raw === null) return null;
    const parsed: unknown = JSON.parse(raw);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
      return null;
    }
    return parsed as Record<string, unknown>;
  } catch {
    return null;
  }
}

/** the stored state: "rig-web.widths" when present (every entry
 *  whitelist-validated — a garbage entry drops, the tab inherits), else the
 *  legacy "rig-web.width" as the global, else the default */
function sanitize(doc: Record<string, unknown> | null): WidthsState {
  if (doc === null) {
    // the legacy key (F7): read-only fallback while the new key is absent —
    // once "rig-web.widths" exists the legacy value is ignored (never read,
    // never deleted)
    try {
      return { global: resolveWidth(localStorage.getItem(KEY_LEGACY)), overrides: {} };
    } catch {
      return { global: DEFAULT_WIDTH, overrides: {} };
    }
  }
  const overrides: Record<string, WidthPref> = {};
  for (const [key, value] of Object.entries(doc)) {
    // per-entry validation: a garbage entry drops (the tab inherits the
    // global), a whitelisted one — including "full" — stays; the "global"
    // key is handled below and never becomes an override
    if (key !== "global" && WIDTH_PRESETS.some((p) => p === value)) {
      overrides[key] = value as WidthPref;
    }
  }
  return { global: resolveWidth(doc.global), overrides };
}

/** the persisted state (the storage shape after whitelist resolution) */
export function loadWidths(): WidthsState {
  return sanitize(readDocument());
}

/** maps one tab-width select value to a storage input: "" (the inherit
 *  option) removes the entry, anything else whitelist-resolves */
export function tabWidthInput(value: string): WidthPref | null {
  return value === "" ? null : resolveWidth(value);
}

/** merge-write: the partial lands on the stored document — a null value
 *  removes the entry (the tab goes back to inheriting; for "global" it
 *  resets to the default). The document is rewritten over the current
 *  state, so garbage never accumulates and a legacy global migrates into
 *  the new key on the first write. Returns the new state. */
export function saveWidths(partial: Record<string, WidthPref | null>): WidthsState {
  const current = loadWidths();
  const overrides: Record<string, WidthPref> = { ...current.overrides };
  let global = current.global;
  for (const [key, value] of Object.entries(partial)) {
    if (key === "global") {
      global = value === null ? DEFAULT_WIDTH : resolveWidth(value);
    } else if (value === null) {
      delete overrides[key];
    } else {
      overrides[key] = resolveWidth(value);
    }
  }
  // the stored shape is flat: "global" plus the tab keys as siblings
  const doc: Record<string, WidthPref> = { global, ...overrides };
  try {
    localStorage.setItem(KEY_WIDTHS, JSON.stringify(doc));
  } catch {
    /* storage blocked or full — the choice just does not persist */
  }
  return { global, overrides };
}

/** resolve the effective width for one tab and apply it to <html>: the
 *  data-width attribute carries the effective value; "full" removes the
 *  attribute (the CSS rules in styles.css mirror the whitelist). Returns
 *  the applied value. */
export function applyWidthForTab(widths: WidthsState, tabId: string): WidthPref {
  const effective = resolveEffective(widths, tabId);
  if (typeof document !== "undefined") {
    if (effective === DEFAULT_WIDTH) {
      delete document.documentElement.dataset.width;
    } else {
      document.documentElement.dataset.width = effective;
    }
  }
  return effective;
}
