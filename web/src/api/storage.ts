// localStorage accessors. Leaf module: no imports.

// ---------------------------------------------------------------------------
// storage
// localStorage is not always usable: private windows and blocked site data
// throw from the getter, an exhausted quota throws from setItem. An unguarded
// throw inside a useState initialiser unmounts the whole tree, so every
// access goes through these three.
export function storageGet(key: string): string | null {
  try {
    return window.localStorage.getItem(key);
  } catch {
    return null;
  }
}

export function storageSet(key: string, value: string): void {
  try {
    window.localStorage.setItem(key, value);
  } catch {
    /* storage full or read-only — the choice just does not persist */
  }
}

export function storageRemove(key: string): void {
  try {
    window.localStorage.removeItem(key);
  } catch {
    /* nothing stored or storage read-only */
  }
}
