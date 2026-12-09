# Деплой rig-web

## На риг (192.168.1.6)

```sh
make deploy        # = bash deploy/deploy.sh
```

Что делает скрипт:

1. Собирает фронтенд: `npm ci && npm run build` на каждом деплое (безусловно —
   устаревший `web/dist` не должен уезжать на риг; `npm run build` гоняет `tsc -b`,
   это обязательная проверка перед деплоем).
2. Бэкапит прежнюю версию на риге в `/home/ashirin/rig-web.prev` (rsync без
   `.venv`: сотни мегабайт зависимостей в бэкапе не нужны).
3. rsync проекта (исключая `.git`, `node_modules`, `.venv`, `__pycache__`, логи
   и `data` — журнал статистики на шаге «Журнал статистики»).
4. Создаёт `.venv` на риге и ставит `server/requirements.txt` с `--upgrade`
   (requirements заданы как `>=`, без `--upgrade` pip считает их
   удовлетворёнными и новый код уезжает со старыми зависимостями).
5. Ставит и включает юнит (шаг **необязательный**: если `sudo -n` на риге
   отвалился, деплой предупреждает и продолжает — иначе он обрывался ровно
   между rsync и рестартом, оставляя новый код со старым процессом).
6. Останавливает юнит, добивает вне-systemd инстансы (могли остаться от
   nohup-фолбэка прошлого деплоя; pkill после `systemctl stop`), перезапускает
   юнит через `systemctl restart` и ждёт `/api/state` до 30 секунд.

Переменные: `RIG_HOST` (192.168.1.6), `RIG_DIR` (/home/ashirin/rig-web),
`RIG_WEB_PORT` (8090 — только порт health-check'а в deploy.sh).

Порт приложения юнит не задаёт — приложение берёт дефолт из `server/config.py`
(8090). Чтобы реально сменить порт, добавьте drop-in юниту и передайте тот же
`RIG_WEB_PORT` в деплой:

```sh
ssh 192.168.1.6 'sudo -n mkdir -p /etc/systemd/system/rig-web.service.d && \
  printf "[Service]\nEnvironment=RIG_WEB_PORT=8091\n" | sudo -n tee /etc/systemd/system/rig-web.service.d/port.conf && \
  sudo -n systemctl daemon-reload'
RIG_WEB_PORT=8091 make deploy
```

`RIG_DIR` меняет только путь rsync для кода. Юнит жёстко прописывает
`WorkingDirectory` и `ExecStart` = `/home/ashirin/rig-web`, поэтому оверрайд
`RIG_DIR` без правки юнита **не поддерживается**: деплой разъедется с юнитом
(код поедет в новый каталог, юнит продолжит запускать старый).

## Автозапуск (systemd system-unit)

Юнит `deploy/rig-web.service` ставится в `/etc/systemd/system/` и включается
при загрузке автоматически — это делает `make deploy` (нужен `sudo -n` на риге;
на нём есть NOPASSWD). Юнит системный, работает от `User=ashirin`, стартует на
`multi-user.target` независимо от логина.

```sh
# вручную (если когда-то юнит потерялся; файл юнита уже лежит на риге
# в /home/ashirin/rig-web/deploy/ после любого деплоя):
ssh 192.168.1.6 'sudo -n install -m 0644 -o root -g root /home/ashirin/rig-web/deploy/rig-web.service \
  /etc/systemd/system/rig-web.service && sudo -n systemctl daemon-reload \
  && sudo -n systemctl enable --now rig-web'
# для самого первого раза, до первого деплоя: scp юнита на риг заранее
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
движок читает таблицу построчно с диска (до −6 % скорости декода).

## Откат

Откат подменяет каталог целиком, поэтому сначала текущий `data/` отодвигается
в сторону: журнал статистики возвращается от работавшей версии (записи между
бэкапом и откатом не теряются), а не копией на момент бэкапа.

```sh
ssh 192.168.1.6 'sudo -n systemctl stop rig-web; \
  mv /home/ashirin/rig-web/data /home/ashirin/rig-web.data-keep 2>/dev/null || true; \
  rm -rf /home/ashirin/rig-web && mv /home/ashirin/rig-web.prev /home/ashirin/rig-web; \
  if [ -d /home/ashirin/rig-web.data-keep ]; then rm -rf /home/ashirin/rig-web/data; \
    mv /home/ashirin/rig-web.data-keep /home/ashirin/rig-web/data; fi; \
  sudo -n systemctl start rig-web'
```

## Журнал статистики

Вкладка «Статистика» копит постоянный журнал (запросы движка + энергия GPU/CPU) в
SQLite `data/usage.db` на риге. Каталог исключён из rsync — журнал переживает
деплои; сбросить его можно кнопкой «Сбросить метрики» на самой вкладке
(`POST /api/stats/reset`).

- Энергия CPU читается как `sudo -n turbostat -q -n 1 -i 1 -s PkgWatt`
  (RAPL-домены на ядре рига выключены — `enabled=0`, включить нельзя;
  `amd_energy` в ядре нет; IPMI DCMI показывает 0 Вт). Нужны пакет `turbostat`
  и passwordless sudo — оба на риге есть. Без них `cpu_wh` просто остаётся 0.
- Цены для «эквивалента API» редактируются в UI и лежат в таблице `meta` той же
  базы; применяются ретроспективно при чтении.
- Каталог можно перенести: `RIG_WEB_DATA_DIR` через drop-in юнита (по образцу
  смены порта выше).

## Порты и переменные

- **8090** — rig-web (API + собранный фронтенд).
- **8080** — прод Strata. Не трогать.
- `RIG_WEB_FAKE=1` — синтетические метрики (разработка, не деплой).
- `RIG_WEB_STRATA_DIR` — каталог Strata (по умолчанию `/home/ashirin/Strata/terminal`).
- `RIG_WEB_ENGINE_PORT` — порт прод-движка Strata (по умолчанию `8080`): API, `/v1/telemetry`, встроенный веб-монитор.