// The guard around the direct load() calls that race the polling loop:
// usePoll hands every tick a signal + isCurrent, and a call after an action
// (a save, a period switch, a created session) must not let a stale answer
// overwrite the fresh state.

import { useCallback, useEffect, useRef } from "react";

export interface GuardedFetchOptions {
  /** a newer call cancels the request in flight instead of merely superseding
   *  it (the model list reloads after every action) */
  abortPrevious?: boolean;
  /** a call while one is in flight is dropped instead of superseding it (the
   *  terminal registry: poll and post-action refresh must not overlap) */
  skipIfBusy?: boolean;
}

/**
 * `load(signal?, isCurrent?)` runs the task with the caller's signal (or the
 * hook's own controller when `abortPrevious` is set — the caller's signal is
 * relayed into it, never replaced by it) and an `isCurrent` that is false
 * once the run was superseded, aborted, or unmounted — the task checks it
 * before touching state.
 */
export function useGuardedFetch(
  task: (signal: AbortSignal | undefined, isCurrent: () => boolean) => unknown,
  opts: GuardedFetchOptions = {},
): {
  load: (signal?: AbortSignal, isCurrent?: () => boolean) => Promise<void>;
} {
  const taskRef = useRef(task);
  taskRef.current = task;
  const abortPrevious = opts.abortPrevious === true;
  const skipIfBusy = opts.skipIfBusy === true;
  const seqRef = useRef(0);
  const ctlRef = useRef<AbortController | null>(null);
  const busyRef = useRef(0);
  const aliveRef = useRef(true);

  useEffect(() => {
    aliveRef.current = true;
    return () => {
      aliveRef.current = false;
      // a late answer of the torn-down component is dropped, and its
      // request (when the hook owns one) is cancelled
      seqRef.current += 1;
      ctlRef.current?.abort();
      ctlRef.current = null;
    };
  }, []);

  const load = useCallback(
    (signal?: AbortSignal, isCurrent?: () => boolean): Promise<void> => {
      if (!aliveRef.current || (skipIfBusy && busyRef.current > 0)) return Promise.resolve();
      const current = ++seqRef.current;
      if (abortPrevious) {
        ctlRef.current?.abort();
        const ctl = new AbortController();
        const outer = signal;
        if (outer?.aborted) {
          ctl.abort();
        } else if (outer) {
          // relay the caller's cancellation into the hook-owned controller:
          // abortPrevious supersedes the previous run, it must not swallow
          // the caller's own abort. The relay is dropped once this run's
          // controller settles for any reason.
          const relay = () => ctl.abort();
          outer.addEventListener("abort", relay, { once: true });
          ctl.signal.addEventListener(
            "abort",
            () => outer.removeEventListener("abort", relay),
            { once: true },
          );
        }
        ctlRef.current = ctl;
        signal = ctl.signal;
      }
      const effSignal = signal;
      const check = () =>
        aliveRef.current &&
        seqRef.current === current &&
        !effSignal?.aborted &&
        (isCurrent ? isCurrent() : true);
      busyRef.current += 1;
      return (async () => {
        try {
          await taskRef.current(effSignal, check);
        } catch {
          /* the task renders its own error state */
        } finally {
          busyRef.current -= 1;
        }
      })();
    },
    [abortPrevious, skipIfBusy],
  );

  return { load };
}
