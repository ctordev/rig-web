# Деплой rig-web

## На риг (текущий риг: <rig-host>)

```sh
make deploy        # = bash deploy/deploy.sh
```

Далее по документу: `<rig-host>` — хост рига, `<user>` — пользователь рига,
`<rig-dir>` — каталог деплоя на риге, `<home>` — его домашний каталог,
`<strata-dir>` — корень checkout'а Strata.

Машинные настройки — в `deploy/deploy.conf` (не в git; шаблон —
`deploy/deploy.conf.example`, канонический перечень всех двенадцати
переменных деплоя с комментариями — там же). Переменные приложения
(`RIG_WEB_*`) — в конце, в разделе «Порты и переменные». У `RIG_HOST` и
`RIG_DIR` дефолтов нет: не заданы ни в conf, ни в окружении — deploy.sh
остановится с подсказкой.

Что делает скрипт:

0. Проверяет `RIG_HOST` (непустой, без whitespace и без ведущего `-` — иначе
   ssh примет его за опцию) и `RIG_DIR`: только абсолютный путь, без сегментов
   `..` и без whitespace. На риге выполняется `realpath -m`, и дальше везде используется
   канонический путь. Запрещены `/`, `/home`, `/home/<user>`, `$RIG_HOME`,
   дерево Strata (`RIG_STRATA_DIR`, по умолчанию `$RIG_HOME/Strata`) и его
   потомки, системные префиксы (`/etc`, `/usr`, `/var`, `/tmp`, `/root` и т.п.).
   Проверяются оба направления: `RIG_DIR` не должен лежать внутри Strata и не
   должен содержать её (иначе `rsync --delete` уничтожит checkout). Symlink на
   Strata отсекается уже после `realpath`. Если `RIG_WEB_STRATA_DIR` на риге
   нестандартный, его корень надо зеркалить в `RIG_STRATA_DIR` deploy.sh —
   иначе guard защищает не то дерево. `COMFY_DIR` (если задан) тоже
   канонизируется: абсолютный путь, не пересекающийся с `RIG_DIR` ни в одну
   сторону. `deploy.sh --check` (алиас `--dry-run`) выполняет только эти
   проверки и печатает канонический путь; rsync/ssh-мутаций и сборки в этом
   режиме нет.
1. Собирает фронтенд: `npm ci && npm run build` на каждом деплое (безусловно —
   устаревший `web/dist` не должен уезжать на риг; `npm run build` гоняет `tsc -b`,
   это обязательная проверка перед деплоем).
2. Прогоняет локальные гейты бэкенда в fake-режиме — единой точкой
   `scripts/gates.sh` (её же зовут `make test` и `scripts/check.sh`): сначала
   QA-набор (`server/tests/run_qa.py`), затем smoke (`server/tests/smoke.py`);
   провал любого из них отменяет деплой до rsync.
3. Берёт lock-файл на рабочей станции (flock по `RIG_HOST:RIG_DIR`): второй
   параллельный деплой отклоняется с понятной ошибкой (защита покрывает только
   эту рабочую станцию). Затем бэкапит прежнюю версию на риге в `$RIG_DIR.prev`
   (rsync с каноническим списком исключений `deploy/rsync-excludes.txt`:
   `.venv` в бэкапе не нужен — его пересоздаст шаг зависимостей; `data/` тоже
   не попадает — бэкап снимается до остановки юнита, а rsync живой SQLite в WAL
   унёс бы порванный дамп). Старый `.prev` не удаляется заранее: новый снимок
   сначала полностью копируется в `$RIG_DIR.prev.new`, затем старый `.prev`
   переименовывается в `.prev.old`, новый — в `.prev`, и только после этого
   `.prev.old` удаляется. Упавший rsync оставляет прежний `.prev` на месте.
4. rsync проекта. Исключения — единый список `deploy/rsync-excludes.txt`
   (deploy.sh передаёт его в `--exclude-from`, тот же файл читает
   `scripts/check.sh`). Ведущий `/` в шаблоне заякоривает его в корне
   выгрузки: верхнеуровневый журнал не затирается, а одноимённые каталоги
   глубже в дереве продолжают синхронизироваться.
5. Ставит узел зеркалирования прогресса в ComfyUI
   (`deploy/comfyui-progress-node` → `$COMFY_DIR/custom_nodes/rigweb_progress`;
   только если `COMFY_DIR` задан и каталог `custom_nodes` на месте). Сам
   ComfyUI деплой НЕ перезапускает — рестарт прервал бы текущую генерацию;
   узел заработает со следующего рестарта службы `comfyui`. Шаг
   **необязательный**: ошибка здесь не обрывает деплой.

   **Путь-зеркало прогресса (`RIGWEB_COMFY_PROGRESS`).** Узел и rig-web берут
   путь к файлу-зеркалу из этой переменной (узел читает её при импорте — т.е.
   только после рестарта comfyui); значения должны совпадать, иначе прогресс
   молча исчезает. По умолчанию обе стороны используют
   `/tmp/rigweb-comfy-progress.json`; если путь меняли — проставьте его явно в
   окружение comfyui.service drop-in'ом и перезапустите службу:

   ```sh
   sudo -n mkdir -p /etc/systemd/system/comfyui.service.d
   printf '[Service]\nEnvironment=RIGWEB_COMFY_PROGRESS=/tmp/rigweb-comfy-progress.json\n' |
     sudo -n tee /etc/systemd/system/comfyui.service.d/progress.conf
   sudo -n systemctl daemon-reload && sudo -n systemctl restart comfyui
   ```
6. Создаёт `.venv` на риге (`$RIG_PYTHON -m venv .venv`) и ставит
   `server/requirements.txt`. Requirements закреплены через `==`, поэтому
   `--upgrade` не используется: версии меняются только осознанной правкой
   файла. Stamp `.venv/.rigweb-python` хранит команду интерпретатора и её
   сигнатуру (версия|implementation), а `.venv/.rigweb-requirements` — хеш
   содержимого `requirements.txt`; venv пересоздаётся, если фактический
   `.venv/bin/python` не запускается, его сигнатура расходится с `$RIG_PYTHON`,
   устарел stamp или изменился `requirements.txt` (критерий общий с
   `scripts/ensure-venv.sh`). Новое окружение всегда собирается рядом
   (`.venv.new`) и лишь потом встаёт на его место, а старое отодвигается в
   `.venv.old`: если создание venv или установка зависимостей упадёт,
   работающий сервис сохранит старый venv и ручной рестарт юнита не уйдёт в
   crash-loop. **In-place `pip install` в живой venv больше не выполняется** —
   смена зависимостей проходит через тот же staging/swap, что и смена
   интерпретатора. Два `mv` свапа не атомарны, поэтому при сбое второго старый
   venv возвращается из `.venv.old`: без рабочего `.venv` риг не остаётся.
   `.venv.new` и `.venv.old` исключены из rsync. Перед
   рестартом на риге запускается smoke через `.venv/bin/python` с временным
   `RIG_WEB_DATA_DIR`; этот smoke изолирован (`RIG_WEB_SMOKE_ISOLATED=1`): он
   не создаёт терминальные сессии, не опрашивает/не меняет ComfyUI и не
   трогает VPN.
7. Рендерит юнит из шаблона локально (`@RIG_USER@`, `@RIG_GROUP@`,
   `@RIG_DIR@`, `@RIG_HOME@`, `@RIG_WEB_BUILD@`; sed-replacement экранирует
   `&`, `\`, `|`) и ставит/включает его (**необязательный** шаг: если `sudo -n`
   на риге отвалился, деплой предупреждает и продолжает — иначе он обрывался
   бы ровно между rsync и рестартом, оставляя новый код со старым процессом).
8. Останавливает юнит, добивает вне-systemd инстансы **только этого деплоя**
   (паттерн по экранированному пути `$RIG_DIR/.venv/bin/python` — инстансы
   из других чекатов не трогает; PID'ы, чей cgroup принадлежит
   `rig-web.service`, пропускаются — ими управляет сам юнит, и снятие
   живого сервиса при сломанном `sudo -n` было бы непреднамеренным kill'ом),
   перезапускает юнит через `systemctl restart`.
   Если systemd недоступен, nohup-фолбэк читает `/etc/rig-web.env` (если он
   есть) и запускает приложение. `RIG_WEB_BUILD=<git short sha>` выставляется
   и в юните, и в фолбэке. Если `systemctl restart` не сработал, старый
   процесс из `$RIG_DIR` больше не считается успешным рестартом: проверяется
   `build` в `/api/state`, и успех засчитывается только при совпадении. Если
   процесс жив, но build чужой/отсутствует, а юнит неуправляем, деплой
   завершается понятной ошибкой — nohup-фолбэк не запускается, потому что он
   всё равно упрётся в занятый порт.
9. Health-check до 60 секунд сверяет `build` из `/api/state` с деплойным SHA и
   проверяет, что процесс запущен из `$RIG_DIR`. Ответ без поля `build` или с
   чужим `build` — это старый процесс, а не успех (HTTP 200 сам по себе ничего
   не значит): деплой ждёт совпадения, а по истечении 60 с падает с FAIL и
   подсказкой по откату. После rsync ошибка вызывает trap: если старый процесс
   ещё не снят (деплой упал до остановки юнита) — FAIL с указанием шага,
   старый инстанс продолжает работать, restart НЕ делается (иначе он убил бы
   рабочую версию и поднял новый код со старым venv); если упал уже после
   шага чистки вне-systemd инстансов — попытка `restart`, чтобы не оставить
   сервис мёртвым.

## Проверка конфигурации без деплоя

```sh
bash deploy/deploy.sh --check     # то же самое: --dry-run
# stdout: /home/<user>/rig-web
# stderr: OK: canonical RIG_DIR=/home/<user>/rig-web
```

В stdout попадает только канонический путь (удобно для скриптов), а
человекочитаемый статус и предупреждения — в stderr. Режим не собирает
фронтенд, не вызывает rsync и не делает ssh-мутаций. `deploy/deploy.conf` в
этом режиме НЕ читается: `--check` работает строго от переменных окружения
(guard-тесты по построению исполняются на чистом окружении, и ни строка
машинного конфига не может там исполниться), поэтому
`RIG_DIR=... bash deploy/deploy.sh --check` проверяет именно переданный путь,
а отключать конфиг через `RIG_DEPLOY_CONF=` для него не нужно. Если
ssh до рига доступен, `realpath -m` выполняется на риге; если нет — для
локальных guard-тестов используется локальный `realpath -m` с предупреждением.
Принудительно локальная канонизация: `RIG_CHECK_LOCAL=1` (только для
`--check`; в реальном деплои локальный `realpath` — не то, что нужно).
`RIG_HOST` обязателен: дефолтов у него нет.

Полезные проверки (без `make deploy`):

```sh
bash -n deploy/deploy.sh scripts/check.sh
make check          # QA-набор, smoke, frontend unit-тесты, fake backend,
                    # web build, deploy guard-тесты, rsync dry-run,
                    # bash -n/shellcheck
```

`scripts/gates.sh` — единая точка гейтов: QA-набор (`run_qa.py`), smoke
(`smoke.py`) и все frontend unit-тесты (`web/tests/*.test.mjs`, включая
SSE-тесты канала). Отсутствие `smoke.py` или `web/tests/*.test.mjs` —
**ошибка**, а не «базовое покрытие»:
релиз/деплой не может молча потерять обязательные проверки. Каждый файл
QA-набора ограничен таймаутом `RIG_WEB_QA_TIMEOUT_SEC` (по умолчанию 300 с),
чтобы зависший тест не блокировал деплой бесконечно. Если установлен
`shellcheck`, он запускается автоматически; его отсутствие не является
ошибкой.

`make test`, `make check` и `make deploy` зависят от `VENV_STAMP`: на чистом
checkout сначала создаётся `server/.venv` и ставятся pinned-зависимости. Stamp
`.rigweb-python` хранит команду интерпретатора и её сигнатуру (версия|implementation) — venv
пересоздаётся, если фактический интерпретатор не запускается, его сигнатура
сменилась или stamp устарел (критерий общий с `deploy.sh`). Локальный
`ensure-venv.sh` тоже не обновляет живой venv на месте: при смене
интерпретатора или `requirements.txt` собирается `.venv.new` и делается swap
(старое дерево удаляется после успеха).

## Перенос на другой риг

Чек-лист:

1. **ssh-доступ с рабочей станции.** `RIG_HOST` — как `user@host`, как
   настроенный ssh-алиас или с ключом через `SSH_OPTS` (`-i`). Без ssh не
   работает ничего.
2. **На риге**: `python3` с модулем venv, `rsync`, `curl` (health-check).
   Опционально (на текущем риге есть):
   - `sudo -n` (NOPASSWD) — для юнита. Без него деплой предупреждает и
     продолжает: приложение поедет через nohup-фолбэк, но **без автозапуска
     при загрузке и без `LimitMEMLOCK=infinity`** — движки, запущенные из UI,
     mlock'ают PLE-таблицу, и без лимита читают её построчно с диска (декод
     медленнее).
   - `turbostat` — без него энергопотребление ЦП в статистике всегда 0.
   - `nvidia-smi` — без него нет метрик GPU (полностью отключить коллектор —
     `RIG_WEB_GPU_BACKEND=off`).
3. **На рабочей станции**: node >= 18 и npm (сборка фронтенда — обязательный
   гейт деплоя), `python3` (dev-venv).
4. **Настройки приложения на риге**, если они отличаются от дефолтов: файл
   `/etc/rig-web.env` — юнит читает его через `EnvironmentFile=-`, а
   nohup-фолбэк перед запуском делает `. /etc/rig-web.env` с `set -a` (если
   файл есть и читается; иначе печатает предупреждение). Минимум при другой
   подсети:
   - `RIG_WEB_ALLOWED_NET` — новый CIDR вместо `192.168.1.0/24`;
   - `RIG_WEB_STRATA_DIR` — новый путь к Strata (дефолт `~/Strata/terminal`
     может не совпадать с раскладкой на другом риге).

   `RIG_WEB_BUILD` из этого файла не влияет на identity: деплой выставляет
   свой git short SHA после чтения env-файла (в юните — через `/usr/bin/env`
   в `ExecStart`, в nohup — через `export`).

   **Ловушка**: health-check деплоя курлит `127.0.0.1:$RIG_WEB_PORT` на самом
   риге и остаётся зелёным, а UI из LAN закрыт `403` — не обновлён
   `ALLOWED_NET` (loopback разрешён всегда). Проверка со станции:
   `curl -s http://<риг>:8090/api/state`.
5. **Юнит рендерится первым же деплоем сам**: `deploy/rig-web.service` —
   шаблон, `deploy.sh` подставляет в него значения на риге и ставит
   отрендеренный файл. Сам шаблон в `/etc/systemd/system/` ставить не нужно
   (и нельзя — в нём placeholders).

Прочие `RIG_WEB_*` — в таблице «Переменные приложения» ниже.

## Смена порт приложения

Порт приложения юнит не задаёт — приложение берёт дефолт из `server/config.py`
(8090). Проще всего сменить его через `/etc/rig-web.env` на риге:

```sh
ssh <rig-host> 'echo "RIG_WEB_PORT=8091" | sudo -n tee /etc/rig-web.env >/dev/null && \
  sudo -n systemctl restart rig-web'
```

и согласовать с деплоем: health-check курлит порт из `RIG_WEB_PORT` deploy.sh
(по умолчанию 8090) — задайте тот же порт в `deploy/deploy.conf` или
`RIG_WEB_PORT=8091 make deploy`. Альтернатива — drop-in юнита:

```sh
ssh <rig-host> 'sudo -n mkdir -p /etc/systemd/system/rig-web.service.d && \
  printf "[Service]\nEnvironment=RIG_WEB_PORT=8091\n" | sudo -n tee /etc/systemd/system/rig-web.service.d/port.conf && \
  sudo -n systemctl daemon-reload'
```

`RIG_DIR` теперь поддерживается полностью: `deploy/rig-web.service` — шаблон,
деплой рендерит его при каждом запуске (`@RIG_USER@`, `@RIG_GROUP@`,
`@RIG_DIR@`, `@RIG_HOME@`, `@RIG_WEB_BUILD@` подставляются значениями деплоя),
поэтому код и юнит всегда смотрят в один каталог. В юнит идёт уже
канонический путь после `realpath -m`; `RIG_GROUP` по умолчанию равен
`RIG_USER`.

Для локальной разработки `make dev` экспортирует `VITE_PROXY_TARGET` из
`RIG_WEB_PORT` (по умолчанию `http://127.0.0.1:8090`), поэтому
`RIG_WEB_PORT=8091 make dev` поднимает backend и Vite-прокси на одном порту;
явно заданный `VITE_PROXY_TARGET` имеет приоритет (например, mock-сервер).

## Автозапуск (systemd system-unit)

Юнит `deploy/rig-web.service` ставится в `/etc/systemd/system/` и включается
при загрузке автоматически — это делает `make deploy` (нужен `sudo -n` на риге;
на текущем риге есть NOPASSWD). Файл в репозитории — шаблон: deploy рендерит
`@RIG_USER@`/`@RIG_GROUP@`/`@RIG_DIR@`/`@RIG_HOME@`/`@RIG_WEB_BUILD@` перед
установкой. Юнит системный, работает от пользователя деплоя (`User=` и
`Group=` в отрендеренном юните), стартует на `multi-user.target` независимо от
логина.

```sh
# вручную (если когда-то юнит потерялся; копия в репозитории — шаблон, её
# сначала рендерим; либо просто make deploy — он делает всё сам):
build=$(git rev-parse --short HEAD)
ssh <rig-host> "sed -e 's|@RIG_USER@|<user>|g' \
  -e 's|@RIG_GROUP@|<user>|g' \
  -e 's|@RIG_DIR@|<rig-dir>|g' \
  -e 's|@RIG_HOME@|<home>|g' \
  -e 's|@RIG_WEB_BUILD@|$build|g' \
  <rig-dir>/deploy/rig-web.service > /tmp/rig-web.service.rendered && \\
  sudo -n install -m 0644 -o root -g root /tmp/rig-web.service.rendered /etc/systemd/system/rig-web.service && \\
  sudo -n systemctl daemon-reload && sudo -n systemctl enable --now rig-web && \\
  rm -f /tmp/rig-web.service.rendered"
```

Проверка и живые логи:

```sh
ssh <rig-host> 'systemctl status rig-web --no-pager'
ssh <rig-host> 'journalctl -u rig-web -f'
```

Заметка про hardening: в юните намеренно нет `NoNewPrivileges`/`ProtectSystem` —
вкладка «Питание» запускает `sudo -n reboot|shutdown` из этого процесса, а
setuid-sudo требует повышения привилегий.

`LimitMEMLOCK=infinity` — обязательный для движков, запущенных из UI: стартер
наследует лимиты юнита, а q4-lite-сборки mlock'ают PLE n-gram-таблицу (у
Qwen4-Ultra 20.3 ГиБ). С системным дефолтом (64 МиБ) лок молча не удаётся и
движок читает таблицу построчно с диска (до −6 % скорости декода). Поэтому
nohup-фолбэк (когда юнита нет) — деградированный режим: без автозапуска и без
этого лимита.

## Откат

Откат подменяет каталог целиком, но не удаляет текущий: он сначала
переименовывается в `<rig-dir>.failed-<дата>`, затем `.prev` встаёт на его
место, и только потом из `.failed-*` возвращается рабочий `data/` — журнал
статистики остаётся от работавшей версии (записи между бэкапом и откатом не
теряются), а не копией на момент бэкапа. Безусловного `rm -rf` здесь нет:
если что-то пошло не так, обе копии остаются на диске. Пример — для рига
<rig-host> и каталога `<rig-dir>`; при другом `RIG_DIR` подставьте свой путь.

```sh
ssh <rig-host> 'set -euo pipefail
# откат возможен только при наличии бэкапа — проверяем до остановки
[ -d <rig-dir>.prev ] || {
  echo "no <rig-dir>.prev — rollback impossible" >&2
  exit 1
}
sudo -n systemctl stop rig-web.service
# убедиться, что сервис действительно остановлен
if systemctl is-active --quiet rig-web.service; then
  echo "rig-web is still active — rollback aborted" >&2
  exit 1
fi
failed=<rig-dir>.failed-$(date +%Y%m%d-%H%M%S)
# сначала отодвигаем текущий каталог, потом восстанавливаем .prev
mv <rig-dir> "$failed"
mv <rig-dir>.prev <rig-dir>
# data/ в бэкапе нет: переносим журнал из отодвинутой версии
if [ -d "$failed/data" ]; then
  if [ -e <rig-dir>/data ]; then
    echo "restored tree unexpectedly has data/ — resolve manually" >&2
    exit 1
  fi
  mv "$failed/data" <rig-dir>/data
fi
cd <rig-dir>
if [ ! -x .venv/bin/python ]; then python3 -m venv .venv; fi
.venv/bin/pip install -q -r server/requirements.txt
sudo -n systemctl start rig-web.service'
```

`.venv` в `.prev` нет (бэкап его исключает), поэтому откат пересоздаёт venv и
ставит зависимости из pinned `requirements.txt` (если после последнего
пересоздания venv на риге остался `.venv.old`, вместо пересоздания можно
вернуть его: он соответствует предыдущей версии кода):
юнит стартует с
`ExecStart=/usr/bin/env RIG_WEB_BUILD=<sha> <RIG_DIR>/.venv/bin/python server/app.py`,
и без этого шага он ушёл бы в crash-loop на отсутствующем интерпретаторе.
Каталог `.failed-*` после успешного отката можно удалить вручную — скрипт
этого не делает.

## Журнал статистики

Вкладка «Статистика» копит постоянный журнал (запросы движка + энергия GPU/CPU) в
SQLite `data/usage.db` на риге. Каталог исключён из rsync шаблоном `/data/`
(якорь в корне выгрузки; рядом исключены `/data-fake/`, `/.dev-data/` и
`/.dev-data2/`) — журнал переживает деплои; сбросить его можно кнопкой
«Сбросить метрики» на самой вкладке (`POST /api/stats/reset`).

- Энергия CPU читается как `sudo -n turbostat -q -n 1 -i 1 -s PkgWatt`
  (RAPL-домены на ядре рига выключены — `enabled=0`, включить нельзя;
  `amd_energy` в ядре нет; IPMI DCMI показывает 0 Вт). Нужны пакет `turbostat`
  и passwordless sudo — оба на текущем риге есть. Без них `cpu_wh` просто
  остаётся 0. Команду чтения можно переопределить: `RIG_WEB_CPU_POWER_CMD`.
- Цены для «эквивалента API» редактируются в UI и лежат в таблице `meta` той же
  базы; применяются ретроспективно при чтении. Дефолты курса и тарифа —
  `RIG_WEB_USD_RUB` и `RIG_WEB_TARIFF_RUB_KWH`.
- Каталог можно перенести: `RIG_WEB_DATA_DIR` через `/etc/rig-web.env` (или
  drop-in юнита, по образцу смены порта выше).

## Автозапуск последней модели при старте демона

Каждый start/stop модели через UI пишет в `data/last_model.json`
(`{"model": "<id>", "running": true|false}`) — тот же каталог, что и журнал
статистики, деплои его не трогают. При старте демона (загрузка рига,
деплой, падение) фоновый поток сверяет журнал с движком и решает:

- на порту уже есть модель (своя или чужая) — ничего не запускается, она
  принимается в журнал: при следующей перезагрузке запускаться будет она;
- движок не отдаёт модель, а журнал говорит `running: true` — модель
  запускается стартером (на риге движок стартует только так, юнита у него
  нет, поэтому после перезагрузки рига модель поднимется сама);
- журнал пуст или `running: false` (модель остановили перед выключением) —
  автозапуска нет.

Итог одного прохода виден в `journalctl -u rig-web` (строка «auto-start:
…»). В fake-режиме поток не создаётся. Деплой во время загрузки модели может
запустить стартер дважды (флаги загрузки живут в памяти демона): не
деплоить во время загрузки — то же правило, что и для параллельных start.

## Порты и переменные

- **8090** — rig-web (API + собранный фронтенд).
- **8080** — прод Strata. Не трогать.

### Переменные деплоя (рабочая станция, deploy.sh)

Задаются в `deploy/deploy.conf` (копия `deploy.conf.example`, в git не
попадает) или в окружении. **Окружение имеет приоритет**: `deploy.conf`
подставляет только те переменные, которых ещё нет в окружении (`RIG_HOST=staging make deploy` уходит на хост из окружения, а не из конфига). У `RIG_HOST` и
`RIG_DIR` дефолтов нет: не заданы ни в conf, ни в окружении — deploy.sh
остановится с подсказкой.

**Про способ передачи**: надёжные пути — переменная окружения
(`RIG_HOST=x make deploy`) или `deploy/deploy.conf`. Не передавайте их аргументами
make (`make deploy RIG_HOST=x`): GNU make (проверено на 4.3) экспортирует
переменные командной строки в окружение рецептов, но другие make могут этого
не делать, и поведение рецептов может измениться — на окружение и deploy.conf
полагаться можно всегда.

Канонический перечень всех двенадцати переменных деплоя — с комментариями
по каждой (валидация `RIG_DIR`/`RIG_STRATA_DIR`/`COMFY_DIR`, порт
health-check'а, подписи venv, опции ssh) — в `deploy/deploy.conf.example`:
`RIG_HOST`, `RIG_USER`, `RIG_DIR`, `RIG_STRATA_DIR`, `RIG_HOME`, `RIG_GROUP`,
`RIG_WEB_PORT`, `RIG_PYTHON`, `SSH_OPTS`, `COMFY_DIR`, `RIG_CHECK_LOCAL`,
`RIG_DEPLOY_CONF`. Это первоисточник, дублей таблицы здесь больше нет:
правится или example, или ваш `deploy/deploy.conf`.

### Переменные приложения (RIG_WEB_*, на риге)

Задаются на риге: `/etc/rig-web.env` (читает юнит; файл необязателен) или
drop-in. Первоисточник правды — `server/config.py`; те же переменные имеют
смысл и на рабочей станции (разработка).

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `RIG_WEB_HOST` | `0.0.0.0` | адрес бинда |
| `RIG_WEB_PORT` | `8090` | порт приложения |
| `RIG_WEB_BUILD` | `dev` | identity сборки в `/api/state`; деплой выставляет git short SHA для systemd и nohup-фолбэка, health-check сверяет его |
| `RIG_WEB_STRATA_DIR` | `~/Strata/terminal` | каталог Strata на риге (стартеры, `rig-stop.sh`) |
| `RIG_WEB_ALLOWED_NET` | `192.168.1.0/24` | CIDR(ы) через запятую, которым открыт UI; loopback разрешён всегда |
| `RIG_WEB_ALLOWED_HOSTS` | (пусто) | дополнительные Host-имена через запятую (защита от DNS rebinding; плюс hostname и адреса интерфейсов) |
| `RIG_WEB_FAKE` | — | `1` — синтетические данные (разработка) |
| `RIG_WEB_DATA_DIR` | `<репозиторий>/data`; в fake-режиме без явного значения — `<репозиторий>/data-fake` | журнал статистики `usage.db` (SQLite); fake не пишет в боевой `data/` |
| `RIG_WEB_LOG_DIR` | `/tmp` | каталог логов запущенных моделей (`rig-web-<id>.log`) |
| `RIGWEB_COMFY_PROGRESS` | `/tmp/rigweb-comfy-progress.json` | файл-зеркало прогресса ComfyUI; одно и то же значение должно быть у rig-web и у comfyui.service |
| `RIGWEB_COMFY_PROGRESS_RING` | `500` | размер кольца событий узла-зеркала (переменная comfyui.service, не rig-web); читается узлом при импорте |
| `RIG_WEB_ENGINE_HOST` | `127.0.0.1` | адрес движка для опроса (API/telemetry/metrics) |
| `RIG_WEB_ENGINE_PORT` | `8080` | порт прод-движка Strata |
| `RIG_WEB_TICK_SEC` | `0.5` | период сбора снимков (частота SSE `snapshot`) |
| `RIG_WEB_HISTORY_SEC` | `1200` | окно серверной истории графиков, сек; размер ring-буфера = `HISTORY_SEC / TICK_SEC` (дефолт: 2400 точек) |
| `RIG_WEB_MODELS_POLL_SEC` | `5.0` | период опроса списка моделей |
| `RIG_WEB_STOP_TIMEOUT_SEC` | `90.0` | таймаут остановки движка, сек |
| `RIG_WEB_STARTING_TTL_SEC` | `300.0` | через сколько секунд модель в состоянии «загружается» считается зависшей |
| `RIG_WEB_RETENTION_DAYS` | `90` | сколько дней держать журнал статистики |
| `RIG_WEB_TERM_ENABLED` | `1` | веб-терминал: `1` — разрешён, `0` — запрещён (иное значение отклоняется при импорте) |
| `RIG_WEB_MAX_LOG_SESSIONS` | `4` | одновременных сессий просмотра лога |
| `RIG_WEB_MAX_TERM_SESSIONS` | `8` | одновременных терминальных сессий (каждая — pty + shell) |
| `RIG_WEB_MAX_TERM_CLIENTS` | `8` | одновременных окон терминала на одну сессию; при превышении — `{"type":"error","code":429}` и close 1013 |
| `RIG_WEB_GPU_BACKEND` | `auto` | бэкенд GPU-коллектора: `auto`\|`nvidia`\|`amd`\|`off` |
| `RIG_WEB_NVIDIA_SMI` | (пусто) | путь к `nvidia-smi`; пусто — искать в `PATH` |
| `RIG_WEB_LSPCI` | (пусто) | путь к `lspci`; пусто — искать в `PATH` |
| `RIG_WEB_CPU_POWER_CMD` | (пусто) | команда чтения мощности ЦП; пусто — `sudo -n turbostat` (контракт команды — TASK.md, «Переменные окружения») |
| `RIG_WEB_USD_RUB` | (пусто) | дефолтный курс USD→RUB; пусто — дефолт `collectors/usage_stats.py` |
| `RIG_WEB_TARIFF_RUB_KWH` | (пусто) | дефолтный тариф, руб/кВт·ч; пусто — дефолт `collectors/usage_stats.py` |
| `RIG_WEB_STOP_SCRIPT` | (пусто) | пусто — встроенная остановка (`server/rigstop.py`, функционал `rig-stop.sh` перенесён в сервис); задано — внешний скрипт остановки (имя в `RIG_WEB_STRATA_DIR` или абсолютный путь) |
| `RIG_WEB_STARTER_GLOB` | `run-*.sh` | глоб стартеров в каталоге Strata |
| `RIG_WEB_VPN_IFACE` | `wg0` | интерфейс WireGuard для кнопки VPN на дашборде |
| `RIG_WEB_VPN_CONF_DIR` | `/etc/wireguard` | каталог wg-quick-конфигов; кнопка видна только там, где есть `<iface>.conf` |
| `RIG_WEB_POWER_ENABLED` | `1` | вкладка «Питание»: `1` — разрешена, `0` — запрещена |
| `RIG_WEB_POWER_REBOOT_CMD` | (пусто) | команда перезагрузки; пусто — `sudo -n /sbin/reboot` |
| `RIG_WEB_POWER_SHUTDOWN_CMD` | (пусто) | команда выключения; пусто — `sudo -n /sbin/shutdown -h now` |

## Переключатель VPN (WireGuard) в шапке

Переключатель-ползунок VPN в шапке (рядом с кнопкой смены темы) появляется
**только там, где есть wg-quick конфиг**: `/etc/wireguard/<iface>.conf`
(iface — `RIG_WEB_VPN_IFACE`, по умолчанию `wg0`; каталог —
`RIG_WEB_VPN_CONF_DIR`). Бэкенд гоняет команды локально под `sudo -n`
(сервис rig-web работает от того же пользователя).

- статус: `GET /api/vpn/status` — `wg show <iface>` (обычный текст: у этого
  wg-tools нет аргумента `json`; кэш 15 с, чтобы sudo-вызовы не спамили
  журнал sudo): `up`, возраст самого свежего handshake пира, rx/tx МиБ,
  endpoint пира;
- переключение: `POST /api/vpn/action {"up": true|false}` —
  `sudo -n wg-quick up|down <iface>`; идемпотентно (up поверх поднятого —
  успех); один клик по ползунку;
- цвета ползунка: зелёный — поднят и handshake свежий (< 180 с); янтарный —
  поднят, но свежего handshake нет; тусклый — опущен; красный — ошибка
  команды (текст в тултипе). Нет конфига — ползунка нет.

### Заметка агентам: как завести VPN на новом риге

1. Поставить `wireguard-tools` (бинари `wg` и `wg-quick`).
2. Создать `/etc/wireguard/wg0.conf` обычным способом wg-quick (ключ,
   peer, endpoint). Кнопка конфиг не создаёт — только поднимает/роняет.
3. Проверить, что `sudo -n wg show wg0` и `sudo -n wg-quick up wg0`
   проходят без пароля (иначе кнопка будет отдавать 502 с текстом sudo).
4. Больше ничего не нужно: кнопка появится при следующем опросе статуса
   (дашборд опрашивает его каждые 5 с).

VPN не переключать без явной просьбы пользователя: `wg-quick down` роняет
маршруты туннеля и может оборвать соединения других сервисов рига.
