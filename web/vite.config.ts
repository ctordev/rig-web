import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// Dev-proxy target: the real backend (127.0.0.1:8090) by default; override with
// VITE_PROXY_TARGET to point at the mock server (e.g. http://127.0.0.1:18091).
const proxyTarget = process.env.VITE_PROXY_TARGET ?? "http://127.0.0.1:8090";

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    // web-common/ lives one level up: the dev server must serve files from
    // there too (the production build resolves ../web-common imports via
    // Rollup regardless). Entries resolve against the project root (web/),
    // so ".." = the repo root, covering both web/ and web-common/.
    fs: { allow: [".."] },
    proxy: {
      "/api": { target: proxyTarget, changeOrigin: true },
      // websockets: /ws/term (Server.tsx terminal) and /ws/log (LogView.tsx)
      "/ws": { target: proxyTarget, ws: true, changeOrigin: true },
    },
  },
  build: {
    outDir: "dist",
    sourcemap: false,
    chunkSizeWarningLimit: 700,
  },
});
