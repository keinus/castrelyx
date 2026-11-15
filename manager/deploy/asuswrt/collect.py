import argparse
import ipaddress
import json
import os
import re
import subprocess
import sys
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


SETTINGS = Path("/etc/castrelyx/asuswrt-telemetry")
SAMPLE_COMMAND = (
    "grep '^cpu ' /proc/stat && sleep 1 && grep '^cpu ' /proc/stat "
    "&& cat /proc/meminfo /proc/net/dev"
)


@dataclass(frozen=True)
class Sample:
    cpu_percent: float
    memory_total: int
    memory_available: int
    rx_bytes: int
    tx_bytes: int


def parse_sample(output: str, interface: str) -> Sample:
    cpu = []
    memory = {}
    counters = None
    for line in output.splitlines():
        if line.startswith("cpu "):
            # User and nice already include guest and guest_nice.
            cpu.append([int(value) for value in line.split()[1:9]])
        name, _, data = line.partition(":")
        if name.startswith("Mem") or name in {"Buffers", "Cached", "SReclaimable", "Shmem"}:
            value, unit = data.split()
            if unit != "kB":
                raise ValueError(f"unexpected memory unit for {name}")
            memory[name] = int(value) * 1024
        if name.strip() == interface and data:
            fields = data.split()
            if len(fields) != 16:
                raise ValueError(f"invalid counters for {interface}")
            counters = int(fields[0]), int(fields[8])

    if len(cpu) != 2 or any(len(row) != 8 for row in cpu):
        raise ValueError("expected two sets of CPU counters")
    elapsed = sum(cpu[1]) - sum(cpu[0])
    idle = (cpu[1][3] + cpu[1][4]) - (cpu[0][3] + cpu[0][4])
    if elapsed <= 0 or not 0 <= idle <= elapsed:
        raise ValueError("CPU counters reset or did not advance")

    total = memory.get("MemTotal", 0)
    available = memory.get("MemAvailable")
    if available is None and "MemFree" in memory:
        available = sum(memory.get(key, 0) for key in ("MemFree", "Buffers", "Cached", "SReclaimable"))
        available = max(0, min(total, available - memory.get("Shmem", 0)))
    if total <= 0 or available is None or not 0 <= available <= total:
        raise ValueError("invalid memory totals")
    if counters is None or min(counters) < 0:
        raise ValueError(f"missing or invalid counters for {interface}")

    return Sample(100 * (elapsed - idle) / elapsed, total, available, *counters)


def metric_rows(sample: Sample, host: str, interface: str, at: datetime) -> list[dict]:
    observed_at = at.astimezone(timezone.utc).strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]
    readings = (
        ("host.cpu.usage_percent", sample.cpu_percent, "percent", {}),
        ("memory.usage", 100 * (sample.memory_total - sample.memory_available) / sample.memory_total, "percent", {}),
        ("host.memory.total_bytes", sample.memory_total, "bytes", {}),
        ("host.memory.available_bytes", sample.memory_available, "bytes", {}),
        ("host.network.rx_bytes", sample.rx_bytes, "bytes", {"interface": interface, "direction": "ingress"}),
        ("host.network.tx_bytes", sample.tx_bytes, "bytes", {"interface": interface, "direction": "egress"}),
    )
    return [
        {
            "observed_at": observed_at,
            "asset_uid": host,
            "source_type": "ASUSWRT",
            "source_id": host,
            "metric_name": name,
            "metric_value": value,
            "unit": unit,
            "labels_json": json.dumps({"collector": "asuswrt-ssh", **labels}, separators=(",", ":")),
        }
        for name, value, unit, labels in readings
    ]


def read_router(host: str, port: int, user: str, *, key: str = "id_ed25519",
                command: str = SAMPLE_COMMAND, timeout: int = 12) -> str:
    result = subprocess.run(
        ["/usr/bin/ssh", "-F", "/dev/null", "-T", "-p", str(port),
         "-o", "BatchMode=yes", "-o", "IdentitiesOnly=yes", "-o", "ConnectTimeout=5",
         "-o", "StrictHostKeyChecking=yes", "-o", f"UserKnownHostsFile={SETTINGS / 'known_hosts'}",
         "-o", "HostKeyAlgorithms=ssh-ed25519", "-o", "ClearAllForwardings=yes",
         "-i", str(SETTINGS / key), f"{user}@{host}", command],
        stdout=subprocess.PIPE, encoding="utf-8", errors="replace", check=True, timeout=timeout,
    )
    return result.stdout


def clickhouse_table(table: str) -> str:
    database = os.environ.get("CLICKHOUSE_DB", "castrelyx")
    if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", database):
        raise ValueError("invalid ClickHouse database name")
    return f"{database}.{table}"


def clickhouse_query(sql: str, body: bytes = b"") -> bytes:
    request = Request(
        "http://127.0.0.1:8123/?" + urlencode({"query": sql}),
        data=body,
        headers={
            "Content-Type": "application/x-ndjson",
            "X-ClickHouse-User": os.environ["CLICKHOUSE_USER"],
            "X-ClickHouse-Key": os.environ["CLICKHOUSE_PASSWORD"],
        },
    )
    with urlopen(request, timeout=8) as response:
        return response.read()


def write_clickhouse(rows: list[dict], table: str = "manager_metric_samples") -> None:
    body = "\n".join(json.dumps(row, separators=(",", ":")) for row in rows).encode()
    clickhouse_query(f"INSERT INTO {clickhouse_table(table)} FORMAT JSONEachRow", body)


def main() -> int:
    parser = argparse.ArgumentParser(description="Collect ASUSWRT CPU, memory and WAN counters")
    parser.add_argument("--check", action="store_true", help="read and validate without storing metrics")
    args = parser.parse_args()
    try:
        host = str(ipaddress.IPv4Address(os.environ["ROUTER_HOST"]))
        port = int(os.environ["ROUTER_PORT"])
        user = os.environ["ROUTER_USER"]
        interface = os.environ["WAN_INTERFACE"]
        if not re.fullmatch(r"[A-Za-z0-9_.-]+", user) or not re.fullmatch(r"[A-Za-z0-9_.-]+", interface):
            raise ValueError("invalid router user or WAN interface")
        sample = parse_sample(read_router(host, port, user), interface)
        rows = metric_rows(sample, host, interface, datetime.now(timezone.utc))
        if not args.check:
            write_clickhouse(rows)
        memory_percent = 100 * (sample.memory_total - sample.memory_available) / sample.memory_total
        print(f"{'Checked' if args.check else 'Stored'} {len(rows)} metrics for {host}: "
              f"CPU {sample.cpu_percent:.1f}%, memory {memory_percent:.1f}%, "
              f"{interface} RX {sample.rx_bytes} B, TX {sample.tx_bytes} B")
    except HTTPError as error:
        print(f"ClickHouse rejected the sample (HTTP {error.code})", file=sys.stderr)
        return 1
    except subprocess.CalledProcessError as error:
        print(f"Router SSH sampling failed (exit {error.returncode})", file=sys.stderr)
        return 1
    except subprocess.TimeoutExpired:
        print("Router SSH sampling timed out", file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError) as error:
        print(f"ASUSWRT sampling failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
