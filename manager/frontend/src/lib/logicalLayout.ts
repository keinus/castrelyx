import cytoscape from 'cytoscape';
import fcose from 'cytoscape-fcose';
import type { LogicalLink, LogicalNode } from './logicalTopology';
import type { StructureRelation } from './logicalStructure';
import { maxTrafficDiameter } from './logicalTraffic';

cytoscape.use(fcose);

export type Point = { x: number; y: number };
type Box = Point & { width: number; height: number };
type Pair = [string, string];
type LayoutInput = { ids: string[]; pairs: Pair[]; backbone: Pair[]; routers: string[] };

const padding = 148;
const componentGap = maxTrafficDiameter + 86;

export function logicalLayoutKey(nodes: LogicalNode[], links: LogicalLink[], structure: StructureRelation[] = []) {
  const pairs = (edges: { a: LogicalNode; b: LogicalNode }[]) => edges.flatMap(({ a, b }): Pair[] =>
    a.id === b.id ? [] : [a.id < b.id ? [a.id, b.id] : [b.id, a.id]]).sort();
  return JSON.stringify({ ids: nodes.map(node => node.id).sort(), pairs: pairs(links), backbone: pairs(structure),
    routers: nodes.filter(n => n.kind === 'router').map(n => n.id).sort() } satisfies LayoutInput);
}

export function layoutLogicalNodes(key: string) {
  const input: LayoutInput = JSON.parse(key);
  const { ids, pairs } = input;
  if (input.backbone.length || ids.length > 64) return layoutByNeighbors(input);
  const graph = cytoscape({
    headless: true,
    styleEnabled: true,
    elements: [
      ...ids.map(id => ({ data: { id } })),
      ...pairs.map(([source, target], index) => ({ data: { id: `edge:${index}`, source, target } }))
    ],
    style: [{ selector: 'node', style: { width: maxTrafficDiameter + 32, height: maxTrafficDiameter + 52 } }],
    layout: { name: 'preset' }
  });

  try {
    const components = [...graph.elements().components()].sort((a, b) => b.nodes().length - a.nodes().length);
    const parts = components.map(elements => {
      const ordered = [...elements.nodes()].sort((a, b) => b.degree() - a.degree() || a.id().localeCompare(b.id()));
      const hub = ordered[0];
      const radius = Math.max(230, 85 * Math.sqrt(ordered.length));
      // Seed each connected component around its busiest hub, then refine the real links with fCoSE.
      graph.batch(() => {
        hub.position({ x: 0, y: 0 });
        ordered.slice(1).forEach((node, index) => {
          const angle = 2 * Math.PI * index / (ordered.length - 1);
          node.position({ x: radius * Math.cos(angle), y: radius * Math.sin(angle) });
        });
      });
      if (ordered.length > 2) {
        const options: fcose.FcoseLayoutOptions = {
          name: 'fcose', quality: 'proof', randomize: false, animate: false, fit: false,
          idealEdgeLength: 164, nodeRepulsion: 18500, edgeElasticity: .36, gravity: .14, numIter: 1300
        };
        elements.layout(options).run();
      }
      const points = ordered.map(node => ({ id: node.id(), ...node.position() }));
      const left = Math.min(...points.map(point => point.x));
      const top = Math.min(...points.map(point => point.y));
      const width = Math.max(...points.map(point => point.x)) - left;
      const height = Math.max(...points.map(point => point.y)) - top;
      return { points, left, top, width, height, hub: hub.id() };
    });

    const positions = new Map<string, Point>();
    const area = parts.reduce((sum, part) => sum + (part.width + componentGap) * (part.height + componentGap), 0);
    const rowWidth = Math.max(Math.sqrt(area * 1.6), ...parts.map(part => part.width));
    let x = 0;
    let y = 0;
    let rowHeight = 0;
    let width = 0;
    for (const part of parts) {
      if (x && x + part.width > rowWidth) {
        x = 0;
        y += rowHeight + componentGap;
        rowHeight = 0;
      }
      for (const point of part.points) {
        positions.set(point.id, { x: padding + x + point.x - part.left, y: padding + y + point.y - part.top });
      }
      width = Math.max(width, x + part.width);
      x += part.width + componentGap;
      rowHeight = Math.max(rowHeight, part.height);
    }
    return { positions, width: Math.ceil(width + 2 * padding), height: Math.ceil(y + rowHeight + 2 * padding),
      hub: parts[0]?.hub };
  } finally {
    graph.destroy();
  }
}

/** Lay out actual adjacencies by distance from a reporting device in each component. Cross-links stay in the drawing. */
function layoutByNeighbors({ ids, pairs, backbone, routers }: LayoutInput) {
  const adjacent = new Map(ids.map(id => [id, new Set<string>()]));
  function connect([a, b]: Pair) {
    adjacent.get(a)!.add(b);
    adjacent.get(b)!.add(a);
  }
  backbone.forEach(connect);
  const structured = new Set(backbone.flat());
  for (const pair of pairs) if (!structured.has(pair[0]) && !structured.has(pair[1])) connect(pair);
  const reporters = new Set(routers);
  const byRoot = (a: string, b: string) => Number(reporters.has(b)) - Number(reporters.has(a))
    || adjacent.get(b)!.size - adjacent.get(a)!.size || a.localeCompare(b);
  const order = [...ids].sort((a, b) => Number(structured.has(b)) - Number(structured.has(a)) || byRoot(a, b));
  const seen = new Set<string>();
  const parts = [];
  for (const root of order) {
    if (seen.has(root)) continue;
    seen.add(root);
    const layers = [[root]];
    for (let depth = 0; depth < layers.length; depth++) {
      const next = [];
      for (const id of layers[depth]) for (const neighbor of [...adjacent.get(id)!].sort()) {
        if (seen.has(neighbor)) continue;
        seen.add(neighbor);
        next.push(neighbor);
      }
      if (next.length) layers.push(next);
    }
    const rowLimit = Math.max(3, Math.ceil(Math.sqrt(layers.reduce((sum, layer) => sum + layer.length, 0)) * 1.4));
    const rows = Math.min(rowLimit, Math.max(...layers.map(layer => layer.length)));
    const points = new Map<string, Point>();
    let column = 0;
    for (const layer of layers) {
      for (let start = 0; start < layer.length; start += rowLimit) {
        const count = Math.min(rowLimit, layer.length - start);
        for (let row = 0; row < count; row++) {
          points.set(layer[start + row], { x: column * 224, y: ((rows - count) / 2 + row) * 184 });
        }
        column++;
      }
    }
    parts.push({ root, points, width: column * 224, height: rows * 184, structured: structured.has(root) });
  }
  const positions = new Map<string, Point>();
  let x = 0, y = 0, height = 0, width = 0;
  for (const structural of [true, false]) {
    const group = parts.filter(part => part.structured === structural);
    if (!group.length) continue;
    const wrap = Math.sqrt(group.reduce((sum, part) => sum + part.width * part.height, 0) * 1.6);
    for (const part of group) {
      if (x && x + part.width > wrap) { x = 0; y += height; height = 0; }
      for (const [id, p] of part.points) positions.set(id, { x: padding + x + p.x, y: padding + y + p.y });
      x += part.width;
      height = Math.max(height, part.height);
      width = Math.max(width, x);
    }
    x = 0; y += height; height = 0;
  }
  return { positions, width: width + padding, height: y + padding, hub: parts[0]?.root };
}

export function placeLogicalLabel(candidates: Point[], size: { width: number; height: number }, occupied: Box[], bounds: {
  x?: number; y?: number; width: number; height: number;
}) {
  const first = candidates[0];
  const left = bounds.x ?? 0, top = bounds.y ?? 0;
  function fits(point: Point) {
    return point.x - size.width / 2 >= left && point.x + size.width / 2 <= left + bounds.width
      && point.y - size.height / 2 >= top && point.y + size.height / 2 <= top + bounds.height
      && !occupied.some(box => Math.abs(point.x - box.x) * 2 < size.width + box.width + 8
        && Math.abs(point.y - box.y) * 2 < size.height + box.height + 8);
  }
  const direct = candidates.find(fits);
  if (direct) {
    occupied.push({ ...direct, ...size });
    return { ...direct, anchor: direct };
  }
  for (const distance of [22, 39, 65, 89]) {
    for (const anchor of candidates) {
      const point = [
        { x: anchor.x, y: anchor.y - distance }, { x: anchor.x, y: anchor.y + distance },
        { x: anchor.x - distance, y: anchor.y }, { x: anchor.x + distance, y: anchor.y }
      ].find(fits);
      if (point) {
        occupied.push({ ...point, ...size });
        return { ...point, anchor };
      }
    }
  }
  return { ...first, anchor: first };
}

