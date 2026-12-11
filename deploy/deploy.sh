#!/usr/bin/env bash
# deploy.sh — деплой rig-web на риг ($RIG_HOST; порт 8090, прод Strata 8080 не трогаем).
# Машинно-зависимые настройки — в deploy/deploy.conf (шаблон: deploy.conf.example).
set -euo pipefail

HERE=$(cd "$(dirname "$0")/.." && pwd)

# machine-specific overrides, not in git (cp deploy.conf.example deploy.conf);
# sourced with set -a so plain KEY=value lines land in the environment
_conf="$HERE/deploy/deploy.conf"
if [ -f "$_conf" ]; then
  set -a; . "$_conf"; set +a
fi

# defaults; deploy.conf (above) and the exported environment take precedence
RIG_HOST=${RIG_HOST:-192.168.1.6}
RIG_USER=${RIG_USER:-}
RIG_DIR=${RIG_DIR:-/home/ashirin/rig-web}
RIG_HOME=${RIG_HOME:-}
RIG_WEB_PORT=${RIG_WEB_PORT:-8090}
RIG_PYTHON=${RIG_PYTHON:-python3}
# BatchMode: при отвалившейся ключевой авторизации ssh висел бы на интерактивном
# запросе пароля (ConnectTimeout покрывает только установку соединения), и
# деплой повис бы без вывода
SSH_OPTS=${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=15 -o ServerAliveCountMax=4}
# a user-supplied SSH_OPTS replaces the default wholesale; re-add the two
# options whose absence makes the deploy hang on an interactive password
# prompt instead of failing fast
case "$SSH_OPTS" in *BatchMode*) ;; *) SSH_OPTS="$SSH_OPTS -o BatchMode=yes" ;; esac
case "$SSH_OPTS" in *ConnectTimeout*) ;; *) SSH_OPTS="$SSH_OPTS -o ConnectTimeout=10" ;; esac

# RIG_USER: the user part of user@host, or determined once via ssh whoami
if [ -z "$RIG_USER" ]; then
  case "$RIG_HOST" in
    *@*) RIG_USER=${RIG_HOST%%@*} ;;
    *) RIG_USER=$(ssh $SSH_OPTS "$RIG_HOST" whoami) || {
         echo "FAIL: RIG_USER не задан и ssh $RIG_HOST whoami не сработал — укажи RIG_USER в deploy/deploy.conf" >&2
         exit 1; } ;;
  esac
fi
RIG_HOME=${RIG_HOME:-/home/$RIG_USER}

# guard: the rsync step below runs with --delete, so RIG_DIR must never point
# at a system path — "", "/" or "/home" (or exactly /home/<one level>) would
# wipe the target directory wholesale; spaces only warn (commands quote it)
RIG_DIR=${RIG_DIR%/}
# system prefixes first: the old guard only knew "/", "/home" and
# /home/<user>, so /etc, /usr, /var, /tmp or the Strata directory itself
# sailed through into rsync --delete
case "$RIG_DIR" in
  /etc | /etc/* | /usr | /usr/* | /var | /var/* | /bin | /bin/* | /sbin | /sbin/* \
  | /lib | /lib/* | /lib64 | /lib64/* | /boot | /boot/* | /root | /root/* \
  | /srv | /srv/* | /tmp | /tmp/* | /dev | /dev/* | /proc | /proc/* | /sys | /sys/*)
    echo "FAIL: RIG_DIR='$RIG_DIR' — системный путь: rsync --delete вычистил бы его целиком. Укажи каталог деплоя в deploy/deploy.conf." >&2
    exit 1 ;;
  "$RIG_HOME/Strata" | "$RIG_HOME/Strata/"*)
    echo "FAIL: RIG_DIR='$RIG_DIR' — каталог Strata: rsync --delete вычистил бы стартеры и конфиги движка." >&2
    exit 1 ;;
esac
case "$RIG_DIR" in
  "" | "/" | "/home" | /home/*)
    case "$RIG_DIR" in
      /home/*/*) ;;  # deeper than /home/<user> — a normal deploy directory
      *) echo "FAIL: RIG_DIR='$RIG_DIR' — системный путь («/», «/home» или /home/<пользователь>): rsync --delete вычистил бы его целиком. Укажи каталог деплоя в deploy/deploy.conf." >&2
         exit 1 ;;
    esac
    ;;
esac
case "$RIG_DIR" in
  *" "*) echo "WARN: в RIG_DIR='$RIG_DIR' есть пробелы — деплой их переживёт, но без них спокойнее" >&2 ;;
esac

echo "== деплой rig-web"
echo "   риг: $RIG_HOST (пользователь: $RIG_USER, home: $RIG_HOME)"
echo "   каталог: $RIG_DIR, порт health-check: $RIG_WEB_PORT, python: $RIG_PYTHON"

# Сборка безусловна на каждом деплое: существующий web/dist может быть устаревшим
# (его увезли бы на риг как есть), а npm run build (tsc -b) — обязательный гейт
# перед любым деплоем (AGENTS.md).
echo "== frontend: npm ci && npm run build"
(cd "$HERE/web" && npm ci && npm run build)

echo "== backend: smoke (fake-режим, временные каталоги)"
# гейтом деплоя был только tsc: регрессия бэкенда уезжала на риг, где
# единственная проверка — 200 на /api/state. smoke быстрый и живёт на своём
# venv репозитория
"$HERE/server/.venv/bin/python" "$HERE/server/tests/smoke.py" || {
  echo "FAIL: smoke-проверки не прошли — деплой отменён" >&2
  exit 1
}

echo "== бэкап прежней версии на риге -> $RIG_DIR.prev"
# rsync, а не cp -a: копия .venv рига (сотни мегабайт) в бэкапе не нужна,
# её всё равно пересоздаёт/доливает шаг зависимостей ниже. data/ тоже нет:
# бэкап снимается до остановки юнита, и rsync живой SQLite в WAL-режиме утащил
# бы порванный дамп; откат (README) отодвигает рабочий data/ в сторону и
# возвращает его, так что копия журнала в .prev не нужна вовсе
ssh $SSH_OPTS "$RIG_HOST" "if [ -d \"$RIG_DIR\" ] && [ -n \"\$(ls -A \"$RIG_DIR\" 2>/dev/null)\" ]; then rm -rf \"$RIG_DIR.prev\"; mkdir -p \"$RIG_DIR.prev\"; rsync -a --exclude .venv --exclude data \"$RIG_DIR/\" \"$RIG_DIR.prev/\"; fi"

echo "== rsync -> $RIG_HOST:$RIG_DIR"
ssh $SSH_OPTS "$RIG_HOST" "mkdir -p \"$RIG_DIR\""
rsync -a --delete -e "ssh $SSH_OPTS" \
  --exclude .git --exclude node_modules --exclude .venv --exclude __pycache__ --exclude '*.log' \
  --exclude data --exclude .dev-data --exclude .env --exclude deploy/deploy.conf \
  "$HERE/" "$RIG_HOST:$RIG_DIR/"

echo "== ComfyUI: узел зеркалирования прогресса"
# ComfyUI адресует события выполнения только клиенту, поставившему задачу в
# очередь, — пошаговый прогресс rig-web читает из файла-зеркала, который
# пишет custom node deploy/comfyui-progress-node. Копируем его в custom_nodes
# ComfyUI; демон подхватывает узел только после рестарта, и деплой его НЕ
# делает (мог бы прервать генерацию) — если узел менялся, рестартаните вручную:
#   sudo systemctl restart comfyui
if [ -n "${COMFY_DIR:-}" ]; then
  if ssh $SSH_OPTS "$RIG_HOST" "test -d \"$COMFY_DIR/custom_nodes\""; then
    ssh $SSH_OPTS "$RIG_HOST" "mkdir -p \"$COMFY_DIR/custom_nodes/rigweb_progress\""
    rsync -a -e "ssh $SSH_OPTS" "$HERE/deploy/comfyui-progress-node/" \
      "$RIG_HOST:$COMFY_DIR/custom_nodes/rigweb_progress/"
    echo "OK: узел -> $COMFY_DIR/custom_nodes/rigweb_progress (нужен рестарт comfyui)"
  else
    echo "WARN: COMFY_DIR='$COMFY_DIR' — каталога custom_nodes нет, узел не установлен"
  fi
else
  echo "note: COMFY_DIR не задан — узел прогресса не ставится (в вкладке не будет пошагового прогресса)"
fi

echo "== venv и зависимости на риге"
# --upgrade обязателен: requirements заданы как >=, а pip на существующем venv
# без --upgrade считает их удовлетворёнными и ничего не поднимает — новый код
# уезжает со старыми зависимостями
ssh $SSH_OPTS "$RIG_HOST" "cd \"$RIG_DIR\" && { [ -x .venv/bin/python ] || $RIG_PYTHON -m venv .venv; } && .venv/bin/pip install -q --upgrade -r server/requirements.txt"

echo "== systemd unit: автозапуск при загрузке"
# deploy/rig-web.service is a TEMPLATE (@RIG_USER@/@RIG_DIR@/@RIG_HOME@): render
# it ON THE RIG from the copy rsync just put there, then install the rendered
# file. The step stays OPTIONAL: a sudo -n that lost NOPASSWD used to abort the
# deploy exactly between rsync and the restart — new code on disk, old process
# in memory. The unit only adds boot autostart; the restart below survives its
# absence (systemd path or the nohup fallback), so warn and continue. st=$?
# keeps the install status for ssh: without it the trailing rm -f would always
# exit 0 and the warn below could never fire.
# mktemp instead of a predictable /tmp path: a local attacker on the rig
# could swap a symlink between the sed write and the root install read
if ! ssh $SSH_OPTS "$RIG_HOST" "tmp=\$(mktemp) && sed -e \"s|@RIG_USER@|$RIG_USER|g\" -e \"s|@RIG_DIR@|$RIG_DIR|g\" -e \"s|@RIG_HOME@|$RIG_HOME|g\" \"$RIG_DIR/deploy/rig-web.service\" > \"\$tmp\" && sudo -n install -m 0644 -o root -g root \"\$tmp\" /etc/systemd/system/rig-web.service && sudo -n systemctl daemon-reload && sudo -n systemctl enable rig-web.service; st=\$?; rm -f \"\$tmp\"; exit \$st"; then
  echo "WARN: не удалось поставить/включить юнит rig-web (нет sudo -n на риге?) —"
  echo "WARN: продолжаю деплой; автозапуск при загрузке НЕ включён, рестарт идёт ниже"
fi

echo "== остановка юнита (если стоит)"
# Штатное завершение через systemd ДО pkill; шаг необязательный (юнита может не
# быть, sudo -n может не работать) — тогда процесс снимет pkill ниже. Окно
# недоступности не растягиваем: stop -> pkill -> restart идут подряд.
ssh $SSH_OPTS "$RIG_HOST" "sudo -n systemctl stop rig-web.service" >/dev/null 2>&1 || true

echo "== чистка вне-systemd инстансов"
# pkill after stop is the insurance against a "ghost" instance of THIS deploy
# outside systemd (left by a previous deploy's nohup fallback): it would make
# `systemctl restart` succeed — the job forks, the new instance dies on
# EADDRINUSE, and the health-check gets OK from the orphan running old code.
# The pattern is narrowed to this deploy's venv path ($RIG_DIR/.venv/bin/python,
# escaped below) so instances from other checkouts are never touched. The [.]
# class around the dot (the old code used [s] before "erver") keeps pkill from
# matching the bash -c of this very ssh call: its command line contains
# "[.]venv...", which the regex does not match.
_dir_re=$(printf '%s' "$RIG_DIR" | sed -e 's/\\/\\\\/g' -e 's/[][*^$.(){}?+|]/\\&/g')
ssh $SSH_OPTS "$RIG_HOST" "pkill -f \"$_dir_re/[.]venv/bin/python\" 2>/dev/null || true; sleep 1; pkill -9 -f \"$_dir_re/[.]venv/bin/python\" 2>/dev/null || true; sleep 1"

echo "== рестарт через systemd"
if ! ssh $SSH_OPTS "$RIG_HOST" "sudo -n systemctl restart rig-web.service"; then
  # pkill выше мог снять юнит вместе с процессом, и systemd (Restart=on-failure)
  # поднимет его сам уже с новым кодом: если порт отвечает, nohup-фолбэк умер бы
  # на EADDRINUSE, оставив в логе пустой файл и панику в health-check
  if ssh $SSH_OPTS "$RIG_HOST" "curl -sf -m 2 http://127.0.0.1:$RIG_WEB_PORT/api/state" > /dev/null 2>&1; then
    echo "OK: юнит поднялся сам после pkill — nohup-фолбэк не нужен"
  else
    # страховка: юнит не поднялся — старый способ, чтобы приложение точно жило.
    # Абсолютные пути, чтобы суженный паттерн pkill выше покрывал и фолбэк.
    echo "WARN: systemctl restart не сработал, откат на nohup"
    ssh $SSH_OPTS "$RIG_HOST" "cd \"$RIG_DIR\" && setsid nohup \"$RIG_DIR/.venv/bin/python\" \"$RIG_DIR/server/app.py\" > /tmp/rig-web.log 2>&1 < /dev/null & echo started"
  fi
fi

echo "== health-check /api/state (до 60 с)"
# дедлайн по часам: одна итерация может стоить ~16 с (ssh ConnectTimeout 10 +
# curl 5 + sleep 1), так что 30 итераций — это не 30 секунд на плохой связи
_hc_deadline=$((SECONDS + 60))
for _ in $(seq 1 30); do
  if ssh $SSH_OPTS "$RIG_HOST" "curl -sf -m 5 http://127.0.0.1:$RIG_WEB_PORT/api/state" > /dev/null 2>&1; then
    echo "OK: rig-web отвечает на http://$RIG_HOST:$RIG_WEB_PORT"
    exit 0
  fi
  sleep 1
  [ "$SECONDS" -ge "$_hc_deadline" ] && break
done
echo "FAIL: rig-web не ответил за 60 с. Лог: ssh $RIG_HOST 'journalctl -u rig-web -n 50 --no-pager' (или /tmp/rig-web.log при откате на nohup)"
echo "Откат: прежняя версия на риге в $RIG_DIR.prev — сценарий в deploy/README.md (раздел отката): отодвинуть data/, вернуть .prev, поднять юнит"
exit 1
