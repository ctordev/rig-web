#!/usr/bin/env bash
# check.sh — интеграционная проверка на рабочей станции:
# QA-набор (run_qa.py) + backend в fake-режиме + все эндпоинты + SSE +
# сборка фронтенда. Плюс guard-тесты deploy.sh, dry-run rsync excludes,
# bash -n/shellcheck.
# SC2317: cleanup вызывается через trap, shellcheck его не видит.
# shellcheck disable=SC2317
set -euo pipefail
cd "$(dirname "$0")/.." || exit 1

FAIL=0
ok()  { printf "CHECK OK   %s\n" "$1"; }
bad() { printf "CHECK FAIL %s\n" "$1"; FAIL=1; }

if [ ! -f server/app.py ]; then bad "server/app.py не найден"; exit 1; fi

# venv
PY=server/.venv/bin/python
if [ ! -x "$PY" ]; then
  echo "== создаю server/.venv"
  python3 -m venv server/.venv || { bad "создание venv"; exit 1; }
  "$PY" -m pip install -q -r server/requirements.txt || { bad "pip install"; exit 1; }
fi
[ -x "$PY" ] || { bad "нет python в server/.venv"; exit 1; }

CHECK_DATA=$(mktemp -d)
BPID=
cleanup() {
  if [ -n "${BPID:-}" ]; then
    kill "$BPID" 2>/dev/null || true
    wait "$BPID" 2>/dev/null || true
  fi
  rm -rf "$CHECK_DATA"
}
trap cleanup EXIT

# ---------------------------------------------------------------- shell syntax
for f in deploy/deploy.sh scripts/check.sh; do
  if bash -n "$f"; then ok "bash -n $f"; else bad "bash -n $f"; fi
done
if command -v shellcheck >/dev/null 2>&1; then
  if shellcheck -x deploy/deploy.sh scripts/check.sh; then
    ok "shellcheck"
  else
    bad "shellcheck"
  fi
else
  echo "CHECK NOTE shellcheck не найден — пропускаю (не ошибка)"
fi

# ------------------------------------------------- deploy RIG_DIR guard tests
# Все проверки идут через --check с локальным realpath и отключённым
# deploy.conf: реальный ssh/rsync/деплой не нужен.
_deploy_check() {
  env RIG_DEPLOY_CONF= RIG_CHECK_LOCAL=1 RIG_HOST=localhost \
    RIG_USER=rigweb-check RIG_HOME=/home/rigweb-check \
    RIG_WEB_PORT=8090 RIG_DIR="$1" \
    bash deploy/deploy.sh --check
}

_expect_guard_fail() {
  local name=$1 dir=$2 out rc
  if out=$(_deploy_check "$dir" 2>&1); then rc=0; else rc=$?; fi
  if [ "$rc" -ne 0 ] && printf '%s' "$out" | grep -q 'FAIL:'; then
    ok "deploy guard: $name"
  else
    bad "deploy guard: $name (rc=$rc, out=$out)"
  fi
}

if out=$(_deploy_check /home/rigweb-check/rig-web 2>&1); then
  if grep -qx '/home/rigweb-check/rig-web' <<<"$out"; then
    ok "deploy --check: канонический путь"
  else
    bad "deploy --check: неожиданный вывод: $out"
  fi
else
  bad "deploy --check: безопасный RIG_DIR отклонён: $out"
fi
_expect_guard_fail "относительный Strata" "Strata"
_expect_guard_fail "относительный ." "."
_expect_guard_fail "сегмент .." "/home/rigweb-check/rig-web/../Strata"
_expect_guard_fail "пробел" "/home/rigweb-check/rig web"
_expect_guard_fail "табуляция" $'/home/rigweb-check/rig\tweb'
_expect_guard_fail "корень /" "/"
_expect_guard_fail "/home" "/home"
_expect_guard_fail "/home/<user>" "/home/rigweb-check"
_expect_guard_fail "потомок Strata" "/home/rigweb-check/Strata/child"
_expect_guard_fail "системный /etc" "/etc/rig-web"
_guard_link=$CHECK_DATA/rigweb-strata-link
if ln -s /home/rigweb-check/Strata "$_guard_link" 2>/dev/null; then
  _expect_guard_fail "symlink на Strata" "$_guard_link"
else
  bad "deploy guard: не удалось создать symlink для проверки"
fi

# ------------------------------------------------------- rsync exclude tests
# Точные anchored-шаблоны deploy.sh. Проверяем dry-run план и реальную копию
# во временный каталог: верхнеуровневые каталоги не едут, одноимённые
# вложенные каталоги обязаны остаться (иначе шаблон не anchored).
if ! command -v rsync >/dev/null 2>&1; then
  bad "rsync не найден"
else
  _rs=$CHECK_DATA/rsync-src
  _rd=$CHECK_DATA/rsync-dst
  mkdir -p "$_rs/data" "$_rs/data-fake" "$_rs/.dev-data" "$_rs/.dev-data2" \
    "$_rs/server/data" "$_rs/sub/.dev-data" "$_rs/sub/.dev-data2" \
    "$_rs/nested/data-fake" \
    "$_rs/keep" "$_rd"
  printf x > "$_rs/data/top.txt"
  printf x > "$_rs/data-fake/top.txt"
  printf x > "$_rs/.dev-data/top.txt"
  printf x > "$_rs/.dev-data2/top.txt"
  printf x > "$_rs/server/data/keep.txt"
  printf x > "$_rs/sub/.dev-data/keep.txt"
  printf x > "$_rs/sub/.dev-data2/keep.txt"
  printf x > "$_rs/nested/data-fake/keep.txt"
  printf x > "$_rs/keep/root.txt"
  # Синхронно с rsync-excludes deploy.sh: править ОБА места вместе, иначе
  # тест соврёт (здесь дубль шаблонов, а не вызов deploy.sh).
  _rs_excludes=(--exclude /data/ --exclude /data-fake/ --exclude /.dev-data/ --exclude /.dev-data2/)

  if _plan=$(rsync -ain --delete "${_rs_excludes[@]}" "$_rs/" "$_rd/" 2>&1); then
    if printf '%s\n' "$_plan" | grep -Eq '(^| )(data|data-fake|\.dev-data|\.dev-data2)/'; then
      bad "rsync dry-run: верхнеуровневый data-каталог попал в план"
    else
      ok "rsync dry-run: /data/, /data-fake/, /.dev-data/, /.dev-data2/ исключены"
    fi
    if printf '%s\n' "$_plan" | grep -Fq 'server/data/keep.txt' \
       && printf '%s\n' "$_plan" | grep -Fq 'sub/.dev-data/keep.txt' \
       && printf '%s\n' "$_plan" | grep -Fq 'sub/.dev-data2/keep.txt' \
       && printf '%s\n' "$_plan" | grep -Fq 'nested/data-fake/keep.txt'; then
      ok "rsync dry-run: вложенные одноимённые каталоги не исключены"
    else
      bad "rsync dry-run: anchored exclude съел вложенный каталог"
    fi
  else
    bad "rsync dry-run: $_plan"
  fi

  if rsync -a --delete "${_rs_excludes[@]}" "$_rs/" "$_rd/" \
     && [ ! -e "$_rd/data" ] && [ ! -e "$_rd/data-fake" ] && [ ! -e "$_rd/.dev-data" ] \
     && [ ! -e "$_rd/.dev-data2" ] \
     && [ -f "$_rd/server/data/keep.txt" ] \
     && [ -f "$_rd/sub/.dev-data/keep.txt" ] \
     && [ -f "$_rd/sub/.dev-data2/keep.txt" ] \
     && [ -f "$_rd/nested/data-fake/keep.txt" ]; then
    ok "rsync: фактическая копия соответствует anchored excludes"
  else
    bad "rsync: фактическая копия нарушила excludes"
  fi
fi

# ------------------------------------------------------------- QA-набор
# B14: раньше ни один гейт не звал run_qa.py — регрессии middleware/websocket/
# деградации/resume/stats не ловились до прода. Провал обязан дать bad +
# FAIL=1, а не мгновенный выход: set -e не срабатывает внутри условия if.
# Внешняя env-обвязка не нужна: run_qa.py сам изолирует каждый файл в
# отдельном процессе и поднимает окружение через _bootstrap.
if "$PY" server/tests/run_qa.py; then
  ok "server QA (run_qa.py)"
else
  bad "server QA (run_qa.py)"
fi

# ------------------------------------------------------------- fake backend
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
LOG=$CHECK_DATA/server.log

# RIG_WEB_STRATA_DIR — в несуществующий каталог: иначе на машине с настоящим
# ~/Strata список моделей/стартеров приходил бы от чужих файлов и проверка
# перестала бы быть герметичной. RIG_WEB_BUILD=check проверяет K6 identity.
RIG_WEB_FAKE=1 RIG_WEB_HOST=127.0.0.1 RIG_WEB_PORT=$PORT \
RIG_WEB_DATA_DIR=$CHECK_DATA RIG_WEB_STRATA_DIR=/nonexistent-rig-web-check \
RIGWEB_COMFY_PROGRESS=$CHECK_DATA/comfy-progress.json \
RIG_WEB_BUILD=check \
  "$PY" server/app.py > "$LOG" 2>&1 &
BPID=$!

_ready=0
# K41: бюджет готовности не должен быть жёстче startup_timeout=20 у QA-харнесса
# (harness.py): на медленной машине 40×0.25 с (~12 с) давали ложный «fake
# backend не поднялся». 100×0.25 с = 25 с — с запасом над 20 с.
for _ in $(seq 1 100); do
  if curl -sf -m 2 "http://127.0.0.1:$PORT/api/state" > /dev/null 2>&1; then
    _ready=1
    break
  fi
  if ! kill -0 "$BPID" 2>/dev/null; then break; fi
  sleep 0.25
done
if [ "$_ready" = 1 ]; then
  ok "fake backend готов"
else
  bad "fake backend не поднялся"
  tail -n 40 "$LOG" 2>/dev/null || true
  exit 1
fi

# GET /api/state — JSON разбирает Python, проверяются значения, не grep '"ok"'.
if state=$(curl -sf -m 5 "http://127.0.0.1:$PORT/api/state"); then
  if ! _state_report=$(printf '%s' "$state" | "$PY" -c '
import json
import math
import sys

try:
    data = json.load(sys.stdin)
except Exception as exc:
    print("FAIL\tJSON /api/state\t%s" % exc)
    raise SystemExit(0)
if not isinstance(data, dict):
    print("FAIL\tJSON /api/state\tожидался объект")
    raise SystemExit(0)

checks = []
def check(name, cond, detail=""):
    checks.append((name, bool(cond), detail))

for key in ("ts", "cpu", "gpus", "mem", "disk", "net", "strata"):
    check("state." + key, key in data)

ts = data.get("ts")
check("state.ts конечен", isinstance(ts, (int, float)) and not isinstance(ts, bool)
      and math.isfinite(ts), repr(ts))
strata = data.get("strata")
check("state.strata объект", isinstance(strata, dict))
engine = strata.get("engine") if isinstance(strata, dict) else None
check("strata.engine объект", isinstance(engine, dict))
if isinstance(engine, dict):
    check("engine.up is True (fake)", engine.get("up") is True, repr(engine.get("up")))
    check("engine.known is True", engine.get("known") is True, repr(engine.get("known")))
check("state.build == check", data.get("build") == "check", repr(data.get("build")))

for name, passed, detail in checks:
    print(("OK" if passed else "FAIL") + "\t" + name + ("\t" + detail if detail else ""))
'); then
    _state_report=$'FAIL\tJSON /api/state\tPython не смог разобрать ответ'
  fi
  while IFS=$'\t' read -r _st _name _detail; do
    case "$_st" in
      OK) ok "$_name" ;;
      FAIL) bad "$_name${_detail:+: $_detail}" ;;
    esac
  done <<< "$_state_report"
else
  bad "GET /api/state"
fi

# GET /api/models + start/stop в fake-режиме
models=$(curl -sf -m 5 "http://127.0.0.1:$PORT/api/models") || bad "GET /api/models"
first_id=
if [ -n "${models:-}" ]; then
  if first_id=$(printf '%s' "$models" | "$PY" -c '
import json
import sys

try:
    data = json.load(sys.stdin)
except Exception:
    raise SystemExit(1)
if not isinstance(data, dict) or not isinstance(data.get("items"), list):
    raise SystemExit(1)
if not isinstance(data.get("current"), str):
    raise SystemExit(1)
items = data["items"]
if not items or not isinstance(items[0], dict):
    raise SystemExit(1)
mid = items[0].get("id")
if not isinstance(mid, str) or not mid:
    raise SystemExit(1)
print(mid)
'); then
    ok "models: items[0].id = $first_id"
  else
    bad "models: нет items[0].id"
  fi
else
  bad "models: пустой ответ"
fi

_action_check() {
  local name=$1 url=$2 expected_code=$3 outfile=$4 code
  if code=$(curl -sS -m 5 -X POST -o "$outfile" -w '%{http_code}' "$url"); then
    if _action_detail=$("$PY" -c '
import json
import sys

path, code, expected = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
try:
    with open(path, encoding="utf-8") as fh:
        data = json.load(fh)
except Exception as exc:
    print("не JSON: %s" % exc)
    raise SystemExit(1)
if not isinstance(data, dict) or data.get("ok") is not True:
    print("ожидался ok is True, получено %r" % (data,))
    raise SystemExit(1)
if code != expected:
    print("HTTP %s, ожидался %s" % (code, expected))
    raise SystemExit(1)
' "$outfile" "$code" "$expected_code"); then
      ok "$name"
    else
      bad "$name${_action_detail:+: $_action_detail}"
    fi
  else
    bad "$name: curl"
  fi
}

if [ -n "${first_id:-}" ]; then
  _action_check "POST start: ok is True" \
    "http://127.0.0.1:$PORT/api/models/$first_id/start" 202 "$CHECK_DATA/start.json"
  _action_check "POST stop: ok is True" \
    "http://127.0.0.1:$PORT/api/models/$first_id/stop" 200 "$CHECK_DATA/stop.json"
fi

# SSE (сид подписчику приходит первым: ждём и snapshot в первых 8 КБ)
sse=$({ curl -s -m 4 -N "http://127.0.0.1:$PORT/api/events" || true; } | head -c 8000)
if printf '%s' "$sse" | grep -q "event: snapshot"; then
  ok "SSE snapshot"
else
  bad "SSE: нет event: snapshot"
fi

# фронтенд
if [ -d web ]; then
  # K42: npm ci не только при отсутствии node_modules, но и когда
  # package-lock.json новее каталога — иначе устаревший node_modules после
  # изменения lock проходил бы проверку, а сборка могла бы разойтись.
  if (cd web && if [ ! -d node_modules ] || [ package-lock.json -nt node_modules ]; then npm ci; fi && npm run build); then
    ok "web build"
  else
    bad "web build"
  fi
  if [ -f web/dist/index.html ]; then
    ok "dist/index.html"
  else
    bad "dist/index.html нет"
  fi
  if [ -f web/tests/sse.test.mjs ]; then
    if (cd web && node --test tests/sse.test.mjs) > "$CHECK_DATA/sse-test.log" 2>&1; then
      ok "SSE channel tests"
    else
      bad "SSE channel tests"
      tail -n 20 "$CHECK_DATA/sse-test.log" 2>/dev/null
    fi
  fi
else
  bad "каталог web/ не найден"
fi

# smoke бэкенда. Если файла нет, успех check.sh означает только базовое
# покрытие — не заявляем полное.
SMOKE_RAN=0
if [ -f server/tests/smoke.py ]; then
  SMOKE_RAN=1
  mkdir -p "$CHECK_DATA/smoke-data"
  if RIG_WEB_DATA_DIR=$CHECK_DATA/smoke-data SMOKE_PORT=$SMOKE_PORT \
      RIGWEB_COMFY_PROGRESS=$CHECK_DATA/smoke-progress.json \
      "$PY" server/tests/smoke.py; then
    ok "server smoke"
  else
    bad "server smoke"
  fi
else
  echo "CHECK NOTE server/tests/smoke.py отсутствует — smoke не запускался"
fi

kill "$BPID" 2>/dev/null || true
wait "$BPID" 2>/dev/null || true
BPID=

if [ $FAIL -ne 0 ]; then
  # лог живёт в $CHECK_DATA и удаляется trap'ом — показываем хвост сейчас,
  # а не оставляем мусор в /tmp
  echo "== хвост $LOG"
  tail -n 40 "$LOG" 2>/dev/null || true
  echo "CHECK FAIL — есть провалы (см. выше)"
elif [ "$SMOKE_RAN" = 1 ]; then
  echo "CHECK OK — backend, frontend, QA-набор, smoke, deploy guards и rsync excludes"
else
  echo "CHECK OK (базовое покрытие) — smoke отсутствует, полное покрытие не подтверждено"
fi
exit "$FAIL"