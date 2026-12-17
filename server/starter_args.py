"""Единый разбор ``args`` стартера Strata.

Конфиги встречаются в двух формах: нормальный JSON-список аргументов и строка,
которую надо разобрать shell-подобно.  Setup иногда дополнительно заключает
каждый токен списка в кавычки (``["\"--parallel\"", "\"4\""]``).  Здесь эти
формы приводятся к одному виду, а флаги читаются/меняются одинаково и для
``--flag value``, и для ``--flag=value``.
"""
from __future__ import annotations

import shlex
from collections.abc import Iterable


def _strip_outer_quotes(token: str) -> str:
    """Снять парные внешние кавычки, оставшиеся от setup-генератора.

    Внутри токена кавычки не трогаем: в списке аргументов они уже часть
    значения, а не синтаксис shell.
    """
    value = token.strip()
    while len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
        value = value[1:-1].strip()
    return value


def normalize_args(raw) -> list[str]:
    """Привести ``raw`` к списку строковых аргументов.

    Строка разбирается через :func:`shlex.split`; при битом quoting остаётся
    консервативный fallback на ``.split()`` (лучше показать аргументы, чем
    уронить весь список моделей).  Для list/tuple снимаются только парные
    внешние кавычки каждого токена.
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
    """Числовое значение флага; отрицательное — как нечисловое (K12).

    Отрицательные context/parallel/prefill движок не понимает: прочитать
    их как значение — значит показать в форме настроек бессмыслицу и при
    сохранении записать её обратно в конфиг."""
    try:
        value = int(float(text))
    except (TypeError, ValueError, OverflowError):
        return None
    return value if value >= 0 else None


def arg_get(args: list[str], flags: str | Iterable[str]) -> int | None:
    """Значение флага (``--flag value`` или ``--flag=value``).

    Возвращается последнее вхождение: именно оно выигрывает при запуске, если
    в старом конфиге уже накопились дубли.  Нечисловое, отрицательное или
    отсутствующее значение даёт ``None``.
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
    """Убрать все вхождения флагов вместе с их значениями."""
    names = _flags(flags)
    out: list[str] = []
    i = 0
    while i < len(args):
        arg = args[i]
        if arg in names:
            # Отдельное значение может отсутствовать (битый хвост конфига)
            # или на его месте может стоять следующий флаг — тогда убираем
            # только сам флаг, не съедая соседа.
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
    """Заменить флаг одним вхождением; ``value <= 0`` удаляет его.

    Позиция первого вхождения сохраняется, остальные дубли удаляются.  Если
    флага не было, каноническая форма ``--flag value`` добавляется в конец.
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
