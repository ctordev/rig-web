# Деплой rig-web

## На риг (текущий риг: 192.168.1.6)

```sh
make deploy        # = bash deploy/deploy.sh
```

Машинные настройки — в `deploy/deploy.conf` (не в git; шаблон —
`deploy/deploy.conf.example`): `RIG_HOST`, `RIG_USER`, `RIG_DIR`, `RIG_HOME`,
`RIG_WEB_PORT`, `RIG_PYTHON`, `SSH_OPTS`, `COMFY_DIR`. Полные таблицы переменных — в конце,
в разделе «Порты и переменные».

Что делает скрипт:

1. Собирает фронтенд: `npm ci && npm run build` на каждом деплое (безусловно —
   устаревший `web/dist` не должен уезжать на риг; `npm run build` гоняет `tsc -b`,
   это обязательная проверка перед деплоем).
2. Бэкапит прежнюю версию на риге в `$RIG_DIR.prev` (rsync без `.venv`: сотни
   мегабайт зависимостей в бэкапе не нужны).
3. rsync проекта (исключая `.git`, `node_modules`, `.venv`, `__pycache__`, логи
   и `data` — журнал статистики на шаге «Журнал статистики»).
4. Ставит узел зеркалирования прогресса в ComfyUI
   (`deploy/comfyui-progress-node` → `$COMFY_DIR/custom_nodes/rigweb_progress`;
   только если `COMFY_DIR` задан и каталог `custom_nodes` на месте). Сам
   ComfyUI деплой НЕ перезапускает — рестарт прервал бы текущую генерацию;
   узел заработает со следующего рестарта службы `comfyui`.
5. Создаёт `.venv` на риге (`$RIG_PYTHON -m venv .venv`) и ставит
   `server/requirements.txt` с `--upgrade` (requirements заданы как `>=`, без
   `--upgrade` pip считает их удовлетворёнными и новый код уезжает со старыми
   зависимостями).
6. Рендерит юнит из шаблона НА РИГЕ (`@RIG_USER@`/`@RIG_DIR@`/`@RIG_HOME@`)
   и ставит/включает его (**необязательный** шаг: если `sudo -n` на риге
   отвалился, деплой предупреждает и продолжает — иначе он обрывался бы ровно
   между rsync и рестартом, оставляя новый код со старым процессом).
7. Останавливает юнит, добивает вне-systemd инстансы **только этого деплоя**
   (pkill по пути venv `$RIG_DIR/.venv/bin/python` — инстансы из других
   чекаутов не трогает), перезапускает юнит через `systemctl restart` и ждёт
   `/api/state` до 60 секунд.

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
   `/etc/rig-web.env` — юнит читает его через `EnvironmentFile=-` (файл
   необязателен, systemd игнорирует его отсутствие). Минимум при другой
   подсети:
   - `RIG_WEB_ALLOWED_NET` — новый CIDR вместо `192.168.1.0/24`;
   - `RIG_WEB_STRATA_DIR` — новый путь к Strata (дефолт `~/Strata/terminal`
     может не совпадать с раскладкой на другом риге).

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
ssh 192.168.1.6 'echo "RIG_WEB_PORT=8091" | sudo -n tee /etc/rig-web.env >/dev/null && \
  sudo -n systemctl restart rig-web'
```

и согласовать с деплоем: health-check курлит порт из `RIG_WEB_PORT` deploy.sh
(по умолчанию 8090) — задайте тот же порт в `deploy/deploy.conf` или
`RIG_WEB_PORT=8091 make deploy`. Альтернатива — drop-in юнита:

```sh
ssh 192.168.1.6 'sudo -n mkdir -p /etc/systemd/system/rig-web.service.d && \
  printf "[Service]\nEnvironment=RIG_WEB_PORT=8091\n" | sudo -n tee /etc/systemd/system/rig-web.service.d/port.conf && \
  sudo -n systemctl daemon-reload'
```

`RIG_DIR` теперь поддерживается полностью: `deploy/rig-web.service` — шаблон,
деплой рендерит его на риге при каждом запуске (`@RIG_USER@`, `@RIG_DIR@`,
`@RIG_HOME@` подставляются значениями деплоя), поэтому код и юнит всегда
смотрят в один каталог.

## Автозапуск (systemd system-unit)

Юнит `deploy/rig-web.service` ставится в `/etc/systemd/system/` и включается
при загрузке автоматически — это делает `make deploy` (нужен `sudo -n` на риге;
на текущем риге есть NOPASSWD). Файл в репозитории — шаблон: deploy рендерит
`@RIG_USER@`/`@RIG_DIR@`/`@RIG_HOME@` на риге перед установкой. Юнит системный,
работает от пользователя деплоя (`User=` в отрендеренном юните), стартует на
`multi-user.target` независимо от логина.

```sh
# вручную (если когда-то юнит потерялся; копия в репозитории — шаблон, её
# сначала рендерим; либо просто make deploy — он делает всё сам):
ssh 192.168.1.6 'sed -e "s|@RIG_USER@|ashirin|g" -e "s|@RIG_DIR@|/home/ashirin/rig-web|g" -e "s|@RIG_HOME@|/home/ashirin|g" \
  /home/ashirin/rig-web/deploy/rig-web.service > /tmp/rig-web.service.rendered && \
  sudo -n install -m 0644 -o root -g root /tmp/rig-web.service.rendered /etc/systemd/system/rig-web.service && \
  sudo -n systemctl daemon-reload && sudo -n systemctl enable --now rig-web && \
  rm -f /tmp/rig-web.service.rendered'
```

Проверка и живые логи:

```sh
ssh 192.168.1.6 'systemctl status rig-web --no-pager'
ssh 192.168.1.6 'journalctl -u rig-web -f'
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

Откат подменяет каталог целиком, поэтому сначала текущий `data/` отодвигается
в сторону: журнал статистики возвращается от работавшей версии (записи между
бэкапом и откатом не теряются), а не копией на момент бэкапа. Пример ниже —
для текущей конфигурации (риг 192.168.1.6, каталог `/home/ashirin/rig-web`);
при другом `RIG_DIR` подставьте свой путь.

```sh
ssh 192.168.1.6 'sudo -n systemctl stop rig-web; \
  mv /home/ashirin/rig-web/data /home/ashirin/rig-web.data-keep 2>/dev/null || true; \
  rm -rf /home/ashirin/rig-web && mv /home/ashirin/rig-web.prev /home/ashirin/rig-web; \
  if [ -d /home/ashirin/rig-web.data-keep ]; then rm -rf /home/ashirin/rig-web/data; \
    mv /home/ashirin/rig-web.data-keep /home/ashirin/rig-web/data; fi; \
  cd /home/ashirin/rig-web && { [ -x .venv/bin/python ] || python3 -m venv .venv; } \
    && .venv/bin/pip install -q --upgrade -r server/requirements.txt; \
  sudo -n systemctl start rig-web'
```

`.venv` в `.prev` нет (бэкап его исключает), поэтому откат пересоздаёт venv и
доливает зависимости: юнит стартует с `ExecStart=<RIG_DIR>/.venv/bin/python`, и
без этого шага он ушёл бы в crash-loop на отсутствующем интерпретаторе.

## Журнал статистики

Вкладка «Статистика» копит постоянный журнал (запросы движка + энергия GPU/CPU) в
SQLite `data/usage.db` на риге. Каталог исключён из rsync — журнал переживает
деплои; сбросить его можно кнопкой «Сбросить метрики» на самой вкладке
(`POST /api/stats/reset`).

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

## Порты и переменные

- **8090** — rig-web (API + собранный фронтенд).
- **8080** — прод Strata. Не трогать.

### Переменные деплоя (рабочая станция, deploy.sh)

Задаются в `deploy/deploy.conf` (копия `deploy.conf.example`, в git не
попадает) или в окружении; `deploy.conf` перекрывает окружение.

**Про способ передачи**: надёжные пути — переменная окружения
(`RIG_HOST=x make deploy`) или `deploy/deploy.conf`. Не передавайте их аргументами
make (`make deploy RIG_HOST=x`): GNU make (проверено на 4.3) экспортирует
переменные командной строки в окружение рецептов, но другие make могут этого
не делать, и поведение рецептов может измениться — на окружение и deploy.conf
полагаться можно всегда.

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `RIG_HOST` | `192.168.1.6` | куда деплоить: хост/IP, `user@host` или ssh-алиас |
| `RIG_USER` | (из `RIG_HOST` или `ssh whoami`) | пользователь на риге |
| `RIG_DIR` | `/home/ashirin/rig-web` | каталог деплоя на риге; системные пути («/», «/home», «/home/<пользователь>») отклоняются |
| `RIG_HOME` | `/home/<RIG_USER>` | домашний каталог пользователя (в юнит, `Environment=HOME`) |
| `RIG_WEB_PORT` | `8090` | только порт health-check'а; порт приложения — `RIG_WEB_PORT` в `/etc/rig-web.env` |
| `RIG_PYTHON` | `python3` | чем создавать venv на риге |
| `SSH_OPTS` | `-o ConnectTimeout=10 -o ServerAliveInterval=15 -o ServerAliveCountMax=4` | опции ssh (таймауты, keep-alive, `-i` ключ) |
| `COMFY_DIR` | (пусто) | корень checkout'а ComfyUI на риге (например, `/home/<user>/comfyui/ComfyUI`); если задан, деплой ставит узел зеркалирования прогресса (`custom_nodes/rigweb_progress`) — без него на вкладке ComfyUI не будет пошагового прогресса |

### Переменные приложения (RIG_WEB_*, на риге)

Задаются на риге: `/etc/rig-web.env` (читает юнит; файл необязателен) или
drop-in. Первоисточник правды — `server/config.py`; те же переменные имеют
смысл и на рабочей станции (разработка).

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `RIG_WEB_HOST` | `0.0.0.0` | адрес бинда |
| `RIG_WEB_PORT` | `8090` | порт приложения |
| `RIG_WEB_STRATA_DIR` | `~/Strata/terminal` | каталог Strata на риге (стартеры, `rig-stop.sh`) |
| `RIG_WEB_ALLOWED_NET` | `192.168.1.0/24` | CIDR(ы) через запятую, которым открыт UI; loopback разрешён всегда |
| `RIG_WEB_FAKE` | — | `1` — синтетические данные (разработка) |
| `RIG_WEB_DATA_DIR` | `<репозиторий>/data` | журнал статистики `usage.db` (SQLite) |
| `RIG_WEB_LOG_DIR` | `/tmp` | каталог логов запущенных моделей (`rig-web-<id>.log`) |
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
| `RIG_WEB_GPU_BACKEND` | `auto` | бэкенд GPU-коллектора: `auto`\|`nvidia`\|`amd`\|`off` |
| `RIG_WEB_NVIDIA_SMI` | (пусто) | путь к `nvidia-smi`; пусто — искать в `PATH` |
| `RIG_WEB_LSPCI` | (пусто) | путь к `lspci`; пусто — искать в `PATH` |
| `RIG_WEB_CPU_POWER_CMD` | (пусто) | команда чтения мощности ЦП; пусто — `sudo -n turbostat` |
| `RIG_WEB_USD_RUB` | (пусто) | дефолтный курс USD→RUB; пусто — дефолт `collectors/usage.py` |
| `RIG_WEB_TARIFF_RUB_KWH` | (пусто) | дефолтный тариф, руб/кВт·ч; пусто — дефолт `collectors/usage.py` |
| `RIG_WEB_STOP_SCRIPT` | `rig-stop.sh` | скрипт остановки (имя в `RIG_WEB_STRATA_DIR` или абсолютный путь) |
| `RIG_WEB_STARTER_GLOB` | `run-*.sh` | глоб стартеров в каталоге Strata |
| `RIG_WEB_POWER_ENABLED` | `1` | вкладка «Питание»: `1` — разрешена, `0` — запрещена |
| `RIG_WEB_POWER_REBOOT_CMD` | (пусто) | команда перезагрузки; пусто — `sudo -n /sbin/reboot` |
| `RIG_WEB_POWER_SHUTDOWN_CMD` | (пусто) | команда выключения; пусто — `sudo -n /sbin/shutdown -h now` |
| `RIG_WEB_PROC_FILTER` | `strata,engine` | фильтры имён процессов для коллектора дискового ввода-вывода (через запятую) |
