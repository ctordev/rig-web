"""WireGuard channel state and toggle for the dashboard button.

The backend runs on the rig with passwordless sudo, so the button drives
wg-quick locally for the interface named by RIG_WEB_VPN_IFACE (default wg0);
the config directory is RIG_WEB_VPN_CONF_DIR (default /etc/wireguard). The
button only exists where the interface is configured — a machine without
WireGuard shows no control rather than a dead one.

Every sudo invocation leaves a line in the journal (sudo logs itself), so
the status poll is throttled two ways: the payload is cached for _TTL_SEC
and `configured()` for _CONF_TTL_SEC, no matter how many tabs ask. The
caches are single-flight (F1, TTLCache.get_or_set): a wave of pollers
meeting an expired entry runs the sudo probe once, the rest wait on the
key's lock — the old hand-rolled dicts let every concurrent poller spawn
its own probe. The state is read from the PLAIN `wg show` text — this
rig's wg-tools (v1.0.20250521) refuses the `json` argument outright.
Handshake ages come from the machine-readable
`wg show <iface> latest-handshakes` dump
(<pubkey>\\t<unix-epoch>, stable for years); the plain view's human
durations («1 minute, 23 seconds ago», «Never») are only the fallback —
the old code float()'d them under a plural «latest handshakes:» prefix
that never matched, so handshake_age_s stayed None forever and the
fresh-handshake indicator never lit up.

Channel state, not just interface state: a wg interface with a stale or
missing handshake is configured and up but not carrying traffic, and the
toggle says so.
"""
import os
import re
import subprocess
import threading
import time

import config
from collectors._util import TTLCache

# Вся toggle-операция целиком (чтение состояния -> wg-quick -> инвалидация
# кэша -> сбор нового статуса).  Два параллельных клика ползунка оба видели
# already=False: второй wg-quick падал «already exists» и UI получал 502
# вместо идемпотентного успеха.
_ACTION_LOCK = threading.Lock()
_TTL_SEC = 15.0        # status cache; also caps the sudo spawns per minute
_CONF_TTL_SEC = 60.0   # configured() changes on a human timescale


class _StampCache(TTLCache):
    """TTLCache with the small dict surface the old hand-rolled caches had.

    The status and configured caches used to be plain dicts
    ``{"ts": ..., "data"/"val": ...}``: the QA suite resets them with
    ``update(ts=0.0, ...)`` and the K9 regression test reads the stamp with
    ``["ts"]``.  The shim keeps that surface — ``update`` empties the cache,
    ``["ts"]`` reports when the entry was last stored — so the migration to
    the single-flight TTLCache changes no caller.  ``set`` stamps after the
    value exists (get_or_set calls it only once the factory returned), which
    is the K9 rule: the stamp must never predate the sudo probe.
    """

    def __init__(self, ttl: float):
        super().__init__(ttl)
        self._last_ts = 0.0

    def set(self, key, value, ttl=None):
        result = super().set(key, value, ttl)
        self._last_ts = self._clock()
        return result

    def update(self, ts=0.0, **_ignored):
        """Legacy reset only: ``update(ts=0.0, val=None)`` empties the cache."""
        self.clear()
        self._last_ts = float(ts) if ts is not None else self._clock()

    def __getitem__(self, key):
        if key == "ts":
            return self._last_ts
        raise KeyError(key)


_CACHE = _StampCache(_TTL_SEC)
_CONF_CACHE = _StampCache(_CONF_TTL_SEC)
# one entry per cache: the last status build, the last configured() answer
_STATUS_KEY = "status"
_CONF_KEY = "configured"

_UNITS = {"B": 1.0, "KiB": 2**10, "MiB": 2**20, "GiB": 2**30}

# Имя интерфейса перед уходом в wg/wg-quick: shell=False от инъекций
# защищает, но имя, начинающееся с «-», wg разберёт как собственный флаг
# (`wg show -x`), а пробелы и метасимволы wg не примет вовсе.  Проверяем
# явно и с внятным текстом ошибки.
_IFACE_RE = re.compile(r"[A-Za-z0-9_.-]+")


def _checked_iface() -> str:
    """config.VPN_IFACE, проверенное перед использованием в subprocess.

    Допустимы только [A-Za-z0-9_.-]+ и имя не начинается с «-».  Ошибка —
    с внятным текстом: set_up донесёт её до UI (502), а опрос статуса при
    невалидном имени деградирует молча в «не сконфигурирован» (кнопка при
    таком имени всё равно не появляется)."""
    iface = config.VPN_IFACE
    if not _IFACE_RE.fullmatch(iface) or iface.startswith("-"):
        raise RuntimeError(
            f"недопустимое имя VPN-интерфейса {iface!r}: допустимы "
            f"A-Z a-z 0-9 _ . -, имя не должно начинаться с '-'")
    return iface


def _conf_path() -> str:
    return os.path.join(config.VPN_CONF_DIR, config.VPN_IFACE + ".conf")


def _mib(token: str) -> float | None:
    """«5.06 KiB» -> MiB float; None on anything unexpected."""
    parts = token.split()
    if len(parts) != 2:
        return None
    try:
        return float(parts[0].replace(",", "")) * _UNITS.get(parts[1], 1.0) / 2**20
    except ValueError:
        return None


# Компоненты человекочитаемой длительности plain-вида: wg печатает их через
# запятую («1 minute, 23 seconds ago»), нулевые компоненты опускает.
_HS_COMPONENT_RE = re.compile(r"(\d+)\s+(second|minute|hour|day)s?\b",
                              re.IGNORECASE)
_HS_UNIT_SEC = {"second": 1.0, "minute": 60.0, "hour": 3600.0, "day": 86400.0}


def _parse_handshake_age(text: str) -> float | None:
    """Человекочитаемая длительность plain-вида -> возраст в секундах.

    «1 minute, 23 seconds ago» -> 83.0; «Never» (пир без рукопожатия) и
    нераспознанный текст -> None.  Запасной путь: основной — dump-режим с
    unix-epoch (_latest_handshakes_dump)."""
    t = text.strip().rstrip(".")
    if not t or t.lower().startswith("never"):
        return None
    total = 0.0
    found = False
    for m in _HS_COMPONENT_RE.finditer(t):
        total += int(m.group(1)) * _HS_UNIT_SEC[m.group(2).lower()]
        found = True
    return total if found else None


def _parse_handshakes_dump(text: str) -> dict[str, int] | None:
    """Вывод `wg show <iface> latest-handshakes` -> {public_key: epoch}.

    Формат: `<public-key>\\t<unix-epoch>` на строку; 0 (или отсутствие
    пира) = «никогда».  Битые строки пропускаются.

    C4: вывод с текстом и нулём разобранных строк — это не «нет пиров», а
    формат не тот (смена wg-tools), поэтому None, и вызывающий уходит на
    запасной plain-парсинг; раньше возвращался пустой dict, и статус
    вечно показывал handshake_age_s=None при живом туннеле. Пустой вывод
    (пира нет вовсе) — по-прежнему {}: ни одного рукопожатия."""
    out: dict[str, int] = {}
    seen_text = False
    for line in text.splitlines():
        if line.strip():
            seen_text = True
        parts = line.split()
        if len(parts) < 2:
            continue
        try:
            out[parts[0]] = int(parts[1])
        except ValueError:
            continue
    if not out and seen_text:
        return None
    return out


def _latest_handshakes_dump() -> dict[str, int] | None:
    """Dump-режим рукопожатий: `<public-key>\\t<unix-epoch>` на пир.

    Этот вывод стабилен много лет и не зависит от человекочитаемого
    форматирования plain-вида — основной путь для handshake_age_s.  None,
    если интерфейс не поднят или wg недоступен: вызывающий уходит на
    запасной plain-парсинг."""
    try:
        name = _checked_iface()
    except RuntimeError:
        return None
    try:
        r = subprocess.run(
            ["sudo", "-n", "wg", "show", name, "latest-handshakes"],
            capture_output=True, text=True, timeout=5,
        )
    except Exception:  # noqa: BLE001 - a wedged sudo must not raise here
        return None
    if r.returncode != 0:
        return None
    return _parse_handshakes_dump(r.stdout)


def _show() -> dict | None:
    """Plain `wg show <iface>`, parsed; None when the interface is down or
    wg is unavailable (a missing interface and a down one answer the same
    way). This wg-tools build has no `json` argument, hence the text.

    Рукопожатия здесь — только запасной путь: plain-вывод несёт
    человекочитаемую длительность, её разбирает _parse_handshake_age;
    основной путь (unix-epoch) — dump-режим в _latest_handshakes_dump()."""
    try:
        name = _checked_iface()
    except RuntimeError:
        return None  # невалидное имя: опрашивать нечего, статус деградирует
    try:
        r = subprocess.run(
            ["sudo", "-n", "wg", "show", name],
            capture_output=True, text=True, timeout=5,
        )
    except Exception:  # noqa: BLE001 - a wedged sudo must not raise here
        return None
    if r.returncode != 0:
        return None
    peers: list[dict] = []
    cur: dict | None = None
    iface = None
    for line in r.stdout.splitlines():
        s = line.strip()
        if s.startswith("interface:"):
            iface = s.split(":", 1)[1].strip()
        elif s.startswith("peer:"):
            cur = {"public_key": s.split(":", 1)[1].strip()}
            peers.append(cur)
        elif cur is None:
            continue
        elif s.startswith("latest handshake:"):
            # Ед. число: старый префикс «latest handshakes:» (мн. ч.) не
            # совпадал с plain-выводом wg никогда — ветка была мертва, а
            # float() по «1 minute, 23 seconds ago» падал в pass и
            # оставлял handshake_age_s всегда None (индикатор «свежий
            # handshake < 180 с» не загорался).
            cur["handshake_age_s"] = _parse_handshake_age(
                s.split(":", 1)[1].strip())
        elif s.startswith("endpoint:"):
            cur["endpoint"] = s.split(":", 1)[1].strip()
        elif s.startswith("transfer:"):
            rest = s.split(":", 1)[1].strip()
            rx, _, tx = rest.partition(" received,")
            cur["transfer_rx"] = _mib(rx.strip())
            cur["transfer_tx"] = _mib(tx.strip().removesuffix(" sent").strip())
    if iface is None:
        return None
    return {"interface": iface, "peers": peers}


def _probe_configured(path: str) -> bool:
    """The cached configured() factory: sudo `test -f` on the conf path.

    A spawn failure is a False like any other failure — and it is cached
    for the ttl, exactly as the pre-TTLCache code did."""
    try:
        r = subprocess.run(["sudo", "-n", "test", "-f", path],
                           capture_output=True, timeout=5)
        return r.returncode == 0
    except Exception:  # noqa: BLE001 - no sudo: no button, not an error
        return False


def configured() -> bool:
    """A wg-quick config for the interface exists: the button's precondition.

    /etc/wireguard is commonly root-only (700), where the backend user
    cannot stat inside at all — a plain isfile would then hide the button
    on a perfectly configured rig, so fall back to asking root. The sudo
    fallback logs itself in the journal, hence the cache."""
    path = _conf_path()
    if os.path.isfile(path):
        return True
    # Single-flight (F1): a wave of pollers meeting the expired cache runs
    # the sudo probe once — the rest wait on the key's lock instead of
    # spawning their own.  The stamp lands after the probe (K9): get_or_set
    # stores only once the factory returned.  The ttl is read from the
    # module global on every call, so the knob stays patchable.
    return bool(_CONF_CACHE.get_or_set(
        _CONF_KEY, lambda: _probe_configured(path), ttl=_CONF_TTL_SEC))


def status() -> dict:
    """The channel state the button renders; cached for _TTL_SEC."""
    # Single-flight (F1): N parallel pollers on an expired cache run the
    # whole build once; the ttl is read from the module global on every
    # call so the knob stays patchable.  Callers keep getting their own
    # copy, as before.
    out = _CACHE.get_or_set(_STATUS_KEY, _build_status, ttl=_TTL_SEC)
    return dict(out)


def _build_status() -> dict:
    """The uncached status build — the get_or_set factory."""
    out = {
        "configured": configured(),
        "iface": config.VPN_IFACE,
        "up": False,
        "handshake_age_s": None,
        "rx_mib": None,
        "tx_mib": None,
        "endpoint": None,
    }
    if out["configured"]:
        data = _show()
        if data is not None:
            peers = data["peers"]
            out["up"] = True
            # Основной путь рукопожатий — dump-режим (unix-epoch, формат
            # стабилен годами); plain-возраст пира — запасной.  Старый код
            # здесь читал мёртвую ветку plain-парсинга («latest
            # handshakes:» + float()), поэтому handshake_age_s был всегда
            # None и индикатор «свежий handshake < 180 с» не работал.
            dump = _latest_handshakes_dump()
            if dump is not None:
                ages = [max(0.0, time.time() - epoch)
                        for epoch in dump.values() if epoch > 0]
            else:
                ages = [p["handshake_age_s"] for p in peers
                        if isinstance(p.get("handshake_age_s"), (int, float))]
            out["handshake_age_s"] = round(min(ages), 1) if ages else None
            rx = [p["transfer_rx"] for p in peers
                  if isinstance(p.get("transfer_rx"), (int, float))]
            tx = [p["transfer_tx"] for p in peers
                  if isinstance(p.get("transfer_tx"), (int, float))]
            out["rx_mib"] = round(sum(rx), 1) if rx else None
            out["tx_mib"] = round(sum(tx), 1) if tx else None
            out["endpoint"] = next((p["endpoint"] for p in peers
                                    if p.get("endpoint")), None)
    return out


def set_up(up: bool) -> dict:
    """wg-quick up/down on the interface; returns the fresh status.

    Idempotent: up over an already-up interface (or down over a down one)
    is a success with the current status — wg-quick itself would fail with
    «already exists» / «does not exist», and a failed toggle in the UI
    reads as a broken button.

    Вся операция — под _ACTION_LOCK: два параллельных toggle раньше оба
    видели already=False, и второй wg-quick падал «already exists» (502);
    кэш сам по себе параллельность не исключал (и не исключает:
    single-flight дедуплицирует лишь промах одного ключа).
    Последовательные вызовы работают как прежде."""
    iface = _checked_iface()
    with _ACTION_LOCK:
        if not configured():
            raise RuntimeError(f"интерфейс {iface} не сконфигурирован")
        already = _show() is not None
        if (up and already) or (not up and not already):
            _CACHE.invalidate(_STATUS_KEY)
            return status()
        r = subprocess.run(
            ["sudo", "-n", "wg-quick", "up" if up else "down", iface],
            capture_output=True, text=True, timeout=30,
        )
        if r.returncode != 0:
            raise RuntimeError((r.stderr or r.stdout or "wg-quick failed").strip()[:300])
        _CACHE.invalidate(_STATUS_KEY)
        return status()