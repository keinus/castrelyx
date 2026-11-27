import type { Asset } from './types';

type Snapshot<T> = { observedAt: string; data: T };

export type Radio = {
  interface: string;
  ssid?: string;
  bssid?: string;
  channel?: number;
  channelSpec?: string;
  noiseDbm?: number;
  utilizationPct?: number;
  dfs?: string;
};

type Station = {
  interface: string;
  mac: string;
  address?: string;
  addressSource?: 'arp';
  hostname?: string;
  rssiDbm?: number;
  txKbps?: number;
  rxKbps?: number;
  connectedSeconds?: number;
};

type Lease = { mac: string; address: string; hostname?: string; expiresAt?: string };

export type Route = {
  destination: string;
  gateway?: string;
  interface?: string;
  table?: string;
  metric?: string;
  type?: string;
};

export type TopologySections = {
  wireless?: Snapshot<{ radios: Radio[]; stations: Station[] }>;
  dhcp?: Snapshot<{ leases: Lease[] }>;
  routes?: Snapshot<{ routes: Route[]; policyCount: number }>;
  ipv6?: Snapshot<{ mode?: string; addressCount: number; routeCount: number; neighborCount: number;
    addresses?: { interface: string; address: string; scope?: string }[];
    routes?: Route[];
    neighbors?: { interface: string; address: string; mac?: string; state?: string }[] }>;
  forwarding?: Snapshot<{ configuredCount: number; activeCount: number }>;
  connections?: Snapshot<{ natCount: number }>;
  security?: Snapshot<{ routerRecords?: number }>;
};

export type ObservedInterface = { sourceId: string; assetUid: string; name: string; observedAt: string; addresses: string[]; mac?: string };
export type NetworkTopology = { routers: { assetUid: string | null; sourceId?: string; sections: TopologySections }[];
  interfaces?: ObservedInterface[]; unavailable?: string[] };

export type TopologyNode = {
  id: string;
  label: string;
  kind: 'wan' | 'router' | 'wifi' | 'dhcp' | 'tunnel' | 'station' | 'lease' | 'route' | 'asset';
  subtitle?: string;
  observedAt?: string;
  asset?: Asset;
  address?: string;
  mac?: string;
  station?: Station;
  radio?: Radio;
  lease?: Lease;
  route?: Route;
};

type BranchKind = 'wifi' | 'dhcp' | 'tunnel';
export type TopologyBranch = {
  node: TopologyNode & { kind: BranchKind };
  children: TopologyNode[];
};

export const topologySectionLabels: Record<keyof TopologySections, string> = {
  wireless: 'Wi-Fi', dhcp: 'DHCP', routes: 'IPv4 경로', ipv6: 'IPv6',
  forwarding: '포트 포워딩', connections: 'NAT', security: '보안 알림'
};

const compare = new Intl.Collator('ko', { numeric: true, sensitivity: 'base' }).compare;
const macPattern = /^(?:[0-9a-f]{2}:){5}[0-9a-f]{2}$/;
const isTunnel = (name = '') => /^(?:wgs?\d|wgc\d|tun\d|tap\d)/.test(name);
const sortNodes = (a: TopologyNode, b: TopologyNode) => compare(a.label, b.label) || compare(a.id, b.id);

export function topologyFreshness(observedAt?: string, now = Date.now()) {
  const at = Date.parse(observedAt ?? '');
  return !Number.isFinite(at) ? 'missing' : now - at > 180_000 ? 'stale' : 'fresh';
}

function ipv4Number(address = '') {
  const parts = address.split('.');
  if (parts.length !== 4 || parts.some(part => !/^\d{1,3}$/.test(part) || Number(part) > 255)) return null;
  return parts.reduce((value, part) => value * 256 + Number(part), 0);
}

function directNetwork(routes: Route[], routerAddress?: string) {
  const target = ipv4Number(routerAddress);
  if (target === null) return undefined;
  let best: Route | undefined;
  let bestPrefix = 0;
  for (const route of routes) {
    if (route.gateway || route.table !== 'main' || route.type !== 'unicast' || isTunnel(route.interface)) continue;
    const [network, width] = route.destination.split('/');
    const prefix = Number(width);
    const base = ipv4Number(network);
    if (base === null || !Number.isInteger(prefix) || prefix <= bestPrefix || prefix > 31) continue;
    const block = 2 ** (32 - prefix);
    if (Math.floor(base / block) === Math.floor(target / block)) {
      best = route;
      bestPrefix = prefix;
    }
  }
  return best;
}

function radioSubtitle(radio: Radio) {
  const band = radio.channelSpec?.match(/\b\d+(?:\.\d+)?\s*GHz\b/i)?.[0];
  return [band, radio.channel != null ? `채널 ${radio.channel}` : null, radio.interface].filter(Boolean).join(' · ');
}

export function nodeMatches(node: TopologyNode, term: string) {
  return [node.label, node.subtitle, node.address, node.mac, node.radio?.bssid, node.lease?.hostname,
    node.station?.hostname, node.route?.destination, node.route?.gateway, node.asset?.name, node.asset?.location]
    .some(value => value?.toLowerCase().includes(term));
}

export function filterTopology(branches: TopologyBranch[], kind: 'all' | BranchKind, term: string) {
  return branches.flatMap(branch => {
    if (kind !== 'all' && branch.node.kind !== kind) return [];
    if (!term || nodeMatches(branch.node, term)) return [branch];
    const children = branch.children.filter(node => nodeMatches(node, term));
    return children.length ? [{ ...branch, children }] : [];
  });
}

export function searchTopologyAssets(nodes: TopologyNode[], term: string) {
  return term ? nodes.filter(node => nodeMatches(node, term)) : nodes;
}

export function buildTopology(router: Asset | undefined, sections: TopologySections, assets: Asset[]) {
  const routes = sections.routes?.data.routes ?? [];
  const routesAt = sections.routes?.observedAt;
  const gateway = routes.filter(route => ['default', '0.0.0.0/0'].includes(route.destination)
    && route.table === 'main' && route.type === 'unicast' && (route.gateway || route.interface))
    .sort((a, b) => Number(a.metric || 0) - Number(b.metric || 0) || compare(a.interface ?? '', b.interface ?? ''))[0];
  const lan = directNetwork(routes, router?.managementIp);
  const routerNode: TopologyNode | undefined = router && {
    id: 'router', label: router.name, kind: 'router', subtitle: router.managementIp, asset: router, address: router.managementIp
  };
  const wan: TopologyNode | undefined = gateway && {
    id: 'wan', label: 'WAN 기본 경로', kind: 'wan', subtitle: gateway.gateway || gateway.interface,
    address: gateway.gateway, route: gateway, observedAt: routesAt
  };

  const leases = new Map<string, Lease>();
  for (const lease of sections.dhcp?.data.leases ?? []) {
    const mac = lease.mac.toLowerCase();
    if (macPattern.test(mac)) leases.set(mac, lease);
  }
  const stations = new Map<string, Station>();
  for (const station of sections.wireless?.data.stations ?? []) {
    const mac = station.mac.toLowerCase();
    if (!station.interface || !macPattern.test(mac)) continue;
    const previous = stations.get(mac);
    if (!previous || (station.rssiDbm ?? -Infinity) > (previous.rssiDbm ?? -Infinity)) stations.set(mac, station);
  }

  const wirelessAt = sections.wireless?.observedAt;
  const dhcpAt = sections.dhcp?.observedAt;
  const stationIsNewer = !dhcpAt || Date.parse(wirelessAt ?? '') > Date.parse(dhcpAt);
  const radios = new Map((sections.wireless?.data.radios ?? []).filter(radio => radio.interface).map(radio => [radio.interface, radio]));
  for (const station of stations.values()) {
    if (!radios.has(station.interface)) radios.set(station.interface, { interface: station.interface });
  }

  const endpoints = new Map<string, TopologyNode>();
  for (const mac of new Set([...leases.keys(), ...stations.keys()])) {
    const lease = leases.get(mac);
    const station = stations.get(mac);
    const address = (stationIsNewer || station?.addressSource === 'arp' ? station?.address : undefined) || lease?.address || undefined;
    const hostname = (stationIsNewer ? station?.hostname : undefined) || lease?.hostname;
    endpoints.set(mac, {
      id: `device:${mac}`, kind: station ? 'station' : 'lease', label: hostname || address || mac,
      subtitle: hostname ? address || mac : address ? mac : undefined,
      observedAt: station ? wirelessAt : dhcpAt, address, mac, lease, station
    });
  }

  const assetsByAddress = new Map<string, Asset | null>();
  for (const asset of assets) {
    const address = asset.managementIp;
    if (!address || ipv4Number(address) === null || asset.assetUid === router?.assetUid) continue;
    assetsByAddress.set(address, assetsByAddress.has(address) ? null : asset);
  }
  const deviceAddressCounts = new Map<string, number>();
  for (const { address } of endpoints.values()) {
    if (address) deviceAddressCounts.set(address, (deviceAddressCounts.get(address) ?? 0) + 1);
  }
  const joinedAssets = new Set<string>();
  const byRadio = new Map<string, TopologyNode[]>();
  const leaseOnly: TopologyNode[] = [];
  for (const device of endpoints.values()) {
    const address = device.address;
    const asset = address && deviceAddressCounts.get(address) === 1 ? assetsByAddress.get(address) : undefined;
    if (asset) {
      device.asset = asset;
      device.label = asset.name;
      device.subtitle = address;
      joinedAssets.add(asset.assetUid);
    }
    if (device.station) {
      const iface = device.station.interface;
      device.radio = radios.get(iface);
      const members = byRadio.get(iface) ?? [];
      members.push(device);
      byRadio.set(iface, members);
    } else {
      leaseOnly.push(device);
    }
  }

  const branches: TopologyBranch[] = [...radios.values()]
    .sort((a, b) => compare(a.interface, b.interface))
    .map(radio => ({
      node: {
        id: `wifi:${radio.interface}`, label: radio.ssid || radio.interface, kind: 'wifi',
        subtitle: radioSubtitle(radio), radio, observedAt: wirelessAt
      },
      children: (byRadio.get(radio.interface) ?? []).sort(sortNodes)
    }));
  if (sections.dhcp || lan) {
    branches.push({
      node: { id: 'dhcp', kind: 'dhcp', label: 'LAN · DHCP', subtitle: lan?.destination, route: lan, observedAt: dhcpAt },
      children: leaseOnly.sort(sortNodes)
    });
  }

  const tunnelRoutes = new Map<string, TopologyNode>();
  for (const route of routes) {
    if (!isTunnel(route.interface) || route.type !== 'unicast' || route === gateway) continue;
    const id = `tunnel:${route.interface}:${route.destination}:${route.table}:${route.gateway ?? ''}`;
    tunnelRoutes.set(id, { id, kind: 'route', label: route.destination, subtitle: route.interface, route, observedAt: routesAt });
  }
  if (tunnelRoutes.size) {
    const interfaces = [...new Set([...tunnelRoutes.values()].map(node => node.subtitle))].join(' · ');
    branches.push({
      node: { id: 'tunnels', kind: 'tunnel', label: '터널 경로', subtitle: interfaces, observedAt: routesAt },
      children: [...tunnelRoutes.values()].sort(sortNodes)
    });
  }

  const unlinked = assets.filter(asset => asset.assetUid !== router?.assetUid && !joinedAssets.has(asset.assetUid))
    .map<TopologyNode>(asset => ({
      id: `asset:${asset.assetUid}`, kind: 'asset', label: asset.name,
      subtitle: asset.managementIp, address: asset.managementIp, asset
    })).sort(sortNodes);

  return {
    router: routerNode, wan, branches, unlinked,
    stationCount: sections.wireless ? stations.size : undefined,
    radioCount: sections.wireless ? radios.size : undefined,
    leaseCount: sections.dhcp ? leases.size : undefined,
    leaseOnlyCount: sections.dhcp ? leaseOnly.length : undefined
  };
}
