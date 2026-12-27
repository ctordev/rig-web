// Authorization API (the frozen contract of the auth plan, §3.1): status,
// login, pair, logout, device tokens and the CA-certificate probe. Typed
// like the rest of client.ts (ApiError, RequestOptions).
//
// The auth-FLOW calls (status/login/pair/logout) exempt the central 401
// gate — their 401 is the error signal the login modal shows, not a gate
// trigger (retrying them through the gate would park the gate on itself).
// The token-management calls go through the gate like every protected
// endpoint: a dead session on the «Доступ» card opens the modal and retries.

import { apiRequest, withTimeout, type RequestOptions } from "./client";

/** GET /api/auth/status — drives the header chip and the «Доступ» card */
export interface AuthStatus {
  enabled: boolean;
  authed: boolean;
  name: string | null;
}

/** one device token (GET /api/auth/tokens): never carries the secret */
export interface AuthToken {
  id: string;
  name: string;
  /** epoch seconds or an ISO string (both tolerated — see parseDeviceTime) */
  created_at: number | string | null;
  last_used_at: number | string | null;
}

/** POST /api/auth/tokens — the answer nests the new account under `token`
 *  (the same shape as the list rows); the secret, the pair URL, the
 *  provision code and the creator appear ONCE, here, next to it. The pair
 *  URL feeds the phone pair link (a text row); the provision code feeds
 *  the kiosk provisioning QR (see provisionUrl). */
export interface AuthTokenCreated {
  ok: boolean;
  token: AuthToken;
  secret: string;
  pair_url: string;
  /** one-time kiosk provisioning code (TTL 10 min): the QR encodes the
   *  provision URL below, never the secret; POST /api/auth/provision
   *  exchanges it for the account secret exactly once */
  provision_code: string;
  created_by: string;
}

/** the login/pair answer: the session cookie travels with the response */
export interface AuthLoginResult {
  ok: boolean;
  name: string;
}

export function fetchAuthStatus(opts?: RequestOptions): Promise<AuthStatus> {
  return apiRequest<AuthStatus>("/api/auth/status", {}, { ...opts, authRetry: false });
}

export function login(token: string, opts?: RequestOptions): Promise<AuthLoginResult> {
  return apiRequest<AuthLoginResult>(
    "/api/auth/login",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ token }),
    },
    // a slow rig answer must not cut the login short; the gate stays exempt
    { timeoutMs: 10_000, ...opts, authRetry: false },
  );
}

/** exchange a one-time pairing code (the QR flow); same cookie as login */
export function pair(code: string, opts?: RequestOptions): Promise<AuthLoginResult> {
  return apiRequest<AuthLoginResult>(
    "/api/auth/pair",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code }),
    },
    { timeoutMs: 10_000, ...opts, authRetry: false },
  );
}

export function logout(opts?: RequestOptions): Promise<{ ok: boolean }> {
  return apiRequest<{ ok: boolean }>(
    "/api/auth/logout",
    { method: "POST" },
    { ...opts, authRetry: false },
  );
}

/** The device registry. The contract says «list»; a bare array and a
 *  `{tokens: [...]}` wrapper are both accepted so the view never depends
 *  on which shape the backend serialises. */
export async function listTokens(opts?: RequestOptions): Promise<AuthToken[]> {
  const d = await apiRequest<AuthToken[] | { tokens?: AuthToken[] }>(
    "/api/auth/tokens",
    {},
    opts,
  );
  if (Array.isArray(d)) return d;
  return Array.isArray(d?.tokens) ? d.tokens : [];
}

/** create a device token: the answer carries the secret and the pair URL
 *  ONCE — the backend stores only a hash and never repeats them */
export function createToken(name: string, opts?: RequestOptions): Promise<AuthTokenCreated> {
  return apiRequest<AuthTokenCreated>(
    "/api/auth/tokens",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ name }),
    },
    opts,
  );
}

/** revoke a device token; revoking the session's own account answers 409 */
export function revokeToken(id: string, opts?: RequestOptions): Promise<{ ok: boolean }> {
  return apiRequest<{ ok: boolean }>(
    `/api/auth/tokens/${encodeURIComponent(id)}`,
    { method: "DELETE" },
    opts,
  );
}

/** POST /api/auth/tokens/<id>/reveal — the answer carries the recovered
 *  secret (encrypted storage, user decision 2026-12-26: the SAME secret the
 *  creation answer showed) and a FRESH one-time provision code (TTL 10 min)
 *  so the dialog QR is scannable immediately. A legacy account (created
 *  before encrypted storage) answers 409: its secret is not recoverable. */
export interface AuthTokenRevealed {
  secret: string;
  name: string;
  /** fresh one-time kiosk provisioning code: the dialog QR encodes the
   *  provision URL below, never the secret; a new code on every open */
  provision_code: string;
}

/** recover a device secret and mint its fresh provisioning code; requires a
 *  session (the middleware protects the mutation route) */
export function revealToken(id: string, opts?: RequestOptions): Promise<AuthTokenRevealed> {
  return apiRequest<AuthTokenRevealed>(
    `/api/auth/tokens/${encodeURIComponent(id)}/reveal`,
    { method: "POST" },
    opts,
  );
}

/** POST /api/auth/tokens/<id>/pair-url — the «URL для браузера» row of the
 *  reveal dialog (user request 2026-12-26): recovers the stored secret and
 *  mints a FRESH one-time pair URL (TTL 60 s) that signs a browser in as
 *  this device — the same pair flow the creation answer's pair_url feeds. */
export interface AuthTokenPairUrl {
  ok: boolean;
  pair_url: string;
}

/** issue a fresh browser pair URL for an existing device; requires a session
 *  (the middleware protects the mutation route). Same contract as
 *  revealToken: 404 unknown/revoked, 409 legacy account (its secret cannot
 *  be recovered), 500 broken store. */
export function issuePairUrl(id: string, opts?: RequestOptions): Promise<AuthTokenPairUrl> {
  return apiRequest<AuthTokenPairUrl>(
    `/api/auth/tokens/${encodeURIComponent(id)}/pair-url`,
    { method: "POST" },
    opts,
  );
}

/** The kiosk provisioning URL encoded in the «Доступ» QR: the rig base URL
 *  the user sees (window.location.origin) plus the one-time provision code
 *  in the #prov fragment. The kiosk app scans it, reads the fragment and
 *  exchanges the code over the network (POST /api/auth/provision) for its
 *  secret — the secret itself never travels in the QR. */
export function provisionUrl(origin: string, code: string): string {
  return `${origin}/#prov=${code}`;
}

/** Extract the one-time pairing code from a location hash (#pair=<code>):
 *  the QR flow lands on this fragment. null when the hash carries no pair
 *  entry or an empty code. Percent-decoding follows URLSearchParams rules
 *  (the backend's token_urlsafe codes need none of it). */
export function parsePairCode(hash: string): string | null {
  const body = hash.startsWith("#") ? hash.slice(1) : hash;
  if (body === "") return null;
  let params: URLSearchParams;
  try {
    params = new URLSearchParams(body);
  } catch {
    return null;
  }
  const code = params.get("pair");
  return code !== null && code.trim() !== "" ? code : null;
}

/** Scrub the pair fragment from the URL WITHOUT a navigation and WITHOUT a
 *  history entry: the secret code must not survive in history, logs or a
 *  later reload. replaceState keeps everything but the fragment. */
export function clearPairHash(): void {
  const { pathname, search } = window.location;
  window.history.replaceState(window.history.state, "", `${pathname}${search}`);
}

/** Does the rig serve its CA certificate (/api/tls/ca)? The login modal
 *  and the header chip show the download link only when the answer is yes:
 *  the endpoint answers 404 while TLS is not configured. Any other failure
 *  (rig down, proxy error) reads as «no» — the link would only lead to an
 *  error page. */
export async function probeTlsCa(opts?: RequestOptions): Promise<boolean> {
  const { signal = null, timeoutMs = 5000 } = opts ?? {};
  const guard = withTimeout(signal, timeoutMs);
  try {
    const res = await fetch("/api/tls/ca", { signal: guard.signal });
    return res.ok;
  } catch {
    return false;
  } finally {
    guard.cancel();
  }
}

/** Parse a device timestamp from the tokens API into a Date: the contract
 *  carries epoch seconds (a number) or an ISO string, both tolerated; a
 *  millisecond-scale number is accepted too. null / 0 / negative / garbage
 *  read as «no activity yet» (null). */
export function parseDeviceTime(raw: number | string | null | undefined): Date | null {
  if (raw === null || raw === undefined) return null;
  if (typeof raw === "number") {
    if (!Number.isFinite(raw) || raw <= 0) return null;
    return new Date(raw < 1e12 ? raw * 1000 : raw);
  }
  const text = raw.trim();
  if (text === "") return null;
  const asNumber = Number(text);
  if (Number.isFinite(asNumber) && asNumber > 0) {
    return new Date(asNumber < 1e12 ? asNumber * 1000 : asNumber);
  }
  const d = new Date(text);
  return Number.isNaN(d.getTime()) ? null : d;
}

/** Device-list formatter: the timestamp rendered in the row's locale, or
 *  null when the value carries no time (the row then prints «не было»). */
export function formatDeviceTime(
  raw: number | string | null | undefined,
  locale: string,
): string | null {
  const d = parseDeviceTime(raw);
  return d === null
    ? null
    : d.toLocaleString(locale, {
        day: "2-digit",
        month: "short",
        year: "numeric",
        hour: "2-digit",
        minute: "2-digit",
      });
}
