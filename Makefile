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

# The venv bootstrap lives in scripts/ensure-venv.sh — the single place
# that decides "when to rebuild the venv" (stamp .rigweb-python: Python
# version + implementation; dependency top-up driven by the
# requirements.txt mtime). scripts/check.sh calls the same script — no
# duplicated logic. The rig side of deploy.sh (_sync_venv) uses the same
# criterion but runs over ssh and rebuilds via the staged .venv.new/.venv.old
# swap (fix E3) — see its comments.
#
# The stamp file is make's "nothing to do" marker: bin/python itself cannot
# serve (it is a symlink to the system python — make's mtime comparison
# follows symlinks, so make would re-run venv+pip on every call).
VENV_STAMP := $(CURDIR)/server/.venv/.rigweb-stamp

$(VENV_STAMP): $(REQ) FORCE
	@bash scripts/ensure-venv.sh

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

# B14: the QA suite was outside the gates. The backend gates (QA + smoke)
# live in scripts/gates.sh — the single place a new gate is added (deploy.sh
# and scripts/check.sh call it too); run_qa.py isolates the files and raises
# the environment itself.
test: $(VENV_STAMP)
	@bash scripts/gates.sh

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
