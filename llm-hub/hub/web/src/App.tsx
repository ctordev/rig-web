// The app root: the route switch and the global 401 gate. The router is a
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

  // the global 401 gate (the vanilla api() redirect): any expired or
  // rejected session parks the app on the login view; the views already
  // swallow the 401 toast, the navigation is the answer
  useEffect(() => {
    setUnauthorizedHandler(() => {
      replace("/login");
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
