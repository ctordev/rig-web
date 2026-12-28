// Kiosk release manifest (GET /api/kiosk/version): the newest APK the rig
// holds — the same endpoint the kiosk apps poll for self-update
// (server/app.py, api_kiosk_version). The web UI shows it in the «Киоск
// (APK)» settings block next to the download link and its QR, so a phone
// on the home LAN can install the app without adb.
//
// Contract: {"versionCode": N, "versionName": "x.y"}; a missing release
// directory or a corrupt manifest answers versionCode 0 — "no release
// staged" — never a 500, so the block degrades to its «нет релиза» state.

import { apiRequest, type RequestOptions } from "./client";

/** GET /api/kiosk/version — the staged kiosk release manifest */
export interface KioskRelease {
  /** the newest versionCode on the rig; 0 when nothing is staged */
  versionCode: number;
  /** the matching versionName ("0.8.4"); "" when nothing is staged */
  versionName: string;
}

export function fetchKioskVersion(opts?: RequestOptions): Promise<KioskRelease> {
  return apiRequest<KioskRelease>("/api/kiosk/version", {}, opts);
}
