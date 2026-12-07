# rig-web

Web UI for the Strata rig (192.168.1.6): model launcher + live monitor.
Source lives here; the rig only receives deploys.

## Read first

- `TASK.md` — requirements, final stack, API contract, definition of done.

## Layout

- `server/`  FastAPI backend (runs on the rig; own venv, never Strata's)
- `web/`     Vite 5 + React 18 + TS frontend, built to `web/dist`, served by the backend
- `deploy/`  deploy.sh (rsync + venv + systemd unit + restart), rig-web.service
            (system unit: автозапуск при загрузке, User=ashirin, port 8090)
- `scripts/` integration checks

## Rules

- Port **8090** for this app; Strata production is **8080** — never touch it.
- Never edit files under `/home/ashirin/Strata` from this project; read-only use
  (starters, configs, monitor.sh).
- Node on this workstation is 18.13: pin `vite@^5`, `react@^18`, `typescript@^5`.
- Develop locally with `RIG_WEB_FAKE=1` (synthetic metrics, no real start/stop).
- `npm run build` in `web/` must pass (tsc) before any deploy.
- No secrets in the repo. Strata runs with `--no-api-key`; this app has no api_key.
- No `git push` to remotes; deploys go over ssh/rsync (see `deploy/README.md`).
- The backend must degrade gracefully when the engine is down:
  `strata.engine.up=false`, UI shows "engine stopped", never a 500.