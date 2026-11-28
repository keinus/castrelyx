import type { Point } from './logicalLayout';
import type { NetworkZone, StructureRelation } from './logicalStructure';
import type { LogicalNode } from './logicalTopology';

export type Zone = NetworkZone | 'observed';
export type Box = Point & { width: number; height: number };
export type Lane = {
  id: string; zone: Zone; owner?: string; iface?: string; head?: LogicalNode;
  members: LogicalNode[]; rows: LogicalNode[][]; prefix?: LogicalNode; compact?: boolean; x: number; y: number; width: number;
};
export type Panel = Box & { zone: Zone; lanes: Lane[]; count: number };
export const zoneNames: Record<Zone, string> = { wan: 'WAN', lan: '내부 LAN', wifi: '무선 접속', vpn: 'VPN', observed: '소속 미확인' };
const collator = new Intl.Collator('ko', { numeric: true, sensitivity: 'base' });
const compare = (a: LogicalNode, b: LogicalNode) => collator.compare(a.label, b.label) || collator.compare(a.id, b.id);
export const isDevice = (n: LogicalNode) => n.kind === 'device' || n.kind === 'router' || n.kind === 'wan';
const rank: Record<StructureRelation['kind'], number> = {
  wireless: 0, assigned: 2, member: 3, direct: 3, interface: 3, nextHop: 4, routed: 4, hostRoute: 5, neighbor: 6
};
const width = 1460;
const rowHeight = 78;
export const railX = (lane: Lane) => lane.x + (lane.zone === 'vpn' ? 28 : lane.zone === 'wifi' ? 116 : 125);
export const rowRailY = (lane: Lane, i: number) => lane.y + (lane.zone === 'vpn' ? 55 : 9) + i * rowHeight;

/** One position per observed identity. Secondary memberships refer back to that same position. */
export function layoutSchematic(nodes: LogicalNode[], relations: StructureRelation[]) {
  const parents = new Map<string, StructureRelation[]>();
  const sources = new Set<string>();
  for (const relation of relations) {
    sources.add(relation.a.id);
    const group = parents.get(relation.b.id) ?? [];
    group.push(relation);
    parents.set(relation.b.id, group);
  }
  const primary = new Map<string, StructureRelation>();
  function priority(r: StructureRelation) {
    // A router-scoped network anchors a dual-stack host. Its agent-only ranges remain selectable.
    return r.kind === 'member' && parents.get(r.a.id)?.some(p => p.kind === 'direct' && p.a.kind === 'router') ? 1 : rank[r.kind];
  }
  for (const [id, candidates] of parents) {
    const ipv6 = candidates[0].b.address?.includes(':') ?? false;
    primary.set(id, candidates.slice().sort((a, b) => priority(a) - priority(b)
      || Number(a.a.label.includes(':') !== ipv6) - Number(b.a.label.includes(':') !== ipv6) || collator.compare(a.id, b.id))[0]);
  }
  const lanes = new Map<string, Lane>();
  const homes = new Map<string, Lane>();
  const positions = new Map<string, Point>();
  function lane(id: string, zone: Zone, owner?: string, iface?: string, head?: LogicalNode) {
    let entry = lanes.get(id);
    if (!entry) {
      entry = { id, zone, owner, iface, head, members: [], rows: [], x: 0, y: 0, width: 0 };
      lanes.set(id, entry);
    }
    return entry;
  }
  const routingLane = (r: StructureRelation) => lane(JSON.stringify([r.path?.owner ?? r.a.id, r.path?.iface ?? '', r.path?.zone ?? 'lan']),
    r.path?.zone ?? 'lan', r.path?.owner ?? r.a.id, r.path?.iface);
  // Keep an interface on the drawing even when all its routes point at devices in another zone.
  for (const r of relations) if (r.path && (r.path.zone === 'vpn' || r.path.zone === 'wan' || r.kind === 'hostRoute')) routingLane(r);
  function home(node: LogicalNode, visiting = new Set<string>()): Lane {
    const known = homes.get(node.id);
    if (known) return known;
    const r = primary.get(node.id);
    let entry: Lane;
    if (visiting.has(node.id)) return lane('observed', 'observed');
    visiting.add(node.id);
    if (r?.path && (r.path.zone === 'wan' || r.path.zone === 'vpn' || ['hostRoute', 'nextHop', 'routed'].includes(r.kind))) {
      entry = routingLane(r);
    } else if (node.kind === 'interface' || node.kind === 'subnet') {
      entry = lane(node.id, r?.path?.zone ?? 'lan', r?.path?.owner, r?.path?.iface, node);
    } else if (r && r.a.kind !== 'router') {
      entry = home(r.a, visiting);
    } else {
      entry = r?.path ? routingLane(r) : lane('observed', 'observed');
    }
    homes.set(node.id, entry);
    return entry;
  }
  const routers = nodes.filter(n => n.kind === 'router').sort(compare);
  const crossRouted = new Set(relations.filter(r => r.kind === 'hostRoute' && r.path?.zone === 'vpn' && primary.get(r.b.id)?.id !== r.id).map(r => r.b.id));
  for (const node of nodes) {
    if (node.kind === 'router') continue;
    const entry = home(node);
    if (entry.head?.id !== node.id) entry.members.push(node);
  }
  const panels: Panel[] = [];
  const multiRouter = routers.length > 1;
  for (const group of lanes.values()) group.compact = Boolean(group.head && !group.owner && !group.members.length && sources.has(group.head.id));
  function panel(zone: Zone, x: number, y: number, w: number) {
    const groups = [...lanes.values()].filter(l => l.zone === zone)
      .sort((a, b) => Number(a.compact) - Number(b.compact) || collator.compare(a.owner ?? '', b.owner ?? '') || collator.compare(a.iface ?? '', b.iface ?? '') || collator.compare(a.id, b.id));
    if (!groups.length) return y;
    let top = y + 51;
    for (const group of groups) {
      group.x = x; group.y = top; group.width = w;
      if (group.compact && group.head) {
        positions.set(group.head.id, { x: x + 34, y: top + 8 }); top += 32;
        continue;
      }
      const sorted = group.members.sort((a, b) => Number(Boolean(b.asset)) - Number(Boolean(a.asset))
        || Number(crossRouted.has(a.id)) - Number(crossRouted.has(b.id)) || compare(a, b));
      if (zone === 'wan') {
        const left = sorted.filter(n => primary.get(n.id)?.kind !== 'routed');
        const right = sorted.filter(n => primary.get(n.id)?.kind === 'routed');
        left.forEach((n, i) => positions.set(n.id, { x: x + 88, y: top + 12 + i * 73 }));
        right.forEach((n, i) => positions.set(n.id, { x: x + w - 85, y: top + 12 + i * 73 }));
        top += Math.max(left.length, right.length, 1) * 73 + 9;
        continue;
      }
      const hasHead = zone !== 'observed';
      const start = hasHead ? railX(group) + 9 : x + 15;
      const space = x + w - 18 - start;
      const cols = Math.max(1, Math.floor(space / (zone === 'vpn' ? 92 : zone === 'wifi' ? 105 : 102)));
      if (zone === 'vpn') {
        group.prefix = sorted.find(n => n.kind === 'subnet' && primary.get(n.id)?.kind === 'direct');
        if (group.prefix) positions.set(group.prefix.id, { x: x + w * .54, y: top + 3 });
      }
      const groupsOfMembers = hasHead && zone === 'lan'
        ? [sorted.filter(n => n.asset), sorted.filter(n => !n.asset)] : [sorted.filter(n => n !== group.prefix)];
      for (const members of groupsOfMembers) for (let i = 0; i < members.length; i += cols) group.rows.push(members.slice(i, i + cols));
      if (group.head) positions.set(group.head.id, { x: x + 78, y: top + 20 });
      group.rows.forEach((row, index) => row.forEach((n, col) => {
        const slots = zone === 'lan' && row.every(item => item.asset) ? row.length
          : zone === 'wifi' && group.rows.length === 1 ? Math.min(cols, Math.max(3, row.length)) : cols;
        positions.set(n.id, { x: start + (col + .5) * space / slots, y: rowRailY(group, index) + 27 });
      }));
      top += Math.max(1, group.rows.length) * rowHeight + (zone === 'vpn' ? 52 : 8);
    }
    const height = top - y + 4;
    panels.push({ zone, x, y, width: w, height, lanes: groups, count: groups.reduce((n, g) => n + g.members.filter(isDevice).length, 0) });
    return y + height;
  }
  const wanBottom = panel('wan', 12, 12, 326);
  const hasLeft = routers.length > 0 || lanes.size > 0 && [...lanes.values()].some(l => l.zone === 'wan');
  const lanLeft = hasLeft ? 367 : 12;
  const lanBottom = panel('lan', lanLeft, 12, width - lanLeft - 12);
  const routerTop = wanBottom + 57;
  routers.forEach((n, i) => positions.set(n.id, { x: 169, y: routerTop + i * 88 }));
  const divide = Math.max(lanBottom, routers.length ? routerTop + (routers.length - 1) * 88 + 54 : wanBottom);
  const lowerY = divide + 32;
  const wifi = [...lanes.values()].some(l => l.zone === 'wifi'), vpn = [...lanes.values()].some(l => l.zone === 'vpn');
  const wifiBottom = panel('wifi', 12, lowerY, vpn ? 798 : width - 24);
  const vpnX = wifi ? 836 : 12;
  const vpnBottom = panel('vpn', vpnX, lowerY, width - vpnX - 12);
  const bottom = Math.max(divide, wifi ? wifiBottom : 0, vpn ? vpnBottom : 0);
  const observedBottom = panel('observed', 12, bottom + 24, width - 24);
  const height = (panels.some(p => p.zone === 'observed') ? observedBottom : bottom) + 15;
  return { positions, panels, homes, primary, parents, routers, multiRouter, divide, bounds: { x: 0, y: 0, width, height } };
}

export type Schematic = ReturnType<typeof layoutSchematic>;
export function ancestorRelations(model: Schematic, ids: string[]) {
  const found = new Set<string>(), seen = new Set(ids);
  for (const id of seen) for (const r of model.parents.get(id) ?? []) {
    found.add(r.id); seen.add(r.a.id);
  }
  return found;
}
