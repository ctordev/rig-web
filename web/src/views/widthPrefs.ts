// Content-width presets for the tabs other than Settings: the «Интерфейс»
// section at the top of the settings tab. Client-side only — the choice
// lives in localStorage under "rig-web.width"; the inline script in
// index.html applies it before first paint (its inline whitelist mirrors
// WIDTH_PRESETS below), applyWidth keeps <html> in sync for runtime
// switches. The applied value reaches the DOM as a data-width attribute
// only after whitelist resolution, so no raw stored string ever reaches
// CSS. The ladder spans phones→4K (960–2560) and the ultrawide natives
// (3440, 3840); "full" (the default) preserves today's unconstrained
// layout and leaves the attribute absent. The Settings tab itself always
// renders at a fixed reading width, so the preset never affects it.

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

const KEY = "rig-web.width";

/** the default keeps today's behavior for existing users: they opt in by
 *  choosing a preset */
export const DEFAULT_WIDTH: WidthPref = "full";

/** whitelist resolution: anything else (garbage, null, unknown) is "full" */
export function resolveWidth(stored: unknown): WidthPref {
  // derived from the whitelist itself — no second encoding to drift
  return WIDTH_PRESETS.find((p) => p === stored) ?? DEFAULT_WIDTH;
}

function readStored(): string | null {
  // guarded: a blocked or absent localStorage throws (private windows,
  // blocked site data, node without a stub) — the default takes over
  try {
    return localStorage.getItem(KEY);
  } catch {
    return null;
  }
}

function writeStored(value: WidthPref): void {
  try {
    localStorage.setItem(KEY, value);
  } catch {
    /* storage blocked or full — the choice just does not persist */
  }
}

/** the stored choice, whitelist-resolved ("full" for garbage/empty) */
export function loadStoredWidth(): WidthPref {
  return resolveWidth(readStored());
}

/** resolve → persist → apply to <html>; returns the applied value.
 *  "full" removes the data-width attribute, a preset sets it (the CSS
 *  rules in styles.css mirror the whitelist). */
export function applyWidth(w: unknown): WidthPref {
  const resolved = resolveWidth(w);
  writeStored(resolved);
  if (typeof document !== "undefined") {
    if (resolved === DEFAULT_WIDTH) {
      delete document.documentElement.dataset.width;
    } else {
      document.documentElement.dataset.width = resolved;
    }
  }
  return resolved;
}
