// Pure logic of the Settings tab (views/Settings.tsx): client-side value
// validation mirroring the server rules (the spec table of
// server/settings_api.py, the validators of server/config.py), the
// dirty-state computation against the loaded values and the category
// grouping the view renders. No React, no i18n: a failure comes back as a
// code the view maps to a dictionary key — an English text built here would
// bypass t() and break the language switch.

import type { SettingsItem } from "../api/types";

/** validation failure codes; the view maps each to a settings.err* key */
export type SettingError =
  /** str: blank after trim (the server's validate_text) */
  | "empty"
  /** int: not an integer literal (the server's int(raw.strip())) */
  | "notInteger"
  /** int: under the inclusive min */
  | "belowMin"
  /** int: over the inclusive max */
  | "aboveMax"
  /** float: unparseable decimal literal */
  | "notNumber"
  /** float: non-finite or <= 0 (the server's validate_positive_float) */
  | "notPositive"
  /** enum: not a member of choices (the server's validate_choice) */
  | "notInChoices"
  /** a type the contract does not define: refuse rather than pass anything */
  | "unsupported";

// The integer literal the server accepts: Python int(raw.strip()) takes an
// optional sign and digits only — no separators, no exponent, no fraction.
const INT_RE = /^[+-]?\d+$/;
// The float literal: Python float() takes a decimal with an optional exponent
// and a leading dot, but not hex ("0x10" is a number in JS, not in Python)
// and not "inf"/"nan" (those stay parseable here and die on the finite check,
// exactly like the server's isfinite guard).
const FLOAT_RE = /^[+-]?(\d+(\.\d*)?|\.\d+)([eE][+-]?\d+)?$/;

/**
 * Validate one draft value against the item's rules; null when valid.
 *
 * Mirrors config.validate_setting per type: str = non-empty after trim;
 * int = integer within the inclusive min..max when present (ports 1..65535,
 * the caps >= 1); float = finite number above zero; enum = exact membership
 * in choices, NO trim (the server compares the raw string).
 *
 * The cross-key HISTORY_SEC/TICK_SEC ring guard is deliberately NOT mirrored:
 * it needs the effective values of two keys, and the server answers 400
 * naming both — the view surfaces that body as-is.
 */
export function validateSettingValue(
  item: SettingsItem,
  raw: string,
): SettingError | null {
  const text = raw.trim();
  switch (item.type) {
    case "str":
      return text === "" ? "empty" : null;
    case "int": {
      if (!INT_RE.test(text)) return "notInteger";
      const value = Number(text);
      if (item.min !== null && value < item.min) return "belowMin";
      if (item.max !== null && value > item.max) return "aboveMax";
      return null;
    }
    case "float": {
      if (!FLOAT_RE.test(text)) return "notNumber";
      const value = Number(text);
      if (!Number.isFinite(value) || value <= 0) return "notPositive";
      return null;
    }
    case "enum": {
      // exact membership, no trim — validate_choice compares raw; an enum
      // without choices carries no constraint (the contract always sends one)
      if (item.choices == null) return null;
      return item.choices.includes(raw) ? null : "notInChoices";
    }
    default:
      return "unsupported";
  }
}

/**
 * True when the row carries a change worth sending: an editable row whose
 * draft differs from the loaded value. Exact string comparison — the server
 * persists the submitted string as-is, so "05" and "5" are different stored
 * values even though they parse equal.
 */
export function isRowDirty(item: SettingsItem, draft: string | undefined): boolean {
  return draft !== undefined && item.editable && draft !== item.value;
}

/**
 * The PUT body: only the editable rows whose draft differs from the loaded
 * value (values stay strings, as the contract requires). Drafts for unknown
 * or locked keys are dropped — the server would answer 400 for them.
 */
export function collectChanges(
  items: SettingsItem[],
  drafts: Record<string, string>,
): Record<string, string> {
  const byKey = new Map(items.map((item) => [item.key, item]));
  const out: Record<string, string> = {};
  for (const [key, draft] of Object.entries(drafts)) {
    const item = byKey.get(key);
    if (item !== undefined && isRowDirty(item, draft)) out[key] = draft;
  }
  return out;
}

/** The contract category order (server settings_api._CATEGORY_ORDER). */
export const CATEGORY_ORDER = [
  "engine",
  "paths",
  "timing",
  "usage",
  "features",
  "security",
  "meta",
] as const;

export interface SettingsGroup {
  category: string;
  items: SettingsItem[];
}

/**
 * Split the items into category sections for rendering: the known categories
 * in the contract order, unknown ones after them in alphabetical order (a
 * future backend adding a category still renders); items keep their incoming
 * order within a group. The server already answers in the contract order —
 * this only groups it, it never reorders the rows themselves.
 */
export function groupSettings(items: SettingsItem[]): SettingsGroup[] {
  const byCategory = new Map<string, SettingsItem[]>();
  for (const item of items) {
    const list = byCategory.get(item.category);
    if (list === undefined) byCategory.set(item.category, [item]);
    else list.push(item);
  }
  const rank = (category: string): number => {
    const i = (CATEGORY_ORDER as readonly string[]).indexOf(category);
    return i === -1 ? CATEGORY_ORDER.length : i;
  };
  const entries = [...byCategory.entries()].sort(
    (a, b) => rank(a[0]) - rank(b[0]) || (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0),
  );
  return entries.map(([category, list]) => ({ category, items: list }));
}
