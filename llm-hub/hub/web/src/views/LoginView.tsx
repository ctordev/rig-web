// The login view (vanilla login.html): the admin token form. Success (204 +
// the hub_session cookie) routes to the dashboard; a 401 shows the vanilla
// «Неверный токен администратора», anything else the envelope message.
// Arriving through the auth gate (?session=expired — a lost session parked
// the app here) shows the banner above the form explaining the redirect;
// a successful login clears it with the navigation.

import { useState, type FormEvent } from "react";
import { ApiError, humanError, login } from "../api/client";
import { rememberLogin } from "../api/sessionState";
import { navigate } from "../router";
import { TopBar } from "../components/TopBar";

export function LoginView() {
  const [token, setToken] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  // the auth gate parked here after a lost session (App installs the handler
  // with ?session=expired): the banner names the reason once
  const sessionExpired = new URLSearchParams(window.location.search).get("session") === "expired";

  function onSubmit(ev: FormEvent) {
    ev.preventDefault();
    if (busy) return;
    setError(null);
    setBusy(true);
    login(token)
      .then(() => {
        // the remembered-login flag of the TopBar session indicator
        // (sessionState.ts): set on the successful login response
        rememberLogin();
        navigate("/dashboard");
      })
      .catch((err) => {
        // the 401 keeps its own wording (a rejected credential, not a
        // lost session); everything else reads through humanError — the
        // auth-throttled login now says «Слишком много попыток входа…»
        // instead of the raw envelope message
        setError(
          err instanceof ApiError && err.status === 401
            ? "Неверный токен администратора"
            : "Не удалось войти: " + humanError(err),
        );
      })
      .finally(() => setBusy(false));
  }

  return (
    <>
      <TopBar withLogout={false} />
      <main className="login-wrap">
        <form className="card login-card" onSubmit={onSubmit}>
          <h1>Вход</h1>
          {sessionExpired && <p className="error">Сессия истекла — войдите снова</p>}
          <label htmlFor="admin-token">Токен администратора</label>
          <input
            id="admin-token"
            type="password"
            autoComplete="current-password"
            required
            value={token}
            onChange={(ev) => setToken(ev.target.value)}
          />
          <button className="btn btn-primary" type="submit" disabled={busy}>
            Войти
          </button>
          {error && <p className="error">{error}</p>}
        </form>
      </main>
    </>
  );
}
