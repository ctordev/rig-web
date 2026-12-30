"""GET /api/kiosk/state: the kiosk projection of a hub snapshot.

The Android kiosk app (subproject ``android/rig-web-kiosk/``) polls a compact endpoint
whose shape belongs to the kiosk alone: ``/api/state`` may evolve for the
web UI without touching it. :func:`project` implements the contract of
``android/rig-web-kiosk/docs/API.md`` (the "projection rules" section) exactly:

* ``strata.engine`` -> ``engine`` without ``port``; ``loading`` stays as
  it is (null or ``{model_id, since, ttl_sec}``);
* ``strata.monitor`` -> ``live``/``slots``/``requests``/``queue``/
  ``rates``/``totals``/``recent``/``topology``/``devices`` plus the
  nullable ``instance``/``model`` blocks and ``source`` string — the
  Strata screen reads group/replica on the work rows, the PCIe link
  keys on the device rows and the full recent rows, like the web does;
  ``schema_version``/``sampled_at``/``activity`` stay web-side;
  ``monitor`` null -> the zeroed/empty shape;
* the system blocks ride as they are (``cpu``, ``gpus``, ``mem``, ``disk``,
  ``net``): the kiosk dashboard is a port of the web dashboard and shows
  every series the web cards draw (pcie charts, swap badge, fs rows);
* ``procs`` -> the top-10 rows by cpu (null rates last), ``total`` as the
  source reports it — the web processes table;
* ``comfy.progress`` stays reduced to the four kiosk keys;
* ``ts``/``build``/``power_enabled`` are added on top.

The projection is pure and lenient: every source read goes through
``.get`` chains with neutral defaults, so a live hub snapshot, a cold
``collect_snapshot()`` and the degraded ``collectors.fallbacks()`` all
project to the same key set. Non-finite floats (NaN/Inf) become null via
``events.finite_json`` — the kiosk JSON parser never sees them.
"""
import math

from events import finite_json

# The devices block drops the PCIe throughput/counter keys: the
# dashboard GPU cards carry those on the system gpus block (the web
# draws the pcie io chart from there). The link keys stay — the Strata
# screen's device table prints the gen/width columns from them.
_DEVICE_PCIE_DROP = ("pcie_rx_mib_s", "pcie_tx_mib_s", "pcie_counters")

# The queue block: the work counters the Strata screen's queue card
# shows, in the contract's order. Everything except oldest_queue_s is
# an integer counter — always a number on the wire (null/junk coerces
# to 0); oldest_queue_s is a nullable sensor.
_QUEUE_COUNTS = ("queued", "max_queue", "admission_rejected",
                 "active", "slots_effective", "waiting", "groups",
                 "occupied_slots", "outside_slots", "queue_timeouts",
                 "client_disconnect_cancels")
_QUEUE_KEYS = ("queued", "max_queue", "admission_rejected",
               "oldest_queue_s", "active", "slots_effective",
               "waiting", "groups", "occupied_slots", "outside_slots",
               "queue_timeouts", "client_disconnect_cancels")


def _count(value) -> int:
    """Integer-counter coercion: the kiosk contract guarantees integer
    counters are always numbers — null, junk or NaN become 0, floats
    truncate (the same leniency as events._safe_int, plus NaN/inf)."""
    try:
        return int(value)
    except (TypeError, ValueError, OverflowError):
        return 0


def _dict_rows(value):
    """The dict rows of a list source: a non-list source (or non-dict
    entries — engine payload garbage) yields nothing instead of raising."""
    if not isinstance(value, list):
        return []
    return [row for row in value if isinstance(row, dict)]


def _copy_minus(row: dict, drop) -> dict:
    return {k: v for k, v in row.items() if k not in drop}


def _copy_device_row(row: dict) -> dict:
    """Device row minus the PCIe throughput/counter keys: the Strata
    device table reads the link keys (gen/width), the dashboard GPU
    cards read the throughput keys from the system gpus block."""
    return {k: v for k, v in row.items() if k not in _DEVICE_PCIE_DROP}


def _project_engine(engine: dict) -> dict:
    """The engine block minus ``port``. Booleans and the two counters are
    coerced so the kiosk's primitives never see null/junk; the nullable
    strings and ``loading`` pass through as they are."""
    return {
        "up": bool(engine.get("up")),
        "known": bool(engine.get("known")),
        "reason": engine.get("reason"),
        "model_id": engine.get("model_id"),
        "state": engine.get("state"),
        "context": _count(engine.get("context")),
        "parallel": _count(engine.get("parallel")),
        "loading": engine.get("loading"),
    }


def _project_monitor(mon: dict) -> dict:
    """The monitor blocks the kiosk carries. schema_version, sampled_at
    and activity stay web-side. The work rows ride as they are (the
    Strata screen's slots/requests cards read group/replica), the queue
    block carries the Strata queue card's counters, ``instance``/
    ``model``/``source`` ride as nullable blocks/strings (the Strata
    instance card and the source hints read them), and ``recent`` rides
    as full rows (the Strata recent-requests table reads the token and
    latency columns). ``finite_json`` rebuilds every container, so
    sharing the source rows is safe."""
    work = mon.get("work")
    if not isinstance(work, dict):
        work = {}

    # the /metrics `live` block minus its own ts (the snapshot ts rides on
    # top); a failed /metrics poll is a null reading, not a missing field
    live = mon.get("live")
    live = _copy_minus(live, ("ts",)) if isinstance(live, dict) else None

    slots = _dict_rows(work.get("slots"))
    requests = _dict_rows(work.get("requests"))

    queue = {}
    for key in _QUEUE_KEYS:
        queue[key] = (_count(work.get(key)) if key in _QUEUE_COUNTS
                      else work.get(key))

    rates = mon.get("rates")
    rates = dict(rates) if isinstance(rates, dict) else None

    # the engine IO ledger totals (prompt_tokens/requests): the speed
    # card's hint row reads them verbatim, like the web does
    totals = mon.get("totals")
    totals = dict(totals) if isinstance(totals, dict) else {}

    # topology as it is (the Strata device table's hint reads stages and
    # source); the collector resolves the engine's device set and carries
    # the host RAM at the monitor level — the contract folds both into
    # topology
    topo_src = mon.get("topology")
    topo = dict(topo_src) if isinstance(topo_src, dict) else {}
    topo["engine_devs"] = mon.get("engine_devs")
    topo["ram"] = mon.get("ram")

    devices = [_copy_device_row(row)
               for row in _dict_rows(mon.get("devices"))]

    instance = mon.get("instance")
    instance = dict(instance) if isinstance(instance, dict) else None
    model = mon.get("model")
    model = dict(model) if isinstance(model, dict) else None

    return {"instance": instance, "model": model,
            "source": mon.get("source"),
            "live": live, "slots": slots, "requests": requests,
            "queue": queue, "rates": rates, "totals": totals,
            "recent": _dict_rows(mon.get("recent")),
            "topology": topo, "devices": devices}


def _no_monitor() -> dict:
    """The monitor==null shape: the same keys with a zeroed queue and
    empty/null readings. The kiosk form must not differ between the live
    and the degraded path — only the values do."""
    return {"instance": None, "model": None, "source": None,
            "live": None, "slots": [], "requests": [],
            "queue": {"queued": 0, "max_queue": 0, "admission_rejected": 0,
                      "oldest_queue_s": None, "active": 0,
                      "slots_effective": 0, "waiting": 0, "groups": 0,
                      "occupied_slots": 0, "outside_slots": 0,
                      "queue_timeouts": 0, "client_disconnect_cancels": 0},
            "rates": None, "totals": {}, "recent": [],
            "topology": None, "devices": []}


def _cpu_sort_key(row: dict):
    """Sort key for the processes top: cpu desc, rows without a finite
    cpu_pct sink to the bottom (a null rate must not poison the order)."""
    v = row.get("cpu_pct")
    if isinstance(v, (int, float)) and not isinstance(v, bool) \
            and math.isfinite(v):
        return (0, -v)
    return (1, 0)


def _project_procs(procs) -> dict:
    """The web processes card's source: top-10 rows by cpu (as they are —
    the table renders pid/name/cmd and the three numeric columns) plus the
    total the badge shows. A missing/garbage block projects empty."""
    if not isinstance(procs, dict):
        procs = {}
    rows = sorted(_dict_rows(procs.get("top")), key=_cpu_sort_key)
    return {"top": rows[:10], "total": _count(procs.get("total"))}


def project(snapshot: dict, power_enabled: bool) -> dict:
    """Project a /api/state-shaped snapshot into the kiosk shape.

    ``power_enabled`` is a parameter (the caller passes
    ``config.POWER_ENABLED == "1"``) so the function stays pure; ``build``
    rides the snapshot — the hub and the handler stamp ``config.BUILD``
    onto it. The result is wire-safe: NaN/Inf floats become null
    (``events.finite_json``). The system blocks and the monitor rows ride
    through as the web reads them (the kiosk dashboard and the Strata
    screen are ports of the web cards); only the monitor extras listed
    in the module docstring and the devices' PCIe throughput keys are
    dropped. Missing source blocks never raise: they project to their
    neutral shapes.
    """
    snap = snapshot if isinstance(snapshot, dict) else {}
    strata = snap.get("strata")
    strata = strata if isinstance(strata, dict) else {}
    engine = strata.get("engine")
    monitor = strata.get("monitor")

    blocks = _project_monitor(monitor) if isinstance(monitor, dict) \
        else _no_monitor()

    comfy = snap.get("comfy")
    progress = comfy.get("progress") if isinstance(comfy, dict) else None
    progress = progress if isinstance(progress, dict) else {}

    cpu = snap.get("cpu")
    mem = snap.get("mem")
    disk = snap.get("disk")
    net = snap.get("net")

    out = {
        "ts": snap.get("ts"),
        "build": snap.get("build"),
        "power_enabled": bool(power_enabled),
        "engine": _project_engine(engine if isinstance(engine, dict) else {}),
        "instance": blocks["instance"],
        "model": blocks["model"],
        "source": blocks["source"],
        "live": blocks["live"],
        "slots": blocks["slots"],
        "requests": blocks["requests"],
        "queue": blocks["queue"],
        "rates": blocks["rates"],
        "totals": blocks["totals"],
        "recent": blocks["recent"],
        "topology": blocks["topology"],
        "devices": blocks["devices"],
        # the system blocks ride as they are: the kiosk dashboard is a port
        # of the web dashboard and draws every series the web cards carry
        "cpu": cpu if isinstance(cpu, dict) else {},
        "gpus": _dict_rows(snap.get("gpus")),
        "mem": mem if isinstance(mem, dict) else {},
        "disk": disk if isinstance(disk, dict) else {},
        "net": net if isinstance(net, dict) else {},
        "procs": _project_procs(snap.get("procs")),
        "comfy": {
            "state": progress.get("state"),
            "pct": progress.get("pct"),
            "node_class": progress.get("node_class"),
            "link": progress.get("link"),
        },
    }
    return finite_json(out)
