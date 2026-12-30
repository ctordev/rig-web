import { Component, StrictMode, type ErrorInfo, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import App from "./App";
// leaf import: the module evaluation applies the stored language (formatters
// + <html lang>) before anything renders — the same wiring theme.ts gets
import { t } from "./i18n";
import { consumePairHash } from "./authStatus";
// shared web foundation (web-common/): the import order IS the cascade —
// tokens first, then the shared recipes, then the app stylesheet; the
// :where() zero-specificity contract in base.css keeps the app rules winning
import "../../web-common/tokens.css";
import "../../web-common/base.css";
import "./styles.css";

interface BoundaryState {
  error: Error | null;
}

// Last line of defence: an unexpected render throw would blank the whole
// page. Catch at the root, show what happened and offer a reload.
// (ChunkErrorBoundary in App.tsx handles stale-chunk errors per tab.)
class ErrorBoundary extends Component<{ children: ReactNode }, BoundaryState> {
  state: BoundaryState = { error: null };

  static getDerivedStateFromError(error: Error): BoundaryState {
    return { error };
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error("rig-web: render failed", error, info.componentStack);
  }

  render() {
    const { error } = this.state;
    if (error === null) return this.props.children;
    return (
      <div className="empty-state">
        <div className="empty-title">{t("shell.boundaryTitle")}</div>
        <div className="empty-hint">{t("shell.boundaryHint")}</div>
        <div className="empty-hint mono">{error.message || String(error)}</div>
        <button type="button" className="btn" onClick={() => window.location.reload()}>
          {t("shell.reload")}
        </button>
      </div>
    );
  }
}

// One-time pairing code in the URL fragment (#pair=<code>, the QR flow):
// exchange it and scrub the fragment from the URL BEFORE anything settles —
// the secret code must not survive in history or logs. The result reaches
// the UI through the auth store (the chip flips; a failed exchange opens
// the login modal with the reason).
void consumePairHash();

const el = document.getElementById("root");
if (el) {
  createRoot(el).render(
    <StrictMode>
      <ErrorBoundary>
        <App />
      </ErrorBoundary>
    </StrictMode>,
  );
}
