import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import App from "./App";
// shared web foundation (web-common/): the import order IS the cascade —
// tokens first, then the shared recipes, then the app stylesheet; the
// :where() zero-specificity contract in base.css keeps the app rules winning
import "../../../../web-common/tokens.css";
import "../../../../web-common/base.css";
import "./styles.css";
// apply the stored content-width preset the moment the bundle evaluates
// (public/prepaint.js already did it before first paint; this re-applies it
// idempotently so the attribute is correct even if prepaint did not run)
import { applyWidth, loadWidth } from "./widthPrefs";

applyWidth(loadWidth());

const el = document.getElementById("root");
if (el) {
  createRoot(el).render(
    <StrictMode>
      <App />
    </StrictMode>,
  );
}
