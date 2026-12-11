#!/usr/bin/env python3
"""Run the QA suite, one test file per fresh Python process.

Why one process per file: config.py binds DATA_DIR, STRATA_DIR, engine and
feature flags at import time.  Isolating files makes an imported app module or
a patched module global unable to leak into the next group.

Usage:
    python server/tests/run_qa.py              # all QA groups
    python server/tests/run_qa.py qa1 qa3      # substring selection
    python server/tests/run_qa.py test_qa5_progress_node.py
"""
from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
SERVER_DIR = TESTS_DIR.parent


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
    for path in files:
        print(f"\n===== {path.name} =====", flush=True)
        proc = subprocess.run(
            [sys.executable, "-m", "unittest", "discover",
             "-s", str(TESTS_DIR), "-p", path.name, "-v"],
            cwd=str(SERVER_DIR), env=env)
        if proc.returncode:
            failed.append(path.name)
    print("\n===== summary =====")
    print(f"files: {len(files)}, failed: {len(failed)}")
    for name in failed:
        print(f"FAIL {name}")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
