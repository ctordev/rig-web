// WireGuard toggle in the topbar: a slider, not a button. The state is the
// channel's, not the interface's: up with a fresh handshake reads as on, up
// with a stale one as amber («поднят, но не несёт»), a failing toggle paints
// the track red. The control exists only where a wg-quick config does.
// Toggling takes TWO presses (useArmConfirm): `wg-quick down` drops the
// tunnel routes the access to the rig runs through.

import { useState } from "react";
import { errorText, fetchVpnStatus, usePoll, vpnAction, type VpnStatus } from "../api";
import { useArmConfirm } from "./useArmConfirm";

const FRESH_S = 180;

export function VpnToggle() {
  const [vpn, setVpn] = useState<VpnStatus | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // once the backend has answered «не сконфигурировано» the control stays
  // hidden for good: stop polling instead of asking every 5 s
  const [unconfigured, setUnconfigured] = useState(false);
  const arm = useArmConfirm<"vpn">();
  const armed = arm.armed === "vpn";

  usePoll((signal) => {
    fetchVpnStatus({ signal })
      .then((s) => {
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
    `интерфейс ${vpn.iface}`,
    vpn.up
      ? `поднят: rx ${vpn.rx_mib ?? 0} / tx ${vpn.tx_mib ?? 0} МиБ`
      : "опущен",
    vpn.handshake_age_s != null
      ? `handshake ${Math.round(vpn.handshake_age_s)} с назад`
      : "handshake: нет",
    vpn.endpoint ? `peer ${vpn.endpoint}` : null,
    armed
      ? "нажмите ещё раз — подтверждение wg-quick"
      : err ?? "клик — включить/выключить (wg-quick)",
  ].filter(Boolean).join(" · ");

  const toggle = (up: boolean) => {
    setBusy(true);
    setErr(null);
    vpnAction(up)
      .then((r) => setVpn(r.status))
      .catch((e) => setErr(errorText(e)))
      .finally(() => setBusy(false));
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
