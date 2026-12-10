# rig-web — разработка и деплой. Цели: dev build test check deploy clean.
PYTHON ?= python3
PY  := $(CURDIR)/server/.venv/bin/python
REQ := $(CURDIR)/server/requirements.txt

.PHONY: dev build test check deploy clean venv

$(PY): $(REQ)
	$(PYTHON) -m venv server/.venv
	$(PY) -m pip install -q --upgrade pip
	$(PY) -m pip install -q -r $(REQ)

venv: $(PY)

# isolated dev data dir (.dev-data, git-ignored): the fake-mode usage worker
# persists synthetic requests, and without this every `make dev` would pollute
# the repo's data/usage.db (same reason as CHECK_DATA in scripts/check.sh)
dev: $(PY)
	@RIG_WEB_FAKE=1 RIG_WEB_DATA_DIR=$(CURDIR)/.dev-data $(PY) server/app.py & bpid=$$!; \
	trap 'kill $$bpid 2>/dev/null' EXIT INT TERM; \
	cd web && { [ -d node_modules ] || npm ci; } && npm run dev

build:
	cd web && npm ci && npm run build

test: $(PY)
	@if [ -f server/tests/smoke.py ]; then $(PY) server/tests/smoke.py; \
	else echo "server/tests/smoke.py ещё нет — пропускаю"; fi

check:
	bash scripts/check.sh

deploy:
	bash deploy/deploy.sh

clean:
	@if [ "$(FORCE)" = "1" ]; then \
		rm -rf server/.venv web/node_modules web/dist; echo cleaned; \
	else \
		read -r -p "Удалить server/.venv, web/node_modules, web/dist? [y/N] " ans; \
		if [ "$$ans" = y ]; then rm -rf server/.venv web/node_modules web/dist; echo cleaned; \
		else echo "оставлено"; fi; \
	fi