import type { Asset } from './types';
import type { NetworkTopology } from './networkTopology';

export type LogicalSource = 'combined' | 'zeek' | 'asus';

export type Communication = {
  startMs: number;
  endMs: number;
  sourceIp: string;
  destinationIp: string;
  sourcePort?: number | null;
  destinationPort?: number | null;
  sourceLocal?: boolean | null;
  destinationLocal?: boolean | null;
  protocol: string;
  state?: string;
  bytesOut?: number | null;
  bytesBack?: number | null;
  packetBytes?: number | null;
  observer?: string;
  interface?: string;
  routerInput?: boolean;
  captureSource?: 'zeek' | 'connections';
  observations?: number;
  nat?: string;
  originalDestinationIp?: string;
  originalDestinationPort?: number | null;
  routerSource?: boolean | null;
  routerDestination?: boolean | null;
};

export type LogicalTopology = {
  source: LogicalSource;
  fromMs: number;
  untilMs: number;
  limited: boolean;
  records: Communication[];
  asusCoverage?: { samples: number; firstMs?: number | null; lastMs?: number | null } | null;
};

export type LogicalNode = {
  id: string;
  label: string;
  address?: string;
  asset?: Asset;
  kind: 'device' | 'external' | 'group' | 'wan';
};

export type LogicalEdge = {
  id: string;
  from: LogicalNode;
  to: LogicalNode;
  records: Communication[];
  protocols: string[];
  bytes: number | null;
  zeekCount: number;
  asusCount: number;
};

/** A single drawn link retains one record list and count per observed direction. */
export type LogicalLink = {
  id: string;
  a: LogicalNode;
  b: LogicalNode;
  directions: LogicalEdge[];
};

const names = new Intl.Collator('ko-KR', { numeric: true, sensitivity: 'base' });
const number = new Intl.NumberFormat('ko-KR');

export function edgeCountLabel(edge: LogicalEdge, source: LogicalSource) {
  if (source === 'asus') return `${number.format(edge.records.length)}건`;
  const zeek = `Z ${number.format(edge.zeekCount)}`;
  return source === 'zeek' ? zeek : `${zeek} · A ${number.format(edge.asusCount)}`;
}

export function edgeAccessLabel(edge: LogicalEdge, source: LogicalSource) {
  const zeek = `Zeek ${number.format(edge.zeekCount)}건`;
  const counts = source === 'asus' ? `차단 ${number.format(edge.records.length)}건`
    : source === 'zeek' ? zeek : `${zeek}, ASUS Connections ${number.format(edge.asusCount)}건`;
  return `${edge.from.label}에서 ${edge.to.label} 방향, ${counts}`;
}

export function linkAccessLabel(link: LogicalLink, source: LogicalSource) {
  return link.directions.map(direction => edgeAccessLabel(direction, source)).join(' / ');
}

export function nodeAccessLabel(node: LogicalNode) {
  const kind = node.kind === 'device' || node.kind === 'wan' ? '장비' : '그룹';
  return `${kind} ${node.label}${node.address && node.address !== node.label ? ` ${node.address}` : ''}`;
}

function addressKey(address: string) {
  address = address.trim();
  if (!address.includes(':')) return address;
  try {
    const canonical = new URL(`http://[${address}]/`).hostname.slice(1, -1);
    const mapped = /^::ffff:([\da-f]{1,4}):([\da-f]{1,4})$/.exec(canonical);
    if (!mapped) return canonical;
    return mapped.slice(1).flatMap(value => {
      const part = parseInt(value, 16);
      return [part >> 8, part & 255];
    }).join('.');
  } catch {
    return address.toLowerCase();
  }
}

function ipv4(address: string) {
  const parts = address.split('.');
  if (parts.length !== 4 || parts.some(part => !/^\d{1,3}$/.test(part) || Number(part) > 255)) return undefined;
  return parts.reduce((value, part) => value * 256 + Number(part), 0);
}

function loopbackAddress(address: string) {
  return address.startsWith('127.') || address === '::1';
}

function localAddress(address: string) {
  return loopbackAddress(address) || /^(?:10\.|192\.168\.|169\.254\.|172\.(?:1[6-9]|2\d|3[01])\.|f[cd][\da-f]{2}:|fe[89ab][\da-f]:)/i.test(address);
}

function groupAddress(address: string, broadcasts: Set<number>) {
  const value = ipv4(address);
  return address === '255.255.255.255' || /^ff[\da-f]{2}:/i.test(address)
    || (value != null && (value >= 0xe0000000 && value < 0xf0000000 || broadcasts.has(value)));
}

export function logicalBroadcasts(subnets: string[], broadcasts: string[]) {
  const result = new Set<number>();
  for (const broadcast of broadcasts) {
    const value = ipv4(broadcast.split('/')[0]);
    if (value != null) result.add(value);
  }
  for (const subnet of subnets) {
    const [network, prefix] = subnet.split('/');
    const address = ipv4(network);
    const bits = Number(prefix);
    if (address == null || !Number.isInteger(bits) || bits < 1 || bits > 30) continue;
    const size = 2 ** (32 - bits);
    result.add(Math.floor(address / size) * size + size - 1);
  }
  return result;
}

export function communicationBytes(record: Communication) {
  if (record.packetBytes != null) return record.packetBytes;
  return record.bytesOut == null && record.bytesBack == null ? null : (record.bytesOut ?? 0) + (record.bytesBack ?? 0);
}

function inventoryByAddress(inventory: NetworkTopology | null | undefined, assets: ReadonlyMap<string, Asset | null>, untilMs: number) {
  const byAddress = new Map<string, string | null>();
  const devices = new Map<string, { addresses: Set<string>; label?: string; address?: string; seen: number }>();
  const earliest = untilMs - 600_000;
  for (const { sections } of inventory?.routers ?? []) {
    const dhcpAt = Date.parse(sections.dhcp?.observedAt ?? '');
    const wirelessAt = Date.parse(sections.wireless?.observedAt ?? '');
    const leases = dhcpAt >= earliest ? sections.dhcp!.data.leases.filter(lease => !lease.expiresAt || Date.parse(lease.expiresAt) >= untilMs) : [];
    const stations = wirelessAt >= earliest ? sections.wireless!.data.stations : [];
    for (const { mac, address, hostname, seen } of [
      ...leases.map(lease => ({ ...lease, seen: dhcpAt })),
      ...stations.map(station => ({ ...station, seen: wirelessAt }))
    ]) {
      const id = mac.trim().toLowerCase();
      if (!/^(?:[a-f\d]{2}:){5}[a-f\d]{2}$/.test(id) || id === '00:00:00:00:00:00' || !address?.trim()) continue;
      const ip = addressKey(address);
      const previous = byAddress.get(ip);
      byAddress.set(ip, previous === undefined || previous === id ? id : null);
      const device = devices.get(id) ?? { addresses: new Set<string>(), seen: 0 };
      device.addresses.add(ip);
      if (seen >= device.seen) {
        if (hostname?.trim() && hostname.trim() !== '*') device.label = hostname.trim();
        if (!device.address || !ip.includes(':') || device.address.includes(':')) device.address = ip;
        device.seen = seen;
      }
      devices.set(id, device);
    }
  }
  const nodes = new Map<string, LogicalNode>();
  for (const [mac, device] of devices) {
    const registered = new Map<string, Asset>();
    for (const address of device.addresses) {
      const asset = assets.get(address);
      if (asset && byAddress.get(address) === mac) registered.set(asset.assetUid, asset);
    }
    if (registered.size > 1 || [...device.addresses].some(address => assets.get(address) === null)) continue;
    const asset = registered.values().next().value;
    const address = asset?.managementIp ?? device.address;
    nodes.set(mac, { id: asset ? `asset:${asset.assetUid}` : `device-mac:${mac}`, label: asset?.name ?? device.label ?? address ?? mac,
      address, asset, kind: 'device' });
  }
  return new Map([...byAddress].flatMap(([address, id]) => {
    const node = id && nodes.get(id);
    return node ? [[address, node] as const] : [];
  }));
}

export function buildLogicalGraph(data: LogicalTopology, assets: Asset[], broadcasts: Set<number>,
  wanInterfaces: ReadonlyMap<string, Set<string>>, query: string, includeGroups: boolean, inventory?: NetworkTopology | null) {
  const byAddress = new Map<string, Asset | null>();
  for (const asset of assets) {
    if (!asset.managementIp) continue;
    const address = addressKey(asset.managementIp);
    const previous = byAddress.get(address);
    byAddress.set(address, previous !== undefined && previous?.assetUid !== asset.assetUid ? null : asset);
  }
  const observedDevices = inventoryByAddress(inventory, byAddress, data.untilMs);

  const external: LogicalNode = { id: 'external', label: '외부 네트워크', kind: 'external' };
  const group: LogicalNode = { id: 'group', label: '멀티캐스트·브로드캐스트', kind: 'group' };
  const nodesById = new Map<string, LogicalNode>();
  const localIps = new Set<string>();
  const routerAddresses = new Map<string, Asset | null>();
  function identifyRouter(address: string, router: Asset) {
    const key = addressKey(address);
    const previous = routerAddresses.has(key) ? routerAddresses.get(key) : byAddress.get(key);
    routerAddresses.set(key, previous === undefined || previous?.assetUid === router.assetUid ? router : null);
  }
  for (const record of data.records) {
    if (record.sourceLocal === true) localIps.add(addressKey(record.sourceIp));
    if (record.destinationLocal === true) localIps.add(addressKey(record.destinationIp));
    if (record.captureSource !== 'connections' || !record.routerSource && !record.routerDestination) continue;
    const router = byAddress.get(addressKey(record.observer ?? ''));
    if (!router) continue;
    if (record.routerSource && !loopbackAddress(addressKey(record.sourceIp))) identifyRouter(record.sourceIp, router);
    if (record.routerDestination && !loopbackAddress(addressKey(record.destinationIp))) identifyRouter(record.destinationIp, router);
  }

  function endpoint(record: Communication, origin: boolean): LogicalNode {
    const address = addressKey(origin ? record.sourceIp : record.destinationIp);
    if (groupAddress(address, broadcasts)) return group;
    const asset = byAddress.get(address) ?? routerAddresses.get(address) ?? undefined;
    if (record.captureSource === 'connections' && (loopbackAddress(address) || (origin ? record.routerSource : record.routerDestination))) {
      const router = byAddress.get(addressKey(record.observer ?? '')) ?? undefined;
      if (router) return { id: `asset:${router.assetUid}`, label: router.name, address: router.managementIp, asset: router, kind: 'device' };
    }
    if (asset) return { id: `asset:${asset.assetUid}`, label: asset.name, address: asset.managementIp ?? address, asset, kind: 'device' };
    const observed = observedDevices.get(address);
    if (observed) return observed;
    if (localIps.has(address) || localAddress(address)) return { id: `device:${address}`, label: address, address, kind: 'device' };
    if (!origin && data.source === 'asus' && record.routerInput) {
      const observer = record.observer ?? '';
      const router = byAddress.get(addressKey(observer)) ?? undefined;
      const isWan = wanInterfaces.get(observer)?.has(record.interface ?? '');
      return { id: router ? `asset:${router.assetUid}` : `wan:${observer || address}`,
        label: router?.name ?? (isWan ? 'ASUS WAN' : 'ASUS 방화벽 입력'), address: router?.managementIp ?? address,
        asset: router, kind: 'wan' };
    }
    return external;
  }

  const connections = new Map<string, Omit<LogicalEdge, 'protocols'>>();
  let groupRecords = 0;
  for (const record of data.records) {
    const from = endpoint(record, true);
    const to = endpoint(record, false);
    if (from.kind === 'group' || to.kind === 'group') {
      groupRecords++;
      if (!includeGroups) continue;
    }
    if (query && ![from.label, to.label, record.sourceIp, record.destinationIp, record.originalDestinationIp, record.protocol,
      record.sourcePort?.toString(), record.destinationPort?.toString()].some(value => value?.toLowerCase().includes(query))) continue;
    const id = JSON.stringify([from.id, to.id]);
    if (!nodesById.has(from.id)) nodesById.set(from.id, from);
    if (!nodesById.has(to.id)) nodesById.set(to.id, to);
    const edge = connections.get(id) ?? { id, from: nodesById.get(from.id)!, to: nodesById.get(to.id)!, records: [], bytes: null, zeekCount: 0, asusCount: 0 };
    edge.records.push(record);
    if (record.captureSource === 'connections') edge.asusCount++;
    else if (data.source !== 'asus') edge.zeekCount++;
    const bytes = communicationBytes(record);
    if (bytes != null) edge.bytes = (edge.bytes ?? 0) + bytes;
    connections.set(id, edge);
  }

  const edges: LogicalEdge[] = [...connections.values()].map(edge => ({
    ...edge, protocols: [...new Set(edge.records.map(record => record.protocol).filter(Boolean))].sort()
  }));
  edges.sort((left, right) => right.records.length - left.records.length || names.compare(left.id, right.id));
  const links = new Map<string, LogicalLink>();
  for (const edge of edges) {
    const [a, b] = edge.from.id <= edge.to.id ? [edge.from, edge.to] : [edge.to, edge.from];
    const id = `link:${JSON.stringify([a.id, b.id])}`;
    const link = links.get(id) ?? { id, a, b, directions: [] };
    link.directions.push(edge);
    links.set(id, link);
  }
  for (const link of links.values()) link.directions.sort((left, right) => Number(right.from.id === link.a.id) - Number(left.from.id === link.a.id));
  return { nodes: [...nodesById.values()], edges, links: [...links.values()], groupRecords };
}

export function endpointLabel(address: string, port: number | null | undefined, protocol: string) {
  if (port == null || protocol !== 'tcp' && protocol !== 'udp' && protocol !== 'sctp') return address;
  return address.includes(':') ? `[${address}]:${port}` : `${address}:${port}`;
}
