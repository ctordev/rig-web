// Auth layer: installs the central 401 login gate (api/client.ts parks
// every 401 here until the modal settles), polls /api/auth/status for the
// chip and the «Доступ» card, probes the CA endpoint once the rig says
// authorization is on, and renders the login modal for all three of its
// sources: the gate (with a resolver — the parked requests retry), the
// chip's «Войти» button and a failed pair-code exchange (no resolver).

import { useCallback, useEffect, useRef, useState } from "react";
import { usePoll } from "../api";
import { setLoginFlow, type LoginOutcome } from "../api/authFlow";
import {
  clearPendingLoginRequest,
  peekPendingLoginRequest,
  probeTls,
  refreshAuthStatus,
  subscribeLoginRequests,
  useAuthStatus,
} from "../authStatus";
import { LoginModal } from "./LoginModal";

interface ModalState {
  hint: string | null;
  /** the gate's resolver: null for opens without a parked request */
  resolve: ((outcome: LoginOutcome) => void) | null;
}

// status poll cadence: the chip follows logins/revocations made in other
// windows; the endpoint is cheap and exempt from the 401 gate
const STATUS_POLL_MS = 10_000;

export function AuthGate() {
  const status = useAuthStatus();
  // a pair exchange can fail before the first render mounts the listener:
  // the pending request rides into the initial state (StrictMode-safe —
  // the peek does not consume)
  const [modal, setModal] = useState<ModalState | null>(() => {
    const peeked = peekPendingLoginRequest();
    return peeked === null ? null : { hint: peeked.hint, resolve: null };
  });
  // the ref mirrors the state for the gate callbacks, which run outside
  // the render cycle and must not read a stale closure
  const modalRef = useRef<ModalState | null>(modal);

  const setModalBoth = useCallback((next: ModalState | null) => {
    modalRef.current = next;
    setModal(next);
  }, []);

  // the gate: every ApiError(401) from the REST client parks on this flow.
  // api/authFlow.ts shares ONE pending flow at a time, so openFromGate is
  // called at most once per modal lifetime; the busy branch below is pure
  // defence — it settles a stranded waiter as cancelled instead of parking
  // it forever (its 401 then propagates like a manual cancel).
  useEffect(() => {
    setLoginFlow(
      (hint?: string | null) =>
        new Promise<LoginOutcome>((resolve) => {
          if (modalRef.current !== null) {
            resolve({ ok: false });
            return;
          }
          setModalBoth({ hint: hint ?? null, resolve });
        }),
    );
    return () => setLoginFlow(null);
  }, [setModalBoth]);

  // external open requests (the chip's «Войти», a failed pair exchange):
  // an already-open modal keeps its own hint
  useEffect(
    () =>
      subscribeLoginRequests((req) => {
        if (modalRef.current === null) {
          setModalBoth({ hint: req.hint, resolve: null });
        }
      }),
    [setModalBoth],
  );

  // the chip and the «Доступ» card follow the status poll; errors keep the
  // last known state (refreshAuthStatus swallows them)
  usePoll((signal) => refreshAuthStatus(signal), STATUS_POLL_MS);

  // the CA probe runs once per page load, only where authorization is on
  const enabled = status?.enabled === true;
  useEffect(() => {
    if (enabled) void probeTls();
  }, [enabled]);

  const onDone = useCallback(
    (outcome: LoginOutcome) => {
      clearPendingLoginRequest();
      const cur = modalRef.current;
      setModalBoth(null);
      cur?.resolve?.(outcome);
      // the chip flips at once instead of waiting for the next poll tick
      if (outcome.ok) void refreshAuthStatus();
    },
    [setModalBoth],
  );

  if (modal === null) return null;
  return <LoginModal hint={modal.hint} onDone={onDone} />;
}
