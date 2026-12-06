# Деплой rig-web

## На риг (192.168.1.6)

```sh
make deploy        # = bash deploy/deploy.sh
```

Что делает скрипт:

1. Собирает фронтенд, если нет `web/dist` (`npm ci && npm run build`).
2. Бэкапит прежнюю версию на риге в `/home/ashirin/rig-web.prev`.
3. rsync проекта (исключая `.git`, `node_modules`, `.venv`, `__pycache__`, логи).
4. Создаёт `.venv` на риге и ставит `server/requirements.txt`.
5. Перезапускает процесс и ждёт `/api/state` до 30 секунд.

Переменные: `RIG_HOST` (192.168.1.6), `RIG_DIR` (/home/ashirin/rig-web),
`RIG_WEB_PORT` (8090). Пример: `RIG_WEB_PORT=8091 make deploy`.

## Автозапуск (systemd user-service, без root)

```sh
# на риге:
mkdir -p ~/.config/systemd/user
cp /home/ashirin/rig-web/deploy/rig-web.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now rig-web
loginctl enable-linger $USER   # чтобы юнит жил без активного логина
```

После этого `make deploy` лучше дополнить рестартом юнита:
`ssh 192.168.1.6 'systemctl --user restart rig-web'`.

## Откат

```sh
ssh 192.168.1.6 'pkill -f "rig-web/.venv/bin/python.*server/app.py"; \
  rm -rf /home/ashirin/rig-web && mv /home/ashirin/rig-web.prev /home/ashirin/rig-web'
# затем перезапуск (юнитом или вручную, как в deploy.sh)
```

## Порты и переменные

- **8090** — rig-web (API + собранный фронтенд).
- **8080** — прод Strata. Не трогать.
- `RIG_WEB_FAKE=1` — синтетические метрики (разработка, не деплой).
- `RIG_WEB_STRATA_DIR` — каталог Strata (по умолчанию `/home/ashirin/Strata/terminal`).
- `RIG_WEB_MONITOR` — путь к `monitor.sh` (по умолчанию `/home/ashirin/Strata/monitor.sh`).