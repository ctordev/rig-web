# rig-web

Web UI for the Strata rig (`RIG_HOST` from `deploy.conf`): model launcher + live monitor.
Source lives here; the rig only receives deploys.

## Read first

- `TASK.md` — requirements, final stack, API contract, definition of done.

## Layout

- `server/`  FastAPI backend (runs on the rig; own venv, never Strata's)
- `web/`     Vite 5 + React 18 + TS frontend, built to `web/dist`, served by the backend
- `web-common/` shared web foundation (owner decision Q36): the canonical design tokens, component recipes and theme/heat/vars helpers both web apps consume via direct source imports (`web/`, `llm-hub/hub/web/`) — no synced copy; `/web-common/` is rsync-excluded (build-time only)
- `deploy/`  deploy.sh (rsync + venv + systemd unit + restart), rig-web.service
            (system unit: автозапуск при загрузке, User=`<rig-user>`, port 8090),
            `rsync-excludes.txt` (the single exclude list deploy.sh and check.sh
            read — do not inline the patterns anywhere else)
- `scripts/` integration checks (`check.sh`) and the shared entry points:
            `gates.sh` (the release gates: QA + smoke + frontend unit tests +
            hub unit tests + the relay e2e — called by deploy.sh, check.sh and
            `make test`; a missing smoke.py, web/tests/*.test.mjs,
            vps-hub/Cargo.toml or scripts/relay_e2e.sh is an error),
            `relay_e2e.sh` (the hermetic relay gate: a local hub in a
            resource-limited container + a fake authorized rig over a real
            wss tunnel, the seven checks of plan §9.3),
            `ensure-venv.sh` (the single local server/.venv bootstrap — called
            by the Makefile and check.sh)
- `vps-hub/` relay hub (VPS): a self-contained Rust binary (static OpenSSL
            inside), deployed by `vps-hub/deploy.sh` — NEVER to the rig (`/vps-hub/`
            is in `deploy/rsync-excludes.txt`); from-scratch guide:
            `vps-hub/README.md`
- `android/` unified Android tree (owner decision Q35, 2026-12-29): ONE
            Gradle build for both kiosks — `common/` (the shared library
            `org.rigweb.android.common`: canvas drawing, screen fonts,
            API-level forks, chart engine), `rig-web-kiosk/` (the rig-web
            kiosk app, formerly `kiosk/`; contract:
            `android/rig-web-kiosk/docs/API.md`, incl. «Режим через хаб»)
            and `llm-hub-kiosk/` (the llm-hub monitor, formerly
            `llm-hub/android/`); built by `android/build.sh` (Docker only)
            — layout and build guide: `android/README.md`
- `llm-hub/` local LLM hub subproject (Go proxy): self-contained — no code
             imports outside the directory, the single exception being the
             one-way dependency of its Android monitor on `android/common`
             (owner decision Q35); builds only in its own devcontainer
             (see `llm-hub/AGENTS.md`);
             NEVER deployed to the rig (`/llm-hub/` is in
             `deploy/rsync-excludes.txt`); converged plan (execution
             started): `llm-hub/docs/PLAN.md`

## Rules

- Port **8090** for this app; Strata production is **8080** — never touch it.
- `android/common` is the shared Android library: both kiosks depend on it
  one-way (`implementation(project(":common"))`); common imports nothing
  from either app. New shared UI/canvas/font code goes there; app-specific
  code stays in the app module. The `:common` lint run is part of the
  Android gates (app-lint does not fully analyze library sources).
- Never edit files under the Strata checkout (`~/Strata`) from this project;
  read-only use (starters, configs). The single exception is the runtime
  model-settings API (`PUT /api/models/<id>/settings`): it atomically updates
  only the whitelisted keys of the selected model's config and keeps a `.bak`
  next to it. No other writes into the checkout — not by agents, not by the
  backend.
- Node on this workstation is 18.13: pin `vite@^5`, `react@^18`, `typescript@^5`.
- Develop locally with `RIG_WEB_FAKE=1` (synthetic metrics, no real start/stop).
  Without an explicit `RIG_WEB_DATA_DIR`, fake mode writes to `data-fake/`
  (not the production `data/` journal); `make dev` uses `.dev-data`.
- `npm run build` in `web/` must pass (tsc) before any deploy.
- No secrets in the repo. Strata runs with `--no-api-key`; this app has no api_key.
- Authorization is deny-by-default: the `RequireAuth` middleware in
  `server/middleware.py` puts every mutation route (POST/PUT/PATCH/DELETE),
  every WebSocket handshake and every GET under `/api/auth/tokens*` behind a
  valid session cookie whenever authorization is enabled
  (`RIG_WEB_AUTH_ADMIN_TOKEN` set or `<DATA_DIR>/auth.json` present; without
  either, authorization stays disabled and behavior is byte-identical to
  before). A new mutation route inherits that protection by default — the
  exempt list `AUTH_EXEMPT_PATHS` is a named, commented constant, and the
  route-guard test (`server/tests/test_qa13_auth.py`) walks `app.routes` and
  fails on any mutation/WS route that is neither middleware-protected nor in
  the exempt list. Do not extend the exempt list without a comment stating
  which credential the route carries in its own request body.
- Cookie-session rule: the `rigweb_session` cookie carries the account secret
  itself (stateless, survives restarts) — never log it, never render it in any
  API payload (the admin token value is masked in `GET /api/settings`), never
  store plaintext device secrets. `auth.json` (mode 0600, in `DATA_DIR` which
  rsync excludes) keeps the sha256 hash AND an AES-256-GCM-encrypted copy of
  each secret (user decision 2026-12-26: encrypted storage instead of
  rotation — the reveal endpoint recovers the same secret); the encryption key
  lives in a separate `<DATA_DIR>/auth.key` file (0600, generated once on
  first use, never rotated automatically, never served by any endpoint).
  Losing the key makes the stored secrets unrecoverable — logins keep working
  through the hashes, so rotate the accounts (revoke + recreate). Auth code
  reads configuration at call time (`config.AUTH_ADMIN_TOKEN`), not at import
  — tests enable auth by patching the config attribute.
- Relay via the hub (plan 2026-12-27) — naming discipline: in the rig code
  «hub» means the SSE hub (`server/events.py`); the rig's relay side is
  «relay» (`server/relay.py`, the `RIG_WEB_RELAY_*` env vars); the VPS hub
  is the `vps-hub/` subproject (`RIGWEB_HUB_*` env vars, deployed by
  `vps-hub/deploy.sh`, never rsynced to the rig). The route whitelist is
  duplicated on purpose (`vps-hub/src/whitelist.rs` + `server/relay.py`,
  defense in depth — a compromised hub cannot dispatch beyond it): change
  both tables together — the parity fixture `vps-hub/whitelist.json` is pinned
  by the Rust tests and `server/tests/test_qa14_relay.py`; the fixture is
  test-only, the runtime tables are constants of both modules.
- Relay secrets: `RIG_WEB_RELAY_TUNNEL_TOKEN` / `RIG_WEB_RELAY_KIOSK_TOKEN`
  (rig side) and the hub tokens (VPS side) live only in `/etc/rig-web.env`,
  `vps-hub/deploy.conf` (outside git, 0600) and `/etc/rig-web-hub.env` — never
  in logs, never in API payloads (both tokens are masked in
  `GET /api/settings`), never in argv.
- No `git push` to remotes; deploys go over ssh/rsync (see `deploy/README.md`).
- Git branching model (owner decision 2026-12-31): `master` holds only the
  verified, working state and is updated via merge requests; `develop` is the
  active development branch (may contain bugs) and carries all work that is
  not on GitHub yet; `develop` is merged into `master` periodically. New
  local work goes on `develop` (the former `llm-hub-plan` branch was renamed
  to `develop`); only the human pushes.
- The backend must degrade gracefully when the engine is down:
  `strata.engine.up=false`, UI shows "engine stopped", never a 500.
- Code language (rule for this project): comments, docstrings, `argparse`
  help, exception/error texts, API error bodies and log messages are written
  in **English** — backend, frontend, shell scripts, tests, new code included.
  Russian stays only where a human reads it as UI or as a document:
  user-facing strings in `web/src/**`, and the markdown docs (`TASK.md`,
  `README.md`, `deploy/README.md`, this file). Existing Russian code texts are
  migrated to English, not kept as exceptions; a comment states the rule, not
  the history of the change.
- `server/collectors/usage.py` is a facade (G5) over `usage_store` /
  `usage_speeds` / `usage_ingest` / `usage_stats`: production code keeps
  importing `from collectors import usage` — do not rewrite those imports to
  the sibling modules. A new public name must be added to the facade (a
  re-export or the `_FORWARD` map), or consumers of the facade never see it
  (K26).

## Никогда не проверять на живом прод-стенде

- Прод: риг по `RIG_HOST` (порт 8090, см. `deploy/deploy.conf`).
  На нём **запрещены любые проверки, способные
  изменить или стереть данные**: деструктивные POST (`/api/stats/reset` и любые
  reset/wipe-эндпоинты), мутации журнала `data/usage.db`, старт/стоп моделей
  ради проверки и т.п.
- Такие проверки — только на временном инстансе: `RIG_WEB_FAKE=1` или отдельный
  `RIG_WEB_DATA_DIR` на свободном порту (как в smoke).
- После деплоя на проде — только безопасные GET/SSE и проверки на отдельном
  инстансе. Rig-smoke деплоя (`_rig_smoke`, `RIG_WEB_SMOKE_ISOLATED=1`) не
  создаёт веб-терминалы, не опрашивает и не меняет ComfyUI (на хосте с
  `comfyui.service` fake-приложение всё равно ходило бы на реальный 8188) и
  не трогает VPN; его `RIGWEB_COMFY_PROGRESS` всегда указывает во временный
  каталог.

## VPN (WireGuard)

Переключатель-ползунок VPN в шапке (рядом с кнопкой смены темы) управляет
WireGuard рига (`wg-quick`, интерфейс из `RIG_WEB_VPN_IFACE`, по умолчанию
`wg0`): показывается только там, где есть `/etc/wireguard/<iface>.conf`.
Компонент: `web/src/components/VpnToggle.tsx`; статус и переключение:
`server/vpn.py`, `/api/vpn/status`, `/api/vpn/action`; установка на новый
риг — в `deploy/README.md` («Заметка агентам»). VPN не переключать без
явной просьбы пользователя: `wg-quick down` роняет маршруты туннеля.
