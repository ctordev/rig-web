#!/usr/bin/env bash
# check.sh — интеграционная проверка на рабочей станции:
# backend в fake-режиме + все эндпоинты + SSE + сборка фронтенда.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

PORT=${CHECK_PORT:-18099}
FAIL=0
ok()  { printf "CHECK OK   %s\n" "$1"; }
bad() { printf "CHECK FAIL %s\n" "$1"; FAIL=1; }

if [ ! -f server/app.py ]; then bad "server/app.py не найден"; exit 1; fi

# venv
if [ ! -x server/.venv/bin/python ]; then
  echo "== создаю server/.venv"
  python3 -m venv server/.venv || bad "создание venv"
  server/.venv/bin/pip install -q -r server/requirements.txt || bad "pip install"
fi
PY=server/.venv/bin/python
[ -x "$PY" ] || { bad "нет python в server/.venv"; exit 1; }

# подъём backend в fake-режиме
RIG_WEB_FAKE=1 RIG_WEB_PORT=$PORT "$PY" server/app.py > /tmp/rig-web-check.log 2>&1 &
BPID=$!
trap 'kill $BPID 2>/dev/null' EXIT

for _ in $(seq 1 20); do
  curl -sf -m 2 "http://127.0.0.1:$PORT/api/state" > /dev/null 2>&1 && break
  sleep 0.5
done

# GET /api/state — ключи контракта
state=$(curl -sf -m 5 "http://127.0.0.1:$PORT/api/state") || bad "GET /api/state"
if [ -n "${state:-}" ]; then
  for key in ts cpu gpus mem disk net strata; do
    if printf '%s' "$state" | grep -q "\"$key\""; then ok "state.$key"; else bad "state: нет ключа $key"; fi
  done
fi

# GET /api/models + start/stop в fake-режиме
models=$(curl -sf -m 5 "http://127.0.0.1:$PORT/api/models") || bad "GET /api/models"
first_id=$("$PY" -c "import json,sys;print(json.load(sys.stdin)['items'][0]['id'])" <<< "${models:-}" 2>/dev/null)
if [ -n "${first_id:-}" ]; then
  ok "models: первый id = $first_id"
  curl -sf -m 5 -X POST "http://127.0.0.1:$PORT/api/models/$first_id/start" | grep -q '"ok"' && ok "POST start" || bad "POST start"
  curl -sf -m 5 -X POST "http://127.0.0.1:$PORT/api/models/$first_id/stop"  | grep -q '"ok"' && ok "POST stop"  || bad "POST stop"
else
  bad "models: нет items[0].id"
fi

# SSE (сид подписчику приходит первым: ждём и snapshot в первых 8 КБ)
sse=$(curl -s -m 4 -N "http://127.0.0.1:$PORT/api/events" | head -c 8000)
printf '%s' "$sse" | grep -q "event: snapshot" && ok "SSE snapshot" || bad "SSE: нет event: snapshot"

# фронтенд
if [ -d web ]; then
  (cd web && { [ -d node_modules ] || npm ci; } && npm run build) && ok "web build" || bad "web build"
  [ -f web/dist/index.html ] && ok "dist/index.html" || bad "dist/index.html нет"
else
  bad "каталог web/ не найден"
fi

# smoke бэкенда, если уже написан
if [ -f server/tests/smoke.py ]; then
  "$PY" server/tests/smoke.py && ok "server smoke" || bad "server smoke"
fi

kill $BPID 2>/dev/null
if [ $FAIL -eq 0 ]; then echo "CHECK OK — все проверки пройдены"; else echo "CHECK FAIL — есть провалы (см. выше и /tmp/rig-web-check.log)"; fi
exit $FAIL