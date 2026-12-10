# rig-web — веб-интерфейс запуска моделей Strata и мониторинга рига

Задача от 2026-12-06. Исходники живут в этом репозитории (`~/work/rig-web`),
деплой — на риг `192.168.1.6` (EPYC 7413, 2×V100-32GB PCIe, 125 ГиБ RAM, Astra Linux).

## Требования пользователя

1. Список моделей для запуска (все стартеры `run-*.sh` в `/home/ashirin/Strata/terminal`).
2. Анализ загрузки сервера в реальном времени: ЦП, видеокарты, память,
   операции с диском (в т.ч. скорость загрузки модели при старте движка).
3. Красивый интерфейс (тёмная тема, графики, аккуратность).
4. Архитектура, которую легко модернизировать: коллекторы — отдельный
   модуль-плагин, API-слой отделён от UI.
5. Анализ работы Страта — как в родном веб-интерфейсе
   (`/home/ashirin/Strata/app/host`, React+Vite) или мониторе (`monitor.sh`):
   слоты, очередь, tok/s, состояние инстанса, события.
6. Репозиторий исходников храним здесь; на сервер делаем деплой (rsync + запуск).
7. Задача ведётся в отдельном workspace OpenCode (этот каталог).
8. Веб-интерфейс стартует при загрузке системы: system unit `rig-web.service`
   (User=ashirin, 8090); `deploy.sh` ставит и включает юнит, деплой перезапускает
   его через `systemctl restart`. Установка юнита необязательна: без `sudo -n`
   на риге деплой продолжается с предупреждением (рестарт — через systemd либо
   nohup-фолбэк), чтобы новый код не остался на диске при старом процессе.

## Стек (решения приняты, не пересматривать без причины)

- **Backend**: Python 3 + FastAPI + uvicorn + psutil. Свой venv; на риге
  `/home/ashirin/rig-web/.venv` (создаёт deploy-скрипт, там Python 3.14).
  Венв Strata (`/home/ashirin/Strata/terminal/.venv`) и его зависимости
  не трогать и не использовать.
- **Realtime**: SSE `GET /api/events` (событие `snapshot` раз в 2 Гц — 500 мс;
  событие `models`). Для метрик WebSocket не нужен — они однонаправленны;
  WebSocket занят только живым логом (`WS /ws/log`) и терминалом (`WS /ws/term`).
- **Frontend**: Vite **5.x** + React 18 + TypeScript 5 + uPlot.
  На рабочей станции Node 18.13 — новые Vite (6/7, требуют Node 20+) не ставить.
  Стили — чистый CSS с дизайн-токенами (CSS-переменные), тёмная тема.
  Без Tailwind и UI-китов.
- **Один порт**: backend раздаёт API и собранный фронтенд (`web/dist`) на **8090**.
  Прод Strata — 8080, не трогать.
- **Fake-режим**: `RIG_WEB_FAKE=1` → коллекторы отдают синтетические данные,
  start/stop не запускают настоящие скрипты. Нужен для разработки на рабочей
  станции без рига.

## Структура репозитория

```
rig-web/
├── server/
│   ├── app.py            # вход FastAPI: маршруты + статика web/dist
│   ├── config.py         # пути и порт из переменных окружения
│   ├── collectors/       # плагины метрик: каждый — свой файл, collect() -> dict
│   │   ├── cpu.py        # loadavg, psutil.cpu_percent(percore)
│   │   ├── gpu.py        # NVIDIA: nvidia-smi --query-gpu (util, mem, temp,
│   │   │                 #   power) + pcie rx/tx через NVML/ctypes; AMD:
│   │   │                 #   sysfs/hwmon + lspci; без зависимостей
│   │   ├── mem.py        # /proc/meminfo + AnonHugePages
│   │   ├── diskio.py     # /proc/diskstats + скорость чтения процессов strata
│   │   │                 #   (/proc/<pid>/io) — это «скорость загрузки модели»
│   │   ├── net.py        # /proc/net/dev
│   │   ├── strata.py     # /v1/telemetry + /v1/models
│   │   └── usage.py      # журнал запросов и энергии (SQLite data/usage.db)
│   ├── strata.py         # управление: список стартеров, start/stop, состояние
│   ├── events.py         # SSE-хаб, фоновый цикл сбора 2 Гц
│   ├── engine_stream.py  # хвост лога движка -> WS /ws/log
│   ├── term.py           # shell в pty <-> WS /ws/term
│   ├── requirements.txt  # fastapi, uvicorn, psutil, websockets
│   └── tests/            # smoke-тесты в fake-режиме
├── web/
│   ├── package.json      # vite@^5, react@^18, typescript@^5, uplot
│   ├── vite.config.ts    # dev-прокси /api и /ws -> 127.0.0.1:8090
│   ├── mock-server.mjs   # фейковый бэкенд по контракту API (визуальные проверки)
│   └── src/
│       ├── api.ts        # типизированный клиент REST + хук SSE
│       ├── palette.ts    # цвета графиков (зеркало CSS-токенов)
│       ├── views/        # Dashboard, Models, Strata, Stats, Server
│       ├── components/   # Chart (обёртка uPlot), карточки, таблицы, LogView
│       └── styles.css    # дизайн-токены, тёмная тема
├── deploy/
│   ├── deploy.sh         # rsync -> риг, venv, pip install, рестарт на 8090
│   ├── rig-web.service   # system unit: автозапуск при загрузке (User=ashirin)
│   └── README.md
├── scripts/              # интеграционные проверки (make check)
│   └── check.sh          # fake-backend + все эндпоинты + сборка + smoke
├── Makefile              # dev / build / test / check / deploy
├── TASK.md               # этот файл
├── AGENTS.md             # правила для агентов в репозитории
└── README.md
```

## Контракт API (frontend и backend сверяются по нему)

`GET /api/state` — и то же тело в SSE-событии `snapshot`:

```json
{
  "ts": 1796582351.1,
  "cpu": {"load1": 0.5, "load5": 1.2, "load15": 0.9, "cores_pct": [12.0, 8.0],
          "temp_c": 52.3},
  "gpus": [{"idx": 0, "name": "V100-SXM2-32GB", "util_pct": 83.0,
            "mem_used_mib": 21000, "mem_total_mib": 32768,
            "temp_c": 74, "power_w": 210.0, "power_limit": 300,
            "pcie_rx_mib_s": 211.1, "pcie_tx_mib_s": 30.7}],
  "mem": {"total_gib": 125.0, "used_gib": 74.0, "avail_gib": 51.0,
          "swap_used_gib": 0.0, "hugepages_mib": 47964},
  "disk": {"read_mib_s": 120.5, "write_mib_s": 3.2, "io_pct": 45.0,
           "top": [{"pid": 1234, "cmd": "strata", "read_mib_s": 118.0, "write_mib_s": 0.4}]},
  "net": {"rx_mib_s": 1.2, "tx_mib_s": 0.3},
  "strata": {
    "engine": {"up": true, "model_id": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k",
               "state": "loaded", "context": 262144, "parallel": 16, "port": 8080},
    "monitor": null
  }
}
```

Поле сенсора, который не отдал показание, приходит `null`, а не ноль: у карты нет датчика
температуры или мощности (у части AMD-карт нет power-hwmon, nvidia-smi отвечает
«[Not Supported]») — и `power_w`, `temp_c`, `power_limit` остаются `null`; то же правило
для `cpu.temp_c`, если датчик температуры ЦП не найден. Проекция истории сохраняет `null`
как есть, а фронтенд рисует на графике пропуск, а не ложный ноль.

`monitor` — объект-снимок из `GET /v1/telemetry` движка (поля `instance`, `model`,
`work`: слоты, очередь, tok/s на слот, admission) или `null`, если движок не отвечает.
Это тот же sanitized-снимок (schema 1), который оборачивает monitor.sh, — backend
забирает его прямым GET (миллисекунды вместо ~0.16 с субпроцесса); снимок обновляет
фоновый поток раз в 1 с, хаб при этом держит свои 2 Гц.

В тот же такт бэкенд берёт `GET /metrics` и кладёт блок `live` в
`monitor.live` — фазу и счётчики текущей операции движка (`state`, `phase`,
`prompt_read`/`prompt_total`, `generated`/`max_tokens`, `tok_s`,
`prefill_tok_s_mean`, `queued`, `running`). Это единственный источник прогресса
для модели без слотов (`parallel: 0`): её запрос в `/v1/telemetry` лежит в
состоянии «admitted» без каких-либо счётчиков, а слотов нет — значит стейт-машина
слотов для неё не работает. Ровно эти поля рисует собственный дашборд Strata
(`app/host/server/monitor-dashboard.mjs`), оттуда же их берёт TUI-монитор.

`GET /api/models`:

```json
{"current": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k",
 "items": [{"id": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k",
            "name": "Qwen4-35B-A3B 256K, 16 slots",
            "family": "qwen4",
            "starter": "run-qwen4-256k-p16.sh",
            "config": "strata-qwen4-256k-p16.json",
            "context": 262144, "parallel": 16, "running": true}]}
```

Список строится по `run-*.sh` в `RIG_WEB_STRATA_DIR`: имя конфига брать из текста
стартера (`--config ".../strata-*.json"`), из конфига — `model_name`, `parallel`,
`--max-context` из args. `current`/`running` — сверка с `/v1/models` на 8080.
`family` — первый токен id (qwen4/hy4/swift/qwen3.8); список отсортирован по
количеству слотов (`parallel`) по возрастанию, при равенстве — по контексту по
возрастанию, затем по `id`; UI группирует по `family` (группа встаёт по первому вхождению,
внутри группы порядок сортировки сохраняется).

`POST /api/models/{id}/start` → `202 {"ok": true}` (запуск стартера в фоне через
`setsid nohup`; загрузка модели идёт 40–120 с, готовность UI видит по `/api/state`).
`POST /api/models/{id}/stop` → `200 {"ok": true}` (запуск `rig-stop.sh`).
Ошибки: `404` неизвестная модель, `409` уже запущена / не запущена / загружается
(своя загрузка или чужая — повторный стартер своим `rig-stop.sh` убил бы первую).
`stop` во время загрузки не отдаёт 409, а запускает `rig-stop.sh` — это единственный
способ прервать незагрузившуюся модель; старт/stop сериализуются локом, старт
дополнительно сверяется с движком минуя кэш списка.
В fake-режиме start/stop отвечают `{ok: true, fake: true}` и ничего не выполняют.

`GET /api/events` — SSE: `snapshot` (2 Гц, 500 мс), `models` (при изменении списка).
События `log` не существует: живой лог идёт WebSocket'ом `WS /ws/log`
(`server/engine_stream.py` хвостит `/tmp/rig-web-<id>.log` запущенной модели), а
REST-снимок хвоста с дельтой по `offset` отдаёт `GET /api/models/{id}/log`.

`GET /api/history` → `{"points": [...]}` — серверная история точек для графиков:
компактная проекция снимков (cpu/gpus/mem/disk/net/strata-rates; в
`monitor.work.slots` — только slot/state/tok_s, без полных таблиц слотов и колец), до 2400 точек (20 мин при 2 Гц — 15-мин окно с запасом на левый край)
в ring-буфере hub'а. Фронт подмешивает её
в ring buffer хука `useSSE` при открытии страницы (`historyUrl`), поэтому графики
заполнены сразу, без накопления с нуля; `latest` при этом формируется только из
живых SSE-кадров.

Вкладка «Сервер» (таб `server`, ленивый бандл с xterm.js):

`POST /api/power` `{"action": "reboot"|"shutdown"}` → `200 {"ok": true, "delay_s": 1}`
— по умолчанию на риге уходит `sudo -n /sbin/reboot` или `sudo -n /sbin/shutdown -h now`
(отдельным процессом с задержкой 1 с, чтобы HTTP-ответ успел уйти клиенту до
остановки сети). `RIG_WEB_POWER_ENABLED=0` — эндпоинт отвечает `403`;
`RIG_WEB_POWER_REBOOT_CMD`/`RIG_WEB_POWER_SHUTDOWN_CMD` заменяют команды
полностью. Preflight `sudo -n true` выполняется только когда команда сама
использует sudo; при отсутствии passwordless sudo —
`502 {"ok": false, "error": ...}`. В fake-режиме — `{ok: true, fake: true}`.
UI требует второго нажатия в течение 5 с (защита от случайного клика).

`WS /ws/term` — веб-терминал: интерактивный shell (login-shell пользователя,
под которым работает бэкенд) в pty (`server/term.py`), мост WebSocket ↔ pty:
бинарные кадры = stdin/stdout, текстовый `{"type":"resize",cols,rows}` = размер
окна, текстовый `{"type":"exit"}` = shell завершился. Не более 4 одновременных
сессий (5-я получает `{"type":"error"}` и close 1013). Это не SSH-протокол, а
локальная сессия: бэкенд уже работает на риге, sshd/ключи для loopback не нужны;
аутентификации нет — как у всего UI (доверенная LAN).

Вкладка «Статистика» (таб `stats`) — постоянный журнал использования и стоимости
(`server/collectors/usage.py`, SQLite в `data/usage.db`, каталог исключён из rsync —
журнал переживает деплои). Фоновый поток раз в 5 с: забирает завершённые запросы из
`GET /metrics` движка (дедуп по `id`), интегрирует в Вт·ч потребление GPU (nvidia-smi)
и CPU (`sudo -n turbostat -s PkgWatt` — RAPL-домены на этом ядре EPYC dead, турбостат
их читает через MSR); стоимость считается на чтении из редактируемых цен, поэтому
смена прайса пересчитывает всю историю ретроспективно. Чтобы чтения (UI опрашивает
постоянно) не сканировали весь журнал, держатся часовые сводки `agg_hour` (токены,
запросы, миллисекунды) и `agg_model` (то же по моделям): воркер дописывает в них
дельты вставленных запросов, полная пересборка — только миграция и сбросы.
Скорость генерации считается отдельным скользящим окном и расколота по
путям прохода: движок одиночный запрос ведёт по GEN-пути, а перекрывающиеся
пакетует через слоты — у путей разная скорость на поток, поэтому одно
«среднее» врёт про оба. В журнале нет флага пути, но пути делимы временем:
интервалы декодирования запросов сворачиваются в компоненты, одиночная
компонента = GEN-путь (`tps_stream` = output / его wall-время), компонента из
2+ перекрывающихся = слоты (`tps` = output / объединение интервалов —
суммарная скорость движка, перекрывающиеся потоки в знаменателе один раз).
Окно — последние 1000 использований, воркер обновляет его при каждом тике с
новыми запросами (`speeds` в ответе `/api/stats`, от выбранного окна не
зависит). Стартер, объявивший 0/1 слот, не может декодить два запроса
одновременно, поэтому для него перекрыва в журнале — артефакт `decode_ms`,
и всё окно считается одним GEN-путём (`multi_requests=0`, в UI «мульти —»);
модели вне списка стартеров сохраняют разбиение по компонентам. reused-токены (кэш-хиты)
имеют собственную цену `price_cached_usd` (раньше был множитель `cached_factor` —
старые сохранённые настройки мигрируют при чтении); fresh и reused токены —
отдельные числа в плитках, таблице, корзинах и графиках, экономия от кэша
(reused × (prompt − cached)) показана отдельным графиком. Переключатель
«reused в учёте» убирает reuse-токены из графиков, стоимости и таблицы (fresh +
вывод; стоимость пересчитывается на клиенте по той же формуле, данные не меняются),
«Накопительно» рисует нарастающие итоги. Клик по дневному
столбцу любого графика открывает этот день по часам (drill-down = custom-диапазон
на сутки), кнопка «← Назад» возвращает к прежнему периоду.

`GET /api/stats?window=day|week|month|all|custom&from=<epoch>&to=<epoch>` →
(для `custom` обязателен диапазон `from`/`to`, секунды эпохи; корзина
подбирается по длине: час для ≤48 ч, иначе сутки; диапазон ограничен 366
сутками; битые параметры → fallback `week`)

```json
{"window": "week", "bucket_sec": 86400, "from": 1796000000.0, "to": 1796700000.0,
 "first_ts": 1796000000.0,
 "totals": {"requests": 21, "prompt_tokens": 1200000, "fresh": 300000, "reused": 900000,
            "output_tokens": 20000, "prompt_ms": 135000.0, "decode_ms": 238000.0,
            "api_cost_usd": 0.42, "api_cost_rub": 37.8, "cache_saved_usd": 1.1,
            "energy_wh": {"gpu": 5400.0, "cpu": 2100.0}, "measured_sec": 21600.0,
            "energy_rub": 45.0},
 "buckets": [{"t": 1796600000, "requests": 4, "prompt": 90000, "fresh": 10000,
              "reused": 80000, "output": 1200, "gpu_wh": 210.5, "cpu_wh": 90.1,
              "measured_sec": 3600.0, "api_cost_usd": 0.03, "saved_usd": 0.016}],
 "speeds": [{"model": "qwen3.8-flash-next-unsloth-ud-q4_k_xl", "requests": 1000,
             "solo_requests": 400, "tps_stream": 83.2,
             "multi_requests": 600, "tps": 97.9, "active": true}],
 "by_model": [{"model": "qwen3.8-flash-next-unsloth-ud-q4_k_xl", "requests": 21,
               "prompt": 1200000, "fresh": 300000, "reused": 900000,
               "output": 20000, "decode_ms": 238000.0, "last_ts": 1796700000.0,
               "api_cost_usd": 0.42, "saved_usd": 0.18, "active": true}],
 "prices": {"label": "deepseek-v3", "price_in_usd": 0.27, "price_cached_usd": 0.07,
            "price_out_usd": 1.1, "usd_rub": 90.0, "tariff_rub_kwh": 6.0}}
```

Каждая строка `by_model`/`speeds` несёт флаг `active`: `false` — стартер этой
модели удалён с рига (журнал переживает конфигурацию); в таблице «По моделям»
такая строка приглушается с янтарным бейджем «неактивна», а вкладка «Модели»
показывает алерт, если движок обслуживает модель вне списка стартеров. Флаг
считается на чтении по уже готовому списку стартеров (TTL 60 с); если каталог
стартеров нечитаем, признак не выставляется (все строки считаются активными —
ложных обвинений нет). Строкам журнала без имени модели («—») флаг не
выставляется.

Неизвестный `window` → fallback `week`. Корзины: час для `day`, сутки для остальных,
выровнены по локальной полуночи/часу рига.

`GET /api/stats/prices` → объект `prices` выше.
`PUT /api/stats/prices` `{...поля частично...}` → полный обновлённый объект; значения
клампятся (`cached_factor` 0..1 и т. п.).
`POST /api/stats/reset` `{}` → `{"ok": true, "model": null, "deleted": {"requests": N, "energy_rows": M}}` —
полная очистка журнала (запросы + энергия), настройки цен остаются. UI требует
подтверждающего второго нажатия. `{"model": "<id>"}` — удаляет только запросы этой
модели (энергия измершается на весь риг, модели не атрибуируется и остаётся); кнопка
«Сброс» в каждой строке таблицы «По моделям».

## Переменные окружения

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `RIG_WEB_HOST` | `0.0.0.0` | адрес бинда |
| `RIG_WEB_PORT` | `8090` | порт |
| `RIG_WEB_STRATA_DIR` | `~/Strata/terminal` | каталог Strata на риге (стартеры, `rig-stop.sh`); дефолт следует за `$HOME` |
| `RIG_WEB_ENGINE_HOST` | `127.0.0.1` | адрес движка для опроса (API, `/v1/telemetry`, `/metrics`); движок живёт на самом риге |
| `RIG_WEB_ENGINE_PORT` | `8080` | порт прод-движка (API, `/v1/telemetry`, встроенный веб-монитор) |
| `RIG_WEB_FAKE` | — | `1` — синтетические данные |
| `RIG_WEB_ALLOWED_NET` | `192.168.1.0/24` | CIDR(ы) через запятой, которым открыт UI; loopback (127.0.0.0/8, ::1) разрешён всегда. Чужой peer получает `403` (HTTP) или close 1008 до accept (WebSocket) — ASGI-мидлварь `LocalNetOnly` в `server/app.py`; аутентификации в приложении нет, поэтому по умолчанию оно живёт только в LAN |
| `RIG_WEB_DATA_DIR` | `<репозиторий>/data` | журнал статистики `usage.db` (SQLite); переживает деплои (rsync исключает `data`) |
| `RIG_WEB_LOG_DIR` | `/tmp` | каталог логов запущенных моделей (`rig-web-<id>.log`) |
| `RIG_WEB_TICK_SEC` | `0.5` | период сбора снимков (частота SSE `snapshot`) |
| `RIG_WEB_HISTORY_SEC` | `1200` | окно серверной истории графиков, сек; связана с `TICK_SEC`: размер ring-буфера = `max(1, HISTORY_SEC / TICK_SEC)` точек (дефолт: 2400) |
| `RIG_WEB_MODELS_POLL_SEC` | `5.0` | период опроса списка моделей |
| `RIG_WEB_STOP_TIMEOUT_SEC` | `90.0` | таймаут остановки движка, сек |
| `RIG_WEB_STARTING_TTL_SEC` | `300.0` | через сколько секунд модель в состоянии «загружается» считается зависшей |
| `RIG_WEB_RETENTION_DAYS` | `90` | сколько дней держать журнал статистики |
| `RIG_WEB_MAX_TERM_SESSIONS` | `4` | одновременных сессий веб-терминала |
| `RIG_WEB_MAX_LOG_SESSIONS` | `4` | одновременных сессий просмотра лога |
| `RIG_WEB_GPU_BACKEND` | `auto` | бэкенд GPU-коллектора: `auto`\|`nvidia`\|`amd`\|`off` (иное значение отклоняется при импорте) |
| `RIG_WEB_NVIDIA_SMI` | (пусто) | путь к `nvidia-smi`; пусто — искать в `PATH` |
| `RIG_WEB_LSPCI` | (пусто) | путь к `lspci`; пусто — искать в `PATH` |
| `RIG_WEB_CPU_POWER_CMD` | (пусто) | команда чтения мощности ЦП; пусто — `sudo -n turbostat` (дефолт `collectors/usage.py`) |
| `RIG_WEB_USD_RUB` | (пусто) | дефолтный курс USD→RUB; пусто — дефолт `collectors/usage.py` |
| `RIG_WEB_TARIFF_RUB_KWH` | (пусто) | дефолтный тариф, руб/кВт·ч; пусто — дефолт `collectors/usage.py` |
| `RIG_WEB_STOP_SCRIPT` | `rig-stop.sh` | скрипт остановки (имя в `RIG_WEB_STRATA_DIR` или абсолютный путь) |
| `RIG_WEB_STARTER_GLOB` | `run-*.sh` | глоб стартеров в каталоге Strata |
| `RIG_WEB_POWER_ENABLED` | `1` | вкладка «Питание»: `1` — разрешена, `0` — запрещена (иное значение отклоняется при импорте) |
| `RIG_WEB_POWER_REBOOT_CMD` | (пусто) | команда перезагрузки; пусто — `sudo -n /sbin/reboot` (дефолт `server/app.py`) |
| `RIG_WEB_POWER_SHUTDOWN_CMD` | (пусто) | команда выключения; пусто — `sudo -n /sbin/shutdown -h now` (дефолт `server/app.py`) |
| `RIG_WEB_PROC_FILTER` | `strata,engine` | фильтры имён процессов для коллектора дискового ввода-вывода (через запятую; разбирает `config.proc_filters()`) |

## Ограничения (правила машины)

- Агент никогда не делает `git push`; деплой — rsync по ssh.
- Один прод-движок на 8080; переключение моделей только стартерами
  (каждый стартер сам зовёт `rig-stop.sh`).
- Никаких `api_key` (Strata работает с `--no-api-key`).
- Файлы `/home/ashirin/Strata` из этого проекта не менять — только читать
  (стартеры, конфиги).
- Backend обязан деградировать без движка: `strata.engine.up=false`,
  страница мониторинга показывает «движок остановлен», без 500.

## Definition of done v1

- [x] `server/`: коллекторы работают в обоих режимах, SSE жив, start/stop работают
      (`server/tests/smoke.py`, fake-режим).
- [x] `web/`: пять вкладок (Dashboard, Models, Strata, Stats, Server), `npm run build` без ошибок.
- [x] `deploy/`: `deploy.sh` копирует проект на риг, ставит venv и зависимости,
      ставит/включает юнит и перезапускает приложение на 8090 (прогон — п. ниже).
- [x] `make check` на рабочей станции проходит (fake-backend + эндпоинты + SSE +
      сборка фронта + smoke бэкенда).
- [ ] Деплой на риг и проверка на реальных данных — делает ведущий задачи.

## Параллельная разработка (эта итерация)

Работают три субагента параллельно; каждый меняет только свою зону:

- **backend** — `server/` (включая `server/tests/`)
- **frontend** — `web/`
- **deploy** — `deploy/`, `Makefile`, `scripts/`

Общие файлы (`TASK.md`, `README.md`, `AGENTS.md`) правит только ведущий задачи;
`Makefile` пишет deploy-агент. Субагенты не делают git-коммитов.