# QA-харнесс rig-web

Только stdlib `unittest`, без pytest и без сети наружу. Все порты —
эфемерные loopback, все каталоги — временные, стартеры пишут маркеры вместо
запуска движка. Прод-риг (`RIG_HOST:8090`) и движок `:8080` не используются.

## Запуск

Набор в гейтах: `make test`, `make check` (scripts/check.sh) и гейт деплоя
(deploy.sh) зовут `scripts/gates.sh` — единственную точку входа бэкенд-гейтов
(QA-набор + smoke) на `server/.venv`.

```bash
# из корня репозитория; каждый файл изолируется в отдельном процессе
python server/tests/run_qa.py

# отдельные группы / файл
python server/tests/run_qa.py qa1 qa3
python server/tests/run_qa.py test_qa2_stats_regressions.py

# обычный unittest тоже работает (один файл):
PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=server:server/tests \
  python -m unittest discover -s server/tests -p 'test_qa1*.py' -v
```

Не запускайте весь каталог через один `unittest discover` вместе с
`server/tests/smoke.py`: smoke рассчитан на собственный сценарий, а QA
намеренно патчит глобальное состояние модулей.

## Файлы

Инфраструктура:

- `_bootstrap.py` — безопасные env до импорта `config` (fake mode, temp data,
  temp Strata/log, GPU off, закрытый engine port).
- `harness.py` — `FakeEngine` (ok/silent/garbage/5xx, настраиваемые
  `/v1/models`, `/v1/telemetry`, `/metrics`), `TempStrata` (маркерные
  `run-*.sh`/`rig-stop.sh`), `AppProcess` (свободный порт, temp
  `RIG_WEB_DATA_DIR`, stdout в файл), ASGI scope/HTTP/WS вызовы,
  `usage_sandbox`.
- `run_qa.py` — раннер: каждый файл отдельным Python-процессом (конфиг
  связывается на импорте, глобалы не текут между файлами); таймаут на
  файл — `RIG_WEB_QA_TIMEOUT_SEC` (дефолт 300 с).
- `smoke.py` — smoke-тест в fake-режиме: поднимает `server/app.py` на
  отдельном порту и проходит все эндпоинты по HTTP; зовётся из
  `scripts/gates.sh`.

Тестовые модули (в файлах `run_qa.py` выбираются подстрокой имени):

- `test_qa1_harness.py` — самопроверка харнесса (он должен быть
  достоверным прежде, чем проверять приложение).
- `test_qa2_core_regressions.py` — ядро: состояние движка `known=False`,
  ECONNREFUSED, стоп во время загрузки (без реального движка).
- `test_qa2_stats_regressions.py` — журнал статистики: по-модельный сброс
  (чужие rollup'ы и энергия выживают), `model_raw`, откат «seen» при
  упавшей транзакции, два сброса + рестарт без воскрешения id, кастомные
  границы inf/1e308.
- `test_qa2_comfy_args.py` — зеркало Comfy (replay writer/seq) и
  кавычки в аргументах стартеров (контракт нормализации, PUT не дублирует
  флаги).
- `test_qa3_middleware.py` — LocalNetOnly / SameOriginWrites через
  ASGI-скоупы без сети: чужой peer, IPv4-mapped IPv6, CIDR,
  Origin/Host/Sec-Fetch-Site.
- `test_qa3_websockets.py` — `/ws/log`, `/ws/term` на loopback-приложениях:
  backlog/живой хвост, meta-кадры, лимит сессий, detach.
- `test_qa4_degradation.py` — валидация API, конечный JSON (NaN/Inf →
  null), degraded-форма снапшота; power/config/editable/systemctl.
- `test_qa5_progress_node.py` — импорт узла-зеркала ComfyUI с фейковым
  `PromptServer`: прозрачный `send_sync`, диск, ring, writer, фильтр
  payload, режим 0600.
- `test_qa6_resume.py` — журнал последней модели (lastmodel) и автозапуск
  при старте демона: adopt чужой модели с порта, запуск запомненной,
  отказ остановленной, fake-режим без потока.
- `test_qa7_collectors_usage.py` — usage-коллекторы: энергия (turbostat/
  nvidia-fallback), окна скоростей, prune, reset-guard, миграции журнала.
- `test_qa7_comfy.py` — ComfyUI: бэкап/откат юнита при set-devices,
  плановый сброс stage-логов, writer-id с токеном, предупреждение о разрывах
  seq, дедупликация WS-кадров по seq.
- `test_qa7_control.py` — контрольная плоскость: разбор VPN-handshake'ов и
  лок на весь toggle, guard'ы запуска/остановки Strata и reap Popen
  стартера, `term.close_all`, помпа `engine_stream` (TICK_MAX_BYTES).
- `test_qa7_core_observability.py` — ядро наблюдаемости: PollFilter,
  `_compact` (мусор в topology, живой SSE-кадр), цены из env (деградация
  в None), пин Comfy-устройства, аудит-строки деструктивных операций.
- `test_qa7_rigstop.py` — встроенная остановка движка (rigstop): сигналы,
  порт, дедлайн, guard'ы; psutil/os.kill залатаны, реальный движок
  не сигнализится никогда.
- `test_qa8_comfy_parity.py` — паритет списков run-событий узла прогресса
  и бэкенда: списки парсятся, а не импортируются (расхождение молча теряет
  типы событий на одной стороне).
- `test_qa8_deploy_guards.py` — guard'ы deploy.sh: загрузка conf (B1),
  `--check` fail-fast, рендер юнита (E5); деплой не выполняется.
- `test_qa8_kiosk_api.py` — контракт проекции `/api/kiosk/state`
  (android/rig-web-kiosk/docs/API.md): чистая проекция (полная форма, monitor=None, degraded,
  NaN/Inf, пропущенные блоки), эндпоинт in-process и end-to-end в
  fake-режиме.
- `test_qa8_stats_buckets.py` — агрегация корзин: каждая корзина равна
  сумме своих часов, суммы корзин равны итогам.
- `test_qa9_app.py` — зона приложения: ре-экспорт мидлварей, 403 с
  security-заголовками для чужого peer, speeds в `/api/models`
  (успех/fallback/журнал недоступен), бюджет очереди offer у `/ws/log`.
- `test_qa9_dedup.py` — инварианты дедупликации: единый источник
  маркерного скрипта (rig-stop), venv-бутстрапа, rsync-excludes, гейтов —
  вторая копия логики больше не заводится молча; контракт K13
  (`SettingsContractK13Tests`: `model_settings` не строит HTTP-ответы —
  плоскость отдаёт словари, хендлеры оборачивают их одним `_action_response`).
- `test_qa9_events_seed.py` — SSE-хаб: seed-пэйлоад и проекция устройств
  (seed моделей без лишнего вещания, carried `engine_devs` поверх
  topology, TTL guard'а загрузки).
- `test_qa9_kiosk_release.py` — эндпоинты самообновления
  `/api/kiosk/version|apk`: чистая раздача файлов из release-каталога;
  отсутствующий каталог/манифест — «нет обновления», никогда не 500.
- `test_qa9_misc.py` — миграции на общие компоненты: atomic_write у
  писателей конфигов (mode-решения), VPN single-flight (один sudo на
  волну холодного кэша).
- `test_qa9_resume_thread.py` — жизненный цикл потока автозапуска: без
  дублей, без падения на старте.
- `test_qa9_strata.py` — фасад strata (старые имена резолвятся, фасад =
  реализации плоскостей), single-flight кэш списка моделей, штамп
  загрузки хабом, отдельные Throttled-гейты таймеров ошибок.
- `test_qa9_term.py` — фасад term (все публичные имена, свой namespace
  для `create_session`) и окно клиента на BoundedQueue (pin/chunk-cap/
  дроны старых данных, контроль-кадры и close-сентинел), жизненный цикл
  сессий.
- `test_qa9_utils.py` — общие компоненты: TTLCache single-flight,
  atomic_write (порядок fsync), Throttled, BoundedQueue,
  `starter_args.parse_config`.
- `test_qa10_kiosk_history.py` — `/api/kiosk/history` и средние 30 с:
  kiosk-кольцо = графическое кольцо минус мёртвая сетка ядер плюс средние,
  принадлежавшие серверу (решение 2026-12-20).
- `test_qa11_history_window.py` — параметр `window_s` обоих кольцевых
  эндпоинтов (`/api/kiosk/history`, `/api/history`): хвостовое окно от
  последнего конечного `ts`, дефолт = полное кольцо, граничные значения,
  средние не режутся окном.
- `test_qa12_settings.py` — бэкенд настроек (GET/PUT `/api/settings`):
  форма и порядок элементов, полнота спеки (каждая RIG_WEB_*/RIGWEB_*
  переменная имеет ровно один спецификационный элемент),
  источник saved > env > default, отклонения PUT (неизвестный/locked
  ключ, битые тела), применение в рантайме, персистентность
  `settings.json`, толерантность к битому оверлею.
- `test_qa13_auth.py` — авторизация опасных операций (план 2026-12-25):
  deny-by-default мидлварь + тест-страж маршрутов (обходит `app.routes`:
  каждый мутационный/WS-роут защищён или в именованных исключениях),
  админ-токен без `auth.json`, парные коды (TTL 60 с) и provision-коды
  киоска (TTL 10 мин, обмен на секрет один раз), мгновенный отзыв
  устройства, рейт-лимит входа (11-я неудача в минуту — сама 429),
  хранилище 0600 (sha256-хэши И AES-256-GCM-копии; `reveal` восстанавливает
  ТОТ ЖЕ секрет), состояние «выключено» побайтово как прежде.
- `test_qa13_tls.py` — guard'ы TLS без единого сокета: fail-fast конфига
  (лист без ключа и обратно — смерть с именем переменной), сборка ssl-
  аргументов uvicorn, `/api/tls/ca` (404 без TLS, CA-файл, 404 без файла
  CA), кука сессии получает `Secure` ровно под TLS, ветка TLS в deploy.sh
  против реального openssl на заглушках (CA один раз, SAN плана, идемпотентная
  запись env с `.bak`, половинка CA отвергается), health-check деплоя
  переключается на `--cacert` ровно при наличии TLS-строки в env.

## Ожидаемые падения

Раздел пуст по построению: набор полностью зелёный, `expectedFailure`-пометок
нет. Неожиданный успех — тоже результат; возвращайте декоратор только
временно, на конкретный известный контракт, и снимайте после починки.
