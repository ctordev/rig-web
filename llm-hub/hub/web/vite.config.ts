import { fileURLToPath } from "node:url";
import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// Dev-proxy target: the real hub listens on 127.0.0.1:8095 (plan §5.2);
// override with VITE_PROXY_TARGET to point at a temporary instance
// (e.g. the W3 parity stand).
const proxyTarget = process.env.VITE_PROXY_TARGET ?? "http://127.0.0.1:8095";

// The repository root: the project lives at <repo>/llm-hub/hub/web, so
// three levels up is the root that carries web-common/ — the shared CSS
// and ES modules the app imports (owner decisions Q36/Q38). The dev
// server must be allowed to serve files from there.
const repoRoot = fileURLToPath(new URL("../../../", import.meta.url));

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    fs: { allow: [repoRoot] },
    proxy: {
      "/api": { target: proxyTarget, changeOrigin: true },
    },
  },
  build: {
    outDir: "dist",
    sourcemap: false,
    chunkSizeWarningLimit: 700,
  },
});
