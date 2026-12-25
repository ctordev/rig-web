// Interface language (RU / EN) state. Modelled 1:1 on ../theme.ts: module
// state + listener set + a useSyncExternalStore hook. Persists in
// localStorage under "rig-web.lang"; index.html applies it before first
// paint, this module keeps it in sync for runtime switches.
//
// The language registry (LANGS) is the single source of truth: the topbar
// switcher and the number formatting iterate it instead of hardcoding two
// languages. Adding a language = one dictionary file (typed against the
// DictKeys of ./ru) + one LANGS entry + one LangId union member; the
// switcher, the storage validation and the formatters pick it up unchanged.

import { useSyncExternalStore } from "react";
// direct module imports: the ../api barrel would drag the network layer into
// this leaf module (the same reason theme.ts imports ./api/storage directly).
// Nothing here imports the api barrel or any view, so client.ts/sse.ts can
// take the leaf t() below without an import cycle.
import { storageGet, storageSet } from "../api/storage";
import { setLocale } from "../api/format";
import ru, { type DictEntry, type DictKeys, type PluralForms } from "./ru";
import en from "./en";

export type LangId = "ru" | "en";

export interface LangInfo {
  /** stable id: the storage value and the dictionary file name */
  id: LangId;
  /** autonym, shown where the language is named in full */
  label: string;
  /** compact form for the topbar switcher */
  short: string;
  /** BCP47 locale for <html lang>, the clock and the number formats */
  locale: string;
}

/** the language registry: iterate this instead of hardcoding languages */
export const LANGS: LangInfo[] = [
  { id: "ru", label: "Русский", short: "RU", locale: "ru-RU" },
  { id: "en", label: "English", short: "EN", locale: "en-US" },
];

/** every dictionary, keyed by registry id (exported for the key-set test) */
export const DICTIONARIES: Record<LangId, Record<DictKeys, DictEntry>> = {
  ru,
  en,
};

// re-exported here so consumers of the store never import ./ru directly
export type { DictEntry, PluralForms };

const KEY = "rig-web.lang";
const DEFAULT: LangId = "ru";

function isLangId(id: string): id is LangId {
  // registry-driven: a stored or passed id is valid iff a dictionary exists
  return LANGS.some((l) => l.id === id);
}

function readStored(): LangId {
  // the guarded storage helpers (api/storage.ts): a blocked getter throws,
  // and an unguarded throw at module evaluation unmounts the whole tree
  const v = storageGet(KEY);
  return v !== null && isLangId(v) ? v : DEFAULT;
}

let current: LangId = typeof window === "undefined" ? DEFAULT : readStored();
const listeners = new Set<() => void>();

/** number formatting and <html lang> follow the interface language */
function apply(id: LangId): void {
  setLocale(id);
  if (typeof document !== "undefined") {
    document.documentElement.lang = langInfo(id).locale;
  }
}

/** the registry entry for a language (falls back to the first registered) */
export function langInfo(id: LangId = current): LangInfo {
  return LANGS.find((l) => l.id === id) ?? LANGS[0];
}

export function getLang(): LangId {
  return current;
}

export function setLang(id: string): void {
  if (!isLangId(id) || id === current) return;
  current = id;
  storageSet(KEY, id);
  apply(id);
  for (const l of listeners) l();
}

/** advance to the next language in the registry (wraps around) */
export function cycleLang(): void {
  const i = LANGS.findIndex((l) => l.id === current);
  setLang(LANGS[(i + 1) % LANGS.length].id);
}

function subscribe(l: () => void) {
  listeners.add(l);
  return () => {
    listeners.delete(l);
  };
}

/** React hook: the active language id, re-rendering the consumer on a switch.
 *  Components that print t() text call it purely for the subscription — the
 *  value itself is only needed where the language is named (switcher, clock). */
export function useLang(): LangId {
  return useSyncExternalStore(subscribe, getLang, () => DEFAULT);
}

// -- leaf translation functions: importable from non-React modules ----------
// (main.tsx boundary, api/client.ts, sse.ts) — they read the module state
// above and never touch React.

/** look up a key in the active dictionary; unknown keys read as undefined */
function entryFor(key: string): DictEntry | undefined {
  // the dictionaries are typed by their literal key sets (that is what makes
  // tsc reject a missing/extra key); looking a key up by a dynamic string
  // needs this one cast — an unknown key must read as undefined, not crash
  const dict = DICTIONARIES[current] as Record<string, DictEntry | undefined>;
  return dict[key];
}

/** substitute {name} placeholders; a missing variable leaves its placeholder
 *  in place (same philosophy as an unknown key: visible, debuggable) */
function interpolate(text: string, vars?: Record<string, string | number>): string {
  if (vars === undefined) return text;
  return text.replace(/\{(\w+)\}/g, (whole, name: string) =>
    name in vars ? String(vars[name]) : whole,
  );
}

/** Translate `key` into the active language. Unknown key → the key itself
 *  (visible and debuggable). A plural-form entry reached without a count
 *  falls back to its `other` form — use tPlural() for counted strings. */
export function t(key: string, vars?: Record<string, string | number>): string {
  const entry = entryFor(key);
  if (entry === undefined) return key;
  return interpolate(typeof entry === "string" ? entry : entry.other, vars);
}

/** Plural-aware translation: the CLDR category comes from the registry's
 *  BCP47 locale (Intl.PluralRules), so ru picks one/few/many and en only
 *  one/other; a dictionary that omits the picked category falls back to
 *  `other`. `vars` interpolates into the picked form like t() does. */
export function tPlural(
  key: string,
  n: number,
  vars?: Record<string, string | number>,
): string {
  const entry = entryFor(key);
  if (entry === undefined) return key;
  const forms: PluralForms = typeof entry === "string" ? { other: entry } : entry;
  const category = new Intl.PluralRules(langInfo(current).locale).select(n);
  const text =
    (forms as Record<string, string | undefined>)[category] ?? forms.other;
  return interpolate(text, vars);
}

// keep the formatters and <html lang> in sync the moment the bundle evaluates
// (the inline script in index.html already set lang for the very first
// paint); node tests import this module too, so every DOM touch stays guarded
apply(current);
