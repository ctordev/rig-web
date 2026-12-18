#!/usr/bin/env python3
"""Run the QA suite, one test file per fresh Python process.

One process per file: config.py binds dirs and flags at import time, so
isolation prevents module globals from leaking between groups.

Usage:
    python server/tests/run_qa.py              # all QA groups
    python server/tests/run_qa.py qa1 qa3      # substring selection
    python server/tests/run_qa.py test_qa5_progress_node.py
"""
from __future__ import annotations

import math
import os
import subprocess
import sys
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
SERVER_DIR = TESTS_DIR.parent

DEFAULT_TIMEOUT_SEC = 300.0


def timeout_sec() -> float:
    """Per-file timeout: RIG_WEB_QA_TIMEOUT_SEC (default 300 s).

    A hung test file must not block the deploy gates forever. Invalid values
    fail fast with the variable name instead of a traceback.
    """
    raw = os.environ.get("RIG_WEB_QA_TIMEOUT_SEC", "")
    if not raw:
        return DEFAULT_TIMEOUT_SEC
    try:
        value = float(raw)
    except ValueError:
        raise SystemExit(
            f"RIG_WEB_QA_TIMEOUT_SEC: expected a number, got {raw!r}") from None
    if not math.isfinite(value) or value <= 0:
        raise SystemExit(
            f"RIG_WEB_QA_TIMEOUT_SEC: expected a positive number, got {raw!r}")
    return value


def selected_files(args: list[str]) -> list[Path]:
    files = sorted(TESTS_DIR.glob("test_qa*.py"))
    if not args:
        return files
    selected = []
    for path in files:
        if any(arg == path.name or arg in path.name for arg in args):
            selected.append(path)
    return selected


def main(argv: list[str]) -> int:
    files = selected_files(argv)
    if not files:
        print("no test files matched", file=sys.stderr)
        return 2
    env = dict(os.environ)
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    env["PYTHONPATH"] = os.pathsep.join(
        [str(SERVER_DIR), str(TESTS_DIR),
         env.get("PYTHONPATH", "")]).rstrip(os.pathsep)
    failed = []
    timeout = timeout_sec()
    for path in files:
        print(f"\n===== {path.name} =====", flush=True)
        try:
            proc = subprocess.run(
                [sys.executable, "-m", "unittest", "discover",
                 "-s", str(TESTS_DIR), "-p", path.name, "-v"],
                cwd=str(SERVER_DIR), env=env, timeout=timeout)
        except subprocess.TimeoutExpired:
            print(f"FAIL {path.name}: timed out after {timeout:g} s",
                  flush=True)
            failed.append(path.name)
            continue
        if proc.returncode:
            failed.append(path.name)
    print("\n===== summary =====")
    print(f"files: {len(files)}, failed: {len(failed)}")
    for name in failed:
        print(f"FAIL {name}")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
