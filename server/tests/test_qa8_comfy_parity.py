#!/usr/bin/env python3
"""QA-8: the backend and the progress node keep their event lists in sync.

F8: server/comfy_progress.py (_RUN_EVENTS/_TERMINAL) and
deploy/comfyui-progress-node/__init__.py (_TYPES/_TERMINAL) carry two
independent copies of the event-type lists — the node mirrors exactly what
the backend folds, and the sync is held together by comments only
("change the two together"). This test parses both files (the node is never
imported by the backend: it needs ComfyUI's ``server`` module at import
time) and compares the sets. A divergence silently loses event types on one
side — the progress/stage aggregates would come out incomplete without any
error on either side.
"""
import ast
import unittest
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent.parent
NODE_PATH = (SERVER_DIR.parent / "deploy" / "comfyui-progress-node"
             / "__init__.py")


def _frozenset_literal(path: Path, name: str) -> set:
    """The string set of a ``NAME = frozenset({...})`` assignment in a file.

    Parsed, not imported: both definitions are plain literals, and importing
    the node would drag in ComfyUI's server module. Assignments whose value
    is not a bare frozenset literal (``_IMPORTANT = _TERMINAL | frozenset``)
    are skipped, so only the plain copies are compared.
    """
    tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
    for node in ast.walk(tree):
        if not isinstance(node, ast.Assign):
            continue
        if not any(isinstance(t, ast.Name) and t.id == name
                   for t in node.targets):
            continue
        call = node.value
        if (isinstance(call, ast.Call)
                and isinstance(call.func, ast.Name)
                and call.func.id == "frozenset"
                and call.args
                and isinstance(call.args[0], (ast.Set, ast.List, ast.Tuple))
                and not call.keywords):
            elts = call.args[0].elts
            if all(isinstance(e, ast.Constant) and isinstance(e.value, str)
                   for e in elts):
                return {e.value for e in elts}
    raise AssertionError(
        f"{path}: no `{name} = frozenset({...})` literal found — the parity "
        "test needs the plain set definition; keep it a literal or update "
        "this test")


class EventListParityTests(unittest.TestCase):
    """The two event-type lists must stay identical."""

    @classmethod
    def setUpClass(cls):
        cls.backend_run = _frozenset_literal(SERVER_DIR / "comfy_progress.py",
                                             "_RUN_EVENTS")
        cls.backend_terminal = _frozenset_literal(
            SERVER_DIR / "comfy_progress.py", "_TERMINAL")
        cls.node_types = _frozenset_literal(NODE_PATH, "_TYPES")
        cls.node_terminal = _frozenset_literal(NODE_PATH, "_TERMINAL")

    def test_run_events_match(self):
        # the backend folds exactly the types the node mirrors: a type on
        # one side only is silently dropped by the other
        self.assertEqual(self.backend_run, self.node_types)

    def test_terminal_types_match(self):
        self.assertEqual(self.backend_terminal, self.node_terminal)

    def test_terminal_types_are_run_events(self):
        # invariant: a terminal event is also a run event — the node derives
        # its _IMPORTANT set from _TERMINAL the same way
        self.assertTrue(self.backend_terminal <= self.backend_run,
                        f"terminal without run: "
                        f"{self.backend_terminal - self.backend_run}")
        self.assertTrue(self.node_terminal <= self.node_types,
                        f"terminal without run: "
                        f"{self.node_terminal - self.node_types}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
