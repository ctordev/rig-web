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

- `_bootstrap.py` — безопасные env до импорта `config` (fake mode, temp data,
  temp Strata/log, GPU off, закрытый engine port).
- `harness.py` — `FakeEngine` (ok/silent/garbage/5xx, настраиваемые
  `/v1/models`, `/v1/telemetry`, `/metrics`), `TempStrata` (маркерные
  `run-*.sh`/`rig-stop.sh`), `AppProcess` (свободный порт, temp
  `RIG_WEB_DATA_DIR`, stdout в файл), ASGI scope/HTTP/WS вызовы,
  `usage_sandbox`.
- `test_qa1_harness.py` — самопроверка харнесса.
- `test_qa2_core_regressions.py` — `known=False` start/stop, ECONNREFUSED,
  stop во время загрузки.
- `test_qa2_stats_regressions.py` — старые rollup'ы, `model_raw`, seen
  rollback, два reset + рестарт, custom inf/1e308.
- `test_qa2_comfy_args.py` — replay writer/seq, quoted args.
- `test_qa3_middleware.py` — HTTP/WS scope без сети: peer, IPv4-mapped,
  CIDR, Origin/Host/Sec-Fetch-Site.
- `test_qa3_websockets.py` — `/ws/log`, `/ws/term`, лимит сессий, detach.
- `test_qa4_degradation.py` — NaN/Inf JSON, degraded shape, stats custom,
  power/config/editable/systemctl.
- `test_qa5_progress_node.py` — импорт узла с fake `PromptServer`,
  прозрачный `send_sync`, диск, ring, writer, фильтр payload, mode 0600.
- `test_qa6_resume.py` — журнал последней модели (lastmodel) и автозапуск при
  старте демона: adopt чужой модели с порта, запуск запомненной, отказ
  остановленной, fake-режим без потока.
- `test_qa7_collectors_usage.py` — usage-коллекторы: энергия (turbostat/
  nvidia-fallback), окна скоростей, prune, reset-guard, миграции журнала.
- `test_qa7_comfy.py` — ComfyUI: зеркало прогресса (seq/writer/epoch),
  stage-логи, set-devices (pin/rollback).
- `test_qa7_control.py` — контрольная плоскость: start/stop (C1/C2/K2/K4),
  guard'ы загрузки, VPN-iface, stored context настроек, term close_all.
- `test_qa7_core_observability.py` — аудит-журнал, SSE-хаб (в т.ч. штамп
  loading, G4), цены из env, компактная проекция истории.
- `test_qa7_rigstop.py` — встроенная остановка движка (rigstop): сигналы,
  порт, дедлайн, guard'ы.
- `test_qa8_comfy_parity.py` — паритет run-событий узла прогресса и бэкенда.
- `test_qa8_deploy_guards.py` — guard'ы deploy.sh: загрузка conf (B1),
  --check fail-fast, рендер юнита (E5).
- `test_qa8_stats_buckets.py` — агрегация корзин: сумма часов = totals.
- `test_qa9_utils.py` — общие компоненты: TTLCache single-flight,
  atomic_write (fsync-порядок), Throttled, BoundedQueue.
- `test_qa9_app.py` — перенос мидлварей (ре-экспорт), speeds в /api/models
  (успех/fallback/журнал недоступен), бюджет ws_engine_log.
- `test_qa9_misc.py` — atomic_write у писателей конфигов, mode-решения,
  VPN single-flight (один sudo на волну).
- `test_qa9_strata.py` — фасад strata (имена, идентичность, ноль
  определений), single-flight скана списка, штамп loading хабом.
- `test_qa9_term.py` — фасад term, окно клиента на BoundedQueue (pin/
  chunk-cap/дропы), жизненный цикл сессий.
- `test_qa9_dedup.py` — инварианты дедупликации: единые источники
  маркерного скрипта, venv-бутстрапа, rsync-excludes, гейтов; контракт K13.

## Ожидаемые падения

Раздел пуст по построению: набор полностью зелёный, `expectedFailure`-пометок
нет. Неожиданный успех — тоже результат; возвращайте декоратор только
временно, на конкретный известный контракт, и снимайте после починки.
