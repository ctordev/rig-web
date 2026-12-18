import { Component, StrictMode, type ErrorInfo, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import App from "./App";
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
        <div className="empty-title">Интерфейс не смог отрисоваться</div>
        <div className="empty-hint">
          страница сломалась из-за ошибки в данных или компоненте — перезагрузите её,
          чтобы продолжить
        </div>
        <div className="empty-hint mono">{error.message || String(error)}</div>
        <button type="button" className="btn" onClick={() => window.location.reload()}>
          Перезагрузить
        </button>
      </div>
    );
  }
}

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
