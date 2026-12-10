# rig-web

Веб-интерфейс для Strata-рига (`RIG_HOST`; текущий риг — 192.168.1.6): запуск
моделей (стартеры Strata) и мониторинг сервера в реальном времени — ЦП, 2×V100,
RAM, диск (скорость загрузки модели), плюс внутренности Страта: слоты, очередь,
tok/s, события.

- Задача и архитектура: [TASK.md](TASK.md)
- Правила для агентов: [AGENTS.md](AGENTS.md)
- Деплой: [deploy/README.md](deploy/README.md)

## Быстрый старт (рабочая станция)

Требования: node ≥ 18.13 с npm ≥ 9, python3 (проверено на 3.11), curl.

```sh
make dev      # backend в fake-режиме (8090) + dev-сервер фронта (5173, прокси на 8090)
make check    # интеграционная проверка: backend + эндпоинты + сборка фронта
```

## Деплой на риг

Параметры деплоя (`RIG_HOST`, `RIG_USER`, `RIG_DIR`, ...) — в `deploy/deploy.conf`
(шаблон: `deploy/deploy.conf.example`) или переменными окружения.

```sh
make deploy   # rsync на риг ($RIG_HOST:$RIG_DIR), venv, рестарт на 8090
```

Перенос на другой риг — чек-лист «Перенос на другой риг» в
[deploy/README.md](deploy/README.md).
