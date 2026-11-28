import type { Asset } from './types';
import { addressKey, ipv4 } from './ipPrefix';
import type { LogicalStructure } from './logicalStructure';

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
  mac?: string;
  aliases?: string[];
  asset?: Asset;
  subtitle?: string;
  kind: 'device' | 'external' | 'group' | 'wan' | 'router' | 'subnet' | 'interface' | 'gateway';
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
  const kind = { device: '장비', wan: '장비', router: '장비', external: '그룹', group: '그룹',
    subnet: '대역', interface: '인터페이스', gateway: '다음 홉' }[node.kind];
  return [kind, node.label, node.address !== node.label && node.address, node.subtitle].filter(Boolean).join(' ');
}

function loopbackAddress(address: string) {
  return address.startsWith('127.') || address === '::1';
}

function groupAddress(address: string) {
  const value = ipv4(address);
  return address === '255.255.255.255' || /^ff[\da-f]{2}:/i.test(address)
    || (value != null && value >= 0xe0000000 && value < 0xf0000000);
}

export function communicationBytes(record: Communication) {
  if (record.packetBytes != null) return record.packetBytes;
  return record.bytesOut == null && record.bytesBack == null ? null : (record.bytesOut ?? 0) + (record.bytesBack ?? 0);
}

export function buildLogicalGraph(data: LogicalTopology, assets: Asset[], query: string, includeGroups: boolean, structure: LogicalStructure) {
  const byAddress = new Map<string, Asset | null>();
  for (const asset of assets) {
    if (!asset.managementIp) continue;
    const address = addressKey(asset.managementIp);
    const previous = byAddress.get(address);
    byAddress.set(address, previous !== undefined && previous?.assetUid !== asset.assetUid ? null : asset);
  }
  const external: LogicalNode = { id: 'external', label: '외부 네트워크', kind: 'external' };
  const group: LogicalNode = { id: 'group', label: '멀티캐스트·브로드캐스트', kind: 'group' };
  const nodesById = new Map<string, LogicalNode>();
  const localIps = new Set<string>();
  const remoteIps = new Set<string>();
  const routerAddresses = new Map<string, Asset | null>();
  function identifyRouter(address: string, router: Asset) {
    const key = addressKey(address);
    const previous = routerAddresses.has(key) ? routerAddresses.get(key) : byAddress.get(key);
    routerAddresses.set(key, previous === undefined || previous?.assetUid === router.assetUid ? router : null);
  }
  for (const record of data.records) {
    if (record.sourceLocal === true) localIps.add(addressKey(record.sourceIp));
    if (record.destinationLocal === true) localIps.add(addressKey(record.destinationIp));
    if (record.sourceLocal === false) remoteIps.add(addressKey(record.sourceIp));
    if (record.destinationLocal === false) remoteIps.add(addressKey(record.destinationIp));
    if (record.captureSource !== 'connections' || !record.routerSource && !record.routerDestination) continue;
    const router = byAddress.get(addressKey(record.observer ?? ''));
    if (!router) continue;
    if (record.routerSource && !loopbackAddress(addressKey(record.sourceIp))) identifyRouter(record.sourceIp, router);
    if (record.routerDestination && !loopbackAddress(addressKey(record.destinationIp))) identifyRouter(record.destinationIp, router);
  }

  function endpoint(record: Communication, origin: boolean, scope?: string): LogicalNode {
    const address = addressKey(origin ? record.sourceIp : record.destinationIp);
    if (groupAddress(address) || structure.isBroadcast(address, scope)) return group;
    const located = structure.resolve(address, scope);
    const shared = scope ? structure.resolve(address).ambiguous : located.ambiguous;
    const asset = located.ambiguous || shared ? undefined : byAddress.get(address) ?? routerAddresses.get(address) ?? undefined;
    if (record.captureSource === 'connections' && (loopbackAddress(address) || (origin ? record.routerSource : record.routerDestination))) {
      const observer = addressKey(record.observer ?? '');
      const reporter = structure.observers.get(observer);
      if (reporter) return reporter.node;
      const router = byAddress.get(observer) ?? undefined;
      if (router) return { id: `asset:${router.assetUid}`, label: router.name, address: router.managementIp, asset: router, kind: 'device' };
    }
    if (located.node) return located.node;
    if (asset) return { id: `asset:${asset.assetUid}`, label: asset.name, address: asset.managementIp ?? address, asset, kind: 'device' };
    if (!origin && data.source === 'asus' && record.routerInput) {
      const observer = record.observer ?? '';
      const reporter = structure.observers.get(addressKey(observer));
      if (reporter) return reporter.node;
      const router = byAddress.get(addressKey(observer)) ?? undefined;
      const isWan = structure.defaultInterfaces.get(observer)?.has(record.interface ?? '');
      return { id: router ? `asset:${router.assetUid}` : `wan:${observer || address}`,
        label: router?.name ?? (isWan ? 'ASUS WAN' : 'ASUS 방화벽 입력'), address: router?.managementIp ?? address,
        asset: router, kind: 'wan' };
    }
    if (!located.candidates.length && !located.ambiguous && !localIps.has(address) && remoteIps.has(address)) return external;
    return { id: scope && (located.ambiguous || shared) ? 'device:' + JSON.stringify([scope, address]) : 'device:' + address,
      label: address, address, kind: 'device' };
  }

  const connections = new Map<string, Omit<LogicalEdge, 'protocols'>>();
  const endpoints = new Map<string, { node: LogicalNode; address: string; router?: string }>();
  let groupRecords = 0;
  for (const record of data.records) {
    const observer = addressKey(record.observer ?? '');
    const scope = record.captureSource === 'connections' || data.source === 'asus'
      ? structure.observers.get(observer)?.uid ?? byAddress.get(observer)?.assetUid : undefined;
    const from = endpoint(record, true, scope);
    const to = endpoint(record, false, scope);
    if (from.kind === 'group' || to.kind === 'group') {
      groupRecords++;
      if (!includeGroups) continue;
    }
    if (query && ![from.label, to.label, from.mac, to.mac, ...(from.aliases ?? []), ...(to.aliases ?? []), record.sourceIp, record.destinationIp, record.originalDestinationIp, record.protocol,
      record.sourcePort?.toString(), record.destinationPort?.toString()].some(value => value?.toLowerCase().includes(query))) continue;
    const id = JSON.stringify([from.id, to.id]);
    for (const [node, ip] of [[from, record.sourceIp], [to, record.destinationIp]] as const) {
      const address = addressKey(ip);
      endpoints.set(JSON.stringify([node.id, address, scope]), { node, address, router: scope });
    }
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
  return { nodes: [...nodesById.values()], edges, links: [...links.values()], groupRecords, endpoints: [...endpoints.values()] };
}

export function endpointLabel(address: string, port: number | null | undefined, protocol: string) {
  if (port == null || protocol !== 'tcp' && protocol !== 'udp' && protocol !== 'sctp') return address;
  return address.includes(':') ? `[${address}]:${port}` : `${address}:${port}`;
}
