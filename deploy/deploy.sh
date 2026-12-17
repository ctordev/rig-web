#!/usr/bin/env bash
# deploy.sh — деплой rig-web на риг ($RIG_HOST; порт 8090, прод Strata 8080 не трогаем).
# Машинно-зависимые настройки — в deploy/deploy.conf (шаблон: deploy.conf.example).
#
# SC2016: удалённые скрипты намеренно передаются в одинарных кавычках — их
#         $1/$2 раскрывает только удалённый bash, а не локальный shell.
# SC2029: cmd уже собран с %q-quoting; его раскрытие на клиенте — это и есть
#         передача аргументов ssh, а не случайная интерполяция.
# SC2317: _cleanup/_on_exit вызываются через trap, shellcheck их не видит.
# shellcheck disable=SC2016,SC2029,SC2317
set -euo pipefail

HERE=$(cd "$(dirname "$0")/.." && pwd)

MODE=deploy
while [ "$#" -gt 0 ]; do
  case "$1" in
    --check|--dry-run)
      # Только проверка конфигурации: ни сборки, ни rsync, ни мутаций на риге.
      MODE=check
      ;;
    -h|--help)
      cat <<'EOF'
Использование: deploy.sh [--check|--dry-run]

  --check, --dry-run  проверить RIG_DIR и напечатать канонический путь.
                      Если ssh до рига недоступен, канонизация выполняется
                      локально (для guard-тестов); принудительно локально —
                      RIG_CHECK_LOCAL=1.
  -h, --help          эта справка.

Без --check/--dry-run выполняется реальный деплой (make deploy вызывает
именно его).
EOF
      exit 0
      ;;
    *)
      echo "FAIL: неизвестный аргумент '$1' (см. deploy.sh --help)" >&2
      exit 2
      ;;
  esac
  shift
done

# machine-specific overrides, not in git (cp deploy.conf.example deploy.conf).
# B1: the ENVIRONMENT wins over the file — deploy.conf only fills variables
# that are not already set in the environment. Previously the file was sourced
# under `set -a` and silently overrode exported variables, so
# `RIG_HOST=staging make deploy` would deploy to the host from the conf.
# A variable that is set in the environment counts as set even when empty
# (${!name+x}). Lines are parsed as plain assignments ([export ]NAME=value)
# with single-line values, as in deploy.conf.example; comments and any other
# shell code in the file are ignored. RIG_DEPLOY_CONF=/dev/null (or an empty
# string) disables the file.
# _CONF_ADDED lists the names taken from the file so --check can unset them
# again (K40: the machine file must never feed the guard tests — previously
# only the known variable names were restored and arbitrary conf variables
# leaked through).
_CONF_ADDED=()
_load_deploy_conf() {
  local conf=${RIG_DEPLOY_CONF-$HERE/deploy/deploy.conf}
  [ -n "$conf" ] && [ -f "$conf" ] || return 0
  local line name
  while IFS= read -r line || [ -n "$line" ]; do
    line=${line#"${line%%[![:space:]]*}"}
    case "$line" in ''|'#'*) continue ;; esac
    case "$line" in
      export\ *)
        line=${line#export}
        line=${line#"${line%%[![:space:]]*}"}
        ;;
    esac
    case "$line" in
      *=*) ;;
      *) continue ;;
    esac
    name=${line%%=*}
    # strict identifier: a case glob cannot express "only these characters"
    # ([A-Za-z_][A-Za-z0-9_]* would let ANY string through — the trailing *
    # matches anything — and a bad name then crashes the loader at ${!name+x}).
    [[ $name =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || continue
    [ -n "${!name+x}" ] && continue
    eval "$line"
    export "$name"
    _CONF_ADDED+=("$name")
  done < "$conf"
}
# K40: --check runs against the pristine environment — unset everything the
# conf introduced (they were applied above only so deploy mode sees them).
_restore_conf_env() {
  local _name
  for _name in ${_CONF_ADDED[@]+"${_CONF_ADDED[@]}"}; do
    unset "$_name"
  done
  _CONF_ADDED=()
}
_load_deploy_conf
if [ "$MODE" = check ]; then
  _restore_conf_env
fi

# defaults; the exported environment and deploy.conf (applied above) take
# precedence. E6: no personal defaults for RIG_HOST/RIG_DIR — they must come
# from deploy/deploy.conf or the environment (fail-fast validation in the
# arguments section below).
RIG_HOST=${RIG_HOST:-}
RIG_USER=${RIG_USER:-}
RIG_DIR=${RIG_DIR:-}
RIG_HOME=${RIG_HOME:-}
RIG_GROUP=${RIG_GROUP:-}
RIG_WEB_PORT=${RIG_WEB_PORT:-8090}
RIG_PYTHON=${RIG_PYTHON:-python3}
# BatchMode: при отвалившейся ключевой авторизации ssh висел бы на интерактивном
# запросе пароля (ConnectTimeout покрывает только установку соединения), и
# деплой повис бы без вывода.
SSH_OPTS=${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=15 -o ServerAliveCountMax=4}
# a user-supplied SSH_OPTS replaces the default wholesale; re-add the two
# options whose absence makes the deploy hang on an interactive password
# prompt instead of failing fast.
case "$SSH_OPTS" in *BatchMode*) ;; *) SSH_OPTS="$SSH_OPTS -o BatchMode=yes" ;; esac
case "$SSH_OPTS" in *ConnectTimeout*) ;; *) SSH_OPTS="$SSH_OPTS -o ConnectTimeout=10" ;; esac

# SSH_OPTS разбираем как shell-слова: quoted ProxyCommand и пути с пробелами
# должны остаться одним аргументом. shlex повторяет правила shell, но не
# исполняет подстановки — значение из окружения CI не становится кодом.
SSH_ARGV=()
if ! _ssh_opts_parsed=$(python3 -c '
import shlex, sys
try:
    print("\n".join(shlex.split(sys.argv[1])))
except ValueError as exc:
    sys.stderr.write("SSH_OPTS: %s\n" % exc)
    raise SystemExit(2)
' "$SSH_OPTS"); then
  echo "FAIL: SSH_OPTS не разбирается как shell-слова" >&2
  exit 1
fi
if [ -n "$_ssh_opts_parsed" ]; then
  mapfile -t SSH_ARGV <<< "$_ssh_opts_parsed"
fi

# rsync -e получает ОДНУ строку (не массив), поэтому те же слова SSH_ARGV
# экранируются %q: quoted ProxyCommand с пробелами в rsync-ветке иначе
# разобрался бы не как в ssh-ветке. Дефолтные опции спецсимволов не содержат,
# их поведение не меняется.
_rsync_ssh_cmd=ssh
if [ "${#SSH_ARGV[@]}" -gt 0 ]; then
  _rsync_ssh_cmd+=" $(printf '%q ' "${SSH_ARGV[@]}")"
fi

# bash-specific quoting: printf %q is a bash builtin and the shebang above
# guarantees bash; the remote side receives the already-quoted string via
# `bash -c` (see _ssh_bash_stdin), never parses it itself.
_sh_quote() { printf '%q' "$1"; }

# Выполнить bash-скрипт на риге, передав значения позиционными параметрами.
# Это убирает два слоя кавычек: локальный shell не интерполирует RIG_DIR/
# COMFY_DIR внутрь текста скрипта, а удалённый bash получает их как "$1"...
_ssh_bash_stdin() {
  local script=$1
  shift
  local cmd arg
  cmd="bash -c $(_sh_quote "$script") _"
  for arg in "$@"; do
    cmd+=" $(_sh_quote "$arg")"
  done
  ssh "${SSH_ARGV[@]}" "$RIG_HOST" "$cmd"
}
_ssh_bash() {
  _ssh_bash_stdin "$@" </dev/null
}

_fail() {
  echo "FAIL: $*" >&2
  exit 1
}

_is_local_host() {
  local h=${RIG_HOST##*@}
  case "$h" in
    localhost|127.0.0.1|::1|\[::1\]) return 0 ;;
  esac
  [ "$h" = "$(hostname 2>/dev/null || true)" ] && return 0
  [ "$h" = "$(hostname -f 2>/dev/null || true)" ] && return 0
  return 1
}

# K6: относительные пути, '..', пустая строка и whitespace запрещены до любых
# ssh/rsync-действий. Пробел нельзя «пережить кавычками»: путь уезжает в
# systemd unit, rsync и health-check, поэтому запрещаем его целиком.
_validate_raw_rig_dir() {
  local d=$1
  [ -n "$d" ] || _fail "RIG_DIR пуст — укажи каталог деплоя"
  if [[ "$d" =~ [[:space:]] ]]; then
    _fail "RIG_DIR='$d' содержит whitespace — укажи путь без пробелов/табуляций"
  fi
  case "$d" in
    /*) ;;
    *) _fail "RIG_DIR='$d' должен быть абсолютным путём" ;;
  esac
  case "/$d/" in
    */../*) _fail "RIG_DIR='$d' содержит сегмент '..' — укажи канонический путь без него" ;;
  esac
  # Даже если /home/<user> — symlink в другой каталог, сам путь остаётся
  # домашним корнем пользователя и не может быть целью rsync --delete.
  case "$d" in
    /home/*)
      local rest=${d#/home/}
      rest=${rest%/}
      if [ -n "$rest" ] && [[ "$rest" != */* ]]; then
        _fail "RIG_DIR='$d' — домашний каталог /home/<user>: rsync --delete вычистил бы его"
      fi
      ;;
  esac
}

_resolve_paths_local() {
  local d h s
  d=$(realpath -m -- "$RIG_DIR") || return 1
  h=$(realpath -m -- "$RIG_HOME") || return 1
  s=$(realpath -m -- "$h/Strata") || return 1
  [ -n "$d" ] && [ -n "$h" ] && [ -n "$s" ] || return 1
  RIG_DIR=$d
  RIG_HOME=$h
  STRATA_DIR=$s
}

_resolve_paths_remote() {
  local d h s
  d=$(_ssh_bash 'realpath -m -- "$1"' "$RIG_DIR") || return 1
  h=$(_ssh_bash 'realpath -m -- "$1"' "$RIG_HOME") || return 1
  s=$(_ssh_bash 'realpath -m -- "$1/Strata"' "$h") || return 1
  [ -n "$d" ] && [ -n "$h" ] && [ -n "$s" ] || return 1
  RIG_DIR=$d
  RIG_HOME=$h
  STRATA_DIR=$s
}

_path_within() {
  [ "$1" = "$2" ] && return 0
  case "$1" in
    "$2"/*) return 0 ;;
    *) return 1 ;;
  esac
}

# Печатает причину запрета и возвращает 0, если путь опасен.
_forbidden_reason() {
  local p=$1 rest root
  if [ "$p" = "/" ]; then
    echo "корень /"; return 0
  fi
  if [ "$p" = "/home" ]; then
    echo "/home"; return 0
  fi
  case "$p" in
    /home/*)
      rest=${p#/home/}
      if [ -n "$rest" ] && [[ "$rest" != */* ]]; then
        echo "домашний каталог /home/<user>"
        return 0
      fi
      ;;
  esac
  if [ "$p" = "$RIG_HOME" ]; then
    echo "домашний каталог \$RIG_HOME"
    return 0
  fi
  if [ -n "${STRATA_DIR:-}" ] && _path_within "$p" "$STRATA_DIR"; then
    echo "каталог Strata или его потомок"
    return 0
  fi
  for root in /bin /boot /dev /etc /lib /lib64 /media /mnt /opt /proc /root /run /sbin /snap /srv /sys /tmp /usr /var; do
    if _path_within "$p" "$root"; then
      echo "системный префикс $root"
      return 0
    fi
  done
  return 1
}

# sed replacement: сначала backslash, потом разделитель | и спецсимвол &.
# Иначе путь с '&' превратился бы в «совпавший» placeholder в unit-файле.
_sed_escape() {
  printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/|/\\|/g' -e 's/&/\\&/g'
}

# ERE-экранирование для pkill -f. Паттерн собирается локально в отдельную
# переменную и передаётся на риг позиционным параметром, поэтому не проходит
# через eval/дополнительный shell-парсинг.
_ere_escape() {
  local s="$1" out="" c i
  for ((i = 0; i < ${#s}; i++)); do
    c=${s:i:1}
    case "$c" in
      \\) out+="\\\\" ;;
      '.'|'['|']'|'^'|'$'|'|'|'*'|'+'|'?'|'('|')'|'{'|'}') out+="\\$c" ;;
      *) out+="$c" ;;
    esac
  done
  printf '%s' "$out"
}

_render_unit() {
  local u d h g b
  u=$(_sed_escape "$RIG_USER")
  d=$(_sed_escape "$RIG_DIR")
  h=$(_sed_escape "$RIG_HOME")
  g=$(_sed_escape "$RIG_GROUP")
  b=$(_sed_escape "$RIG_WEB_BUILD")
  sed -e "s|@RIG_USER@|$u|g" \
      -e "s|@RIG_DIR@|$d|g" \
      -e "s|@RIG_HOME@|$h|g" \
      -e "s|@RIG_GROUP@|$g|g" \
      -e "s|@RIG_WEB_BUILD@|$b|g" \
      "$HERE/deploy/rig-web.service"
}

_remote_process_ok() {
  _ssh_bash '
target=$1
for p in /proc/[0-9]*; do
  [ -r "$p/cmdline" ] || continue
  cmd=$(tr "\\000" " " < "$p/cmdline" 2>/dev/null) || continue
  case "$cmd" in
    "$target/.venv/bin/python "*|".venv/bin/python "*)
      case "$cmd" in
        *"server/app.py"*)
          cwd=$(readlink -f "$p/cwd" 2>/dev/null || true)
          [ "$cwd" = "$target" ] && exit 0
          ;;
      esac
      ;;
  esac
done
exit 1
' "$RIG_DIR"
}

_start_nohup() {
  _ssh_bash '
set -euo pipefail
dir=$1
build=$2
cd "$dir"
if [ -f /etc/rig-web.env ]; then
  if [ -r /etc/rig-web.env ]; then
    set -a
    . /etc/rig-web.env
    set +a
  else
    echo "WARN: /etc/rig-web.env есть, но не читается пользователем $USER" >&2
  fi
else
  echo "WARN: /etc/rig-web.env отсутствует — nohup использует только окружение деплоя" >&2
fi
# Identity деплоя не должна переопределяться старым значением из env-файла.
RIG_WEB_BUILD=$build
export RIG_WEB_BUILD
setsid nohup "$dir/.venv/bin/python" "$dir/server/app.py" > /tmp/rig-web.log 2>&1 < /dev/null &
echo started
' "$RIG_DIR" "$RIG_WEB_BUILD"
}

_restart_service() {
  if _ssh_bash 'sudo -n systemctl restart rig-web.service'; then
    return 0
  fi
  echo "WARN: systemctl restart не сработал" >&2
  # Юнит мог подняться сам после pkill (Restart=on-failure). Проверяем именно
  # процесс этого каталога, а не любой HTTP 200 на порту.
  local _
  for _ in 1 2 3 4 5; do
    if _remote_process_ok; then
      echo "OK: процесс rig-web из $RIG_DIR уже запущен"
      return 0
    fi
    sleep 1
  done
  echo "WARN: откат на nohup-фолбэк" >&2
  _start_nohup
}

_install_comfy_node() {
  if [ -z "${COMFY_DIR:-}" ]; then
    echo "note: COMFY_DIR не задан — узел прогресса не ставится (в вкладке не будет пошагового прогресса)"
    return 0
  fi
  if ! _ssh_bash 'test -d "$1/custom_nodes"' "$COMFY_DIR"; then
    echo "WARN: COMFY_DIR='$COMFY_DIR' — каталога custom_nodes нет или ssh недоступен, узел не установлен"
    return 0
  fi
  if ! _ssh_bash 'mkdir -p "$1/custom_nodes/rigweb_progress"' "$COMFY_DIR"; then
    return 1
  fi
  if ! rsync -a -e "$_rsync_ssh_cmd" "$HERE/deploy/comfyui-progress-node/" \
      "$RIG_HOST:$COMFY_DIR/custom_nodes/rigweb_progress/"; then
    return 1
  fi
  echo "OK: узел -> $COMFY_DIR/custom_nodes/rigweb_progress (нужен рестарт comfyui)"
}

_sync_venv() {
  # F13(д): the "when to rebuild the venv" criterion is shared with the
  # local side — the .venv/.rigweb-python stamp holding the interpreter
  # signature (version + implementation). The local side (Makefile +
  # scripts/check.sh) lives in scripts/ensure-venv.sh; this block cannot
  # call it — it runs on the rig over ssh. The one rig-side difference is
  # sacred (E3): the venv is never removed from under a running service —
  # a rebuild is staged in .venv.new and swapped in atomically, the old
  # tree moves aside to .venv.old.
  _ssh_bash '
set -euo pipefail
dir=$1
py=$2
cd "$dir"
sig=$("$py" -c "import sys; print(\"{}.{}.{}|{}\".format(sys.version_info[0], sys.version_info[1], sys.version_info[2], sys.implementation.name))")
want="command=$py
python=$sig"
stamp_rel=.venv/.rigweb-python
# E3: never rm -rf .venv out from under a running service. A rebuild is
# staged next to it (.venv.new): the old tree keeps serving until the swap,
# and a failed venv/pip step leaves the old venv untouched — a manual unit
# restart afterwards still starts the old code instead of a crash-loop.
venv_ok() {
  [ -x "$1/bin/python" ] && "$1/bin/python" -c "import sys; print(\"{}.{}.{}|{}\".format(sys.version_info[0], sys.version_info[1], sys.version_info[2], sys.implementation.name))" >/dev/null 2>&1
}
rebuild=0
if [ -e .venv ] && ! venv_ok .venv; then
  rebuild=1
elif [ -f "$stamp_rel" ] && [ "$(cat "$stamp_rel" 2>/dev/null || true)" != "$want" ]; then
  rebuild=1
fi
if [ "$rebuild" = 1 ]; then
  rm -rf .venv.new
  mkdir -p .venv.new
  "$py" -m venv .venv.new
  .venv.new/bin/pip install -q -r server/requirements.txt
  printf "%s\n" "$want" > .venv.new/.rigweb-python
  # Swap: the new tree takes the name; the old one moves aside so a failed
  # restart can be rolled back by hand (README, "Откат"). .venv.old is
  # removed on the next rebuild. The rename window between the two mv is
  # microseconds; a lazy import landing exactly in it fails once, same class
  # of window as any in-place dependency change.
  rm -rf .venv.old
  if [ -e .venv ]; then mv .venv .venv.old; fi
  mv .venv.new .venv
else
  # Top up the LIVE venv without recreating it: requirements are pinned with
  # ==, so this only adds what is missing and never re-resolves existing
  # versions. (Lazy imports of the old process may still pick these up —
  # documented trade-off of not stopping the service for a venv update.)
  if [ ! -x .venv/bin/python ]; then
    # fresh install: nothing is running on it yet, create in place
    "$py" -m venv .venv
  fi
  mkdir -p .venv
  if [ ! -f "$stamp_rel" ] || [ "$(cat "$stamp_rel" 2>/dev/null || true)" != "$want" ]; then
    printf "%s\n" "$want" > "$stamp_rel.tmp"
    mv -f "$stamp_rel.tmp" "$stamp_rel"
  fi
  # requirements.txt is pinned with ==: versions are fixed by the file itself,
  # so --upgrade is not needed and must not silently pull new releases.
  .venv/bin/pip install -q -r server/requirements.txt
fi
' "$RIG_DIR" "$RIG_PYTHON"
}

_rig_smoke() {
  _ssh_bash '
set -euo pipefail
dir=$1
tmp=$(mktemp -d)
trap "rm -rf \"$tmp\"" EXIT
cd "$dir"
# the mirror is isolated too: on the rig the live ComfyUI writes
# /tmp/rigweb-comfy-progress.json, and a running generation would fold a
# real running state into the smoke fake and break its idle checks
env -u SMOKE_PORT -u RIG_WEB_SMOKE_PORT \
  RIG_WEB_FAKE=1 RIG_WEB_DATA_DIR="$tmp" \
  RIG_WEB_STRATA_DIR=/nonexistent-rig-web-deploy-smoke \
  RIGWEB_COMFY_PROGRESS="$tmp/comfy-progress.json" \
  "$dir/.venv/bin/python" "$dir/server/tests/smoke.py"
' "$RIG_DIR"
}

_install_unit() {
  _UNIT_TMP=$(mktemp) || return 1
  if ! _render_unit > "$_UNIT_TMP"; then
    return 1
  fi
  _ssh_bash_stdin '
set -euo pipefail
tmp=$(mktemp)
trap "rm -f \"$tmp\"" EXIT
cat > "$tmp"
sudo -n install -m 0644 -o root -g root "$tmp" /etc/systemd/system/rig-web.service
sudo -n systemctl daemon-reload
sudo -n systemctl enable rig-web.service
' < "$_UNIT_TMP"
}

_failed_line=
_rsync_started=0
_deploy_complete=0
# B13: старый процесс на риге намеренно снят (systemctl stop / pkill)? До этого
# момента trap'у ЗАПРЕЩЕНО делать restart: он убил бы РАБОЧИЙ старый инстанс и
# поднял новый код со СТАРЫМ venv (упав _sync_venv/юнит/rig-smoke) — при
# изменившихся зависимостях это crash-loop вместо сохранённой старой версии.
_killed_old=0
_UNIT_TMP=
# Текущий шаг деплоя: trap печатает его в FAIL-сообщении — по одному номеру
# строки (_failed_line) непонятно, где именно прервалось.
_deploy_step=подготовка
_step() {
  _deploy_step=$1
  echo "== $1"
}

_cleanup() {
  if [ -n "${_UNIT_TMP:-}" ]; then
    rm -f "$_UNIT_TMP"
  fi
}

_on_exit() {
  local rc=$?
  trap - EXIT ERR
  if [ "$MODE" = deploy ] && [ "$_rsync_started" = 1 ] && [ "$_deploy_complete" != 1 ] && [ "$rc" -ne 0 ]; then
    if [ "$_killed_old" = 1 ]; then
      # Старый процесс уже снят — откатываться некуда, единственный путь
      # вперёд: попытка restart (штатное поведение).
      echo "FAIL: деплой прерван на шаге «$_deploy_step» (код $rc${_failed_line:+, строка $_failed_line})" >&2
      echo "FAIL: попытка вернуть сервис в согласованное состояние (restart)" >&2
      if ! _restart_service; then
        echo "FAIL: автовосстановление не удалось — проверь systemctl status rig-web и /tmp/rig-web.log" >&2
      fi
    else
      # B13: сбой ДО снятия старого процесса — не трогаем работающий инстанс.
      echo "FAIL: деплой прерван на шаге «$_deploy_step» (код $rc${_failed_line:+, строка $_failed_line})" >&2
      echo "FAIL: старый инстанс продолжает работать (старый код в памяти, новые файлы на диске)" >&2
      echo "FAIL: откат: deploy/README.md, раздел «Откат»" >&2
    fi
  fi
  _cleanup
  exit "$rc"
}

# ---------------------------------------------------------------- arguments
# E6: RIG_HOST/RIG_DIR have no built-in defaults — they must come from
# deploy/deploy.conf or the environment; fail fast with a pointer instead of
# deploying to a guessed host.
if [ -z "$RIG_HOST" ]; then
  _fail "RIG_HOST не задан — создай deploy/deploy.conf из deploy.conf.example или экспортируй переменную"
fi
if [ -z "$RIG_DIR" ]; then
  _fail "RIG_DIR не задан — создай deploy/deploy.conf из deploy.conf.example или экспортируй переменную (каталог деплоя на риге)"
fi
_validate_raw_rig_dir "$RIG_DIR"

# RIG_USER: the user part of user@host, or determined once via ssh whoami.
_want_local=0
# RIG_CHECK_LOCAL — только для --check: в настоящем деплое локальный realpath
# не видит риговских symlink и обходил бы защиту Strata/home.
if [ "$MODE" = check ] && [ "${RIG_CHECK_LOCAL:-0}" = 1 ]; then
  _want_local=1
fi
if _is_local_host; then _want_local=1; fi
if [ -z "$RIG_USER" ]; then
  case "$RIG_HOST" in
    *@*) RIG_USER=${RIG_HOST%%@*} ;;
    *)
      if [ "$_want_local" = 1 ]; then
        RIG_USER=$(id -un)
      elif _user=$(_ssh_bash 'whoami' 2>/dev/null); then
        RIG_USER=$_user
      elif [ "$MODE" = check ]; then
        echo "WARN: ssh whoami недоступен — для локальной проверки беру пользователя $(id -un)" >&2
        RIG_USER=$(id -un)
        _want_local=1
      else
        _fail "RIG_USER не задан и ssh $RIG_HOST whoami не сработал — укажи RIG_USER в deploy/deploy.conf"
      fi
      ;;
  esac
fi
[ -n "$RIG_USER" ] || _fail "RIG_USER пуст"
RIG_GROUP=${RIG_GROUP:-$RIG_USER}
RIG_HOME=${RIG_HOME:-/home/$RIG_USER}

[ -n "$RIG_GROUP" ] || _fail "RIG_GROUP пуст"
if [[ "$RIG_USER" =~ [[:space:]] ]] || [[ "$RIG_GROUP" =~ [[:space:]] ]]; then
  _fail "RIG_USER/RIG_GROUP не должны содержать whitespace"
fi
case "$RIG_HOME" in
  /*) ;;
  *) _fail "RIG_HOME='$RIG_HOME' должен быть абсолютным путём" ;;
esac
if [[ "$RIG_HOME" =~ [[:space:]] ]]; then
  _fail "RIG_HOME='$RIG_HOME' содержит whitespace"
fi
# K45: COMFY_DIR ends up in remote rsync targets and test paths — reject
# whitespace in it like RIG_DIR (empty is valid: the step is skipped).
if [[ "${COMFY_DIR:-}" =~ [[:space:]] ]]; then
  _fail "COMFY_DIR='$COMFY_DIR' содержит whitespace — укажи путь без пробелов/табуляций"
fi
case "$RIG_WEB_PORT" in
  ''|*[!0-9]*) _fail "RIG_WEB_PORT='$RIG_WEB_PORT' должен быть числом" ;;
esac
if [ "$RIG_WEB_PORT" -lt 1 ] || [ "$RIG_WEB_PORT" -gt 65535 ]; then
  _fail "RIG_WEB_PORT вне диапазона 1..65535"
fi

# K6: realpath -m выполняется на риге; в --check при недоступном ssh допускаем
# локальный realpath, чтобы guard-тесты не требовали стенда. Для реального
# деплоя локальный fallback запрещён: symlink на риге мог бы увести rsync в
# Strata/home.
if [ "$_want_local" = 1 ]; then
  _resolve_paths_local || _fail "не удалось вычислить локальный realpath -m"
else
  if ! _resolve_paths_remote; then
    if [ "$MODE" = check ]; then
      echo "WARN: ssh/realpath на риге недоступен — проверяю локальным realpath -m" >&2
      _resolve_paths_local || _fail "не удалось вычислить локальный realpath -m"
    else
      _fail "не удалось вычислить канонический RIG_DIR на риге через realpath -m"
    fi
  fi
fi

case "$RIG_DIR" in
  /*) ;;
  *) _fail "канонический RIG_DIR='$RIG_DIR' не абсолютен" ;;
esac
if [[ "$RIG_DIR" =~ [[:space:]] ]]; then
  _fail "канонический RIG_DIR='$RIG_DIR' содержит whitespace"
fi
case "$RIG_HOME" in
  /*) ;;
  *) _fail "канонический RIG_HOME='$RIG_HOME' не абсолютен" ;;
esac
if [[ "$RIG_HOME" =~ [[:space:]] ]]; then
  _fail "канонический RIG_HOME='$RIG_HOME' содержит whitespace"
fi
if reason=$(_forbidden_reason "$RIG_DIR"); then
  _fail "RIG_DIR='$RIG_DIR' запрещён: $reason. Укажи отдельный каталог деплоя, не Strata/home/системный путь"
fi

if [ "$MODE" = check ]; then
  # На stdout — только канонический путь (удобно для скриптов); человекочитаемая
  # строка уходит в stderr, как и предупреждения о локальном fallback.
  echo "OK: канонический RIG_DIR=$RIG_DIR" >&2
  printf '%s\n' "$RIG_DIR"
  exit 0
fi

# E2: one deploy at a time per rig+dir. Two parallel `make deploy` runs race
# the .prev backup against the other's rsync --delete and fight over the unit
# restart. The lock is a flock on a workstation-local file keyed by
# RIG_HOST:RIG_DIR (deploys to different rigs never block each other); it is
# held for the whole deploy and released automatically on exit, including on
# a crash. NOTE: this covers this workstation only — two different
# workstations deploying to the same rig are not serialized by it.
if command -v flock >/dev/null 2>&1; then
  _lock_key=$(printf '%s' "$RIG_HOST:$RIG_DIR" | sha256sum | cut -c1-16)
  _lock_file="${TMPDIR:-/tmp}/rig-web-deploy-${_lock_key}.lock"
  exec 9>"$_lock_file"
  if ! flock -n 9; then
    echo "FAIL: уже идёт деплой rig-web на $RIG_HOST:$RIG_DIR (lock: $_lock_file)" >&2
    echo "FAIL: дождись завершения другого деплоя; если деплоя точно нет — удали lock-файл" >&2
    exit 1
  fi
else
  echo "WARN: flock не найден — деплой без защиты от параллельных запусков" >&2
fi

# Deploy identity (K6): короткий git SHA плюс отпечаток незакоммиченного
# дерева. Один SHA на грязном checkout не отличает новый код от уже
# запущенного процесса того же коммита — health-check принял бы старый процесс.
_build_sha=$(git -C "$HERE" rev-parse --short HEAD 2>/dev/null || true)
if [ -z "$_build_sha" ]; then
  # K39: no git metadata — two consecutive deploys with different content
  # must still get different identities, otherwise the health-check cannot
  # tell the new process from a previous deploy's. Hash the payload instead,
  # with the same exclusions as the rsync below (canonical list:
  # deploy/rsync-excludes.txt; the tar escape hatches differ in shape —
  # --exclude=./data instead of the anchored /data/).
  _payload_sha=$(
    { tar -C "$HERE" \
        --exclude=.git --exclude=node_modules --exclude=.venv \
        --exclude=__pycache__ --exclude='*.log' --exclude=.env \
        --exclude=./data --exclude=./data-fake \
        --exclude=./.dev-data --exclude=./.dev-data2 \
        --exclude=./deploy/deploy.conf \
        -cf - . 2>/dev/null || true; } | sha256sum | cut -c1-12
  )
  [ -n "$_payload_sha" ] || _payload_sha=$(date +%s)
  RIG_WEB_BUILD="dev-$_payload_sha"
elif [ -n "$(git -C "$HERE" status --porcelain 2>/dev/null)" ]; then
  _build_dirty=$(
    {
      git -C "$HERE" diff --no-ext-diff HEAD 2>/dev/null
      git -C "$HERE" ls-files --others --exclude-standard 2>/dev/null
      git -C "$HERE" ls-files --others --exclude-standard -z 2>/dev/null \
        | xargs -0 -r cat 2>/dev/null
    } | sha256sum | cut -c1-8
  )
  RIG_WEB_BUILD="${_build_sha}-d${_build_dirty}"
else
  RIG_WEB_BUILD=$_build_sha
fi
if [[ ! "$RIG_WEB_BUILD" =~ ^[A-Za-z0-9_.-]+$ ]]; then
  _fail "RIG_WEB_BUILD='$RIG_WEB_BUILD' содержит недопустимые символы"
fi

echo "== деплой rig-web"
echo "   риг: $RIG_HOST (пользователь: $RIG_USER, группа: $RIG_GROUP, home: $RIG_HOME)"
echo "   каталог: $RIG_DIR, порт health-check: $RIG_WEB_PORT, python: $RIG_PYTHON, build: $RIG_WEB_BUILD"

# Сборка безусловна на каждом деплое: существующий web/dist может быть устаревшим
# (его увезли бы на риг как есть), а npm run build (tsc -b) — обязательный гейт
# перед любым деплоем (AGENTS.md).
_step "frontend: npm ci && npm run build"
(cd "$HERE/web" && npm ci && npm run build)

# The backend gates live on the repository's own venv and are hermetic
# (fake mode, temp dirs); any of them failing cancels the deploy before
# rsync. F13(з): the gate list moved to scripts/gates.sh — the single
# entry point check.sh and `make test` call as well, so a new gate is
# added in one place and reaches all three callers.
[ -x "$HERE/server/.venv/bin/python" ] || _fail "нет server/.venv — выполни make venv (или make deploy)"

_step "backend: гейты (QA-набор + smoke, scripts/gates.sh)"
if ! bash "$HERE/scripts/gates.sh"; then
  echo "FAIL: бэкенд-гейты не прошли — деплой отменён" >&2
  exit 1
fi

# K38: errtrace — without `set -E` the ERR trap is not inherited by
# functions, so failures inside _sync_venv/_rig_smoke/_restart_service would
# never update _failed_line (the FAIL message would carry the step but no
# line number).
set -E
trap '_failed_line=$LINENO' ERR
trap _on_exit EXIT

_step "бэкап прежней версии на риге -> $RIG_DIR.prev"
# rsync, а не cp -a: копия .venv рига (сотни мегабайт) в бэкапе не нужна,
# её всё равно пересоздаёт/доливает шаг зависимостей ниже. data/ тоже нет:
# бэкап снимается до остановки юнита, и rsync живой SQLite в WAL-режиме утащил
# бы порванный дамп; откат (README) отодвигает рабочий data/ в сторону и
# возвращает его, так что копия журнала в .prev не нужна вовсе.
_ssh_bash '
set -euo pipefail
dir=$1
if [ -d "$dir" ] && [ -n "$(ls -A "$dir" 2>/dev/null)" ]; then
  rm -rf -- "$dir.prev"
  mkdir -p -- "$dir.prev"
  rsync -a --exclude "/.venv/" --exclude "/data/" --exclude "/data-fake/" \
    --exclude "/.dev-data/" --exclude "/.dev-data2/" "$dir/" "$dir.prev/"
fi
' "$RIG_DIR"

_step "rsync -> $RIG_HOST:$RIG_DIR"
_ssh_bash 'mkdir -p "$1"' "$RIG_DIR"
_rsync_started=1
# F13(е): the excludes live in deploy/rsync-excludes.txt — the single
# source scripts/check.sh validates against. A leading / in a pattern
# anchors it to the transfer root: the top-level data/, data-fake/,
# .dev-data/ and .dev-data2/ dirs stay on the rig, while same-named dirs
# deeper in the tree (e.g. server/data) are still synced.
rsync -a --delete -e "$_rsync_ssh_cmd" \
  --exclude-from="$HERE/deploy/rsync-excludes.txt" \
  "$HERE/" "$RIG_HOST:$RIG_DIR/"

_step "ComfyUI: узел зеркалирования прогресса"
# ComfyUI адресует события выполнения только клиенту, поставившему задачу в
# очередь, — пошаговый прогресс rig-web читает из файла-зеркала, который
# пишет custom node deploy/comfyui-progress-node. Копируем его в custom_nodes
# ComfyUI; демон подхватывает узел только после рестарта, и деплой его НЕ
# делает (мог бы прервать генерацию) — если узел менялся, рестартаните вручную:
#   sudo systemctl restart comfyui
# Шаг опциональный: его сбой не обрывает деплой — узел просто не установлен.
if ! _install_comfy_node; then
  echo "WARN: не удалось установить узел ComfyUI — продолжаю деплой" >&2
fi

_step "venv и зависимости на риге"
_sync_venv

_step "smoke на риге (.venv, временный RIG_WEB_DATA_DIR)"
_rig_smoke

_step "systemd unit: автозапуск при загрузке"
# deploy/rig-web.service is a TEMPLATE: render it locally with escaped sed
# replacements, then install on the rig. Шаг НЕОБЯЗАТЕЛЬНЫЙ: если sudo -n
# отвалился, предупреждаем и продолжаем к рестарту — иначе новый код на диске
# оставался бы со старым процессом в памяти.
if ! _install_unit; then
  echo "WARN: не удалось поставить/включить юнит rig-web (нет sudo -n на риге?) —" >&2
  echo "WARN: продолжаю деплой; автозапуск при загрузке НЕ включён, рестарт идёт ниже" >&2
fi

_step "остановка юнита (если стоит)"
# Штатное завершение через systemd ДО pkill; шаг необязательный (юнита может не
# быть, sudo -n может не работать) — тогда процесс снимет pkill ниже. Окно
# недоступности не растягиваем: stop -> pkill -> restart идут подряд.
# B13: с этого момента старый процесс намеренно снимается — trap'у разрешено
# пытаться restart, если деплой упадёт дальше (см. _killed_old выше).
_killed_old=1
_ssh_bash 'sudo -n systemctl stop rig-web.service' >/dev/null 2>&1 || true

_step "чистка вне-systemd инстансов"
# pkill after stop is the insurance against a "ghost" instance of THIS deploy
# outside systemd (left by a previous deploy's nohup fallback): it would make
# `systemctl restart` succeed — the job forks, the new instance dies on
# EADDRINUSE, and the health-check gets OK from the orphan running old code.
# E1: the pattern alone does NOT identify the deploy's own instances — the
# unit's ExecStart goes through /usr/bin/env, which disappears from cmdline
# after exec, so the live systemd process matches the same pattern. Killing
# it when `systemctl stop` above failed (broken sudo) would be an unintended
# kill of the running service. The remote step therefore skips every PID
# whose cgroup belongs to rig-web.service: those are managed by the unit.
# Паттерн собирается локально в отдельную переменную и передаётся на риг
# позиционным параметром: локальные кавычки больше не проходят через
# ssh-строку. [_dir_re] экранирует ERE-метасимволы пути; [.]venv не даёт
# шаблону совпасть с командной строкой этого скрипта.
_dir_re=$(_ere_escape "$RIG_DIR")
_pkill_pattern="^${_dir_re}/[.]venv/bin/python([[:space:]]|$)"
_ssh_bash '
set -uo pipefail
pattern=$1
# Kill only instances OUTSIDE the rig-web.service cgroup (see E1 above).
# pgrep -f matches the full cmdline like pkill did; the pattern is ^-anchored,
# so neither pgrep itself nor this bash -c wrapper can match it.
kill_non_systemd() {
  local sig=$1 pid cg pids
  pids=$(pgrep -f "$pattern" 2>/dev/null) || true
  for pid in $pids; do
    cg=$(cat "/proc/$pid/cgroup" 2>/dev/null) || continue
    case "$cg" in
      *rig-web.service*) continue ;;
    esac
    kill "$sig" "$pid" 2>/dev/null || true
  done
}
kill_non_systemd -TERM
sleep 1
kill_non_systemd -KILL
sleep 1
' "$_pkill_pattern"

_step "рестарт через systemd"
if ! _restart_service; then
  echo "FAIL: не удалось запустить rig-web ни через systemd, ни через nohup" >&2
  exit 1
fi

_step "health-check /api/state (до 60 с)"
# Build-проверка: старый процесс мог пережить rsync. Принимаем только
# совпадение build; ответ без build — это старый процесс, а не успех.
LOCAL_PY=$HERE/server/.venv/bin/python
_hc_deadline=$((SECONDS + 60))
_last_health="нет ответа"
_build_missing_warned=0
for ((_i = 1; _i <= 60; _i++)); do
  if state=$(_ssh_bash 'curl -sf -m 5 "$1"' "http://127.0.0.1:$RIG_WEB_PORT/api/state"); then
    probe=$(printf '%s' "$state" | "$LOCAL_PY" -c '
import json
import sys

expected = sys.argv[1]
try:
    data = json.load(sys.stdin)
except Exception:
    print("invalid")
    raise SystemExit(0)
if not isinstance(data, dict):
    print("invalid")
elif "build" not in data:
    print("missing")
elif data.get("build") == expected:
    print("match")
else:
    print("mismatch:" + repr(data.get("build")))
' "$RIG_WEB_BUILD")
    case "$probe" in
      match)
        if _remote_process_ok; then
          echo "OK: rig-web отвечает на http://$RIG_HOST:$RIG_WEB_PORT (build $RIG_WEB_BUILD, процесс из $RIG_DIR)"
          _deploy_complete=1
          exit 0
        fi
        _last_health="build совпал, но процесс не из $RIG_DIR"
        ;;
      missing)
        # Старый процесс без build — это не успешный деплой: новый код ещё
        # не поднялся (или поднялся не он). Ждём совпадения, а не принимаем
        # HTTP 200 за identity.
        if [ "$_build_missing_warned" = 0 ]; then
          echo "WARN: /api/state не содержит build — вероятно, отвечает старый процесс" >&2
          _build_missing_warned=1
        fi
        _last_health="процесс без build (старый код)"
        ;;
      mismatch:*)
        _last_health="$probe (ожидался $RIG_WEB_BUILD)"
        ;;
      *)
        _last_health="ответ /api/state не является ожидаемым JSON"
        ;;
    esac
  else
    _last_health="HTTP /api/state недоступен"
  fi
  sleep 1
  [ "$SECONDS" -ge "$_hc_deadline" ] && break
done
echo "FAIL: rig-web не прошёл health-check за 60 с: $_last_health" >&2
echo "Лог: ssh $RIG_HOST 'journalctl -u rig-web -n 50 --no-pager' (или /tmp/rig-web.log при откате на nohup)" >&2
echo "Откат: прежняя версия на риге в $RIG_DIR.prev — сценарий в deploy/README.md (раздел отката): отодвинуть data/, вернуть .prev, поднять юнит" >&2
exit 1