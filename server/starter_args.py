"""Single parse of a Strata starter's ``args``.

Configs come in two shapes: a normal JSON list of arguments and a string that
must be parsed shell-style. Setup sometimes additionally wraps every token of
the list in quotes (``["\\"--parallel\\"", "\\"4\\""]``). Here both shapes are
brought to one form, and flags are read/replaced the same way for
``--flag value`` and ``--flag=value``.

Besides args the module keeps the shared parse of the run knobs from the
model JSON config (:func:`parse_config`): the model list (strata_scan) and
the settings form (model_settings) read them from one source and cannot
drift apart.
"""
from __future__ import annotations

import shlex
from collections.abc import Iterable


def _strip_outer_quotes(token: str) -> str:
    """Strip the matching outer quotes left by the setup generator.

    Quotes inside the token are left alone: in an argument list they are part
    of the value, not shell syntax.
    """
    value = token.strip()
    while len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
        value = value[1:-1].strip()
    return value


def normalize_args(raw) -> list[str]:
    """Bring ``raw`` to a list of string arguments.

    A string is parsed with :func:`shlex.split`; on broken quoting a
    conservative ``.split()`` fallback stays (better to show the arguments
    than to crash the whole model list). For list/tuple only the matching
    outer quotes of each token are stripped.
    """
    if isinstance(raw, str):
        try:
            return [str(a) for a in shlex.split(raw)]
        except ValueError:
            return raw.split()
    if isinstance(raw, (list, tuple)):
        return [_strip_outer_quotes(a) if isinstance(a, str) else str(a)
                for a in raw]
    return []


def _flags(flags: str | Iterable[str]) -> tuple[str, ...]:
    if isinstance(flags, str):
        return (flags,)
    return tuple(str(f) for f in flags)


def _parse_value(text: str) -> int | None:
    """Numeric flag value; a negative one counts as non-numeric.

    The engine does not understand negative context/parallel/prefill: reading
    one as a value would mean showing nonsense in the settings form and
    writing it back into the config on save."""
    try:
        value = int(float(text))
    except (TypeError, ValueError, OverflowError):
        return None
    return value if value >= 0 else None


def arg_get(args: list[str], flags: str | Iterable[str]) -> int | None:
    """The flag's value (``--flag value`` or ``--flag=value``).

    The last occurrence wins: that is the one the launch honours when an old
    config has accumulated duplicates. A non-numeric, negative or missing
    value yields ``None``.
    """
    names = _flags(flags)
    found: int | None = None
    i = 0
    while i < len(args):
        arg = args[i]
        if arg in names:
            if i + 1 < len(args) and not args[i + 1].startswith("--"):
                found = _parse_value(args[i + 1])
                i += 2
                continue
            i += 1
            continue
        for name in names:
            prefix = name + "="
            if arg.startswith(prefix):
                found = _parse_value(arg[len(prefix):])
                break
        i += 1
    return found


def arg_drop(args: list[str], flags: str | Iterable[str]) -> list[str]:
    """Remove every occurrence of the flags together with their values."""
    names = _flags(flags)
    out: list[str] = []
    i = 0
    while i < len(args):
        arg = args[i]
        if arg in names:
            # The separate value may be missing (a broken config tail) or the
            # next flag may stand in its place — then remove only the flag
            # itself, never eating the neighbour.
            has_value = i + 1 < len(args) and not args[i + 1].startswith("--")
            i += 2 if has_value else 1
            continue
        if any(arg.startswith(name + "=") for name in names):
            i += 1
            continue
        out.append(arg)
        i += 1
    return out


def arg_set(args: list[str], flags: str | Iterable[str],
            value: int) -> list[str]:
    """Replace the flag with a single occurrence; ``value <= 0`` removes it.

    The position of the first occurrence is kept, the other duplicates are
    removed. If the flag was not there, the canonical ``--flag value`` form
    is appended at the end.
    """
    names = _flags(flags)
    if not names:
        return list(args)
    if value <= 0:
        return arg_drop(args, names)
    canonical = names[0]
    out: list[str] = []
    inserted = False
    i = 0
    while i < len(args):
        arg = args[i]
        replacement: list[str] | None = None
        if arg in names:
            replacement = [arg, str(value)]
            has_value = i + 1 < len(args) and not args[i + 1].startswith("--")
            i += 2 if has_value else 1
        else:
            for name in names:
                if arg.startswith(name + "="):
                    replacement = [f"{name}={value}"]
                    i += 1
                    break
        if replacement is not None:
            if not inserted:
                out += replacement
                inserted = True
            continue
        out.append(arg)
        i += 1
    if not inserted:
        out += [canonical, str(value)]
    return out


# ------------------------------------------------------------------ run config
# The same knob under different build spellings: --max-context (GGUF builds),
# --max-ctx (.strata builds), --ctx (ling32). The spelling table exists once
# for the whole server: the settings form (model_settings._ARG_FLAGS) and the
# model list (strata_scan) read the knobs only through it.
CONTEXT_FLAGS = ("--max-context", "--max-ctx", "--ctx")
PARALLEL_FLAGS = ("--parallel",)
PREFILL_FLAGS = ("--prefill",)

# Top-level JSON-config fields where setup sometimes wrote the knobs instead
# of args flags (qwen4: "parallel"/"n_parallel"; older builds:
# max_context_length/context_length).
_PARALLEL_TOP_KEYS = ("parallel", "n_parallel")
# Public: the settings writer clears these when context=0 is chosen, so the
# field names live in this module only (a second copy would drift).
CONTEXT_TOP_KEYS = ("max_context_length", "context_length")


def _top_level_int(raw: dict, keys) -> int | None:
    """The first integer from the config's top-level fields; None if there is
    none.

    bool/"auto"/null values do not count — the next key is tried."""
    for key in keys:
        value = raw.get(key)
        if isinstance(value, bool) or value is None:
            continue
        try:
            return int(value)
        except (TypeError, ValueError):
            continue
    return None


def parse_config(raw) -> dict:
    """The run knobs from a model JSON config: model_name, parallel, context,
    prefill.

    One parse shared by the model list (strata_scan._parse_config) and the
    settings form, so the list and the form cannot drift apart. Every knob
    follows the same rule: an explicit flag in args beats the legacy
    top-level field (a 0 in the flag is also a value — the engine's default —
    and does not fall through to the top-level field); a knob found nowhere
    is 0. A non-dict config (None, list) yields zeros."""
    out = {"model_name": "", "parallel": 0, "context": 0, "prefill": 0}
    if not isinstance(raw, dict):
        return out
    name = raw.get("model_name") or raw.get("name")
    if not name and isinstance(raw.get("model"), dict):
        name = raw["model"].get("name")
    out["model_name"] = str(name or "")
    args = normalize_args(raw.get("args") or [])
    for key, flags, top_keys in (
            ("parallel", PARALLEL_FLAGS, _PARALLEL_TOP_KEYS),
            ("context", CONTEXT_FLAGS, CONTEXT_TOP_KEYS),
            ("prefill", PREFILL_FLAGS, ())):
        found = arg_get(args, flags)
        if found is None and top_keys:
            found = _top_level_int(raw, top_keys)
        out[key] = found or 0
    return out
