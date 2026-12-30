// «Доступ» block (Settings tab): the device-token registry behind the auth
// plan — list with created / last-activity stamps, add-device (the secret,
// the kiosk provisioning QR and the phone pair link appear ONCE), «Показать»
// on every row (the dialog recovers the stored secret, mints a fresh
// provisioning QR and — below the secret row — offers a fresh browser pair
// URL on demand), two-click revoke. The Settings tab renders it inside a
// SettingsBlock spoiler whose head owns the title and caret, so this
// component contributes only the body content: settings rows + Badge, no
// card head of its own. The QR encodes the provisioning URL (origin +
// one-time provision code) for the kiosk app; the pair link stays a
// copyable text row for phone web login. Renders NOTHING while authorization
// is disabled: the block exists only where the rig answers enabled:true.
// The relay status (GET /api/relay/status) rides the same refresh cycle: the
// chip at the top reports the hub tunnel, and while the relay is up through a
// public hub a SECOND provisioning QR («Через хаб») appears next to the LAN
// one — the same one-time code, the hub's https origin instead of the rig URL.
// QR spoilers + auto-regeneration (owner request 2026-12-30): both created-
// panel QRs hide behind spoilers (one accordion, default closed, one QR per
// page), and every one-time code on this card — the created provision code,
// the created pair URL, the reveal dialog's provision code and its browser
// pair URL — re-mints itself automatically through the EXISTING session-
// protected endpoints (reveal / pair-url) when it is due or expired; the
// mechanics live in components/qrSpoiler.tsx.

import { useEffect, useRef, useState } from "react";
import QRCode from "qrcode";
import {
  ApiError,
  errorText,
  listTokens,
  usePoll,
  createToken,
  revokeToken,
  revealToken,
  fetchRelayStatus,
  relayQrTargets,
  issuePairUrl,
} from "../api";
import {
  formatDeviceTime,
  provisionUrl,
  type AuthToken,
  type AuthTokenCreated,
  type AuthTokenRevealed,
  type RelayStatus,
} from "../api";
import { authUiEnabled, useAuthStatus } from "../authStatus";
import { t, useLang } from "../i18n";
import { Badge, EmptyState, useDialog, type BadgeTone } from "./ui";
import {
  QrSpoiler,
  useSpoilerAccordion,
  useQrSpoilerRegen,
  type RegenSurface,
} from "./qrSpoiler";
import { useArmConfirm } from "./useArmConfirm";
import { useGuardedFetch } from "./useGuardedFetch";
import { copyText } from "./clipboard";

// the provisioning QR pixel size shared by ALL the QRs (creation panel +
// reveal dialog × LAN + hub); styles.css caps the display size at the
// container width, so narrow screens never overflow
const QR_PX = 800;

/**
 * One QR data URL per target: the shared QRCode.toDataURL options, a
 * disposed-guard so a slow render cannot land after a newer target took
 * over, and a failed render resets the URL to null (the hints next to each
 * QR explain the fallback). A null/undefined target resets without
 * rendering.
 */
function useQrDataUrl(
  target: string | null | undefined,
  setUrl: (url: string | null) => void,
): void {
  useEffect(() => {
    if (target == null) {
      setUrl(null);
      return;
    }
    let disposed = false;
    QRCode.toDataURL(
      target,
      { margin: 1, width: QR_PX, errorCorrectionLevel: "M" },
    )
      .then((url) => {
        if (!disposed) setUrl(url);
      })
      .catch(() => {
        if (!disposed) setUrl(null);
      });
    return () => {
      disposed = true;
    };
  }, [target, setUrl]);
}

/** the reveal dialog's state: loading -> ok (the answer + its QR) or error
 *  (the human message — a 409 legacy account gets the localized line,
 *  everything else errorText). issuedAt: the epoch (ms) the answer's
 *  one-time provision code was minted — the regeneration scheduler keys on
 *  it (null while loading/error: nothing to regenerate). */
interface RevealDialogState {
  token: AuthToken;
  answer: AuthTokenRevealed | null;
  error: string | null;
  issuedAt: number | null;
}

/** The reveal dialog's QR target: the FRESH one-time code through the SAME
 *  provisionUrl wrapper as the created-token QR — the kiosk strict parser
 *  (net/ProvisionPayload) accepts only <origin>/#prov=<code> and rejects a
 *  raw code (NOT_HTTPS/NO_FRAGMENT), so the wrapper IS the contract. null
 *  while the dialog has no answer yet (loading/error): useQrDataUrl resets
 *  the QR on null. Exported for the node test pinning the target string. */
export function revealQrTarget(
  answer: AuthTokenRevealed | null | undefined,
): string | null {
  return answer
    ? provisionUrl(window.location.origin, answer.provision_code)
    : null;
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
  // the just-created token: the pair URL exists nowhere else; the secret and
  // the provision code are recoverable again through «Показать» (reveal)
  const [created, setCreated] = useState<AuthTokenCreated | null>(null);
  const [qr, setQr] = useState<string | null>(null);
  const [copied, setCopied] =
    useState<"secret" | "pair" | "reveal" | "browser" | null>(null);
  // the «Показать» dialog: one at a time, null when closed
  const [reveal, setReveal] = useState<RevealDialogState | null>(null);
  const [revealQr, setRevealQr] = useState<string | null>(null);
  // the relay status (GET /api/relay/status): the chip + the hub QRs; null =
  // never answered (the chip hides, like the auth chip does). It rides the
  // token-list refresh cycle below so the chip never drifts from the card
  const [relay, setRelay] = useState<RelayStatus | null>(null);
  // the hub QRs: the created-token panel and the reveal dialog each render
  // one (the same one-time code, the hub's public origin instead of the rig URL)
  const [hubQr, setHubQr] = useState<string | null>(null);
  const [revealHubQr, setRevealHubQr] = useState<string | null>(null);
  // a close bumps the counter: a reveal answer landing after the close must
  // not reopen the dialog
  const revealSeq = useRef(0);
  // second-click confirmation for the revoke buttons, like the power ones
  const arm = useArmConfirm<string>();
  // QR spoilers (2026-12-30): one accordion for the created panel's two QR
  // slots — default CLOSED, opening one closes the sibling
  const [openQr, toggleQr, closeQr] = useSpoilerAccordion();
  // the issue epochs (ms) of the created panel's one-time codes: the
  // provision code (shared by BOTH QRs — the hub variant renders the SAME
  // code) and the pair URL (its own 60 s code). The scheduler resets each
  // epoch when it re-mints that code.
  const [createdIssued, setCreatedIssued] = useState<{
    provision: number;
    pair: number;
  } | null>(null);
  // the quiet failure hint of the regeneration scheduler: the last good
  // code stays on screen, the hint shows until a retry succeeds
  const [regenErr, setRegenErr] = useState<string | null>(null);

  // the poll and the post-action refresh merge the same list, so a refresh
  // overlapping an in-flight one is dropped (the shared guard's skipIfBusy)
  const { load: refresh } = useGuardedFetch(
    async (signal, isCurrent) => {
      // the relay status rides the same refresh cycle as the token list: the
      // chip and the hub QR must not drift from the card data. A relay
      // failure keeps the last known status (the degradation the auth status
      // and the VPN toggle use) and never blanks the registry
      const relayTask = fetchRelayStatus({ signal })
        .then((s) => {
          if (isCurrent()) setRelay(s);
        })
        .catch(() => {
          /* keep the last known relay status */
        });
      try {
        const list = await listTokens({ signal });
        if (!isCurrent()) return;
        setTokens(list);
        setErr(null);
      } catch (e) {
        if (!isCurrent()) return;
        setErr(errorText(e));
      }
      await relayTask;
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
  const createdQrTarget =
    created === null
      ? null
      : provisionUrl(window.location.origin, created.provision_code);
  useQrDataUrl(createdQrTarget, setQr);

  // the dialog QR renders once per reveal answer: the FRESH one-time code
  // (the server mints a new one on every reveal) through the same provisionUrl
  // helper as the created-token QR — never the secret
  useQrDataUrl(revealQrTarget(reveal?.answer), setRevealQr);

  // the hub QR targets: the hub's public origin + the SAME one-time code as
  // the LAN QR (relayQrTargets answers [] while the relay is off, the origin
  // is unknown — a dev ws:// relay — or no code exists: the blocks hide).
  // Keyed on the target string: the poll answers a new status object every
  // tick, but the URL only changes when the code or the origin does
  const hubQrTarget = relayQrTargets(relay, created?.provision_code)[0] ?? null;
  const revealHubQrTarget =
    relayQrTargets(relay, reveal?.answer?.provision_code)[0] ?? null;

  // the created-token panel's hub QR: same provisionUrl machinery and the
  // same pixel size as the LAN QR; a failed render leaves the loading
  // placeholder (the hints next to it explain both QRs)
  useQrDataUrl(hubQrTarget, setHubQr);

  // the dialog's hub QR: the FRESH one-time code from the reveal answer
  // through the same helper; resets to null when the dialog closes
  useQrDataUrl(revealHubQrTarget, setRevealHubQr);

  // the copied badge clears itself after 2 s; the ref + cleanup keep a pending
  // timer from firing after the card unmounted
  const copiedTimer = useRef<number | null>(null);
  useEffect(
    () => () => {
      if (copiedTimer.current !== null) window.clearTimeout(copiedTimer.current);
    },
    [],
  );

  const copy = async (
    what: "secret" | "pair" | "reveal" | "browser",
    text: string,
  ) => {
    const ok = await copyText(text);
    if (!ok) {
      setErr(t("access.copyFailed"));
      return;
    }
    setCopied(what);
    // one timer at a time: a second copy restarts the countdown
    if (copiedTimer.current !== null) window.clearTimeout(copiedTimer.current);
    copiedTimer.current = window.setTimeout(
      () => setCopied((c) => (c === what ? null : c)),
      2000,
    );
  };

  const add = async () => {
    const name = newName.trim();
    if (name === "" || adding) return;
    setAdding(true);
    setErr(null);
    try {
      const r = await createToken(name);
      setCreated(r);
      // both one-time codes are minted by THIS answer: the scheduler epochs
      // start here (2026-12-30)
      setCreatedIssued({ provision: Date.now(), pair: Date.now() });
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

  // «Показать»: recover the stored secret and mint its fresh provisioning
  // code (user decision 2026-12-26). The dialog opens immediately in the
  // loading state; a 409 legacy account shows the localized «not
  // recoverable» line instead of the server's raw English body.
  const revealDevice = async (tk: AuthToken) => {
    const seq = ++revealSeq.current;
    setReveal({ token: tk, answer: null, error: null, issuedAt: null });
    setRevealQr(null);
    try {
      const answer = await revealToken(tk.id);
      if (revealSeq.current !== seq) return; // closed while in flight
      // the answer mints the dialog's fresh provision code: the scheduler
      // epoch starts here (2026-12-30)
      setReveal({ token: tk, answer, error: null, issuedAt: Date.now() });
    } catch (e) {
      if (revealSeq.current !== seq) return;
      setReveal({
        token: tk,
        answer: null,
        error:
          e instanceof ApiError && e.status === 409
            ? t("access.revealLegacy")
            : errorText(e),
        issuedAt: null,
      });
    }
  };

  const closeReveal = () => {
    // bump the sequence: an in-flight answer must not reopen the dialog
    revealSeq.current += 1;
    setReveal(null);
  };

  // -- auto-regeneration of the expired one-time codes (2026-12-30) --------
  // Every callback re-mints through an EXISTING session-protected endpoint
  // (no server change, nothing added to api/client.ts): provision → reveal
  // (the answer carries the SAME secret — encrypted storage, user decision
  // 2026-12-26 — plus a FRESH one-time code), pair → pair-url (a FRESH
  // pair_url). On success the epoch resets (the QR/row rebuilds from the
  // new code); on failure the last good value stays and the quiet hint
  // shows until the next tick's retry succeeds.
  const regenCreatedProvision = async (s: RegenSurface) => {
    try {
      const answer = await revealToken(s.tokenId);
      setCreated((prev) =>
        prev !== null && prev.token.id === s.tokenId
          ? { ...prev, provision_code: answer.provision_code }
          : prev,
      );
      setCreatedIssued((prev) =>
        prev === null ? prev : { ...prev, provision: Date.now() },
      );
      setRegenErr(null);
    } catch {
      setRegenErr(t("access.codeRefreshFailed"));
    }
  };

  const regenCreatedPair = async (s: RegenSurface) => {
    try {
      const issued = await issuePairUrl(s.tokenId);
      setCreated((prev) =>
        prev !== null && prev.token.id === s.tokenId
          ? { ...prev, pair_url: issued.pair_url }
          : prev,
      );
      setCreatedIssued((prev) =>
        prev === null ? prev : { ...prev, pair: Date.now() },
      );
      setRegenErr(null);
    } catch {
      setRegenErr(t("access.codeRefreshFailed"));
    }
  };

  const regenRevealProvision = async (s: RegenSurface) => {
    // capture the dialog sequence: a close/re-open during the flight must
    // drop the late answer (the race revealSeq guards for the open flow)
    const seq = revealSeq.current;
    try {
      const answer = await revealToken(s.tokenId);
      if (revealSeq.current !== seq) return; // closed/re-opened in flight
      setReveal((prev) =>
        prev !== null &&
        prev.answer !== null &&
        prev.token.id === s.tokenId
          ? { ...prev, answer, issuedAt: Date.now() }
          : prev,
      );
      setRegenErr(null);
    } catch {
      if (revealSeq.current !== seq) return;
      setRegenErr(t("access.codeRefreshFailed"));
    }
  };

  // the scheduler surfaces: the created panel's provision code (BOTH QRs
  // share the epoch — they render the same code, so one mint feeds both;
  // the hub slot counts as visible only while its spoiler actually renders,
  // relayQrTargets === null hides it), the created panel's pair URL row (a
  // text row, visible with the panel) and the reveal dialog's provision
  // code (the dialog stays a focused modal but JOINS the scheduler). The
  // dialog's browser pair URL row is scheduled inside RevealDialog itself —
  // its state lives there. The KioskSection QRs are NOT here: static
  // download URLs, no code, nothing to regenerate.
  const regenSurfaceOf = (s: RegenSurface): Promise<void> => {
    switch (s.id) {
      case "created-pair":
        return regenCreatedPair(s);
      case "reveal-provision":
        return regenRevealProvision(s);
      default:
        return regenCreatedProvision(s);
    }
  };
  const panelRegen = useQrSpoilerRegen(
    [
      {
        id: "created-provision",
        kind: "provision",
        tokenId: created?.token.id ?? "",
        visible:
          created !== null &&
          (openQr === "lan" || (openQr === "hub" && hubQrTarget !== null)),
        issuedAt: createdIssued?.provision ?? null,
      },
      {
        id: "created-pair",
        kind: "pair",
        tokenId: created?.token.id ?? "",
        visible: created !== null,
        issuedAt: createdIssued?.pair ?? null,
      },
      {
        id: "reveal-provision",
        kind: "provision",
        tokenId: reveal?.token.id ?? "",
        visible: reveal !== null && reveal.answer !== null,
        issuedAt: reveal?.issuedAt ?? null,
      },
    ],
    regenSurfaceOf,
  );

  // the relay chip: three states, colour by connection — green while the
  // tunnel is up, grey while it is down, muted while the relay is off; null
  // (never answered) hides the chip entirely (the auth chip's rule)
  const relayChip: { tone: BadgeTone; label: string } | null =
    relay === null
      ? null
      : !relay.enabled
        ? { tone: "dim", label: t("access.relayOff") }
        : relay.connected
          ? { tone: "ok", label: t("access.relayOn") }
          : { tone: "dim", label: t("access.relayDown") };

  // the spoiler head owns the title and its note slot stays empty (no
  // dirty-edits counter for this block), so no head badge rides along
  return (
    <>
      {err && <div className="alert alert-err">{err}</div>}

      {/* the relay status chip: the hub tunnel the second QR depends on;
          hidden until the first answer arrives */}
      {relayChip !== null && (
        <div className="settings-row access-relay-row">
          <Badge tone={relayChip.tone}>{relayChip.label}</Badge>
        </div>
      )}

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
                  className="btn btn-sm access-show"
                  data-tip={t("access.revealTip")}
                  aria-label={t("access.revealAria", { name: tk.name })}
                  onClick={() => void revealDevice(tk)}
                >
                  {t("access.reveal")}
                </button>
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

      {/* the just-created token: secret + kiosk QR + phone pair link, shown
          ONCE. The two QRs hide behind spoilers (2026-12-30): one accordion,
          default closed, at most one QR on the page; their one-time codes
          re-mint automatically while a slot is open (scheduler below). */}
      {created !== null && (
        <div className="settings-row access-created">
          <div className="access-created-title">
            {t("access.createdTitle", { name: created.token.name })}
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
          {/* the LAN provisioning QR behind a spoiler: the kiosk app scans
              it and exchanges the code for its own secret; a failed render
              leaves the copy-link fallback (the hints next to it explain
              both). The hint sits centered UNDER the code (user request
              2026-12-26): the block is one centered column */}
          <QrSpoiler
            id="access-created-lan"
            open={openQr === "lan"}
            onToggle={() => toggleQr("lan")}
            title={t("access.qrSpoilerTitle")}
          >
            <div className="access-qr-row">
              {qr !== null ? (
                <img
                  className="access-qr"
                  src={qr}
                  alt={t("access.qrAlt")}
                  width={QR_PX}
                  height={QR_PX}
                />
              ) : (
                <div className="access-qr access-qr-empty">{t("common.loading")}</div>
              )}
              <div className="hint">{t("access.qrHint")}</div>
            </div>
          </QrSpoiler>
          {/* the second QR: the hub's public origin + the SAME one-time code
              — hidden entirely while the relay is off or the origin is
              unknown (relayQrTargets answers []). Opening it closes the LAN
              spoiler (the accordion): one QR per page group */}
          {hubQrTarget !== null && (
            <QrSpoiler
              id="access-created-hub"
              open={openQr === "hub"}
              onToggle={() => toggleQr("hub")}
              title={t("access.hubQrSpoilerTitle")}
            >
              <div className="access-qr-row">
                <div className="access-created-title">{t("access.hubQrTitle")}</div>
                {hubQr !== null ? (
                  <img
                    className="access-qr"
                    src={hubQr}
                    alt={t("access.hubQrAlt")}
                    width={QR_PX}
                    height={QR_PX}
                  />
                ) : (
                  <div className="access-qr access-qr-empty">{t("common.loading")}</div>
                )}
                <div className="hint">{t("access.hubQrHint")}</div>
              </div>
            </QrSpoiler>
          )}
          {/* the pair link stays a text row (not a QR): it stays visible
              with the panel — its own 60 s one-time code joins the scheduler
              while the panel is open */}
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
          {/* the quiet scheduler hints (2026-12-30): a refresh is owed or
              running, or it failed — the last good code stays on screen
              either way, the next tick retries a failure */}
          {regenErr !== null ? (
            <div className="settings-help access-regen-hint">{regenErr}</div>
          ) : panelRegen.busy ? (
            <div className="settings-help access-regen-hint">
              {t("access.codeRefreshing")}
            </div>
          ) : null}
          <div>
            <button
              type="button"
              className="btn btn-sm"
              onClick={() => {
                setCreated(null);
                setCreatedIssued(null);
                // the next created panel starts with both spoilers closed
                closeQr();
              }}
            >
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

      {/* the «Показать» dialog: recovered secret + fresh provisioning QR */}
      {reveal !== null && (
        <RevealDialog
          state={reveal}
          qr={revealQr}
          hubQrTarget={revealHubQrTarget}
          hubQr={revealHubQr}
          copied={copied === "reveal"}
          copiedBrowser={copied === "browser"}
          locale={locale}
          onCopy={(text) => void copy("reveal", text)}
          onCopyBrowser={(text) => void copy("browser", text)}
          onClose={closeReveal}
          regenBusy={panelRegen.busy}
          regenErr={regenErr}
        />
      )}
    </>
  );
}

/** The «Показать» dialog (user decision 2026-12-26): the recovered secret
 *  (mono, copyable), the «URL для браузера» row right below it (a FRESH
 *  one-time pair URL minted on demand — user request 2026-12-26), the rig
 *  base URL the device sees, the created / last-used stamps and a FRESH
 *  provisioning QR (one-time code, 10-minute window — the hint says so);
 *  the hub QR (same fresh code, the hub's public origin) rides along while
 *  the relay is up. Minimal accessible dialog on the house pattern: the
 *  shared .modal-backdrop/.modal skin (+ the .modal-wide modifier so the
 *  large QR fits) + useDialog (Esc closes, Tab cycles inside, focus moves
 *  in and back to the opener); the backdrop click
 *  closes too. */
function RevealDialog({
  state,
  qr,
  hubQrTarget,
  hubQr,
  copied,
  copiedBrowser,
  locale,
  onCopy,
  onCopyBrowser,
  onClose,
  regenBusy,
  regenErr,
}: {
  state: RevealDialogState;
  qr: string | null;
  /** the hub QR target: null hides the whole hub block (relay off, origin
   *  unknown — the []-rule of relayQrTargets) */
  hubQrTarget: string | null;
  hubQr: string | null;
  copied: boolean;
  copiedBrowser: boolean;
  locale: string;
  onCopy: (text: string) => void;
  onCopyBrowser: (text: string) => void;
  onClose: () => void;
  /** the panel-level scheduler (it owns the dialog's provision code): busy
   *  = a refresh is owed or running */
  regenBusy: boolean;
  /** the panel-level scheduler's quiet failure hint (null = none) */
  regenErr: string | null;
}) {
  // Escape / focus trap / focus restore on the dialog panel
  const dlgRef = useDialog(onClose);
  const { token, answer, error } = state;

  // «URL для браузера» (user request 2026-12-26): the fresh pair URL is
  // minted on demand — one press, one POST. The dialog can close while the
  // request is in flight: the mounted flag drops the late answer instead of
  // setting state on an unmounted dialog (the race the panel-level revealSeq
  // counter guards for the reveal itself). The state dies with the dialog:
  // a re-open starts from the button again, and the next press mints a
  // brand-new code.
  const mountedRef = useRef(true);
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);
  const [browser, setBrowser] = useState<{
    loading: boolean;
    url: string | null;
    error: string | null;
    /** epoch ms the current pair URL was minted — the scheduler keys on it
     *  (null until the first press: nothing to regenerate) */
    issuedAt: number | null;
  }>({ loading: false, url: null, error: null, issuedAt: null });
  // a const copy of the url: the narrowing survives into the JSX handlers
  const revealedUrl = browser.url;

  const showBrowserUrl = async () => {
    if (browser.loading || revealedUrl !== null) return;
    setBrowser({ loading: true, url: null, error: null, issuedAt: null });
    try {
      const issued = await issuePairUrl(token.id);
      if (!mountedRef.current) return; // closed while in flight
      // the row renders the URL EXACTLY as the endpoint answered it: the
      // server builds the rig origin + the one-time #pair fragment, and the
      // client never rewrites the origin
      setBrowser({
        loading: false,
        url: issued.pair_url,
        error: null,
        issuedAt: Date.now(),
      });
    } catch (e) {
      if (!mountedRef.current) return;
      setBrowser({
        loading: false,
        url: null,
        error:
          e instanceof ApiError && e.status === 409
            ? t("access.revealLegacy")
            : errorText(e),
        issuedAt: null,
      });
    }
  };

  // the dialog's pair URL row joins the regeneration scheduler (2026-12-30):
  // its 60 s one-time code re-mints through the SAME existing pair-url
  // endpoint while the row is on screen. (The dialog's provision code is
  // scheduled at the panel level — its state lives there — and its hints
  // ride in as the regenBusy/regenErr props.)
  const [pairRegenErr, setPairRegenErr] = useState<string | null>(null);
  const regenPairRow = async (s: RegenSurface) => {
    try {
      const issued = await issuePairUrl(s.tokenId);
      if (!mountedRef.current) return; // closed while in flight
      setBrowser({
        loading: false,
        url: issued.pair_url,
        error: null,
        issuedAt: Date.now(),
      });
      setPairRegenErr(null);
    } catch {
      if (!mountedRef.current) return;
      setPairRegenErr(t("access.codeRefreshFailed"));
    }
  };
  const pairRegen = useQrSpoilerRegen(
    [
      {
        id: "reveal-pair",
        kind: "pair",
        tokenId: token.id,
        visible: revealedUrl !== null,
        issuedAt: browser.issuedAt,
      },
    ],
    regenPairRow,
  );
  // one quiet hint line for both schedulers that feed this dialog: failure
  // wins over the «обновляем…» state (the last good code stays on screen)
  const dialogRegenErr = regenErr ?? pairRegenErr;
  const dialogRegenBusy = regenBusy || pairRegen.busy;

  const createdText =
    formatDeviceTime(token.created_at, locale) ?? t("access.never");
  const lastText =
    formatDeviceTime(token.last_used_at, locale) ?? t("access.never");
  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div
        className="modal modal-wide"
        ref={dlgRef}
        role="dialog"
        aria-modal="true"
        aria-label={t("access.revealTitle", { name: token.name })}
        onClick={(e) => e.stopPropagation()}
      >
        <div className="modal-head">
          <div className="modal-head-text">
            <div className="modal-title">
              {t("access.revealTitle", { name: token.name })}
            </div>
            {/* the rig base URL the user sees — public information */}
            <div className="modal-sub mono">{window.location.origin}</div>
          </div>
          <button type="button" className="btn btn-sm" onClick={onClose}>
            {t("access.revealClose")}
          </button>
        </div>

        {error !== null ? (
          <div className="alert alert-err">{error}</div>
        ) : answer === null ? (
          <div className="muted">{t("common.loading")}</div>
        ) : (
          <div className="settings-form">
            <div className="settings-keyrow">
              <Badge tone="dim">{t("access.created", { when: createdText })}</Badge>
              <Badge tone="dim">{t("access.lastUsed", { when: lastText })}</Badge>
            </div>
            <div className="hint">{t("access.revealHint")}</div>
            <div className="access-secret-row">
              <code className="access-secret mono" aria-label={t("access.secretAria")}>
                {answer.secret}
              </code>
              <button
                type="button"
                className="btn btn-sm"
                onClick={() => onCopy(answer.secret)}
              >
                {copied ? t("access.copied") : t("access.copy")}
              </button>
            </div>
            {/* «URL для браузера» (user request 2026-12-26, placement per
                the user screenshot): directly below the secret row, before
                the QR block. One button until pressed; after the press the
                fresh pair URL renders exactly as the endpoint answered it
                (the server builds the rig origin + the #pair fragment) with
                copy and open buttons — .access-pair-row wraps on narrow
                screens inside the centered .modal-wide column */}
            <div className="access-browser-row">
              {revealedUrl !== null ? (
                <>
                  <div className="access-pair-row">
                    <code className="access-pair-url mono">{revealedUrl}</code>
                    <button
                      type="button"
                      className="btn btn-sm"
                      onClick={() => onCopyBrowser(revealedUrl)}
                    >
                      {copiedBrowser ? t("access.copied") : t("access.copy")}
                    </button>
                    <a
                      className="btn btn-sm"
                      href={revealedUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                    >
                      {t("access.browserUrlOpen")}
                    </a>
                  </div>
                  <div className="hint">{t("access.browserUrlHint")}</div>
                </>
              ) : browser.loading ? (
                <div className="muted">{t("common.loading")}</div>
              ) : browser.error !== null ? (
                <div className="alert alert-err">{browser.error}</div>
              ) : (
                <button
                  type="button"
                  className="btn btn-sm"
                  onClick={() => void showBrowserUrl()}
                >
                  {t("access.browserUrlShow")}
                </button>
              )}
            </div>
            {/* the quiet scheduler hints of this dialog (2026-12-30): a
                refresh is owed or running, or it failed — the last good
                code stays on screen either way */}
            {dialogRegenErr !== null ? (
              <div className="settings-help access-regen-hint">{dialogRegenErr}</div>
            ) : dialogRegenBusy ? (
              <div className="settings-help access-regen-hint">
                {t("access.codeRefreshing")}
              </div>
            ) : null}
            <div className="access-qr-row">
              {qr !== null ? (
                <img
                  className="access-qr"
                  src={qr}
                  alt={t("access.qrAlt")}
                  width={QR_PX}
                  height={QR_PX}
                />
              ) : (
                <div className="access-qr access-qr-empty">{t("common.loading")}</div>
              )}
              <div className="hint">{t("access.qrHint")}</div>
            </div>
            {/* the second QR: the same fresh one-time code through the hub's
                public origin — hidden entirely while the relay is off or the
                origin is unknown (hubQrTarget === null) */}
            {hubQrTarget !== null && (
              <div className="access-qr-row">
                <div className="access-created-title">{t("access.hubQrTitle")}</div>
                {hubQr !== null ? (
                  <img
                    className="access-qr"
                    src={hubQr}
                    alt={t("access.hubQrAlt")}
                    width={QR_PX}
                    height={QR_PX}
                  />
                ) : (
                  <div className="access-qr access-qr-empty">{t("common.loading")}</div>
                )}
                <div className="hint">{t("access.hubQrHint")}</div>
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
}
