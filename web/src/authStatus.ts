// Auth UI state: the status store (module state + listener set + a
// useSyncExternalStore hook — the pattern theme.ts uses) plus the plumbing
// the header chip, the «Доступ» card and the login modal share: who asks
// the modal to open (the chip's «Войти» button, a failed pair-code
// exchange) and what it should warn about.
//
// The central 401 gate does NOT come through here: api/client.ts parks on
// awaitLogin() (api/authFlow.ts) with its own resolver; the modal layer in
// AuthGate.tsx installs that flow and renders the modal for both sources.
//
// Leaf-safe: no DOM at module evaluation, the node tests bundle it.

import { useSyncExternalStore } from "react";
import {
  clearPairHash,
  fetchAuthStatus,
  pair,
  parsePairCode,
  probeTlsCa,
  type AuthStatus,
} from "./api/auth";
import { errorText } from "./api/client";
import { t } from "./i18n";

// ---------------------------------------------------------------------------
// status store
// ---------------------------------------------------------------------------

let current: AuthStatus | null = null;
const listeners = new Set<() => void>();

function emit(): void {
  for (const l of listeners) l();
}

export function getAuthStatus(): AuthStatus | null {
  return current;
}

/** Store update with a shallow compare: the status poll answers every few
 *  seconds and an identical answer must not re-render the subscribers. */
export function setAuthStatus(s: AuthStatus | null): void {
  if (current === s) return;
  if (
    current !== null &&
    s !== null &&
    current.enabled === s.enabled &&
    current.authed === s.authed &&
    current.name === s.name
  ) {
    return;
  }
  current = s;
  emit();
}

function subscribe(l: () => void): () => void {
  listeners.add(l);
  return () => {
    listeners.delete(l);
  };
}

/** raw subscription (useAuthStatus wraps it for React): exported for the
 *  node tests, which exercise the store without a renderer */
export function subscribeAuthStatus(l: () => void): () => void {
  return subscribe(l);
}

/** React hook: the auth status, re-rendering the consumer on a change.
 *  null = never answered yet — the chip and the «Доступ» card stay hidden
 *  until the first answer (a rig without auth must not flash controls). */
export function useAuthStatus(): AuthStatus | null {
  return useSyncExternalStore(subscribe, getAuthStatus, () => null);
}

/** The single gating predicate the chip and the «Доступ» card share: the
 *  auth UI exists only where the rig answers enabled:true. null (never
 *  answered) reads as hidden. */
export function authUiEnabled(status: AuthStatus | null | undefined): boolean {
  return status?.enabled === true;
}

/** Fetch + store; errors are swallowed — the subscribers keep the last
 *  known state (the same degradation the VPN toggle uses). */
export async function refreshAuthStatus(signal?: AbortSignal | null): Promise<AuthStatus | null> {
  try {
    const s = await fetchAuthStatus(signal ? { signal } : undefined);
    setAuthStatus(s);
    return s;
  } catch {
    return null;
  }
}

// ---------------------------------------------------------------------------
// CA certificate probe (the «Скачать сертификат» link)
// ---------------------------------------------------------------------------

let tlsAvailable = false;
let tlsProbed = false;

export function getTlsAvailable(): boolean {
  return tlsAvailable;
}

/** Probe the CA endpoint once per page load: TLS is configured at deploy
 *  time, not at runtime, so the answer flips at most once. */
export async function probeTls(): Promise<void> {
  if (tlsProbed) return;
  tlsProbed = true;
  tlsAvailable = await probeTlsCa();
  emit();
}

/** React hook: whether /api/tls/ca serves the CA certificate. */
export function useTlsAvailable(): boolean {
  return useSyncExternalStore(subscribe, getTlsAvailable, () => false);
}

// ---------------------------------------------------------------------------
// login modal requests (chip button, failed pair exchange)
// ---------------------------------------------------------------------------

export interface LoginRequest {
  /** warning shown inside the modal (e.g. a failed pair-code exchange) */
  hint: string | null;
}

// The last request stays pending until the modal layer consumes it: the
// pair exchange can fail before the first render mounts the listener, and
// a request that arrives while a modal is already open is dropped there
// (the subscriber keeps the first request).
let pendingLogin: LoginRequest | null = null;
const openListeners = new Set<(req: LoginRequest) => void>();

/** Ask the global login modal to open (the chip's «Войти» button, a failed
 *  pair exchange). */
export function requestLogin(hint: string | null = null): void {
  pendingLogin = { hint };
  for (const l of openListeners) l(pendingLogin);
}

/** A request that arrived before the modal layer mounted (the pair
 *  exchange beats the first render): delivered once on mount, cleared when
 *  the modal settles. */
export function peekPendingLoginRequest(): LoginRequest | null {
  return pendingLogin;
}

export function clearPendingLoginRequest(): void {
  pendingLogin = null;
}

export function subscribeLoginRequests(fn: (req: LoginRequest) => void): () => void {
  openListeners.add(fn);
  return () => {
    openListeners.delete(fn);
  };
}

// ---------------------------------------------------------------------------
// the #pair=<code> bootstrap (main.tsx calls it once at startup)
// ---------------------------------------------------------------------------

/** Consume a #pair=<code> fragment (the QR flow): exchange it, then scrub
 *  the fragment from the URL BEFORE the exchange settles — the secret code
 *  must not survive in history or logs. On success the store flips to the
 *  paired account; on failure (an expired code is the common case) the
 *  login modal opens with the reason as a hint. */
export async function consumePairHash(): Promise<void> {
  const code = parsePairCode(window.location.hash);
  if (code === null) return;
  clearPairHash();
  try {
    const r = await pair(code);
    setAuthStatus({ enabled: true, authed: true, name: r.name });
    void probeTls();
  } catch (e) {
    requestLogin(t("auth.pairFailed", { error: errorText(e) }));
    await refreshAuthStatus();
  }
}
