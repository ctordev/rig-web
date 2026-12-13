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
      .catch(() => setVpn(null));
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

  return (
    <button
      type="button"
      className="vpn-switch"
      data-state={state}
      disabled={busy}
      title={title}
      aria-label="VPN (WireGuard)"
      aria-pressed={vpn.up}
      onClick={() => {
        setBusy(true);
        setErr(null);
        vpnAction(!vpn.up)
          .then((r) => setVpn(r.status))
          .catch((e) => setErr(errorText(e)))
          .finally(() => setBusy(false));
      }}
    >
      <span className="vpn-switch-track" aria-hidden="true">
        <span className="vpn-switch-knob" />
      </span>
      VPN
    </button>
  );
}