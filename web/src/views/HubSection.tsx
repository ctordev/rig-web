// Body of the «Хаб (релей)» settings block: the relay status (GET
// /api/relay/status — the same source as the «Доступ» chip and its «Через
// хаб» QR) plus, while the relay is OFF, the setup recipe. The block exists
// so the hub leg of the relay is discoverable IN the product: before it,
// enabling the relay meant reading deploy/README.md, because every settings
// block starts collapsed and the RIG_WEB_RELAY_* rows sit locked under
// «Безопасность» with empty values. The state decision is pure (hubStatus.ts);
// this component only renders it. The recipe mirrors vps-hub/README.md
// («Релей-сторона рига») and deploy/README.md — keep the two in sync.

import type { RelayStatus } from "../api";
import { Badge } from "../components/ui";
import { t, useLang } from "../i18n";
import { hubView } from "./hubStatus";

export interface HubSectionProps {
  /** the last successful status, or null when none arrived yet */
  status: RelayStatus | null;
  /** the error of the last load attempt (cleared once a load succeeds) */
  loadErr: string | null;
  /** a fetch is in flight — the refresh button waits for it */
  busy: boolean;
  onRefresh: () => void;
}

export function HubSection({ status, loadErr, busy, onRefresh }: HubSectionProps) {
  // the language switch re-renders the block (same as every t() consumer)
  useLang();
  const view = hubView(status, loadErr);

  return (
    <div className="settings-hub">
      {/* line 1: the state chip, a stale note when a refresh failed after a
          successful load, and the refresh button */}
      <div className="settings-hub-status">
        <Badge tone={view.tone}>{t(view.labelKey)}</Badge>
        {loadErr !== null && status !== null && (
          <span className="settings-hub-stale">
            {t("settings.hubStale", { error: loadErr })}
          </span>
        )}
        <button
          type="button"
          className="btn btn-sm settings-hub-refresh"
          disabled={busy}
          onClick={onRefresh}
        >
          {t("settings.retry")}
        </button>
      </div>

      {/* the first load failed and there is nothing to fall back on */}
      {view.state === "error" && (
        <div className="alert alert-err">
          <span>{t("settings.hubLoadFailed", { error: loadErr ?? "" })}</span>
        </div>
      )}

      {/* enabled: the tunnel facts the status endpoint carries — host:port
          only, never a token (the contract of api/relay.ts) */}
      {status !== null && status.enabled && (
        <div className="settings-hub-facts">
          <div className="settings-hub-fact">
            <span className="settings-hub-factlabel">{t("settings.hubUrl")}</span>
            <span className="mono">{status.url ?? "—"}</span>
          </div>
          {status.public_url !== null && (
            <div className="settings-hub-fact">
              <span className="settings-hub-factlabel">{t("settings.hubPublic")}</span>
              <span className="mono">{status.public_url}</span>
            </div>
          )}
          {status.last_error !== null && (
            <div className="settings-hub-fact settings-hub-fact-err">
              <span className="settings-hub-factlabel">{t("settings.hubLastError")}</span>
              <span>{status.last_error}</span>
            </div>
          )}
          <div className="settings-help">{t("settings.hubOnHint")}</div>
        </div>
      )}

      {/* off: the setup recipe — the whole point of the block. The env names
          and the template are language-neutral (code/pre elements); the
          sentences around them carry the i18n */}
      {view.state === "off" && (
        <div className="settings-hub-off">
          <p className="settings-hub-lead">{t("settings.hubOffLead")}</p>
          <ol className="settings-hub-steps">
            <li>{t("settings.hubStep1")}</li>
            <li>{t("settings.hubStep2")}</li>
            <li>
              {t("settings.hubStep3")}{" "}
              <code>RIG_WEB_RELAY_URL</code>, <code>RIG_WEB_RELAY_TUNNEL_TOKEN</code>,{" "}
              <code>RIG_WEB_RELAY_KIOSK_TOKEN</code>, <code>RIG_WEB_RELAY_CA</code>
              <pre className="settings-hub-tpl">
{`RIG_WEB_RELAY_URL=wss://<HOST>:<PORT>/tunnel
RIG_WEB_RELAY_TUNNEL_TOKEN=<TUNNEL_TOKEN>
RIG_WEB_RELAY_KIOSK_TOKEN=<KIOSK_TOKEN>
RIG_WEB_RELAY_CA=/etc/rig-web/hub-ca.pem`}
              </pre>
              <div className="settings-help">{t("settings.hubTplHint")}</div>
            </li>
            <li>{t("settings.hubStep4")}</li>
          </ol>
        </div>
      )}
    </div>
  );
}
