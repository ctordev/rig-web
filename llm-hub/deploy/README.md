# llm-hub — deployment

This directory is the deployment kit for the llm-hub service:

- `llm-hub.service` — the systemd unit (exact text of plan §14.2).
- `config.example.json` — the configuration example (plan §5.3); copy it to
  `/etc/llm-hub/config.json` and adapt.
- `make-ca.sh`, `issue-server-cert.sh`, `fetch-ca.sh` — the CA and
  certificate scripts (plan §14.3); see «TLS and the CA scripts» below.
- `README.md` — this file.

**There is NO relay unit here.** The shared relay is external infrastructure
operated by the owner outside this repository (plan §11.1); this repository
ships only the hub-side tunnel client (`relay.enabled`). Deploying llm-hub
means installing exactly one service: `llm-hub.service`.

## Installed layout

| Path | Mode | Owner | Content |
| --- | --- | --- | --- |
| `/usr/local/bin/llm-hub` | 0755 | root | the hub binary (built in the devcontainer, `make dev/build`) |
| `/etc/systemd/system/llm-hub.service` | 0644 | root | the unit from this directory |
| `/etc/llm-hub/config.json` | 0600 | llm-hub | the configuration (from `config.example.json`) |
| `/etc/llm-hub/keys/` | 0700 | llm-hub | all token and key files (0600 each) |
| `/etc/llm-hub/tls/` | 0700 | llm-hub | `server.crt`, `server.key` (0600 each) |
| `/etc/llm-hub/ca/` | 0700 | root (or the operator) | `ca.key`, `ca.pem` — the private CA, backed up offline |
| `/var/lib/llm-hub/` (DATA_DIR) | 0700 | llm-hub | `usage.db` (0600), journal, the monitor APK |

All key, token and TLS files are 0600 and live OUTSIDE the repository
(plan §14.1); the APK signing keystore stays outside the repository too.
The CA scripts refuse to write inside the repository tree.

## Installation

1. **User and DATA_DIR.** Create the system user and group `llm-hub`
   (no login shell). Create the DATA_DIR `/var/lib/llm-hub` with mode
   0700, owned by `llm-hub:llm-hub` (the unit sets
   `LLM_HUB_DATA_DIR=/var/lib/llm-hub`).
2. **Binary.** Build in the devcontainer (`make dev/build` from `llm-hub/`;
   the artifact is `hub/bin/llm-hub`, a static `CGO_ENABLED=0` binary) and
   install it as `/usr/local/bin/llm-hub`.
3. **Unit.** `install -m 0644 deploy/llm-hub.service /etc/systemd/system/`
   then `systemctl daemon-reload`.
4. **Private CA** (once; plan §14.3). Run `deploy/make-ca.sh <dir>` with a
   directory OUTSIDE the repository (e.g. `/etc/llm-hub/ca` or a private
   directory under the operator's home). It writes `ca.key` and `ca.pem`
   (0600) and refuses to overwrite an existing CA. **Back up `ca.key`
   offline** — losing it forces a new CA and a re-import on every device.
5. **Server certificate.** Run
   `deploy/issue-server-cert.sh <ca-dir> <out-dir> <san> [san ...]` with
   the SAN list from the guidance in the script header (every connect
   address; `localhost`/`127.0.0.1` are always included). Install
   `server.crt` and `server.key` as `tls.cert_file` / `tls.key_file`
   (e.g. under `/etc/llm-hub/tls/`).
6. **Config.** `install -m 0600 deploy/config.example.json
   /etc/llm-hub/config.json` (as the `llm-hub` user or fix ownership after),
   then edit: `listen`, gateways, aliases, `agent_routing`, `policy`,
   `relay` (leave `relay.enabled=false` unless the external relay is in
   use). The example is internally consistent and mirrors plan §5.3.
7. **Keys and tokens.** Create `/etc/llm-hub/keys/` (0700) and one 0600
   file per credential referenced by the config — generate each with
   `openssl rand -hex 32` (gateway keys with `openssl rand -hex 24` or the
   gateway's own format): `admin.token`, `monitor.token`, one `.key` per
   gateway, one `.token` per `proxy_tokens` entry, and (relay only)
   `relay-tunnel.key`. See «Credentials and token rotation» below.
8. **Ownership.** `chown -R llm-hub:llm-hub /etc/llm-hub /var/lib/llm-hub`
   (keep `ca/` readable only by the operator if you prefer — the hub never
   reads it).
9. **Start.** `systemctl enable --now llm-hub`.
10. **Verify** with the safe GETs below, then run `deploy/fetch-ca.sh` and
    hand `ca.pem` to each device («TLS and the CA scripts»).

Config lookup order: `-config` flag → env `LLM_HUB_CONFIG` → default
`/etc/llm-hub/config.json`. DATA_DIR: env `LLM_HUB_DATA_DIR` → default
`/var/lib/llm-hub`. The admin and monitor tokens may instead come from the
environment (`LLM_HUB_ADMIN_TOKEN`, `LLM_HUB_MONITOR_TOKEN`) when the
corresponding `*_token_file` is unset; file and env are alternatives, not
additive.

## TLS and the CA scripts

How the three scripts fit together (plan §14.3):

1. `make-ca.sh <dir>` — once, at deployment. Creates the private CA
   (`ca.key` + `ca.pem`, 0600) in a directory outside the repository.
   Everything downstream trusts this CA.
2. `issue-server-cert.sh <ca-dir> <out-dir> <san>...` — signs the hub
   server certificate (`server.key` + `server.crt`, 0600) with the CA. The
   SAN list must carry every address clients actually dial (see the SAN
   guidance in the script header). Renewal/reissue: re-run with `--force`,
   install the new files, restart the hub — devices keep trusting the same
   CA and need no change.
3. `fetch-ca.sh [-o <file>] <ca-dir>` — prepares `ca.pem` on the admin's
   machine and verifies it. Transferring the file to a device is a manual
   side-channel performed by the owner (scp, USB, ...). On Android the
   monitor's «Import CA» settings action parses and stores it (plan §13.3,
   §13.5); the direct profile then trusts exactly the hub's own CA. No CA
   bytes travel in the provisioning QR.

The relay's own certificate is provided by the relay operator; the hub pins
the relay's CA via `relay.ca_file` (e.g. `/etc/llm-hub/keys/relay-ca.pem`,
0600). It need not be the hub's own CA — the relay is external
infrastructure (plan §11.2, §14.3).

TLS is 1.2 minimum with an explicit cipher list (plan §14.1). The only
plain-text exception is the debug-only `plain_listen` port, which serves
exactly `GET /healthz` unauthenticated and is never a client transport.

## Credentials and token rotation

Every credential from plan §19.1, where its file lives, how to replace it,
what to restart and how to verify. **Only the hub is ever restarted**
(`systemctl restart llm-hub`); the shared relay is external, so anything on
the relay side is changed by the owner where the relay runs (plan §11).
Token values are never logged and never appear in API responses.

| Credential | File (0600) | Replace | Restart | Verify |
| --- | --- | --- | --- | --- |
| Admin token | `/etc/llm-hub/keys/admin.token` (or env `LLM_HUB_ADMIN_TOKEN`) | write a new `openssl rand -hex 32` value | hub | web login with the new token succeeds; the old token is rejected |
| Monitor token (= the relay's shared client-leg credential, §11.5) | `/etc/llm-hub/keys/monitor.token` (or env `LLM_HUB_MONITOR_TOKEN`) | **one rotation point:** write the new value in BOTH the hub file AND the relay configuration (external — the owner's step); then re-provision devices (below) | hub | `GET /api/qr/relay` renders a QR carrying the new token; monitor requests authenticate |
| Gateway key (per gateway) | `/etc/llm-hub/keys/<gateway-id>.key` (e.g. `gateway-a.key`) | replace the file with the new gateway key | hub | `/api/status` shows the gateway up; its models appear in `/v1/models` |
| Class (proxy) token | `/etc/llm-hub/keys/<id>.token` per `proxy_tokens` entry | replace the file (tokens are also manageable via `/api/routing/tokens`) | hub | a client using that token still lists only the permitted gateways |
| Relay tunnel token (relay only) | `/etc/llm-hub/keys/relay-tunnel.key` | write the new value in BOTH the hub file AND the relay configuration (external) | hub | the tunnel reconnects; the relay section of `/api/status` shows it connected |

Rotation notes:

- **Monitor token / shared relay credential (plan §11.5):** the relay's
  client-leg token and the hub's monitor token are the SAME value, and
  there is exactly one rotation point: replacing the token in both copies
  rotates both legs at once. After rotation, already-provisioned devices
  still hold the old token and stop authenticating — re-provision them by
  scanning a fresh QR (the web «Remote access» section renders the relay QR
  from the current monitor token; the LAN QR likewise).
- Generate new random values; a lost or leaked token is never «recovered»
  — it is replaced.
- After replacing any file: `chown llm-hub:llm-hub` it, keep mode 0600,
  then `systemctl restart llm-hub`.

**Recovery after a lost token:** re-provision via QR for the monitor
(fresh QR from the web UI); file replacement for everything else (write a
new value into the file, restart the hub).

## Verification (safe GETs only)

After installation and after every rotation:

```sh
curl --cacert <ca.pem> https://<host>:8095/v1/models
curl --cacert <ca.pem> https://<host>:8095/api/status
```

Both must answer 200 without touching any mutable state. If a
`plain_listen` port is configured (debugging only), `curl
http://127.0.0.1:<plain-port>/healthz` is the only plain-text check.

## Client connection

The agent CLI and any OpenAI-compatible client connect as a provider with:

- `baseURL` `https://<host>:8095/v1`
- `apiKey` the proxy or admin token (empty when no token is configured)
- `model` any id from `/v1/models`: a concrete gateway model or an alias
  with balancing (see `docs/agents.md` for the agent-class map)

For a pure localhost setup set `tls.enabled=false` (plain HTTP on `listen`;
local debugging only, never production — plan §5.2). The debug-only
`plain_listen` port serves exactly `GET /healthz` and is never a client
transport.

**LAN QR caveat:** with `listen` bound to `0.0.0.0` the provisioning QR
still carries the correct address, because its `server` value comes from the
admin browser's `Host` header, not from `listen` (plan §17.9 step 7).

## Firewall and listen address

Recommendations (plan §14.2):

- Restrict `listen` to the LAN interface, or to `127.0.0.1` when remote
  access is not needed.
- Firewall port 8095: allow only the LAN subnet, e.g.
  `ufw allow from <lan-subnet> to any port 8095 proto tcp`.
- The shared relay on its public host is the only surface that must stay
  reachable from the internet — it is external infrastructure (plan §11);
  nothing on the hub host needs to be internet-reachable.

## Other assets (plan §19.1)

- Session hashes and journal metadata live in the DATA_DIR
  (`/var/lib/llm-hub`, 0700; `usage.db` 0600) — the directory's 0700 mode
  is the protection.
- The monitor APK is served by the hub from `monitor.apk_path` over HTTPS;
  the APK signing keystore stays outside the repository (build-time env
  vars only, plan §13.9).
- TLS keys, the CA and every token file: 0600, outside the repository,
  owned by `llm-hub` (except the offline `ca.key` backup).
