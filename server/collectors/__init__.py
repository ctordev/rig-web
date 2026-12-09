"""Metric collector plugins. Each module exposes collect() -> dict.

The registry below is what the events loop calls on every tick.
"""
from . import cpu, gpu, mem, diskio, net, strata

REGISTRY = [cpu, gpu, mem, diskio, net, strata]


def collect_snapshot() -> dict:
    """Collect all collectors into the /api/state payload shape (TASK.md)."""
    cpu_d = cpu.collect()
    gpu_d = gpu.collect()
    mem_d = mem.collect()
    disk_d = diskio.collect()
    net_d = net.collect()
    strata_d = strata.collect()
    return {
        "cpu": {
            "load1": cpu_d["load1"],
            "load5": cpu_d["load5"],
            "load15": cpu_d["load15"],
            "cores_pct": cpu_d["cores_pct"],
            "temp_c": cpu_d.get("temp_c"),
        },
        "gpus": gpu_d["gpus"],
        "mem": {
            "total_gib": mem_d["total_gib"],
            "used_gib": mem_d["used_gib"],
            "avail_gib": mem_d["avail_gib"],
            "swap_used_gib": mem_d["swap_used_gib"],
            "hugepages_mib": mem_d["hugepages_mib"],
        },
        "disk": {
            "read_mib_s": disk_d["read_mib_s"],
            "write_mib_s": disk_d["write_mib_s"],
            "io_pct": disk_d["io_pct"],
            "top": disk_d["top"],
        },
        "net": {
            "rx_mib_s": net_d["rx_mib_s"],
            "tx_mib_s": net_d["tx_mib_s"],
        },
        "strata": strata_d["strata"],
    }
