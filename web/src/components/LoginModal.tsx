// Global login modal: the token field every protected action parks on (the
// central 401 gate in api/client.ts), the chip's «Войти» button and a
// failed pair-code exchange all open it. Dialog anatomy follows the app's
// existing pattern (ModelSettings.tsx): backdrop, useDialog focus trap,
// alert slots, modal-actions footer.

import { useState } from "react";
import { errorText, login } from "../api";
import { t, useLang } from "../i18n";
import { useTlsAvailable } from "../authStatus";
import type { LoginOutcome } from "../api/authFlow";
import { useDialog } from "./ui";

export function LoginModal({
  hint,
  onDone,
}: {
  /** warning shown above the form (a failed pair-code exchange); null when
   *  the modal was opened by the 401 gate or the chip button */
  hint: string | null;
  /** called exactly once with the flow outcome: ok:true lets the parked
   *  requests retry, ok:false propagates their 401 untouched */
  onDone: (outcome: LoginOutcome) => void;
}) {
  // language subscription: the modal chrome re-renders on a switch
  useLang();
  const tls = useTlsAvailable();
  const [token, setToken] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  // Escape / backdrop / close all cancel — but never mid-login: a request
  // in flight would resolve into an unmounted modal
  const cancel = () => {
    if (!busy) onDone({ ok: false });
  };
  const dlgRef = useDialog(cancel);

  const submit = async () => {
    const value = token.trim();
    if (value === "" || busy) return;
    setBusy(true);
    setErr(null);
    try {
      await login(value);
      // the modal unmounts on the outcome; the busy state dies with it
      onDone({ ok: true });
    } catch (e) {
      // 401 (wrong token), 429 (rate limit): the backend's english reason
      // is the error UI — keep the field filled, the user fixes the token
      setErr(errorText(e));
      setBusy(false);
    }
  };

  return (
    <div className="modal-backdrop" onClick={cancel}>
      <div
        className="modal modal-auth"
        ref={dlgRef}
        role="dialog"
        aria-modal="true"
        aria-label={t("auth.title")}
        onClick={(e) => e.stopPropagation()}
      >
        <div className="modal-head">
          <div className="modal-head-text">
            <div className="modal-title">{t("auth.title")}</div>
            <div className="modal-sub">{t("auth.subtitle")}</div>
          </div>
          <button type="button" className="btn btn-sm" onClick={cancel}>
            {t("auth.close")}
          </button>
        </div>

        {hint && <div className="alert alert-warn">{hint}</div>}
        {err && <div className="alert alert-err">{err}</div>}

        <form
          className="auth-form"
          onSubmit={(e) => {
            e.preventDefault();
            void submit();
          }}
        >
          <label className="settings-field">
            <span>{t("auth.tokenLabel")}</span>
            <input
              type="password"
              value={token}
              data-autofocus
              autoComplete="current-password"
              placeholder={t("auth.tokenPlaceholder")}
              disabled={busy}
              onChange={(e) => setToken(e.target.value)}
            />
          </label>
          <div className="modal-actions">
            {/* the CA download exists only where the rig serves it: the
                probe answers 404 while TLS is not configured */}
            {tls && (
              <a className="btn btn-sm auth-ca" href="/api/tls/ca" download="rigweb-ca.pem">
                {t("auth.downloadCa")}
              </a>
            )}
            <button
              type="submit"
              className="btn btn-primary"
              disabled={busy || token.trim() === ""}
            >
              {busy ? t("auth.signingIn") : t("auth.signIn")}
            </button>
          </div>
        </form>

        <div className="hint">{t("auth.hint")}</div>
      </div>
    </div>
  );
}
