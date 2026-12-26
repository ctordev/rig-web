// «Доступ» block (Settings tab): the device-token registry behind the auth
// plan — list with created / last-activity stamps, add-device (the secret,
// the kiosk provisioning QR and the phone pair link appear ONCE), two-click
// revoke. The Settings tab renders it inside a SettingsBlock spoiler whose
// head owns the title and caret, so this component contributes only the body
// content: settings rows + Badge, no card head of its own. The QR encodes
// the provisioning URL (origin + one-time provision code) for the kiosk app;
// the pair link stays a copyable text row for phone web login. Renders
// NOTHING while authorization is disabled: the block exists only where the
// rig answers enabled:true.

import { useEffect, useState } from "react";
import QRCode from "qrcode";
import { errorText, listTokens, usePoll, createToken, revokeToken } from "../api";
import {
  formatDeviceTime,
  provisionUrl,
  type AuthToken,
  type AuthTokenCreated,
} from "../api";
import { authUiEnabled, useAuthStatus } from "../authStatus";
import { t, useLang } from "../i18n";
import { Badge, EmptyState } from "./ui";
import { useArmConfirm } from "./useArmConfirm";
import { useGuardedFetch } from "./useGuardedFetch";

// clipboard write with the legacy fallback: the async clipboard API needs a
// secure context (https or localhost), and the rig serves plain http on the
// LAN before TLS is switched on
async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    /* fall through to the legacy path */
  }
  try {
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.setAttribute("readonly", "");
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    ta.select();
    const ok = document.execCommand("copy");
    document.body.removeChild(ta);
    return ok;
  } catch {
    return false;
  }
}

/** the gated wrapper: nothing at all while authorization is disabled. The
 *  Settings tab gates its whole SettingsBlock on the same predicate (so the
 *  block header hides too); this internal gate keeps the contract for any
 *  other consumer of the component. */
export function AccessCard() {
  const status = useAuthStatus();
  if (!authUiEnabled(status)) return null;
  return <AccessPanel />;
}

function AccessPanel() {
  // language subscription: the row stamps re-render on a switch
  const lang = useLang();
  const locale = lang === "ru" ? "ru-RU" : "en-US";

  const [tokens, setTokens] = useState<AuthToken[] | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const [newName, setNewName] = useState("");
  const [adding, setAdding] = useState(false);
  // the just-created token: the ONLY place its secret, provision code and
  // pair URL exist
  const [created, setCreated] = useState<AuthTokenCreated | null>(null);
  const [qr, setQr] = useState<string | null>(null);
  const [copied, setCopied] = useState<"secret" | "pair" | null>(null);
  // second-click confirmation for the revoke buttons, like the power ones
  const arm = useArmConfirm<string>();

  // the poll and the post-action refresh merge the same list, so a refresh
  // overlapping an in-flight one is dropped (the shared guard's skipIfBusy)
  const { load: refresh } = useGuardedFetch(
    async (signal, isCurrent) => {
      try {
        const list = await listTokens({ signal });
        if (!isCurrent()) return;
        setTokens(list);
        setErr(null);
      } catch (e) {
        if (!isCurrent()) return;
        setErr(errorText(e));
      }
    },
    { skipIfBusy: true },
  );

  // first load + a slow poll: the registry changes in other windows too
  useEffect(() => {
    void refresh();
  }, [refresh]);
  usePoll((signal, isCurrent) => refresh(signal, isCurrent), 10_000, {
    immediate: false,
  });

  // the provisioning QR renders once per created token: the rig base URL the
  // user sees plus the one-time provision code (never the secret) — the
  // kiosk app scans it and exchanges the code for its own secret; a failed
  // render leaves the copy-link fallback (the hints next to it explain both)
  useEffect(() => {
    if (created === null) {
      setQr(null);
      return;
    }
    let disposed = false;
    QRCode.toDataURL(
      provisionUrl(window.location.origin, created.provision_code),
      { margin: 1, width: 232, errorCorrectionLevel: "M" },
    )
      .then((url) => {
        if (!disposed) setQr(url);
      })
      .catch(() => {
        if (!disposed) setQr(null);
      });
    return () => {
      disposed = true;
    };
  }, [created]);

  const copy = async (what: "secret" | "pair", text: string) => {
    const ok = await copyText(text);
    if (!ok) {
      setErr(t("access.copyFailed"));
      return;
    }
    setCopied(what);
    window.setTimeout(() => setCopied((c) => (c === what ? null : c)), 2000);
  };

  const add = async () => {
    const name = newName.trim();
    if (name === "" || adding) return;
    setAdding(true);
    setErr(null);
    try {
      const r = await createToken(name);
      setCreated(r);
      setNewName("");
      await refresh();
    } catch (e) {
      setErr(errorText(e));
    } finally {
      setAdding(false);
    }
  };

  const revoke = async (id: string) => {
    // first click only arms; a second click within 5 s fires the revoke
    if (!arm.press(id)) return;
    try {
      await revokeToken(id);
      setErr(null);
      // drop the row at once; the refresh corrects the rest
      setTokens((prev) => (prev === null ? prev : prev.filter((tk) => tk.id !== id)));
      void refresh();
    } catch (e) {
      // 409 (revoking your own session) lands here with the backend's reason
      setErr(errorText(e));
      arm.disarm();
    }
  };

  // the spoiler head owns the title and its note slot stays empty (no
  // dirty-edits counter for this block), so no head badge rides along
  return (
    <>
      {err && <div className="alert alert-err">{err}</div>}

      <div className="settings-rows">
        {tokens !== null && tokens.length === 0 && (
          <EmptyState title={t("access.empty")} />
        )}
        {(tokens ?? []).map((tk) => {
          const createdText =
            formatDeviceTime(tk.created_at, locale) ?? t("access.never");
          const lastText =
            formatDeviceTime(tk.last_used_at, locale) ?? t("access.never");
          const armed = arm.armed === tk.id;
          return (
            <div key={tk.id} className="settings-row access-row">
              <div className="settings-keyrow">
                <b className="access-device-name">{tk.name}</b>
                <Badge tone="dim">{t("access.created", { when: createdText })}</Badge>
                <Badge tone="dim">{t("access.lastUsed", { when: lastText })}</Badge>
                <button
                  type="button"
                  className={`btn btn-sm access-revoke${armed ? " btn-danger" : ""}`}
                  data-tip={t("access.revokeTip")}
                  aria-label={t("access.revokeAria", { name: tk.name })}
                  onClick={() => void revoke(tk.id)}
                >
                  {armed ? t("access.revokeArmed") : t("access.revoke")}
                </button>
              </div>
            </div>
          );
        })}
      </div>

      {/* the just-created token: secret + kiosk QR + phone pair link, shown ONCE */}
      {created !== null && (
        <div className="settings-row access-created">
          <div className="access-created-title">
            {t("access.createdTitle", { name: created.name })}
          </div>
          <div className="hint">{t("access.secretOnce")}</div>
          <div className="access-secret-row">
            <code className="access-secret mono" aria-label={t("access.secretAria")}>
              {created.secret}
            </code>
            <button
              type="button"
              className="btn btn-sm"
              onClick={() => void copy("secret", created.secret)}
            >
              {copied === "secret" ? t("access.copied") : t("access.copy")}
            </button>
          </div>
          <div className="access-qr-row">
            {qr !== null ? (
              <img
                className="access-qr"
                src={qr}
                alt={t("access.qrAlt")}
                width={116}
                height={116}
              />
            ) : (
              <div className="access-qr access-qr-empty">{t("common.loading")}</div>
            )}
            <div className="access-qr-side">
              <div className="hint">{t("access.qrHint")}</div>
              {/* the pair link stays a text row: the phone web login opens it */}
              <div className="access-pair-row">
                <code className="access-pair-url mono">{created.pair_url}</code>
                <button
                  type="button"
                  className="btn btn-sm"
                  onClick={() => void copy("pair", created.pair_url)}
                >
                  {copied === "pair" ? t("access.copied") : t("access.copyPair")}
                </button>
              </div>
              <div className="hint">{t("access.pairHint")}</div>
            </div>
          </div>
          <div>
            <button type="button" className="btn btn-sm" onClick={() => setCreated(null)}>
              {t("access.done")}
            </button>
          </div>
        </div>
      )}

      {/* add-device row: name in, secret + kiosk QR + pair link out */}
      <div className="settings-row access-add">
        <div className="access-add-form">
          <input
            type="text"
            className="access-name-input"
            value={newName}
            placeholder={t("access.namePlaceholder")}
            aria-label={t("access.nameAria")}
            maxLength={64}
            disabled={adding}
            onChange={(e) => setNewName(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter") {
                e.preventDefault();
                void add();
              }
            }}
          />
          <button
            type="button"
            className="btn btn-sm btn-primary"
            disabled={adding || newName.trim() === ""}
            onClick={() => void add()}
          >
            {adding ? t("access.adding") : t("access.add")}
          </button>
        </div>
        <div className="hint">{t("access.addHint")}</div>
      </div>
    </>
  );
}
