// WireGuard toggle in the topbar, next to the theme switch: a slider, not a
// button — one click flips wg-quick up/down on the rig. The state is the
// channel's, not the interface's: up with a fresh handshake reads as on, up
// with a stale one as amber («поднят, но не несёт»), a failing toggle paints
// the track red with the reason in the tooltip. The whole control exists only
// where a wg-quick config does (the backend hides it otherwise).

import { useState } from "react";
import { errorText, fetchVpnStatus, usePoll, vpnAction, type VpnStatus } from "../api";

const FRESH_S = 180;

export function VpnToggle() {
  const [vpn, setVpn] = useState<VpnStatus | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  usePoll((signal) => {
    fetchVpnStatus({ signal })
      .then((s) => {
        setVpn(s);
        setErr(null);
      })
      .catch(() => {
        // a transient poll failure keeps the last known state: dropping it
        // would hide the toggle from the header for the outage and pop it
        // back afterwards. Only an explicit configured=false (or a status
        // that never arrived) hides the control
      });
  }, 5000);

  if (!vpn?.configured) return null;

  const fresh = vpn.handshake_age_s != null && vpn.handshake_age_s < FRESH_S;
  const state = err ? "err" : !vpn.up ? "off" : fresh ? "on" : "stale";
  const title = [
    `интерфейс ${vpn.iface}`,
    vpn.up
      ? `поднят: rx ${vpn.rx_mib ?? 0} / tx ${vpn.tx_mib ?? 0} МиБ`
      : "опущен",
    vpn.handshake_age_s != null
      ? `handshake ${Math.round(vpn.handshake_age_s)} с назад`
      : "handshake: нет",
    vpn.endpoint ? `peer ${vpn.endpoint}` : null,
    err ?? "клик — включить/выключить (wg-quick)",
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
        onChange={(e) => toggle(e.target.checked)}
      />
      <span className="switch-track">
        <span className="switch-knob" />
      </span>
      VPN
    </label>
  );
}