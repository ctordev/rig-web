// Header auth chip: the «вошли как <name>» pill with the sign-out button
// and the CA certificate link, or the «Войти» button while logged out.
// Driven by GET /api/auth/status (the auth store): with authorization
// disabled (enabled:false) or before the first answer it renders NOTHING —
// the header stays exactly as it is on a rig without auth.

import { logout } from "../api";
import {
  authUiEnabled,
  refreshAuthStatus,
  requestLogin,
  useAuthStatus,
  useTlsAvailable,
} from "../authStatus";
import { t, useLang } from "../i18n";

export function AuthChip() {
  // language subscription: the chip text re-renders on a switch
  useLang();
  const status = useAuthStatus();
  const tls = useTlsAvailable();
  if (!authUiEnabled(status)) return null;

  if (!status?.authed) {
    return (
      <button
        type="button"
        className="btn btn-sm auth-chip-btn"
        data-tip={t("auth.signInTip")}
        onClick={() => requestLogin()}
      >
        {t("auth.signInBtn")}
      </button>
    );
  }

  const doLogout = async () => {
    // a failed logout changes nothing locally: the status poll corrects
    // the chip on its next tick
    try {
      await logout();
    } catch {
      /* the poll below re-syncs the chip either way */
    }
    await refreshAuthStatus();
  };

  return (
    <span className="auth-chip">
      <span className="auth-chip-id">
        <svg
          viewBox="0 0 24 24"
          width="13"
          height="13"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.8"
          strokeLinecap="round"
          strokeLinejoin="round"
          aria-hidden
        >
          <circle cx="12" cy="8" r="4" />
          <path d="M4 21c0-4 3.6-6.5 8-6.5s8 2.5 8 6.5" />
        </svg>
        {t("auth.signedInAs", { name: status.name ?? "" })}
      </span>
      {tls && (
        <a
          className="auth-ca-link"
          href="/api/tls/ca"
          download="rigweb-ca.pem"
          data-tip={t("auth.certTip")}
        >
          {t("auth.cert")}
        </a>
      )}
      <button
        type="button"
        className="auth-signout"
        data-tip={t("auth.signOutTip")}
        onClick={() => void doLogout()}
      >
        {t("auth.signOut")}
      </button>
    </span>
  );
}
