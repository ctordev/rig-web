// WireGuard toggle in the topbar: a slider, not a button. The state is the
// channel's, not the interface's: up with a fresh handshake reads as on, up
// with a stale one as amber (up but not passing traffic), a failing toggle paints
// the track red. The control exists only where a wg-quick config does.
// Toggling takes TWO presses (useArmConfirm): `wg-quick down` drops the
// tunnel routes the access to the rig runs through.

import { useRef, useState } from "react";
import { errorText, fetchVpnStatus, usePoll, vpnAction, type VpnStatus } from "../api";
import { t, useLang } from "../i18n";
import { useArmConfirm } from "./useArmConfirm";

const FRESH_S = 180;

export function VpnToggle() {
  const [vpn, setVpn] = useState<VpnStatus | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // once the backend has answered "not configured" the control stays
  // hidden for good: stop polling instead of asking every 5 s
  const [unconfigured, setUnconfigured] = useState(false);
  // a poll answer must not land over a toggle: `genRef` bumps when an action
  // starts, so a poll that began before it is discarded; `busyRef` covers the
  // answers of polls that began while the action runs (the poll closure reads
  // state, the refs are the live truth inside .then)
  const genRef = useRef(0);
  const busyRef = useRef(false);
  // language subscription: the tooltip re-renders on a switch
  useLang();
  const arm = useArmConfirm<"vpn">();
  const armed = arm.armed === "vpn";

  usePoll((signal, isCurrent) => {
    const gen = genRef.current;
    // return the promise: usePoll's in-flight guard only schedules the next
    // tick after this settles, so a slow status call cannot pile up
    return fetchVpnStatus({ signal })
      .then((s) => {
        if (!isCurrent() || busyRef.current || gen !== genRef.current) return;
        setVpn(s);
        setErr(null);
        if (!s.configured) setUnconfigured(true);
      })
      .catch(() => {
        // a transient poll failure keeps the last known state: dropping it
        // would hide the toggle during the outage
      });
  }, 5000, { enabled: !unconfigured });

  if (!vpn?.configured) return null;

  const fresh = vpn.handshake_age_s != null && vpn.handshake_age_s < FRESH_S;
  const state = err ? "err" : armed ? "armed" : !vpn.up ? "off" : fresh ? "on" : "stale";
  const title = [
    t("vpn.iface", { iface: vpn.iface }),
    vpn.up
      ? t("vpn.up", { rx: vpn.rx_mib ?? 0, tx: vpn.tx_mib ?? 0 })
      : t("vpn.down"),
    vpn.handshake_age_s != null
      ? t("vpn.handshake", { seconds: Math.round(vpn.handshake_age_s) })
      : t("vpn.noHandshake"),
    vpn.endpoint ? t("vpn.peer", { endpoint: vpn.endpoint }) : null,
    armed
      ? t("vpn.armedTip")
      : err ?? t("vpn.idleTip"),
  ].filter(Boolean).join(" · ");

  const toggle = (up: boolean) => {
    genRef.current += 1; // stale poll answers: see genRef above
    busyRef.current = true;
    setBusy(true);
    setErr(null);
    vpnAction(up)
      .then((r) => setVpn(r.status))
      .catch((e) => setErr(errorText(e)))
      .finally(() => {
        busyRef.current = false;
        setBusy(false);
      });
  };

  return (
    <label className="switch" data-state={state} data-tip={title}>
      <input
        type="checkbox"
        checked={vpn.up}
        disabled={busy}
        // the first click only arms; a second one within 5 s fires wg-quick.
        // The checkbox is controlled: while armed it snaps back to vpn.up
        onChange={(e) => {
          if (!arm.press("vpn")) return;
          toggle(e.target.checked);
        }}
      />
      <span className="switch-track">
        <span className="switch-knob" />
      </span>
      VPN
    </label>
  );
}
