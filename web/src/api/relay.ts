// Relay status API (GET /api/relay/status): the hub-tunnel state behind the
// «Доступ» card's relay chip and the second provisioning QR («Через хаб»).
// Contract (relay-over-hub plan §6.3.5): the answer carries enabled, url
// (host:port only, NEVER the tunnel token), connected, last_error and
// public_url — the hub's https origin, computed from the wss:// relay URL
// (the /tunnel path dropped). public_url stays null for a dev ws:// relay:
// the kiosk provisioner refuses an http origin (NOT_HTTPS), so the hub QR
// hides instead of encoding a target the kiosk would reject.

import { provisionUrl } from "./auth";
import { apiRequest, type RequestOptions } from "./client";

/** GET /api/relay/status — drives the relay chip and the hub QR of the
 *  «Доступ» card; a LAN-open GET like the other reads */
export interface RelayStatus {
  enabled: boolean;
  /** hub host:port without the tunnel token; null while the relay is off */
  url: string | null;
  connected: boolean;
  last_error: string | null;
  /** https origin of the hub (wss:// mapped to https://, /tunnel dropped);
   *  null for a dev ws:// relay — the second QR is not rendered then */
  public_url: string | null;
}

export function fetchRelayStatus(opts?: RequestOptions): Promise<RelayStatus> {
  return apiRequest<RelayStatus>("/api/relay/status", {}, opts);
}

/** The hub QR targets for the one-time provision code: exactly one URL —
 *  provisionUrl(public_url, code), the SAME helper and the SAME code as the
 *  LAN QR (never the secret) — or [] when the block must hide: the relay is
 *  off, the public origin is unknown (a dev ws:// relay) or no code exists.
 *  Pure by design: the node tests exercise it without a DOM. */
export function relayQrTargets(
  status: RelayStatus | null,
  provisionCode?: string,
): string[] {
  if (status === null || !status.enabled) return [];
  if (!status.public_url) return [];
  if (provisionCode === undefined || provisionCode.trim() === "") return [];
  return [provisionUrl(status.public_url, provisionCode)];
}
