# rig-web — разработка и деплой. Цели: dev build test check deploy clean.
PYTHON ?= python3
PY  := $(CURDIR)/server/.venv/bin/python
REQ := $(CURDIR)/server/requirements.txt

.PHONY: dev build test check deploy clean venv FORCE

# Явная цель по умолчанию: добавленный ниже служебный FORCE не должен стать
# первым target'ом (раньше им был venv).
.DEFAULT_GOAL := venv

# Объявление FORCE как prerequisite заставляет make зайти в рецепт проверки,
# но сам рецепт может выйти без pip/пересоздания, если всё актуально.
FORCE:

# stamp file instead of bin/python itself: bin/python is a symlink to the
# system python — make's mtime comparison follows symlinks (and touching the
# link would touch the system file) — so a re-run on a ready directory never
# updates the target's mtime and make re-ran venv+pip on every call.
VENV_STAMP := $(CURDIR)/server/.venv/.rigweb-stamp
# Отдельный stamp с версией Python: при смене PYTHON/интерпретатора старый
# venv нельзя переиспользовать (бинарные пакеты и пути привязаны к версии).
VENV_PY_STAMP := $(CURDIR)/server/.venv/.rigweb-python

# Версия + implementation: python3 и python3.12 могут указывать на разные
# интерпретаторы. Путь к executable сюда специально не входит: venv, созданный
# из активированного venv, имеет другой sys.executable, но ту же версию, и
# сравнение путей зациклило бы пересоздание.
PY_SIG_CMD = $(PYTHON) -c 'import sys; print("{}.{}.{}|{}".format(sys.version_info[0], sys.version_info[1], sys.version_info[2], sys.implementation.name))'
VENV_PY_SIG_CMD = $(PY) -c 'import sys; print("{}.{}.{}|{}".format(sys.version_info[0], sys.version_info[1], sys.version_info[2], sys.implementation.name))'

$(VENV_PY_STAMP): FORCE
	@_want=$$($(PY_SIG_CMD) 2>/dev/null); \
	if [ -z "$$_want" ]; then \
		echo "FAIL: $(PYTHON) не запускается — нужен Python 3 с модулем venv" >&2; \
		exit 1; \
	fi; \
	if [ -e server/.venv ] && [ ! -x "$(PY)" ]; then \
		rm -rf server/.venv; \
	fi; \
	if [ -x "$(PY)" ]; then \
		_have=$$($(VENV_PY_SIG_CMD) 2>/dev/null || true); \
		if [ -z "$$_have" ] || [ "$$_have" != "$$_want" ]; then \
			echo "== Python изменился — пересоздаю server/.venv"; \
			rm -rf server/.venv; \
		fi; \
	fi; \
	mkdir -p server/.venv; \
	if [ ! -f "$@" ] || [ "$$(cat "$@" 2>/dev/null || true)" != "$$_want" ]; then \
		printf '%s\n' "$$_want" > "$@"; \
	fi

$(VENV_STAMP): $(REQ) $(VENV_PY_STAMP) FORCE
	@if [ -x "$(PY)" ] && [ -f "$@" ] && [ "$@" -nt "$(REQ)" ] && [ "$@" -nt "$(VENV_PY_STAMP)" ]; then \
		exit 0; \
	fi; \
	if [ ! -x "$(PY)" ]; then \
		echo "== создаю server/.venv"; \
		$(PYTHON) -m venv server/.venv || exit 1; \
	fi; \
	$(PY) -m pip install -q --upgrade pip || exit 1; \
	$(PY) -m pip install -q -r "$(REQ)" || exit 1; \
	touch "$@"

venv: $(VENV_STAMP)

# isolated dev data dir (.dev-data, git-ignored): the fake-mode usage worker
# persists synthetic requests, and without this every `make dev` would pollute
# the repo's data/usage.db (same reason as CHECK_DATA in scripts/check.sh).
# RIG_WEB_STRATA_DIR goes to a nonexistent dir: on a machine with a real
# ~/Strata the model list would not come from foreign starters (the fake engine
# declares a model that is not there → «ничего не запущено»). A second parallel
# dev: RIG_WEB_PORT=8091 make dev and VITE_PROXY_TARGET=http://127.0.0.1:8091
# npm run dev (the vite proxy follows the backend port).
dev: $(VENV_STAMP)
	@RIG_WEB_FAKE=1 RIG_WEB_STRATA_DIR=/nonexistent-rig-web-dev \
	RIG_WEB_DATA_DIR=$(CURDIR)/.dev-data RIG_WEB_PORT=$${RIG_WEB_PORT:-8090} \
	$(PY) server/app.py & bpid=$$!; \
	trap 'kill $$bpid 2>/dev/null' EXIT INT TERM; \
	cd web && { [ -d node_modules ] || npm ci; } && npm run dev

build:
	cd web && npm ci && npm run build

# B14: QA-набор был вне гейтов — прогоняем его здесь вместе со smoke.
# run_qa.py сам изолирует файлы и поднимает окружение; порядок: сначала
# быстрый smoke, затем QA.
test: $(VENV_STAMP)
	@if [ -f server/tests/smoke.py ]; then $(PY) server/tests/smoke.py; \
	else echo "server/tests/smoke.py ещё нет — пропускаю"; fi
	@$(PY) server/tests/run_qa.py

check: $(VENV_STAMP)
	bash scripts/check.sh

deploy: $(VENV_STAMP)
	bash deploy/deploy.sh

clean:
	@if [ "$(FORCE)" = "1" ]; then \
		rm -rf server/.venv web/node_modules web/dist .dev-data .dev-data2; echo cleaned; \
	else \
		read -r -p "Удалить server/.venv, web/node_modules, web/dist, .dev-data, .dev-data2? [y/N] " ans; \
		if [ "$$ans" = y ]; then rm -rf server/.venv web/node_modules web/dist .dev-data .dev-data2; echo cleaned; \
		else echo "оставлено"; fi; \
	fi
