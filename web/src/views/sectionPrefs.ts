// Collapse state of the settings tab blocks: the «Интерфейс» card and every
// server settings category card is a collapsible spoiler, and this module
// persists which of them the user left open. Client-side only, same shape as
// widthPrefs.ts. The storage is one JSON document under "rig-web.sections": a
// flat map of block id → open (boolean), e.g. {"iface":true,"engine":false}.
//
// Block ids are stable: IFACE_SECTION_ID ("iface") for the «Интерфейс» card,
// ACCESS_SECTION_ID ("access") for the «Доступ» block, HUB_SECTION_ID ("hub")
// for the «Хаб (релей)» block, KIOSK_SECTION_ID ("kiosk") for the «Киоск
// (APK)» block, plus the raw category ids the settings API groups by
// (engine, paths, …).
// A future backend category simply appears as a new id — an id missing from
// the stored document reads as COLLAPSED (the default is every block closed,
// the user decision of 2026-12-25), so a new category never breaks stored
// state. Entries the view does not render (a category that disappeared) are
// kept inert: they cost nothing and survive a category's temporary absence.
//
// Validation is structural — the id set is dynamic (the API decides it), so
// the whitelist lives in the value and key rules instead: only strict
// booleans under sane ids survive a read, garbage entries drop (they read as
// collapsed), a corrupt document counts as absent, and a blocked or absent
// localStorage makes the whole thing stateless — the view keeps working.
// Writes are merge-write over the sanitized document and validate before
// persisting, so garbage never accumulates.

/** the «Интерфейс» card's block id (the server categories use their own
 *  ids, straight from the settings API) */
export const IFACE_SECTION_ID = "iface";

/** the «Доступ» block's id (the AccessCard section of the settings tab):
 *  stored under the same document, same collapse rules as every other block */
export const ACCESS_SECTION_ID = "access";

/** the «Хаб (релей)» block's id (the relay status + the setup recipe of the
 *  settings tab): same document, same collapse rules — collapsed until the
 *  user opens it (the 2026-12-25 default stands); the collapsed header
 *  carries the relay state as its note badge, so the hub leg stays visible
 *  without opening the block */
export const HUB_SECTION_ID = "hub";

/** the «Киоск (APK)» block's id (the staged release + the download link of
 *  the settings tab): same document, same collapse rules — collapsed until
 *  the user opens it (the 2026-12-25 default stands); the collapsed header
 *  carries the staged version as its note badge */
export const KIOSK_SECTION_ID = "kiosk";

/** the storage key: one flat JSON document, block id → open */
const KEY = "rig-web.sections";

/** the persisted state: block id → open; only validated entries survive
 *  (loadSections/saveSection guarantee it) */
export type SectionState = Record<string, boolean>;

// id sanity: JSON object keys are always strings, but a hand-edited document
// can still carry garbage — empty strings, prototype keys, unbounded blobs.
// The view only writes the ids it renders; the guards keep a foreign document
// from injecting prototype-polluting keys or pathological strings.
const MAX_ID_LEN = 64;
const FORBIDDEN_IDS: readonly string[] = ["__proto__", "constructor", "prototype"];

function isValidId(id: unknown): id is string {
  return (
    typeof id === "string" &&
    id.length > 0 &&
    id.length <= MAX_ID_LEN &&
    !FORBIDDEN_IDS.includes(id)
  );
}

/** the stored document as a plain object, or null when the key is absent or
 *  its content is not a plain object (corrupt JSON, a number, an array):
 *  callers read the null as "nothing stored" — every block collapsed */
function readDocument(): Record<string, unknown> | null {
  // guarded: a blocked or absent localStorage throws (private windows,
  // blocked site data, node without a stub) — the default takes over
  try {
    const raw = localStorage.getItem(KEY);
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

/** the persisted state: every entry whitelist-validated — the value must be
 *  a strict boolean and the id a sane string; a garbage entry drops and
 *  reads as collapsed. A corrupt or absent document yields the empty state. */
export function loadSections(): SectionState {
  const doc = readDocument();
  const state: SectionState = {};
  if (doc === null) return state;
  for (const [id, value] of Object.entries(doc)) {
    if (isValidId(id) && (value === true || value === false)) state[id] = value;
  }
  return state;
}

/** is one block open? anything else (a missing id, a stored false, a garbage
 *  value — the last can only appear in a hand-built object, loadSections
 *  filters it) is collapsed */
export function isSectionOpen(state: SectionState, id: string): boolean {
  // strict equality: a prototype property (toString, valueOf, …) reached
  // through the id can never read as open
  return state[id] === true;
}

/** merge-write one block's state and return the new state: the entry lands
 *  on the stored document, everything else survives (a sanitized read
 *  first, so garbage never accumulates). An invalid id is refused — the
 *  state comes back unchanged; the open flag is coerced strictly (only
 *  `true` opens, anything else stores the collapsed default — the same rule
 *  isSectionOpen reads by). Blocked or full storage: the state is still
 *  returned, nothing persists — the view works stateless. */
export function saveSection(id: string, open: boolean): SectionState {
  const current = loadSections();
  if (!isValidId(id)) return current;
  const next: SectionState = { ...current, [id]: open === true };
  try {
    localStorage.setItem(KEY, JSON.stringify(next));
  } catch {
    /* storage blocked or full — the choice just does not persist */
  }
  return next;
}
