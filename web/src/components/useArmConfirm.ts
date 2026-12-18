// The two-press confirmation every destructive button uses (power, terminal
// kill/restart, daemon restart, stage reset): the first press arms the given
// key, a second press of the SAME key within the window fires.

import { useEffect, useRef, useState } from "react";

/**
 * `press(key)` returns true when the call FIRES (the key was armed and the
 * timer is dropped) and false when it only ARMS the key. Pressing another
 * key re-arms without firing the previous one; the timeout disarms silently.
 * `disarm()` drops the armed key at once. The timer dies with the component.
 */
export function useArmConfirm<K extends string>(timeoutMs = 5000): {
  armed: K | null;
  press: (key: K) => boolean;
  disarm: () => void;
} {
  const [armed, setArmed] = useState<K | null>(null);
  const timer = useRef(0);
  useEffect(() => () => window.clearTimeout(timer.current), []);
  const press = (key: K): boolean => {
    window.clearTimeout(timer.current);
    if (armed === key) {
      setArmed(null);
      return true;
    }
    setArmed(key);
    timer.current = window.setTimeout(() => setArmed(null), timeoutMs);
    return false;
  };
  const disarm = (): void => {
    window.clearTimeout(timer.current);
    setArmed(null);
  };
  return { armed, press, disarm };
}
