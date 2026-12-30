// The app root: the route switch and the global auth gate. The router is a
// handful of pathname cases — the Go handler serves index.html for every
// SPA route, so a direct load or a refresh lands here with the right path
// and the view mounts fresh.

import { useEffect } from "react";
import { setUnauthorizedHandler } from "./api/client";
import { replace, usePath } from "./router";
import { Toasts } from "./components/Toasts";
import { LandingView } from "./views/LandingView";
import { LoginView } from "./views/LoginView";
import { DashboardView } from "./views/DashboardView";
import { StateView } from "./views/StateView";
import { StatsView } from "./views/StatsView";
import { SettingsView } from "./views/SettingsView";

export default function App() {
  const path = usePath();

  // the global auth gate (the vanilla api() redirect): any lost or rejected
  // session parks the app on the login view with the ?session=expired banner
  // (the views swallow the auth-error toasts — the navigation is the answer).
  // Already parked on /login (e.g. a failed login attempt answering 401
  // invalid_credentials): stay put — the banner names a LOST session, not a
  // rejected credential.
  useEffect(() => {
    setUnauthorizedHandler(() => {
      if (window.location.pathname === "/login") return;
      replace("/login?session=expired");
    });
    return () => setUnauthorizedHandler(null);
  }, []);

  let view;
  switch (path) {
    case "/login":
      view = <LoginView />;
      break;
    case "/dashboard":
      view = <DashboardView />;
      break;
    case "/state":
      view = <StateView />;
      break;
    case "/stats":
      view = <StatsView />;
      break;
    case "/settings":
      view = <SettingsView />;
      break;
    default:
      view = <LandingView />;
  }

  return (
    <>
      {view}
      <Toasts />
    </>
  );
}
