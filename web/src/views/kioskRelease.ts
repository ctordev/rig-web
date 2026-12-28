// Pure helpers of the «Киоск (APK)» settings block: the download URL of
// the staged kiosk APK built from the page origin, the hub-origin check
// (a page served through the public hub cannot hand out a working link —
// the hub does not relay /api/kiosk/apk, the whitelist of plan D3), and
// the view-state mapping behind KioskSection.tsx. No DOM, no React, no
// i18n: the node tests exercise it directly (kiosk-release.test.mjs).

import type { KioskRelease } from "../api/kiosk";

/** the download path the rig serves for the staged APK (server/app.py,
 *  api_kiosk_apk) — pinned here so the block and its tests agree on one
 *  string with the backend route */
export const APK_PATH = "/api/kiosk/apk";

/** what the block renders:
 *  loading — nothing known yet (the first fetch is in flight)
 *  error   — the version endpoint failed on the FIRST load, no data exists
 *  none    — the rig holds no staged release (versionCode 0)
 *  ready   — a release is staged: the version + the download link show */
export type KioskReleaseState = "loading" | "error" | "none" | "ready";

export interface KioskReleaseView {
  state: KioskReleaseState;
  /** Badge tone of the state chip (a BadgeTone subset of ui.tsx) */
  tone: "ok" | "err" | "dim";
  /** dictionary key of the label text — resolved with t() at render time —
   *  or null when the label is raw data text (the staged version name) */
  labelKey: string | null;
  /** the raw label text; non-null exactly when labelKey is null */
  text: string | null;
}

/** the download URL for a page origin: trailing slashes trimmed, the APK
 *  path appended. An empty origin yields "" — the component hides the
 *  link row then (it cannot happen in a browser; the contract stays total) */
export function apkUrl(origin: string): string {
  const base = origin.replace(/\/+$/, "");
  return base === "" ? "" : base + APK_PATH;
}

/** is the page itself served through the public hub? The hub whitelist
 *  excludes /api/kiosk/apk (plan D3: the hub relays the kiosk API, never
 *  binaries), so a link built from a hub origin is dead — the block warns
 *  instead. Comparison is trailing-slash-insensitive; an unknown hub
 *  origin (relay off, dev ws:// relay) never matches. */
export function isHubOrigin(
  origin: string,
  hubPublicUrl: string | null | undefined,
): boolean {
  if (!hubPublicUrl) return false;
  const a = origin.replace(/\/+$/, "");
  const b = hubPublicUrl.replace(/\/+$/, "");
  return a !== "" && a === b;
}

/** the mapping itself. loadErr is the error of the LAST load attempt: a
 *  failure after a successful load keeps the last known release (the same
 *  degradation hubView uses — a flaky refresh never blanks the block),
 *  only a failed FIRST load surfaces as the error state. */
export function releaseView(
  release: KioskRelease | null,
  loadErr: string | null,
): KioskReleaseView {
  if (loadErr !== null && release === null) {
    return {
      state: "error",
      tone: "err",
      labelKey: "settings.kioskStateError",
      text: null,
    };
  }
  if (release === null) {
    return { state: "loading", tone: "dim", labelKey: "common.loading", text: null };
  }
  if (release.versionCode <= 0) {
    return { state: "none", tone: "dim", labelKey: "settings.kioskNone", text: null };
  }
  // a staged release: the badge carries the version name; an empty name
  // (a malformed manifest) falls back to the numeric code
  return {
    state: "ready",
    tone: "ok",
    labelKey: null,
    text: release.versionName !== "" ? release.versionName : String(release.versionCode),
  };
}
