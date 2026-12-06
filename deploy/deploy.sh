#!/usr/bin/env bash
# deploy.sh — деплой rig-web на риг 192.168.1.6 (порт 8090; прод Strata 8080 не трогаем).
set -euo pipefail

RIG_HOST=${RIG_HOST:-192.168.1.6}
RIG_DIR=${RIG_DIR:-/home/ashirin/rig-web}
RIG_WEB_PORT=${RIG_WEB_PORT:-8090}
HERE=$(cd "$(dirname "$0")/.." && pwd)

echo "== frontend: собираем, если нет dist"
if [ ! -f "$HERE/web/dist/index.html" ]; then
  (cd "$HERE/web" && npm ci && npm run build)
fi

echo "== бэкап прежней версии на риге -> $RIG_DIR.prev"
ssh "$RIG_HOST" "if [ -d $RIG_DIR ] && [ -n \"\$(ls -A $RIG_DIR 2>/dev/null)\" ]; then rm -rf $RIG_DIR.prev; cp -a $RIG_DIR $RIG_DIR.prev; fi"

echo "== rsync -> $RIG_HOST:$RIG_DIR"
ssh "$RIG_HOST" "mkdir -p $RIG_DIR"
rsync -a --delete \
  --exclude .git --exclude node_modules --exclude .venv --exclude __pycache__ --exclude '*.log' \
  "$HERE/" "$RIG_HOST:$RIG_DIR/"

echo "== venv и зависимости на риге"
ssh "$RIG_HOST" "cd $RIG_DIR && { [ -x .venv/bin/python ] || python3 -m venv .venv; } && .venv/bin/pip install -q -r server/requirements.txt"

echo "== рестарт"
# Два отдельных ssh-вызова: в командной строке shell, который ЗАПУСКАЕТ процесс, есть литерал
# server/app.py, поэтому pkill в том же вызове убил бы сам ssh-сеанс (Error 255). Класс-запись [s]
# в паттерне не даёт pkill совпасть с самим собой и с bash -c этого вызова (там "[s]erver...", а не "server...").
# Второй pkill -9 добивает экземпляры, зависшие на graceful shutdown из-за открытых SSE-соединений
# (в app.py для этого есть timeout_graceful_shutdown=3 — здесь -9 работает как страховка).
ssh "$RIG_HOST" "pkill -f '[s]erver/app\.py' 2>/dev/null || true; sleep 1; pkill -9 -f '[s]erver/app\.py' 2>/dev/null || true; sleep 1"
ssh "$RIG_HOST" "cd $RIG_DIR && setsid nohup .venv/bin/python server/app.py > /tmp/rig-web.log 2>&1 < /dev/null & echo started"

echo "== health-check /api/state (до 30 с)"
for _ in $(seq 1 30); do
  if ssh "$RIG_HOST" "curl -sf -m 5 http://127.0.0.1:$RIG_WEB_PORT/api/state" > /dev/null 2>&1; then
    echo "OK: rig-web отвечает на http://$RIG_HOST:$RIG_WEB_PORT"
    exit 0
  fi
  sleep 1
done
echo "FAIL: rig-web не ответил за 30 с. Лог: ssh $RIG_HOST 'tail -50 /tmp/rig-web.log'"
exit 1