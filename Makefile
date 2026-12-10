# rig-web — разработка и деплой. Цели: dev build test check deploy clean.
PYTHON ?= python3
PY  := $(CURDIR)/server/.venv/bin/python
REQ := $(CURDIR)/server/requirements.txt

.PHONY: dev build test check deploy clean venv

# stamp file instead of bin/python itself: bin/python is a symlink to the
# system python — make's mtime comparison follows symlinks (and touching the
# link would touch the system file) — so a re-run on a ready directory never
# updates the target's mtime and make re-ran venv+pip on every call
VENV_STAMP := $(CURDIR)/server/.venv/.rigweb-stamp

$(VENV_STAMP): $(REQ)
	$(PYTHON) -m venv server/.venv
	$(PY) -m pip install -q --upgrade pip
	$(PY) -m pip install -q -r $(REQ)
	@touch $(VENV_STAMP)

$(PY):
	@test -x $(PY) || { $(RM) $(VENV_STAMP); $(MAKE) --no-print-directory $(VENV_STAMP); }

venv: $(VENV_STAMP)

# isolated dev data dir (.dev-data, git-ignored): the fake-mode usage worker
# persists synthetic requests, and without this every `make dev` would pollute
# the repo's data/usage.db (same reason as CHECK_DATA in scripts/check.sh).
# RIG_WEB_STRATA_DIR goes to a nonexistent dir: on a machine with a real
# ~/Strata the model list would not come from foreign starters (the fake engine
# declares a model that is not there → «ничего не запущено»). A second parallel
# dev: RIG_WEB_PORT=8091 make dev and VITE_PROXY_TARGET=http://127.0.0.1:8091
# npm run dev (the vite proxy follows the backend port).
dev: $(PY)
	@RIG_WEB_FAKE=1 RIG_WEB_STRATA_DIR=/nonexistent-rig-web-dev \
	RIG_WEB_DATA_DIR=$(CURDIR)/.dev-data RIG_WEB_PORT=$${RIG_WEB_PORT:-8090} \
	$(PY) server/app.py & bpid=$$!; \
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
		rm -rf server/.venv web/node_modules web/dist .dev-data; echo cleaned; \
	else \
		read -r -p "Удалить server/.venv, web/node_modules, web/dist, .dev-data? [y/N] " ans; \
		if [ "$$ans" = y ]; then rm -rf server/.venv web/node_modules web/dist .dev-data; echo cleaned; \
		else echo "оставлено"; fi; \
	fi