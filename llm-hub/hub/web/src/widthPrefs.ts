// Content-width presets for the pages: the «Интерфейс» section at the top
// of Настройки (owner decision 2026-12-30, mirroring the rig-web width
// mechanism). Client-side only: one value under "llmhub.width" — the app's
// storage-key family (the theme lives under "llmhub.theme"). Validated reads
// (the whitelist below), a stateless "full" fallback and guarded storage
// access: a blocked localStorage (private windows, node without a stub)
// simply keeps the default. The applied value reaches the DOM as the
// html[data-width] attribute only after whitelist resolution, so no raw
// stored string ever reaches CSS; public/prepaint.js mirrors the whitelist
// and applies the choice before the first paint. The ladder spans
// phones→4K (960–2560) and the ultrawide natives (3440, 3840); "full" (the
// default) keeps today's 1200px layout and leaves the attribute absent.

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

const KEY = "llmhub.width";

/** the default keeps today's behavior for existing users: they opt in by
 *  choosing a preset */
export const DEFAULT_WIDTH: WidthPref = "full";

/** whitelist resolution: anything else (garbage, null, unknown) is "full" */
export function resolveWidth(stored: unknown): WidthPref {
  // derived from the whitelist itself — no second encoding to drift
  return WIDTH_PRESETS.find((p) => p === stored) ?? DEFAULT_WIDTH;
}

/** the stored choice, whitelist-validated; the default when the key is
 *  absent or its content is garbage (guarded: blocked storage throws) */
export function loadWidth(): WidthPref {
  try {
    return resolveWidth(localStorage.getItem(KEY));
  } catch {
    return DEFAULT_WIDTH;
  }
}

/** persist the choice and return the resolved value; a blocked or full
 *  storage just means the choice does not persist */
export function saveWidth(p: WidthPref): WidthPref {
  const value = resolveWidth(p);
  try {
    localStorage.setItem(KEY, value);
  } catch {
    /* storage blocked or full — the choice just does not persist */
  }
  return value;
}

/** apply the choice to <html>: the data-width attribute carries the
 *  whitelist-resolved value; "full" removes the attribute (the CSS rules in
 *  styles.css mirror the whitelist — nothing else can reach them). Returns
 *  the applied value. */
export function applyWidth(p: WidthPref): WidthPref {
  const value = resolveWidth(p);
  if (typeof document !== "undefined") {
    if (value === DEFAULT_WIDTH) delete document.documentElement.dataset.width;
    else document.documentElement.dataset.width = value;
  }
  return value;
}
