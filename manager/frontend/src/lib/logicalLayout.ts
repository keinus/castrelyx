import cytoscape from 'cytoscape';
import fcose from 'cytoscape-fcose';
import type { LogicalLink, LogicalNode } from './logicalTopology';
import { maxTrafficDiameter } from './logicalTraffic';

cytoscape.use(fcose);

export type Point = { x: number; y: number };
type Box = Point & { width: number; height: number };
type LayoutInput = { ids: string[]; pairs: [string, string][] };

const padding = 148;
const componentGap = maxTrafficDiameter + 86;

export function logicalLayoutKey(nodes: LogicalNode[], links: LogicalLink[]) {
  const pairs = links.flatMap(({ a, b }): [string, string][] => a.id === b.id ? [] : [[a.id, b.id]]);
  return JSON.stringify({ ids: nodes.map(node => node.id).sort(), pairs: pairs.sort() } satisfies LayoutInput);
}

export function layoutLogicalNodes(key: string) {
  const { ids, pairs }: LayoutInput = JSON.parse(key);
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

export function placeLogicalLabel(candidates: Point[], size: { width: number; height: number }, occupied: Box[], bounds: {
  width: number; height: number;
}) {
  const first = candidates[0];
  function fits(point: Point) {
    return point.x >= size.width / 2 && point.x + size.width / 2 <= bounds.width
      && point.y >= size.height / 2 && point.y + size.height / 2 <= bounds.height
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

