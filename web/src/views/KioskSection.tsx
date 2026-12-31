// Body of the «Киоск (APK)» settings block: the staged release version
// (GET /api/kiosk/version — the same manifest the kiosk apps poll for
// self-update), its download link and QR, so a phone downloads and installs
// the kiosk app without adb. Two legs, the same pair the «Доступ» QRs use:
// the page-origin link (works from the LAN the page is opened from) and,
// while the relay is up, a second «Через хаб» link + QR on the hub's public
// origin — the hub relays /api/kiosk/apk without a relay token (whitelist
// of vps-hub/src/whitelist.rs, user decision 2026-12-28), so that leg works
// from any network. When the page itself is served through the hub the two
// legs coincide and only one row/QR renders. The state decision is pure
// (kioskRelease.ts); this component only renders it. The QR column reuses
// the .access-qr classes: the white QR card is view-independent. Both QRs
// hide behind spoilers (2026-12-30: one open per group, default closed);
// their targets are STATIC download URLs without a one-time code, so they
// carry NO regeneration scheduler (see the render site).

import { useEffect, useRef, useState } from "react";
import QRCode from "qrcode";
import type { KioskRelease } from "../api/kiosk";
import { copyText } from "../components/clipboard";
import { QrSpoiler, useSpoilerAccordion } from "../components/qrSpoiler";
import { Badge } from "../components/ui";
import { t, useLang } from "../i18n";
import { apkUrl, isHubOrigin, releaseView } from "./kioskRelease";

// the QR source size, the same as the «Доступ» QRs (styles.css caps the
// display size at the container width; the square ratio holds)
const QR_PX = 800;

/** one QR data URL for one target: the shared QRCode.toDataURL options and
 *  a disposed-guard so a slow render cannot land after the target moved on
 *  (the «Доступ» pattern); a null target resets without rendering */
function useQrDataUrl(target: string | null): string | null {
  const [url, setUrl] = useState<string | null>(null);
  useEffect(() => {
    if (target === null) {
      setUrl(null);
      return;
    }
    let disposed = false;
    QRCode.toDataURL(target, { margin: 1, width: QR_PX, errorCorrectionLevel: "M" })
      .then((data) => {
        if (!disposed) setUrl(data);
      })
      .catch(() => {
        if (!disposed) setUrl(null);
      });
    return () => {
      disposed = true;
    };
  }, [target]);
  return url;
}

export interface KioskSectionProps {
  /** the last successful manifest, or null when none arrived yet */
  release: KioskRelease | null;
  /** the error of the last load attempt (cleared once a load succeeds) */
  loadErr: string | null;
  /** a fetch is in flight — the refresh button waits for it */
  busy: boolean;
  onRefresh: () => void;
  /** the hub's public origin while the relay is up (null otherwise): the
   *  second «Через хаб» row and QR appear with it */
  hubPublicUrl: string | null;
}

export function KioskSection({
  release,
  loadErr,
  busy,
  onRefresh,
  hubPublicUrl,
}: KioskSectionProps) {
  // the language switch re-renders the block (same as every t() consumer)
  useLang();
  const view = releaseView(release, loadErr);
  // the page origin drives the first link; read at render, a reload picks
  // up a new origin without any state
  const origin = window.location.origin;
  const lanUrl = apkUrl(origin);
  const throughHub = isHubOrigin(origin, hubPublicUrl);
  // the hub leg exists only when the relay is up AND the page is not served
  // through the hub already (then the first row IS the hub row)
  const hubUrl = hubPublicUrl === null ? null : apkUrl(hubPublicUrl);
  const showHubRow = hubUrl !== null && hubUrl !== "" && !throughHub;

  const [copied, setCopied] = useState<"lan" | "hub" | null>(null);
  const [copyFailed, setCopyFailed] = useState(false);
  const copiedTimer = useRef<number | null>(null);
  // the QR spoilers (2026-12-30): one accordion for the two QR slots —
  // default CLOSED, opening one closes the sibling, so at most one QR is
  // on the page at any moment
  const [openQr, toggleQr] = useSpoilerAccordion();
  const qrLan = useQrDataUrl(view.state === "ready" && lanUrl !== "" ? lanUrl : null);
  const qrHub = useQrDataUrl(view.state === "ready" && showHubRow ? hubUrl : null);

  // the copied countdown dies with the component
  useEffect(
    () => () => {
      if (copiedTimer.current !== null) window.clearTimeout(copiedTimer.current);
    },
    [],
  );

  // one timer at a time: a second copy restarts the countdown (the
  // «Доступ» pattern)
  const copy = async (what: "lan" | "hub", text: string) => {
    const ok = await copyText(text);
    if (!ok) {
      setCopyFailed(true);
      return;
    }
    setCopyFailed(false);
    setCopied(what);
    if (copiedTimer.current !== null) window.clearTimeout(copiedTimer.current);
    copiedTimer.current = window.setTimeout(
      () => setCopied((c) => (c === what ? null : c)),
      2000,
    );
  };

  return (
    <div className="settings-kiosk">
      {/* line 1: the state chip, a stale note when a refresh failed after a
          successful load, and the refresh button */}
      <div className="settings-kiosk-status">
        <Badge tone={view.tone}>
          {view.text ?? t(view.labelKey ?? "common.loading")}
        </Badge>
        {loadErr !== null && release !== null && (
          <span className="settings-kiosk-stale">
            {t("settings.kioskStale", { error: loadErr })}
          </span>
        )}
        <button
          type="button"
          className="btn btn-sm settings-kiosk-refresh"
          disabled={busy}
          onClick={onRefresh}
        >
          {t("settings.retry")}
        </button>
      </div>

      {/* the first load failed and there is nothing to fall back on */}
      {view.state === "error" && (
        <div className="alert alert-err">
          <span>{t("settings.kioskLoadFailed", { error: loadErr ?? "" })}</span>
        </div>
      )}

      {/* no release staged: the download link would 404, so it stays hidden */}
      {view.state === "none" && (
        <div className="settings-help">{t("settings.kioskNoneHint")}</div>
      )}

      {view.state === "ready" && release !== null && (
        <>
          <div className="settings-kiosk-facts">
            <div className="settings-kiosk-fact">
              <span className="settings-kiosk-factlabel">{t("settings.kioskVersion")}</span>
              <span className="mono">
                {release.versionName !== "" ? release.versionName : "—"} ({release.versionCode})
              </span>
            </div>
            <div className="settings-kiosk-fact">
              <span className="settings-kiosk-factlabel">{t("settings.kioskDownload")}</span>
              <span className="mono settings-kiosk-url">{lanUrl}</span>
              <button
                type="button"
                className="btn btn-sm"
                onClick={() => void copy("lan", lanUrl)}
              >
                {copied === "lan" ? t("settings.kioskCopied") : t("settings.kioskCopy")}
              </button>
            </div>
            {/* the second leg: the hub's public origin, works from any
                network (the hub relays the APK path without a token) */}
            {showHubRow && hubUrl !== null && (
              <div className="settings-kiosk-fact">
                <span className="settings-kiosk-factlabel">{t("settings.kioskHubRow")}</span>
                <span className="mono settings-kiosk-url">{hubUrl}</span>
                <button
                  type="button"
                  className="btn btn-sm"
                  onClick={() => void copy("hub", hubUrl)}
                >
                  {copied === "hub" ? t("settings.kioskCopied") : t("settings.kioskCopy")}
                </button>
              </div>
            )}
          </div>
          {copyFailed && (
            <div className="settings-help settings-kiosk-copyfail">
              {t("settings.kioskCopyFailed")}
            </div>
          )}
          {/* the page opened through the hub: the LAN leg cannot be built
              from here (the rig's LAN address is not visible), the rows
              above already point at the hub and work from anywhere */}
          {throughHub && (
            <div className="settings-help">{t("settings.kioskHubOnly")}</div>
          )}
          {/* the QR column: the same centered layout and white QR card as
              the «Доступ» codes (the access-qr classes are view-neutral).
              Both QRs hide behind spoilers (2026-12-30): one accordion for
              the two slots, default closed, one QR on the page at a time.
              NO regeneration scheduler here: these QRs encode STATIC
              download URLs (apkUrl of the page origin / the hub origin) —
              they carry no one-time code, so nothing about them can expire
              (owner request 2026-12-30 scoped the auto-regeneration to the
              code-bearing «Доступ» surfaces). */}
          <div className="settings-kiosk-qrrow">
            <QrSpoiler
              id="kiosk-qr-lan"
              open={openQr === "lan"}
              onToggle={() => toggleQr("lan")}
              title={t("settings.kioskQrSpoilerTitle")}
            >
              <div className="access-qr-row">
                {qrLan !== null ? (
                  <img
                    className="access-qr"
                    src={qrLan}
                    alt={t("settings.kioskQrAlt")}
                    width={QR_PX}
                    height={QR_PX}
                  />
                ) : (
                  <div className="access-qr access-qr-empty">{t("common.loading")}</div>
                )}
                <div className="hint">{t("settings.kioskHint")}</div>
              </div>
            </QrSpoiler>
            {showHubRow && (
              <QrSpoiler
                id="kiosk-qr-hub"
                open={openQr === "hub"}
                onToggle={() => toggleQr("hub")}
                title={t("settings.kioskHubQrSpoilerTitle")}
              >
                <div className="access-qr-row">
                  <div className="settings-kiosk-qrtitle">{t("settings.kioskHubQrTitle")}</div>
                  {qrHub !== null ? (
                    <img
                      className="access-qr"
                      src={qrHub}
                      alt={t("settings.kioskHubQrAlt")}
                      width={QR_PX}
                      height={QR_PX}
                    />
                  ) : (
                    <div className="access-qr access-qr-empty">{t("common.loading")}</div>
                  )}
                  <div className="hint">{t("settings.kioskHubHint")}</div>
                </div>
              </QrSpoiler>
            )}
          </div>
        </>
      )}
    </div>
  );
}
