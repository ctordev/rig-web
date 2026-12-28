// View-state mapping of the «Хаб (релей)» block of the settings tab: the
// pure decision layer behind HubSection.tsx — WHICH state the block shows
// for a given relay status. No DOM, no React, no i18n: the result carries
// dictionary keys and the component resolves them with t() at render time
// (the same split settingsLogic.ts uses for the settings rows). The relay
// status itself comes from GET /api/relay/status (api/relay.ts) — the same
// source that drives the «Доступ» chip, so the two never disagree.

import type { RelayStatus } from "../api/relay";

/** what the block renders:
 *  loading   — nothing known yet (the first fetch is in flight)
 *  error     — the status endpoint failed on the FIRST load, no data exists
 *  off       — the relay is disabled (RIG_WEB_RELAY_URL empty on the rig)
 *  connected — the relay is enabled and the tunnel to the hub is up
 *  down      — the relay is enabled but the tunnel is not connected */
export type HubState = "loading" | "error" | "off" | "connected" | "down";

export interface HubView {
  state: HubState;
  /** Badge tone of the state chip (a BadgeTone subset of ui.tsx) */
  tone: "ok" | "warn" | "err" | "dim";
  /** dictionary key of the state label — resolved with t() at render time */
  labelKey: string;
}

/** the mapping itself. loadErr is the error of the LAST load attempt: a
 *  failure after a successful load keeps the last known status (the same
 *  degradation AccessCard uses — a flaky poll never blanks the block),
 *  only a failed FIRST load surfaces as the error state. */
export function hubView(status: RelayStatus | null, loadErr: string | null): HubView {
  if (loadErr !== null && status === null) {
    return { state: "error", tone: "err", labelKey: "settings.hubStateError" };
  }
  if (status === null) {
    return { state: "loading", tone: "dim", labelKey: "common.loading" };
  }
  if (!status.enabled) {
    return { state: "off", tone: "dim", labelKey: "settings.hubStateOff" };
  }
  if (status.connected) {
    return { state: "connected", tone: "ok", labelKey: "settings.hubStateConnected" };
  }
  return { state: "down", tone: "warn", labelKey: "settings.hubStateDown" };
}
