import { expect, it } from 'vitest';
import { layoutLogicalNodes, logicalLayoutKey } from './logicalLayout';
import type { LogicalLink, LogicalNode } from './logicalTopology';

it('spreads a star and disconnected devices with one position per node', () => {
  const external: LogicalNode = { id: 'external', label: '외부 네트워크', kind: 'external' };
  const devices: LogicalNode[] = Array.from({ length: 16 }, (_, index) => ({
    id: `device:${index}`, label: `192.0.2.${index + 1}`, kind: 'device'
  }));
  const links: LogicalLink[] = [
    ...devices.slice(0, -2).map(node => ({ id: node.id, a: node, b: external, directions: [] })),
    { id: 'external-loop', a: external, b: external, directions: [] },
    { id: 'local-link', a: devices[14], b: devices[15], directions: [] }
  ];
  const nodes = [external, ...devices];
  const key = logicalLayoutKey(nodes, links);
  const { positions, hub } = layoutLogicalNodes(key);

  expect(hub).toBe(external.id);
  expect(positions.size).toBe(nodes.length);
  expect(logicalLayoutKey([...nodes].reverse(), [...links].reverse())).toBe(key);
  const points = [...positions.values()];
  for (const [index, a] of points.entries()) {
    expect(Number.isFinite(a.x) && Number.isFinite(a.y)).toBe(true);
    for (const b of points.slice(index + 1)) {
      expect(Math.hypot(b.x - a.x, b.y - a.y)).toBeGreaterThan(156);
    }
  }
});
