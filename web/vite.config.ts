import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// Dev-proxy target: the real backend (127.0.0.1:8090) by default; override with
// VITE_PROXY_TARGET to point at the mock server (e.g. http://127.0.0.1:18091).
const proxyTarget = process.env.VITE_PROXY_TARGET ?? "http://127.0.0.1:8090";

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      "/api": { target: proxyTarget, changeOrigin: true },
      "/events": { target: proxyTarget, changeOrigin: true },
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
