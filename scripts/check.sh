#!/usr/bin/env bash
# check.sh — интеграционная проверка на рабочей станции:
# backend в fake-режиме + все эндпоинты + SSE + сборка фронтенда.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

FAIL=0
ok()  { printf "CHECK OK   %s\n" "$1"; }
bad() { printf "CHECK FAIL %s\n" "$1"; FAIL=1; }

if [ ! -f server/app.py ]; then bad "server/app.py не найден"; exit 1; fi

# venv
if [ ! -x server/.venv/bin/python ]; then
  echo "== создаю server/.venv"
  python3 -m venv server/.venv || bad "создание venv"
  server/.venv/bin/pip install -q -r server/requirements.txt || { bad "pip install"; exit 1; }
fi
PY=server/.venv/bin/python
[ -x "$PY" ] || { bad "нет python в server/.venv"; exit 1; }

# свободный порт через bind-тест: фиксированные 18099/18100 ломали два
# параллельных `make check` (EADDRINUSE у второго) и мешали любому, кто занял
# эти порты. CHECK_PORT переопределяет выбор (нужен для отладки).
free_port() {
  "$PY" -c 'import socket
s = socket.socket()
s.bind(("127.0.0.1", 0))
print(s.getsockname()[1])
s.close()'
}
PORT=${CHECK_PORT:-$(free_port)}
# порт для smoke — тоже свободный: PORT+1 мог быть занят чужим процессом
SMOKE_PORT=${CHECK_SMOKE_PORT:-$(free_port)}

# throwaway data dir: the fake-mode usage worker persists synthetic requests,
# and without this every `make check` would pollute the repo's data/usage.db
CHECK_DATA=$(mktemp -d)
LOG=$CHECK_DATA/server.log

# подъём backend в fake-режиме (только loopback: на время проверки UI не
# должен светиться в LAN). RIG_WEB_STRATA_DIR — в несуществующий каталог:
# иначе на машине с настоящим ~/Strata список моделей/стартеров приходил бы от
# чужих файлов и проверка перестала бы быть герметичной.
RIG_WEB_FAKE=1 RIG_WEB_HOST=127.0.0.1 RIG_WEB_PORT=$PORT RIG_WEB_DATA_DIR=$CHECK_DATA \
RIG_WEB_STRATA_DIR=/nonexistent-rig-web-check \
  "$PY" server/app.py > "$LOG" 2>&1 &
BPID=$!
trap 'kill $BPID 2>/dev/null; rm -rf "$CHECK_DATA"' EXIT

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

# smoke бэкенда, если уже написан. Отдельный свободный SMOKE_PORT: основной
# backend проверки ещё поднят, и smoke со своим сервером на том же порту упёрся
# бы в EADDRINUSE.
if [ -f server/tests/smoke.py ]; then
  SMOKE_PORT=$SMOKE_PORT "$PY" server/tests/smoke.py && ok "server smoke" || bad "server smoke"
fi

kill $BPID 2>/dev/null
if [ $FAIL -ne 0 ]; then
  # лог живёт в $CHECK_DATA и удаляется trap'ом — показываем хвост сейчас,
  # а не оставляем мусор в /tmp
  echo "== хвост $LOG"
  tail -n 40 "$LOG" 2>/dev/null
fi
rm -rf "$CHECK_DATA"
if [ $FAIL -eq 0 ]; then echo "CHECK OK — все проверки пройдены"; else echo "CHECK FAIL — есть провалы (см. выше)"; fi
exit $FAIL
