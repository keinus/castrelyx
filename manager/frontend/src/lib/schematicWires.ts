import type { Point } from './logicalLayout';
import { railX, rowRailY, type Lane, type Schematic, type Zone } from './logicalSchematic';
import type { StructureRelation } from './logicalStructure';
import type { LogicalLink } from './logicalTopology';

export function elbow(points: Point[]) {
  const path = [`M${points[0].x},${points[0].y}`];
  for (let i = 1; i < points.length - 1; i++) {
    const a = points[i - 1], b = points[i], c = points[i + 1];
    const incoming = Math.hypot(a.x - b.x, a.y - b.y), outgoing = Math.hypot(c.x - b.x, c.y - b.y);
    if (!incoming || !outgoing) continue;
    const r = Math.min(7, incoming / 2, outgoing / 2);
    path.push(`L${b.x + (a.x - b.x) * r / incoming},${b.y + (a.y - b.y) * r / incoming} Q${b.x},${b.y} ${b.x + (c.x - b.x) * r / outgoing},${b.y + (c.y - b.y) * r / outgoing}`);
  }
  const end = points[points.length - 1];
  return path.join(' ') + ` L${end.x},${end.y}`;
}

const p = (x: number, y: number): Point => ({ x, y });

export function feedPath(router: Point, lane: Lane, head: Point) {
  const above = lane.zone === 'wan', right = lane.zone === 'lan' || lane.zone === 'vpn';
  const start = p(router.x + (right ? 28 : -28), router.y + (lane.zone === 'vpn' ? 8 : 0));
  const gutter = lane.x + 13;
  if (lane.zone === 'vpn') {
    const middle = lane.y - 62;
    return elbow([start, p(start.x + 38, start.y), p(start.x + 38, middle), p(gutter, middle), p(gutter, head.y), p(head.x - 19, head.y)]);
  }
  return elbow([start, p(gutter, start.y), p(gutter, head.y), p(head.x - (above ? 16 : 19), head.y)]);
}

export function structureWire(r: StructureRelation, model: Schematic, lanesByPath: Map<string, Lane>) {
  const a = model.positions.get(r.a.id), b = model.positions.get(r.b.id);
  if (!a || !b) return;
  const home = model.homes.get(r.b.id);
  const pathLane = r.path && lanesByPath.get(JSON.stringify([r.path.owner, r.path.iface, r.path.zone]));
  const isPrimary = model.primary.get(r.b.id)?.id === r.id;
  const zone: Zone = r.path?.zone ?? model.homes.get(r.a.id)?.zone ?? home?.zone ?? 'lan';
  let d: string, caption: Point | undefined;
  if (home && home.prefix?.id === r.b.id && pathLane === home) {
    const y = home.y + 20;
    d = elbow([p(home.x + 94, y), p(b.x - 56, y), p(b.x - 56, b.y), p(b.x - 17, b.y)]);
  } else if (home && home.zone !== 'wan' && isPrimary && (r.a.id === home.head?.id || pathLane === home && r.a.kind === 'router')) {
    d = elbow([p(b.x, b.y - 27), p(b.x, b.y - 14)]);
  } else if (pathLane?.zone === 'vpn' && pathLane !== home && r.kind === 'hostRoute') {
    const x = pathLane.x + pathLane.width - 10, railY = rowRailY(pathLane, 0);
    d = elbow([p(railX(pathLane), railY), p(x, railY), p(x, b.y), p(b.x + 21, b.y)]);
    caption = p(x - 4, model.divide + 15);
  } else if (r.a.kind === 'router' && home && (home.head?.id === r.b.id || home.zone === 'wan')) {
    d = feedPath(a, home, b);
  } else if (r.kind === 'routed' || r.kind === 'nextHop') {
    if (Math.abs(a.x - b.x) < 5) {
      const bend = Math.min(a.x, b.x) - 61;
      d = elbow([p(a.x - 16, a.y), p(bend, a.y), p(bend, b.y), p(b.x - 17, b.y)]);
    } else {
      const middle = (a.x + b.x) / 2;
      d = elbow([p(a.x + 18, a.y), p(middle, a.y), p(middle, b.y), p(b.x - 18, b.y)]);
    }
  } else {
    const gutter = (home?.x ?? Math.min(a.x, b.x)) + 12;
    d = elbow([p(a.x - 17, a.y), p(gutter, a.y), p(gutter, b.y - 25), p(b.x, b.y - 25), p(b.x, b.y - 14)]);
  }
  return { d, caption, zone, secondary: !isPrimary && r.b.kind !== 'router' };
}

export function trafficWire(link: LogicalLink, points: ReadonlyMap<string, Point>, model: Schematic) {
  const edge = link.directions[0];
  const a = points.get(edge.from.id), b = points.get(edge.to.id);
  if (!a || !b) return;
  const start = p(a.x - 7, a.y + (edge.from.kind === 'router' ? 58 : 41));
  const end = p(b.x + 7, b.y + (edge.to.kind === 'router' ? 58 : 41));
  const rowA = start.y + 8, rowB = end.y + 8;
  if (edge.from.id === edge.to.id) {
    return { d: elbow([start, p(start.x - 30, start.y), p(start.x - 30, rowA + 8), p(end.x + 25, rowA + 8), p(end.x + 25, end.y), end]), label: p(a.x, rowA + 8) };
  }
  if (Math.abs(a.y - b.y) < 2) return { d: elbow([start, p(start.x, rowA), p(end.x, rowB), end]), label: p((a.x + b.x) / 2, rowA) };
  const laneA = model.homes.get(edge.from.id), laneB = model.homes.get(edge.to.id);
  const gutter = (lane: Lane | undefined, node: Point) => lane ? lane.x + lane.width - 7 : node.x + 76;
  const x1 = gutter(laneA, a), x2 = gutter(laneB, b);
  const between = model.divide + 21;
  const route = x1 === x2 ? [p(x1, rowA), p(x1, rowB)] : [p(x1, rowA), p(x1, between), p(x2, between), p(x2, rowB)];
  return { d: elbow([start, p(start.x, rowA), ...route, p(end.x, rowB), end]), label: p((x2 + end.x) / 2, rowB) };
}
