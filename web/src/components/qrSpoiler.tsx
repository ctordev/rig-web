// QR spoilers + automatic code regeneration (owner request 2026-12-30:
// «риг веб: qr коды скрой под спойлеры, чтобы не было сразу 2 на 1 странице.
// сделай перегенерацию кода автоматической, если код уже протух.»).
//
// Two contracts live here:
//
// S1 — spoilers: every code-bearing QR renders inside a collapsible spoiler
// (QrSpoiler below); one accordion per page group guarantees at most ONE QR
// visible per group at any moment (opening one closes the sibling), and the
// default state is CLOSED. The reveal dialog stays a focused modal surface
// by design — it does not join the accordion.
//
// S2 — regeneration: every one-time code carries a TTL (provision 600 s,
// pair 60 s — the server docstring values). A VISIBLE surface whose code is
// inside the lead window of expiry (provision 30 s, pair 10 s), or an
// OPENED surface whose code already expired, re-mints through the EXISTING
// session-protected endpoints: provision → POST /api/auth/tokens/<id>/reveal
// (fresh provision_code + the same secret), pair →
// POST /api/auth/tokens/<id>/pair-url (fresh pair_url). NO server change,
// NO new endpoint: the components call the existing api helpers
// revealToken()/issuePairUrl(), nothing is added to api/client.ts. On
// failure the last good code stays on screen with a quiet hint and the next
// tick retries.
//
// KioskSection's two QRs encode STATIC download URLs (apkUrl of the page
// origin / the hub origin) — they carry no one-time code, so they join the
// spoilers (S1) but NEVER the regeneration scheduler (S2); see the comment
// at their render site.
//
// The scheduler core, the accordion reducer and the endpoint mapping are
// PURE functions, pinned by tests/qrSpoiler.test.mjs without a DOM; the
// hooks below are thin React glue around them.

import {
  useCallback,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from "react";

/** the two code-bearing kinds the scheduler knows: a kiosk provisioning
 *  code (QR target, 10-minute window) or a browser pair URL (text row,
 *  60-second window). */
export type CodeKind = "provision" | "pair";

/** TTL of each kind in SECONDS — the server contract values (the provision
 *  code and the pair code docstrings in server/app.py); the client never
 *  invents its own numbers. */
export const CODE_TTL_S: Record<CodeKind, number> = {
  provision: 600,
  pair: 60,
};

/** how early (seconds before expiry) a VISIBLE surface re-mints: provision
 *  30 s, pair 10 s — the fresh code lands while the old one still works, so
 *  a scan/open in flight never meets a dead code. */
export const REGEN_LEAD_S: Record<CodeKind, number> = {
  provision: 30,
  pair: 10,
};

/** the scheduler verdict for one issue epoch:
 *  - fresh: enough life left, do nothing;
 *  - due:   inside the lead window — a VISIBLE surface refetches now;
 *  - stale: the code is gone (age >= ttl) — an OPENED surface refetches
 *           before it shows the code to the user. */
export type CodeState = "fresh" | "due" | "stale";

/** Pure scheduler step: the state of the code issued at `issuedAt` (epoch
 *  ms) as seen at `now` (epoch ms). `issuedAt === null` means no code has
 *  been issued yet (loading/error placeholder): there is nothing to
 *  regenerate, so it reads fresh — the initial load flow owns that code. */
export function codeState(
  issuedAt: number | null,
  now: number,
  kind: CodeKind,
): CodeState {
  if (issuedAt === null) return "fresh";
  const ttlMs = CODE_TTL_S[kind] * 1000;
  const leadMs = REGEN_LEAD_S[kind] * 1000;
  const ageMs = now - issuedAt;
  if (ageMs >= ttlMs) return "stale";
  if (ageMs >= ttlMs - leadMs) return "due";
  return "fresh";
}

/** The policy on top of the verdict: regenerate ONLY while the surface is
 *  visible — a closed spoiler never burns a request. The «opened while
 *  already expired» case falls out of the same predicate: opening flips
 *  visible to true, the stale epoch refetches (the scheduler evaluates
 *  visibility transitions immediately, not only on the interval tick). */
export function needsRegeneration(state: CodeState, visible: boolean): boolean {
  return visible && state !== "fresh";
}

/** The re-mint endpoint per QR kind (the mapping the spec pins): provision
 *  → reveal (the answer carries a FRESH one-time provision_code and the
 *  SAME secret), pair → pair-url (the answer carries a FRESH pair_url).
 *  Both are EXISTING session-protected mutations; the components post them
 *  through the existing api helpers revealToken()/issuePairUrl(), which
 *  build exactly these URLs — api/client.ts stays untouched. */
export function regenEndpoint(kind: CodeKind, tokenId: string): string {
  const base = `/api/auth/tokens/${encodeURIComponent(tokenId)}`;
  return kind === "provision" ? `${base}/reveal` : `${base}/pair-url`;
}

/** Accordion state of one spoiler group: the id of the open spoiler or
 *  null (ALL closed — the default). Holding ONE id at a time IS the S1
 *  guarantee: opening a sibling replaces it in the reducer, so at most one
 *  QR per group is ever visible. */
export type AccordionAction =
  | { type: "toggle"; id: string }
  | { type: "open"; id: string }
  | { type: "close" };

/** Pure accordion step: toggle flips one spoiler (open ↔ closed) and any
 *  other open id is replaced, never kept alongside. */
export function accordionReducer(
  open: string | null,
  action: AccordionAction,
): string | null {
  switch (action.type) {
    case "toggle":
      return open === action.id ? null : action.id;
    case "open":
      return action.id;
    case "close":
      return null;
  }
}

/** The React glue of the reducer: one accordion per spoiler group
 *  (KioskSection lan+hub, AccessCard lan provision + hub provision).
 *  Returns [openId, toggle, close]: toggle drives the spoiler buttons,
 *  close resets the group to the default closed state (the AccessCard done
 *  button uses it so the next created panel starts closed). */
export function useSpoilerAccordion(): [
  string | null,
  (id: string) => void,
  () => void,
] {
  const [open, setOpen] = useState<string | null>(null);
  const toggle = useCallback((id: string) => {
    setOpen((prev) => accordionReducer(prev, { type: "toggle", id }));
  }, []);
  const close = useCallback(() => {
    setOpen((prev) => accordionReducer(prev, { type: "close" }));
  }, []);
  return [open, toggle, close];
}

/** One code-bearing surface registered with the scheduler: the QR/row the
 *  user sees, its kind (TTL + endpoint mapping), the device token its code
 *  re-mints for, its visibility and its issue epoch. The ids of the
 *  surfaces of ONE hook instance must be unique (the in-flight guard keys
 *  on them). */
export interface RegenSurface {
  id: string;
  kind: CodeKind;
  tokenId: string;
  /** true while the surface is on screen (spoiler open, dialog open, row
   *  rendered): only visible surfaces refetch */
  visible: boolean;
  /** epoch ms of the code's issue; null = no code issued yet (the surface
   *  shows its loading placeholder and never regenerates) */
  issuedAt: number | null;
}

/** Scheduler cadence: 5 s is far below the pair lead (10 s), so a due code
 *  never sits expired while its surface stays open, and a failure retry
 *  costs at most one request per 5 s per surface. */
export const REGEN_TICK_MS = 5_000;

/** The regeneration scheduler hook. Every REGEN_TICK_MS — and IMMEDIATELY
 *  whenever a surface's visibility or epoch changes (the «opened while
 *  already stale» case) — it evaluates all registered surfaces; each visible
 *  due/stale one fires the regen callback ONCE (the in-flight set skips a
 *  surface whose fetch is still running, so a slow answer never stacks
 *  requests). Failures stay quiet: the callback keeps the last good code on
 *  screen (its own catch shows the hint string) and the next tick retries.
 *  Returns busy = "a refresh is owed or running" for the quiet
 *  «код устарел — обновляем…» hint next to the QR block. */
export function useQrSpoilerRegen(
  surfaces: RegenSurface[],
  regen: (surface: RegenSurface) => Promise<void>,
): { busy: boolean } {
  const surfacesRef = useRef<RegenSurface[]>(surfaces);
  const regenRef = useRef(regen);
  const inFlight = useRef<Set<string>>(new Set());
  const [busy, setBusy] = useState(false);

  // the refs chase the latest render without re-arming the interval
  useEffect(() => {
    surfacesRef.current = surfaces;
    regenRef.current = regen;
  });

  const evaluate = useCallback(() => {
    const now = Date.now();
    let owed = false;
    for (const s of surfacesRef.current) {
      if (!needsRegeneration(codeState(s.issuedAt, now, s.kind), s.visible)) {
        continue;
      }
      owed = true;
      if (inFlight.current.has(s.id)) continue;
      inFlight.current.add(s.id);
      void Promise.resolve()
        .then(() => regenRef.current(s))
        .catch(() => {
          /* quiet failure: the callback keeps the last good value and shows
             its own hint; the next tick retries */
        })
        .finally(() => {
          inFlight.current.delete(s.id);
        });
    }
    setBusy(owed || inFlight.current.size > 0);
  }, []);

  // visibility/epoch transitions evaluate immediately: a spoiler opened on
  // an already-expired code refetches without waiting for the next tick
  const visKey = surfaces
    .map((s) => `${s.id}:${s.visible ? 1 : 0}:${s.issuedAt === null ? 0 : 1}`)
    .join("|");
  useEffect(() => {
    evaluate();
  }, [evaluate, visKey]);

  useEffect(() => {
    const id = window.setInterval(evaluate, REGEN_TICK_MS);
    return () => window.clearInterval(id);
  }, [evaluate]);

  return { busy };
}

/** One collapsible QR spoiler: a real <button> summary (aria-expanded +
 *  aria-controls, caret flipping with the state) and a region that MOUNTS
 *  only while open — the closed sibling QR leaves the DOM entirely, which
 *  is the at-most-one-QR guarantee (the reducer above owns the policy; this
 *  component renders one slot of a group). The wrapper rides the existing
 *  .settings-row family; the head/body styles live in styles.css. */
export function QrSpoiler({
  id,
  open,
  onToggle,
  title,
  children,
}: {
  /** group-scoped stable id: doubles as the aria id prefix */
  id: string;
  open: boolean;
  onToggle: () => void;
  title: string;
  children: ReactNode;
}) {
  return (
    <div className="settings-row qr-spoiler">
      <button
        type="button"
        id={`${id}-head`}
        className="qr-spoiler-head"
        aria-expanded={open}
        aria-controls={`${id}-body`}
        onClick={onToggle}
      >
        <span className="qr-spoiler-caret" aria-hidden="true">
          {open ? "▾" : "▸"}
        </span>
        <span>{title}</span>
      </button>
      {open && (
        <div
          className="qr-spoiler-body"
          id={`${id}-body`}
          role="region"
          aria-labelledby={`${id}-head`}
        >
          {children}
        </div>
      )}
    </div>
  );
}
