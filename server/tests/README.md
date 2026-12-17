# QA-харнесс rig-web

Только stdlib `unittest`, без pytest и без сети наружу. Все порты —
эфемерные loopback, все каталоги — временные, стартеры пишут маркеры вместо
запуска движка. Прод-риг (`RIG_HOST:8090`) и движок `:8080` не используются.

## Запуск

Набор теперь в гейтах: `make test`, `make check` (scripts/check.sh) и локальный
гейт деплоя (deploy.sh, перед smoke) зовут `run_qa.py` на `server/.venv`.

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

## Ожидаемые падения

Пока Wave 1 правил код параллельно, новые контракты помечались
`@unittest.expectedFailure`. После интеграции этих правок все пометки сняты:
текущий набор должен быть полностью зелёным. Если тесты запускаются на более
старом срезе Wave 1, временно верните декоратор на конкретный контракт, а после
его починки обязательно снимите — неожиданный успех unittest тоже считает
отдельным результатом.
