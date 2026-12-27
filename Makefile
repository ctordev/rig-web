# rig-web — development and deploy. Targets: dev build test check deploy clean.
PYTHON ?= python3
PY  := $(CURDIR)/server/.venv/bin/python
REQ := $(CURDIR)/server/requirements.txt

.PHONY: dev build test check deps deploy clean venv FORCE

# Explicit default goal: the helper FORCE target below must not become the
# first target.
.DEFAULT_GOAL := venv

# Declaring FORCE as a prerequisite makes make enter the recipe, but the
# recipe may still exit without pip/rebuild when everything is up to date.
FORCE:

# The venv bootstrap lives in scripts/ensure-venv.sh — the single place that
# decides "when to rebuild the venv" (stamp .rigweb-python: the interpreter
# command and its "version|implementation" signature — the same two lines as
# on the rig; the dependency rebuild follows the requirements.txt content
# hash — stamp .rigweb-requirements, sha256 with a cksum fallback, like the
# rig side).
# scripts/check.sh calls the same script — no duplicated logic. Neither side
# installs into the live venv: both stage .venv.new and swap, moving the old
# tree to .venv.old (the rig side runs the same logic over ssh).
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
# ~/Strata the model list would not come from foreign starters (the fake
# engine declares a model that is not there, so the UI shows the empty
# state). The vite dev proxy follows the backend port by default; an explicit
# VITE_PROXY_TARGET still wins (e.g. the mock server on 18091).
dev: $(VENV_STAMP)
	@RIG_WEB_PORT=$${RIG_WEB_PORT:-8090}; export RIG_WEB_PORT; \
	VITE_PROXY_TARGET=$${VITE_PROXY_TARGET:-http://127.0.0.1:$${RIG_WEB_PORT}}; \
	export VITE_PROXY_TARGET; \
	RIG_WEB_FAKE=1 RIG_WEB_STRATA_DIR=/nonexistent-rig-web-dev \
	RIG_WEB_DATA_DIR=$(CURDIR)/.dev-data \
	$(PY) server/app.py & bpid=$$!; \
	trap 'kill $$bpid 2>/dev/null' EXIT INT TERM; \
	cd web && { [ -d node_modules ] || npm ci; } && npm run dev

build:
	cd web && npm ci && npm run build

# The backend gates (QA + smoke) live in scripts/gates.sh — the single place
# a new gate is added (deploy.sh and scripts/check.sh call it too);
# run_qa.py isolates the files and raises the environment itself.
test: $(VENV_STAMP)
	@bash scripts/gates.sh

# The dependency audit of the whole chain (workstation + rig over read-only
# ssh + the VPS note): scripts/deps-check.sh prints what is missing with the
# install commands and installs nothing itself (plan §5.7).
deps:
	@bash scripts/deps-check.sh

check: $(VENV_STAMP)
	bash scripts/check.sh

deploy: $(VENV_STAMP)
	bash deploy/deploy.sh

clean:
	@if [ "$(FORCE)" = "1" ]; then \
		rm -rf server/.venv server/.venv.new server/.venv.old web/node_modules web/dist .dev-data .dev-data2; echo cleaned; \
	else \
		read -r -p "Delete server/.venv[.new|.old], web/node_modules, web/dist, .dev-data, .dev-data2? [y/N] " ans; \
		if [ "$$ans" = y ]; then rm -rf server/.venv server/.venv.new server/.venv.old web/node_modules web/dist .dev-data .dev-data2; echo cleaned; \
		else echo "kept"; fi; \
	fi
