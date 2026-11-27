import argparse
import hashlib
import ipaddress
import json
import os
import re
import shlex
import subprocess
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone, tzinfo
from pathlib import Path
from urllib.error import HTTPError
from zoneinfo import ZoneInfo

from collect import clickhouse_query, clickhouse_table, read_router, write_clickhouse


MAC = r"(?:[\da-fA-F]{2}:){5}[\da-fA-F]{2}"
SECTION_START = re.compile(r"@@ ([a-z][a-z_0-9]*)")
SECTION_END = re.compile(r"@@exit (\d+)")
SECURITY_LINE = re.compile(
    r"^[A-Za-z]{3} ([A-Za-z]{3})\s+(\d{1,2}) (\d{2}:\d{2}:\d{2}) (\d{4})\s+\[([^\]]+)]\s*(.*)$"
)
MONTHS = {name: number for number, name in enumerate(
    "Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split(), 1
)}


def parse_sections(text: str) -> dict[str, tuple[int, str]]:
    sections = {}
    name = None
    lines = []
    for line in text.splitlines():
        start = SECTION_START.fullmatch(line)
        end = SECTION_END.fullmatch(line)
        if start:
            if name is not None or start[1] in sections:
                raise ValueError("Incomplete or duplicate router section")
            name = start[1]
            lines = []
        elif end and name is not None:
            sections[name] = (int(end[1]), "\n".join(lines).strip("\n"))
            name = None
        elif name is not None:
            lines.append(line)
    if name is not None or not sections:
        raise ValueError("Incomplete router output")
    return sections


def utc_stamp(at: datetime) -> str:
    return at.astimezone(timezone.utc).strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]


def utc_iso(at: datetime) -> str:
    return at.astimezone(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def parse_leases(text: str) -> list[dict]:
    leases = []
    for line in text.splitlines():
        fields = line.split()
        if len(fields) < 4 or not fields[0].isdigit() or not re.fullmatch(MAC, fields[1]):
            continue
        expiry, mac, address, hostname = fields[:4]
        try:
            expiration = utc_iso(datetime.fromtimestamp(int(expiry), timezone.utc)) if int(expiry) else None
        except (ValueError, OverflowError, OSError):
            expiration = None
        leases.append(dict(mac=mac.lower(), address=address, hostname="" if hostname == "*" else hostname,
                           expiresAt=expiration))
    return leases


def link_arp_addresses(text: str, router: str) -> dict[str, str]:
    rows = set()
    for line in text.splitlines():
        fields = line.split()
        if len(fields) != 6:
            continue
        ip, hardware, flags, mac, _, interface = fields
        try:
            address = ipaddress.IPv4Address(ip)
            complete = hardware == "0x1" and int(flags, 16) & 2
        except ValueError:
            continue
        if (not complete or not re.fullmatch(MAC, mac) or int(mac[:2], 16) & 1
                or mac == "00:00:00:00:00:00" or address.is_unspecified or address.is_multicast
                or address.is_loopback or address.is_link_local or ip == "255.255.255.255"):
            continue
        rows.add((ip, mac.lower(), interface))
    router_rows = [(mac, interface) for ip, mac, interface in rows if ip == router]
    if len(router_rows) != 1:
        return {}

    router_mac, lan = router_rows[0]
    by_ip = defaultdict(set)
    by_mac = defaultdict(set)
    for ip, mac, interface in rows:
        if interface == lan and ip != router and mac != router_mac:
            by_ip[ip].add(mac)
            by_mac[mac].add(ip)
    result = {}
    for mac, addresses in by_mac.items():
        if len(addresses) == 1:
            ip = next(iter(addresses))
            if len(by_ip[ip]) == 1:
                result[mac] = ip
    return result


def match(text: str, expression: str) -> str:
    result = re.search(expression, text, re.MULTILINE | re.IGNORECASE)
    return result[1].strip() if result else ""


def number(text: str, expression: str) -> int | None:
    value = match(text, expression)
    return int(value) if value else None


def parse_wireless(text: str, leases: list[dict], arp_by_mac: dict[str, str] | None = None) -> dict:
    arp_by_mac = arp_by_mac or {}
    lease_by_mac = {lease["mac"]: lease for lease in leases}
    leased_addresses = {lease["address"] for lease in leases}
    radios = []
    stations = []
    for radio in re.split(r"(?m)^RADIO ", text)[1:]:
        interface, _, body = radio.partition("\n")
        blocks = re.split(r"(?m)^STATION ", body)
        status = blocks[0]
        ssid = match(status, r'^SSID:\s*"(.*)"\s*$')
        bssid = match(status, rf"^BSSID:\s*({MAC})")
        if not bssid and not status.strip():
            continue
        radios.append(dict(
            interface=interface.strip(), ssid=ssid, bssid=bssid,
            channel=number(status, r"\bChannel:\s*(\d+)"),
            noiseDbm=number(status, r"\bnoise:\s*(-?\d+)"),
            utilizationPct=number(status, r"QBSS Channel Utilization:.*?\((\d+)\s*%"),
            channelSpec=match(status, r"^\s*Chanspec:[ \t]*(.+)$"),
            dfs=match(status, r"^\s*DFS status:[ \t]*(.+)$"),
            raw=status.strip(),
        ))
        for block in blocks[1:]:
            mac, _, details = block.partition("\n")
            mac = mac.strip().lower()
            if not re.fullmatch(MAC, mac):
                continue
            lease = lease_by_mac.get(mac, {})
            address = lease.get("address", "")
            arp_address = arp_by_mac.get(mac, "")
            from_arp = not address and bool(arp_address) and arp_address not in leased_addresses
            rssi = number(details, r"^(-?\d+)[ \t]*$")
            if rssi is None:
                rssi = number(details, r"smoothed rssi:\s*(-?\d+)")
            station = dict(
                interface=interface.strip(), ssid=ssid, mac=mac,
                hostname=lease.get("hostname", ""), address=arp_address if from_arp else address,
                rssiDbm=rssi, state=match(details, r"^\s*state:[ \t]*(.+)$"),
                txKbps=number(details, r"rate of last tx pkt:\s*(\d+)"),
                rxKbps=number(details, r"rate of last rx pkt:\s*(\d+)"),
                connectedSeconds=number(details, r"in network\s+(\d+)\s+seconds"),
                raw=details.strip(),
            )
            if from_arp:
                station["addressSource"] = "arp"
            stations.append(station)
    return dict(radios=radios, stations=stations)


def token_after(tokens: list[str], key: str) -> str:
    if key in tokens:
        index = tokens.index(key) + 1
        if index < len(tokens):
            return tokens[index]
    return ""


def parse_routes(text: str) -> list[dict]:
    routes = []
    kinds = {"local", "broadcast", "unicast", "unreachable", "prohibit", "blackhole", "throw", "multicast", "anycast"}
    for line in text.splitlines():
        fields = line.split()
        if not fields:
            continue
        kind = fields.pop(0) if fields[0] in kinds else "unicast"
        if fields:
            routes.append(dict(destination=fields[0], gateway=token_after(fields, "via"),
                               interface=token_after(fields, "dev"), table=token_after(fields, "table") or "main",
                               metric=token_after(fields, "metric"), type=kind, raw=line.strip()))
    return routes


def parse_ipv6(mode: str, addresses: str, routes: str, neighbors: str) -> dict:
    interface = ""
    assigned = []
    for line in addresses.splitlines():
        link = re.match(r"^\d+:\s+([^:]+):", line)
        if link:
            interface = link[1].split("@", 1)[0]
        fields = line.split()
        if len(fields) > 1 and fields[0] == "inet6":
            assigned.append(dict(interface=interface, address=fields[1], scope=token_after(fields, "scope")))
    nearby = []
    for line in neighbors.splitlines():
        fields = line.split()
        if fields:
            nearby.append(dict(address=fields[0], interface=token_after(fields, "dev"),
                               mac=token_after(fields, "lladdr"), state=fields[-1]))
    return dict(mode=mode.strip(), addresses=assigned, routes=parse_routes(routes), neighbors=nearby)


def parse_forwarding(enabled: str, config: str, active: str) -> dict:
    configured = []
    for entry in config.split("<"):
        fields = entry.split(">")
        if len(fields) >= 5:
            name, external, target, port, proto = fields[:5]
            configured.append(dict(name=name, externalPort=external, destination=target,
                                   internalPort=port, protocol=proto, source=fields[5] if len(fields) > 5 else ""))
    rules = []
    for line in active.splitlines():
        fields = shlex.split(line)
        action = token_after(fields, "-j")
        chain = token_after(fields, "-A")
        if action not in {"DNAT", "REDIRECT", "NETMAP"} or not chain:
            continue
        rules.append(dict(chain=chain, protocol=token_after(fields, "-p"), source=token_after(fields, "-s"),
                          externalPort=token_after(fields, "--dport") or token_after(fields, "--dports"),
                          destination=token_after(fields, "--to-destination") or token_after(fields, "--to"),
                          internalPort=token_after(fields, "--to-ports"), action=action))
    return dict(enabled=enabled.strip() == "1", configured=configured, active=rules)


def endpoint(address: str, port: str | None) -> str:
    if not port:
        return address
    return f"[{address}]:{port}" if ":" in address else f"{address}:{port}"


def connection_port(fields: dict, key: str) -> int | None:
    value = fields.get(key, "")
    if not value.isascii() or not value.isdecimal() or len(value) > 5:
        return None
    port = int(value)
    return port if port <= 65535 else None


def parse_connections(text: str, history: list[dict] | None = None, wan_address: str = "") -> list[dict]:
    rows = []
    for line in text.splitlines():
        header, *tuples = line.split(" src=")
        fields = header.split()
        family = fields[0] if fields and fields[0] in {"ipv4", "ipv6"} else "ipv4"
        if fields and fields[0] == family:
            fields = fields[2:]
        if len(tuples) != 2 or len(fields) < 3 or not fields[2].isdigit():
            continue
        original, reply = (dict(re.findall(r"\b(src|dst|sport|dport|type|code|id|zone)=([^\s]+)", "src=" + item)) for item in tuples)
        if not {"src", "dst"} <= original.keys() or not {"src", "dst"} <= reply.keys():
            continue
        source = endpoint(original["src"], original.get("sport"))
        destination = endpoint(original["dst"], original.get("dport"))
        translated_source = endpoint(reply["dst"], reply.get("dport"))
        translated_destination = endpoint(reply["src"], reply.get("sport"))
        source_nat = source != translated_source
        destination_nat = destination != translated_destination
        nat = "/".join(name for name, active in (("SNAT", source_nat), ("DNAT", destination_nat)) if active)
        state = fields[3] if len(fields) > 3 else ""
        if "[UNREPLIED]" in line:
            state = "UNREPLIED"
        protocol = fields[0]
        if history is not None:
            identity = json.dumps((family, protocol, original, reply), sort_keys=True, separators=(",", ":"))
            destination_half = reply if destination_nat else original
            destination_key, port_key = ("src", "sport") if destination_nat else ("dst", "dport")
            history.append(dict(id=hashlib.sha256(identity.encode()).hexdigest(), protocol=protocol, state=state, nat=nat,
                                sourceIp=original["src"], sourcePort=connection_port(original, "sport"),
                                destinationIp=destination_half[destination_key], destinationPort=connection_port(destination_half, port_key),
                                routerSource=bool(wan_address and original["src"] == wan_address),
                                routerDestination=bool(wan_address and not destination_nat and original["dst"] == wan_address),
                                originalDestinationIp=original["dst"], originalDestinationPort=connection_port(original, "dport")))
        rows.append(dict(family=family, protocol=protocol, source=source, destination=destination,
                         translatedSource=translated_source if source_nat else "",
                         translatedDestination=translated_destination if destination_nat else "",
                         nat=nat, state=state, timeoutSeconds=int(fields[2])))
    return rows


def connection_snapshot(connections: list[dict], host: str, observed: datetime) -> dict:
    observations = {row["id"]: row for row in connections}
    return dict(source_id=host, observed_at=utc_stamp(observed),
                payload=json.dumps(list(observations.values()), separators=(",", ":")))


def wan_address(routes: list[dict]) -> str:
    main = [route for route in routes if route["table"] == "main" and route["type"] == "unicast"]
    default = next((route for route in main if route["destination"] == "default" and route["interface"]), None)
    if default is None:
        return ""
    address = token_after(default["raw"].split(), "src")
    if address:
        return address
    for route in main:
        if route["interface"] == default["interface"] and "scope link" in route["raw"]:
            address = token_after(route["raw"].split(), "src")
            if address:
                return address
    return ""


def security_rows(text: str, host: str, observed: datetime, zone: tzinfo) -> list[dict]:
    occurrences = Counter()
    rows = []
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        occurrences[line] += 1
        event_id = hashlib.sha256(f"{line}\0{occurrences[line]}".encode()).hexdigest()
        parts = SECURITY_LINE.fullmatch(line)
        event_at = None
        level = ""
        message = line
        if parts:
            month, day, time, year, level, message = parts.groups()
            try:
                hour, minute, second = map(int, time.split(":"))
                event_at = utc_stamp(datetime(int(year), MONTHS[month], int(day), hour, minute, second, tzinfo=zone))
            except (ValueError, KeyError):
                message = line
        rows.append(dict(source_id=host, event_id=event_id, event_at=event_at,
                         observed_at=utc_stamp(observed), level=level, message=message))
    return rows


def inventory_data(sections: dict, connection_history: list[dict] | None = None, *,
                   router: str = "", arp: str = "", observed: datetime | None = None) -> dict:
    data = {}

    def value(key):
        return sections.get(key, (1, ""))[1]

    def available(*keys):
        return all(sections.get(key, (1, ""))[0] == 0 for key in keys)

    leases = parse_leases(value("dhcp"))
    if available("dhcp"):
        data["dhcp"] = {"leases": leases}
    if available("wireless"):
        at = utc_iso(observed or datetime.now(timezone.utc))
        active_leases = [lease for lease in leases if not lease["expiresAt"] or lease["expiresAt"] > at]
        wireless = parse_wireless(value("wireless"), active_leases, link_arp_addresses(arp, router))
        if wireless["radios"]:
            data["wireless"] = wireless
    if available("ipv6_mode", "ipv6_addresses", "ipv6_routes", "ipv6_neighbors"):
        data["ipv6"] = parse_ipv6(*(value(key) for key in ("ipv6_mode", "ipv6_addresses", "ipv6_routes", "ipv6_neighbors")))
    if available("routes", "route_rules"):
        data["routes"] = {"routes": parse_routes(value("routes")), "rules": value("route_rules").splitlines()}
    if available("forwarding_enabled", "forwarding_config", "forwarding_active"):
        data["forwarding"] = parse_forwarding(*(value(key) for key in ("forwarding_enabled", "forwarding_config", "forwarding_active")))
    if available("connections"):
        address = wan_address(data.get("routes", {}).get("routes", [])) if connection_history is not None else ""
        connections = parse_connections(value("connections"), connection_history, address)
        if connections or not value("connections").strip():
            data["connections"] = {"connections": connections}
    return data


def archive_security(rows: list[dict], host: str) -> int:
    if not rows:
        return 0
    table = clickhouse_table("manager_asuswrt_security")
    ids = ",".join("'" + row["event_id"] + "'" for row in rows)
    known = set(clickhouse_query(
        f"SELECT event_id FROM {table} WHERE source_id = '{host}' AND event_id IN ({ids}) FORMAT TSVRaw"
    ).decode().splitlines())
    new = [row for row in rows if row["event_id"] not in known]
    if new:
        write_clickhouse(new, "manager_asuswrt_security")
    return len(new)


def main() -> int:
    parser = argparse.ArgumentParser(description="Collect the ASUSWRT network inventory and security history")
    parser.add_argument("--check", action="store_true", help="validate without storing any data")
    args = parser.parse_args()
    try:
        host = str(ipaddress.IPv4Address(os.environ["ROUTER_HOST"]))
        port = int(os.environ["ROUTER_PORT"])
        user = os.environ["ROUTER_USER"]
        if not re.fullmatch(r"[A-Za-z0-9_.-]+", user):
            raise ValueError("invalid router user")
        zone = ZoneInfo(os.environ.get("ROUTER_TIMEZONE", "Asia/Seoul"))
        text = read_router(host, port, user, key="inventory_ed25519", command="asuswrt-inventory", timeout=22)
        observed = datetime.now(timezone.utc)
        sections = parse_sections(text)
        connection_history = []
        try:
            arp = Path("/proc/net/arp").read_text(encoding="ascii")
        except OSError:
            arp = ""
        data = inventory_data(sections, connection_history, router=host, arp=arp, observed=observed)
        security_available = sections.get("security", (1, ""))[0] == 0
        alerts = security_rows(sections["security"][1], host, observed, zone) if security_available else []
        added = 0
        if not args.check:
            if security_available:
                added = archive_security(alerts, host)
                data["security"] = {"routerRecords": len(alerts)}
            if data:
                write_clickhouse([
                    dict(source_id=host, section=section, observed_at=utc_stamp(observed),
                         payload=json.dumps(payload, separators=(",", ":")))
                    for section, payload in data.items()
                ], "manager_asuswrt_inventory")
            if "connections" in data:
                write_clickhouse([connection_snapshot(connection_history, host, observed)],
                                 "manager_asuswrt_connection_snapshots")
        elif security_available:
            data["security"] = {}
        print(f"ASUSWRT inventory {host}: {', '.join(data)}, router security records {len(alerts)}, new {added}")
        if len(data) != 7:
            print("ASUSWRT inventory is incomplete", file=sys.stderr)
            return 1
    except HTTPError as error:
        print(f"ClickHouse rejected the ASUSWRT inventory (HTTP {error.code})", file=sys.stderr)
        return 1
    except (OSError, KeyError, ValueError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
        print(f"ASUSWRT inventory failed: {type(error).__name__}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
