#!/usr/bin/env bash
# deploy.sh — деплой rig-web на риг 192.168.1.6 (порт 8090; прод Strata 8080 не трогаем).
set -euo pipefail

RIG_HOST=${RIG_HOST:-192.168.1.6}
RIG_DIR=${RIG_DIR:-/home/ashirin/rig-web}
RIG_WEB_PORT=${RIG_WEB_PORT:-8090}
HERE=$(cd "$(dirname "$0")/.." && pwd)

# Сборка безусловна на каждом деплое: существующий web/dist может быть устаревшим
# (его увезли бы на риг как есть), а npm run build (tsc -b) — обязательный гейт
# перед любым деплоем (AGENTS.md).
echo "== frontend: npm ci && npm run build"
(cd "$HERE/web" && npm ci && npm run build)

echo "== бэкап прежней версии на риге -> $RIG_DIR.prev"
ssh "$RIG_HOST" "if [ -d $RIG_DIR ] && [ -n \"\$(ls -A $RIG_DIR 2>/dev/null)\" ]; then rm -rf $RIG_DIR.prev; cp -a $RIG_DIR $RIG_DIR.prev; fi"

echo "== rsync -> $RIG_HOST:$RIG_DIR"
ssh "$RIG_HOST" "mkdir -p $RIG_DIR"
rsync -a --delete \
  --exclude .git --exclude node_modules --exclude .venv --exclude __pycache__ --exclude '*.log' \
  --exclude data \
  "$HERE/" "$RIG_HOST:$RIG_DIR/"

echo "== venv и зависимости на риге"
ssh "$RIG_HOST" "cd $RIG_DIR && { [ -x .venv/bin/python ] || python3 -m venv .venv; } && .venv/bin/pip install -q -r server/requirements.txt"

echo "== systemd unit: автозапуск при загрузке"
# ставим юнит из уже засинхроненной на риг копии репозитория (rsync выше),
# включаем при загрузке; /dev/stdin-трюк с pipe-stdin срабатывает через раз,
# поэтому берём путь на риге
ssh "$RIG_HOST" "sudo -n install -m 0644 -o root -g root $RIG_DIR/deploy/rig-web.service /etc/systemd/system/rig-web.service && sudo -n systemctl daemon-reload && sudo -n systemctl enable rig-web.service"

echo "== чистка вне-systemd инстансов"
# Безусловный pkill перед рестартом: «призрачный» инстанс вне systemd (остался от
# nohup-фолбэка прошлого деплоя) делает systemctl restart успешным — job на форке,
# новый инстанс падает на EADDRINUSE, а health-check получает OK от процесса-сироты
# со старым кодом. Паттерн убивает и юнитовский процесс — не страшно: следом идёт
# systemctl restart. Два отдельных ssh-вызова: в командной строке shell, который
# ЗАПУСКАЕТ процесс, есть литерал server/app.py, поэтому pkill в том же вызове убил бы
# сам ssh-сеанс (Error 255). Класс-запись [s] в паттерне не даёт pkill совпасть с самим
# собой и с bash -c этого вызова (там "[s]erver...", а не "server...").
ssh "$RIG_HOST" "pkill -f '[s]erver/app\.py' 2>/dev/null || true; sleep 1; pkill -9 -f '[s]erver/app\.py' 2>/dev/null || true; sleep 1"

echo "== рестарт через systemd"
if ! ssh "$RIG_HOST" "sudo -n systemctl restart rig-web.service"; then
  # страховка: юнит не поднялся — старый способ, чтобы приложение точно жило
  echo "WARN: systemctl restart не сработал, откат на nohup"
  ssh "$RIG_HOST" "cd $RIG_DIR && setsid nohup .venv/bin/python server/app.py > /tmp/rig-web.log 2>&1 < /dev/null & echo started"
fi

echo "== health-check /api/state (до 30 с)"
for _ in $(seq 1 30); do
  if ssh "$RIG_HOST" "curl -sf -m 5 http://127.0.0.1:$RIG_WEB_PORT/api/state" > /dev/null 2>&1; then
    echo "OK: rig-web отвечает на http://$RIG_HOST:$RIG_WEB_PORT"
    exit 0
  fi
  sleep 1
done
echo "FAIL: rig-web не ответил за 30 с. Лог: ssh $RIG_HOST 'journalctl -u rig-web -n 50 --no-pager' (или /tmp/rig-web.log при откате на nohup)"
exit 1