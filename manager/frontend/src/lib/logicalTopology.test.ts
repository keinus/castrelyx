import { expect, it } from 'vitest';
import { buildLogicalGraph, type Communication, type LogicalTopology } from './logicalTopology';
import { logicalNodeTraffic, trafficDiameter, minTrafficDiameter, maxTrafficDiameter } from './logicalTraffic';
import type { NetworkTopology } from './networkTopology';
import { inferLogicalStructure } from './logicalStructure';
import type { Asset } from './types';

const untilMs = Date.parse('2026-11-14T12:00:00Z');
const observedAt = new Date(untilMs - 5000).toISOString();
const router: Asset = { id: 1, assetUid: 'router', name: 'ASUS TUF-AX5400', assetType: 'ROUTER',
  managementIp: '192.168.50.1', status: 'ACTIVE' };
const clientMac = '02:00:00:00:00:10';
const ipv4 = '192.168.50.10';
const ipv6 = 'fd00::10';
const external = '198.51.100.8';
const inventory: NetworkTopology = { routers: [{ assetUid: router.assetUid, sections: {
  dhcp: { observedAt, data: { leases: [{ mac: clientMac, address: ipv4, hostname: 'Workstation' }] } },
  wireless: { observedAt, data: { radios: [], stations: [{ mac: clientMac, address: ipv6, interface: 'eth6' }] } },
  routes: { observedAt, data: { routes: [{ destination: '192.168.50.0/24', table: 'main', interface: 'br0', type: 'unicast' }], policyCount: 0 } }
} }] };

function row(sourceIp: string, destinationIp: string, captureSource: Communication['captureSource'] = 'zeek'): Communication {
  return { startMs: untilMs - 1000, endMs: untilMs, sourceIp, destinationIp, captureSource,
    protocol: 'tcp', sourcePort: 40000, destinationPort: 443,
    sourceLocal: sourceIp === external ? false : undefined, destinationLocal: destinationIp === external ? false : undefined };
}

function graphFor(records: Communication[], assets = [router], topology = inventory, query = '') {
  const data: LogicalTopology = { source: 'combined', fromMs: untilMs - 600000, untilMs, limited: false, records };
  return buildLogicalGraph(data, assets, query, false, inferLogicalStructure(topology, assets, untilMs));
}

it('uses the registered asset for both observed addresses of one device and keeps direction records on one link', () => {
  const workstation: Asset = { id: 2, assetUid: 'pc', name: 'Registered PC', assetType: 'WINDOWS_HOST',
    managementIp: ipv4, status: 'ACTIVE' };
  const outgoing = row(ipv6, external);
  const observed = { ...row(ipv4, external, 'connections'), observations: 8 };
  const incoming = row(external, ipv6);
  const graph = graphFor([incoming, observed, outgoing], [router, workstation], inventory, 'registered pc');

  expect(graph.nodes.map(node => node.id).sort()).toEqual(['asset:pc', 'external']);
  expect(graph.links).toHaveLength(1);
  expect(graph.links[0].directions).toMatchObject([
    { from: { id: 'asset:pc' }, to: { id: 'external' }, zeekCount: 1, asusCount: 1, records: [observed, outgoing] },
    { from: { id: 'external' }, to: { id: 'asset:pc' }, zeekCount: 1, asusCount: 0, records: [incoming] }
  ]);
  expect(graphFor([incoming]).links[0].id).toBe(graphFor([outgoing]).links[0].id);
});

it('uses only recent inventory and keeps the router self-link as one direction', () => {
  const stale: NetworkTopology = { routers: inventory.routers.map(entry => ({ ...entry,
    sections: { dhcp: { ...entry.sections.dhcp!, observedAt: new Date(untilMs - 610000).toISOString() } }
  })) };
  const self = { ...row('::1', '127.0.0.1', 'connections'), observer: router.managementIp };
  const graph = graphFor([row(ipv4, external), self], [router], stale);

  expect(graph.nodes.find(node => node.address === ipv4)?.label).toBe(ipv4);
  const loop = graph.links.find(link => link.a.id === link.b.id);
  expect(loop?.directions).toMatchObject([{ from: { id: 'asset:router' }, asusCount: 1 }]);
});

it('sums Zeek IP bytes from each device’s perspective regardless of connection direction', () => {
  const graph = graphFor([
    { ...row(ipv4, external), bytesOut: 300, bytesBack: 600 },
    { ...row(external, ipv6), bytesOut: 90, bytesBack: 15 },
    row(ipv4, external, 'connections'),
    { ...row(ipv4, ipv6), bytesOut: 20, bytesBack: 5 }
  ]);
  const client = graph.nodes.find(node => node.address === ipv4)!;
  const totals = logicalNodeTraffic(graph.edges);

  expect(totals.get(client.id)).toEqual({ tx: 340, rx: 715 });
  expect(totals.get('external')).toEqual({ tx: 690, rx: 315 });
});

it('keeps missing, measured zero and ASUS-only byte totals distinct', () => {
  const graph = graphFor([
    { ...row(ipv4, external), bytesOut: 0 },
    { ...row('192.168.50.2', external, 'connections'), packetBytes: 100 }
  ]);
  const totals = logicalNodeTraffic(graph.edges);
  const client = graph.nodes.find(node => node.address === ipv4)!;

  expect(totals.get(client.id)).toEqual({ tx: 0, rx: null });
  expect(totals.get('device:192.168.50.2')).toBeUndefined();
  expect(totals.get('external')).toEqual({ tx: null, rx: 0 });
});

it('bounds logarithmic traffic diameters and grows them with measured bytes', () => {
  expect(trafficDiameter()).toBe(minTrafficDiameter);
  expect(trafficDiameter({ tx: 0, rx: null })).toBe(minTrafficDiameter);
  expect(trafficDiameter({ tx: 1024, rx: 2048 })).toBeGreaterThan(minTrafficDiameter);
  expect(trafficDiameter({ tx: 1 << 20, rx: null })).toBeGreaterThan(trafficDiameter({ tx: 1024, rx: 2048 }));
  expect(trafficDiameter({ tx: 2 ** 36, rx: 2 ** 36 })).toBe(maxTrafficDiameter);
});
