import { expect, it } from 'vitest';
import { inferLogicalStructure, composeLogicalMap } from './logicalStructure';
import { buildLogicalGraph, type Communication, type LogicalTopology } from './logicalTopology';
import type { NetworkTopology, ObservedInterface, Route, TopologySections } from './networkTopology';
import { buildTopology } from './networkTopology';

const now = Date.parse('2026-11-21T03:00:00Z');
const observedAt = new Date(now - 1000).toISOString();
const snapshot = <T,>(data: T) => ({ observedAt, data });
const routes = (...rows: Route[]) => snapshot({ policyCount: 0, routes: rows });
const router = (assetUid: string, sections: TopologySections) => ({ assetUid, sections });
const flow = (sourceIp: string, destinationIp: string): Communication =>
  ({ sourceIp, destinationIp, startMs: now - 300, endMs: now, protocol: 'tcp' });

function graph(routers: NetworkTopology['routers'], records: Communication[] = [], query = '', interfaces: ObservedInterface[] = []) {
  const structure = inferLogicalStructure({ routers, interfaces }, [], now);
  const data: LogicalTopology = { source: 'combined', fromMs: now - 600000, untilMs: now, limited: false, records };
  const traffic = buildLogicalGraph(data, [], query, false, structure);
  return composeLogicalMap(structure, traffic, query);
}

it('draws collected prefixes, multiple next hops and routed destinations without any traffic', () => {
  const map = graph([router('alpha', { routes: routes(
    { destination: '198.51.100.32/27', interface: 'fabric.77' },
    { destination: 'default', gateway: '198.51.100.33', interface: 'fabric.77' },
    { destination: 'default', gateway: '192.0.2.1', interface: 'uplink-b', table: '43' },
    { destination: '172.20.0.0/16', gateway: '198.51.100.33', interface: 'fabric.77' },
    { destination: '203.0.113.0/28', type: 'blackhole', interface: 'fabric.77' }
  ) })], []);
  expect(map.relations.filter(r => r.kind === 'nextHop')).toHaveLength(2);
  expect(map.relations.find(r => r.kind === 'nextHop' && r.b.address === '198.51.100.33')?.a.label).toBe('198.51.100.32/27');
  expect(map.relations.find(r => r.kind === 'routed')).toMatchObject({ a: { address: '198.51.100.33' }, b: { label: '172.20.0.0/16' } });
  expect(map.relations.find(r => r.kind === 'direct')).toMatchObject({ a: { id: 'asset:alpha' }, b: { label: '198.51.100.32/27' } });
  expect(map.nodes.some(n => n.label.startsWith('203.0.113'))).toBe(false);
  expect(map.links).toHaveLength(0);
});

it('keeps a point-to-point host route distinct from a shared subnet', () => {
  const map = graph([router('r', { routes: routes({ destination: '10.0.0.7', interface: 'ppp7' },
    { destination: '192.0.2.0/31', interface: 'peer' }) })], [flow('10.0.0.7', '192.0.2.1')]);
  expect(map.relations.find(r => r.kind === 'hostRoute')?.b.id).toBe(map.links[0].directions[0].from.id);
  expect(map.nodes.filter(n => n.kind === 'subnet').map(n => n.label)).toEqual(['192.0.2.0/31']);
  expect(map.relations.find(r => r.kind === 'member')?.b.address).toBe('192.0.2.1');
});

it('uses agent-reported masks with no router or registry, keeps multi-homed hosts, and never promotes a host to gateway', () => {
  const adapters: ObservedInterface[] = [
    { sourceId: 'a', assetUid: 'host-a', name: 'front', observedAt: new Date(now - 48 * 60_000).toISOString(), addresses: ['10.20.1.9/22'] },
    { sourceId: 'a', assetUid: 'host-a', name: 'back', observedAt, addresses: ['2001:db8:4::1/60'] },
    { sourceId: 'b', assetUid: 'host-b', name: 'other', observedAt, addresses: ['10.20.3.17/22'] }
  ];
  const map = graph([], [flow('10.20.1.9', '10.20.3.17')], '', adapters);
  expect(map.relations.filter(r => r.kind === 'assigned')).toHaveLength(3);
  expect(map.nodes.filter(n => n.label === '10.20.0.0/22')).toHaveLength(1);
  expect(map.links[0].directions[0]).toMatchObject({ from: { id: 'asset:host-a' }, to: { id: 'asset:host-b' } });
  expect(map.nodes.filter(n => n.kind === 'router' || n.kind === 'gateway')).toEqual([]);
  expect(map.nodes.find(n => n.label === '2001:db8:4::/60')).toBeDefined();
});

it('names an unregistered reporter from its actual source and joins a next hop to another router only with address evidence', () => {
  const map = graph([{ assetUid: null, sourceId: 'edge-A', sections: { routes: routes(
    { destination: 'default', gateway: '10.7.0.2', interface: 'p2p' }) } },
    { assetUid: null, sourceId: 'edge-B', sections: { routes: routes({ destination: '10.7.0.2', type: 'local', interface: 'port1' },
      { destination: '10.8.0.0/17', interface: 'transit' }) } }]);
  expect(map.relations.find(r => r.kind === 'nextHop')).toMatchObject({ a: { label: 'edge-A' }, b: { label: 'edge-B', kind: 'router' } });
  expect(map.nodes.filter(n => n.kind === 'router')).toHaveLength(2);
});

it('assigns a public address using the most specific collected prefix and never invents a subnet from peers', () => {
  const entry = router('alpha', { routes: routes(
    { destination: '198.51.100.0/24', interface: 'trunk' }, { destination: '198.51.100.32/27', interface: 'blue' }
  ) });
  const record = flow('198.51.100.42', '10.9.0.3');
  const map = graph([entry], [record]);
  expect(map.relations.filter(r => r.kind === 'member')).toMatchObject([{ a: { label: '198.51.100.32/27' }, b: { address: '198.51.100.42' } }]);
  const trafficOnly = graph([], [record]);
  expect(trafficOnly.relations).toEqual([]);
  expect(trafficOnly.nodes.map(n => n.address).sort()).toEqual(['10.9.0.3', '198.51.100.42']);
});

it('preserves separate routing domains and leaves an unscoped peer unassigned when address ranges overlap', () => {
  const entry = (id: string, mac: string) => router(id, { routes: routes({ destination: '10.0.0.0/25', interface: 'blue' }),
    dhcp: snapshot({ leases: [{ address: '10.0.0.3', mac, hostname: id + '-client' }] }) });
  const map = graph([entry('a', '02:00:00:00:00:01'), entry('b', '02:00:00:00:00:02')], [flow('10.0.0.3', '10.2.1.4')]);
  expect(map.nodes.filter(n => n.label === '10.0.0.0/25')).toHaveLength(2);
  expect(map.relations.filter(r => r.kind === 'member').map(r => r.b.label).sort()).toEqual(['a-client', 'b-client']);
  expect(map.links[0].directions[0].from).toMatchObject({ label: '10.0.0.3' });
  expect(map.notes.get(map.links[0].directions[0].from.id)?.join(' ')).toContain('여러');
});

it('uses an IPv6 interface prefix and valid NDP and wireless observations; ignores expired or stale bindings', () => {
  const entry = router('v6', { ipv6: snapshot({ addressCount: 1, routeCount: 0, neighborCount: 2,
    addresses: [{ address: '2001:db8:0:2::1/64', interface: 'mesh' }], routes: [],
    neighbors: [{ address: '2001:db8:0:2::a', mac: '02:00:00:00:00:0a', interface: 'mesh', state: 'STALE' },
      { address: '2001:db8:0:2::b', interface: 'mesh', state: 'FAILED' }] }),
    wireless: snapshot({ radios: [], stations: [{ mac: '02:00:00:00:00:0a', interface: 'radio7' }] }),
    dhcp: snapshot({ leases: [{ address: '10.0.0.2', mac: '02:00:00:00:00:02', expiresAt: observedAt }] }),
    routes: { observedAt: new Date(now - 3600000).toISOString(), data: { policyCount: 0, routes: [{ destination: '10.1.0.0/16', interface: 'old' }] } }
  });
  const map = graph([entry]);
  expect(map.nodes.find(n => n.label === '2001:db8:0:2::/64')).toBeDefined();
  const peer = map.relations.find(r => r.kind === 'neighbor')!.b;
  expect(map.relations.find(r => r.kind === 'wireless')?.b.id).toEqual(peer.id);
  expect(map.nodes.some(n => ['2001:db8:0:2::b', '10.0.0.2', '10.1.0.0/16'].includes(n.label))).toBe(false);
});

it('does not merge same-address flow endpoints reported by different routers in overlapping routing domains', () => {
  const reporters = ['probe-a', 'probe-b'].map(sourceId => ({ assetUid: null, sourceId, sections: {
    routes: routes({ destination: '10.1.0.0/25', interface: 'inside' })
  } }));
  const records = reporters.map(r => ({ ...flow('10.1.0.7', '198.51.100.1'), captureSource: 'connections' as const,
    observer: r.sourceId, destinationLocal: false }));
  const map = graph(reporters, records);
  const endpoints = map.nodes.filter(n => n.address === '10.1.0.7');
  expect(endpoints).toHaveLength(2);
  expect(map.links).toHaveLength(2);
  expect(map.relations.filter(r => r.kind === 'member')).toHaveLength(2);
  for (const endpoint of endpoints) expect(map.relations.filter(r => r.b.id === endpoint.id)).toHaveLength(1);
});

it('keeps IPv6 link-local next hops on separate interfaces and excludes expired DHCP names copied into station records', () => {
  const mac = '02:00:00:00:00:01';
  const map = graph([router('r', {
    ipv6: snapshot({ addressCount: 0, routeCount: 2, neighborCount: 0, routes: ['ppp6', 'port9'].map(name =>
      ({ destination: '::/0', gateway: 'fe80::1', interface: name })) }),
    wireless: snapshot({ radios: [], stations: [{ mac, interface: 'ap', address: '10.0.0.5', hostname: 'expired-name' }] }),
    dhcp: snapshot({ leases: [{ mac, address: '10.0.0.5', expiresAt: observedAt }] })
  })]);
  expect(map.relations.filter(r => r.kind === 'nextHop')).toHaveLength(2);
  expect(map.nodes.filter(n => n.label === 'fe80::1')).toHaveLength(2);
  expect(map.relations.find(r => r.kind === 'wireless')?.b).toMatchObject({ label: mac });
  expect(map.nodes.some(n => n.address === '10.0.0.5')).toBe(false);
});

it('uses an ARP-confirmed Wi-Fi address for one node in both topology views', () => {
  const mac = '02:00:00:00:00:17';
  const ip = '192.0.2.17';
  const sections: TopologySections = {
    routes: routes({ destination: '192.0.2.0/24', interface: 'br0' }),
    wireless: snapshot({ radios: [], stations: [{ interface: 'ap', mac, address: ip, addressSource: 'arp' }] }),
    dhcp: snapshot({ leases: [{ mac, address: ip, expiresAt: observedAt }] })
  };
  const map = graph([router('r', sections)], [flow(ip, '198.51.100.1')]);
  const station = map.relations.find(relation => relation.kind === 'wireless')!.b;
  expect(station).toMatchObject({ address: ip, mac });
  expect(map.links[0].directions[0].from.id).toBe(station.id);
  expect(map.nodes.filter(node => node.address === ip)).toHaveLength(1);
  expect(graph([router('r', sections)], [], mac).nodes.some(node => node.id === station.id)).toBe(true);
  const devices = buildTopology(undefined, sections, []);
  expect(devices.branches.flatMap(branch => branch.children)).toMatchObject([{ address: ip, mac }]);
});
