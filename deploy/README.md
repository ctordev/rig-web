# Деплой rig-web

## На риг (192.168.1.6)

```sh
make deploy        # = bash deploy/deploy.sh
```

Что делает скрипт:

1. Собирает фронтенд, если нет `web/dist` (`npm ci && npm run build`).
2. Бэкапит прежнюю версию на риге в `/home/ashirin/rig-web.prev`.
3. rsync проекта (исключая `.git`, `node_modules`, `.venv`, `__pycache__`, логи
   и `data` — журнал статистики на шаге «Журнал статистики»).
4. Создаёт `.venv` на риге и ставит `server/requirements.txt`.
5. Перезапускает процесс и ждёт `/api/state` до 30 секунд.

Переменные: `RIG_HOST` (192.168.1.6), `RIG_DIR` (/home/ashirin/rig-web),
`RIG_WEB_PORT` (8090). Пример: `RIG_WEB_PORT=8091 make deploy`.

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

## Откат

```sh
ssh 192.168.1.6 'sudo -n systemctl stop rig-web; \
  rm -rf /home/ashirin/rig-web && mv /home/ashirin/rig-web.prev /home/ashirin/rig-web; \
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
- Каталог можно перенести: `RIG_WEB_DATA_DIR` в юните.

## Порты и переменные

- **8090** — rig-web (API + собранный фронтенд).
- **8080** — прод Strata. Не трогать.
- `RIG_WEB_FAKE=1` — синтетические метрики (разработка, не деплой).
- `RIG_WEB_STRATA_DIR` — каталог Strata (по умолчанию `/home/ashirin/Strata/terminal`).
- `RIG_WEB_ENGINE_PORT` — порт прод-движка Strata (по умолчанию `8080`): API, `/v1/telemetry`, встроенный веб-монитор.