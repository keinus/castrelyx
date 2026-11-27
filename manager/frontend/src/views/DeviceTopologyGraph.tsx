import { ChevronDown } from 'lucide-react';
import { useMemo, type ReactNode } from 'react';
import type { TopologyBranch, TopologyNode } from '../lib/networkTopology';
import { TopologyCanvas, type Point } from './TopologyCanvas';

const cardWidth = 192;
const cardHeight = 54;
const columnStep = cardWidth + 54;
const margin = { x: cardWidth / 2 + 24, y: cardHeight / 2 + 33 };

function trunk(a: Point, b: Point) {
  const direction = b.y >= a.y ? 1 : -1;
  const start = a.y + direction * cardHeight / 2, end = b.y - direction * cardHeight / 2;
  return `M ${a.x} ${start} V ${(start + end) / 2} H ${b.x} V ${end}`;
}

function leafLine(a: Point, b: Point) {
  const side = b.x < a.x - cardWidth ? 1 : -1;
  const rail = b.x + side * (cardWidth / 2 + 12);
  return `M ${a.x} ${a.y + cardHeight / 2} V ${a.y + cardHeight / 2 + 8} H ${rail} V ${b.y} H ${b.x + side * cardWidth / 2}`;
}

export function DeviceTopologyGraph({ router, wan, branches, expanded, searching, frameKey, selectedId, storageKey, renderNode, onToggle }: {
  router: TopologyNode; wan?: TopologyNode; branches: TopologyBranch[]; expanded: Set<string>; searching: boolean; frameKey: string;
  selectedId?: string; storageKey: string; renderNode: (node: TopologyNode, detail?: string, point?: Point) => ReactNode;
  onToggle: (id: string) => void;
}) {
  const rows = useMemo(() => branches.map(({ node, children }) => {
    const limit = node.kind === 'wifi' ? 8 : 5;
    const open = searching || expanded.has(node.id);
    return { node, total: children.length, shown: open ? children : children.slice(0, limit), limit, open };
  }), [branches, expanded, searching]);
  const automatic = useMemo(() => {
    const center = (Math.max(1, rows.length) - 1) * columnStep / 2;
    const routerY = wan ? 88 : 0;
    const branchY = routerY + 100;
    const points = new Map<string, Point>([[router.id, { x: center, y: routerY }]]);
    if (wan) points.set(wan.id, { x: center, y: 0 });
    rows.forEach(({ node, shown }, column) => {
      const x = column * columnStep;
      points.set(node.id, { x, y: branchY });
      shown.forEach((child, index) => points.set(child.id, { x: x + 24, y: branchY + 96 + index * 70 }));
    });
    return points;
  }, [router.id, wan, rows]);

  return <TopologyCanvas key={storageKey} automatic={automatic} storageKey={storageKey} frameKey={frameKey} margin={margin} hub={router.id}
    selection={selectedId} label="장비 배치 영역">
    {({ positions }) => {
      const root = positions.get(router.id)!;
      return <>
        <svg className="topology-wires device-wires" width="1" height="1" aria-hidden="true">
          {wan && <path d={trunk(positions.get(wan.id)!, root)} />}
          {rows.map(({ node, shown }) => {
            const parent = positions.get(node.id)!;
            return <g key={node.id} className={'is-' + node.kind}>
              <path d={trunk(root, parent)} />
              {shown.map(child => <path key={child.id} d={leafLine(parent, positions.get(child.id)!)} />)}
            </g>;
          })}
        </svg>
        {wan && renderNode(wan, wan.route?.interface, positions.get(wan.id))}
        {renderNode(router, undefined, root)}
        {rows.map(({ node, shown, total, limit, open }) => {
          const point = positions.get(node.id)!;
          const unit = node.kind === 'tunnel' ? '개 경로' : '대';
          return <div key={node.id}>
            {renderNode(node, total.toLocaleString('ko-KR') + unit, point)}
            {shown.length > 0 && <ul className="device-leaves" aria-label={node.label + ' 하위 노드'}>
              {shown.map(child => <li key={child.id}>{renderNode(child, child.station?.rssiDbm != null ? child.station.rssiDbm + ' dBm' : undefined,
                positions.get(child.id))}</li>)}
            </ul>}
            {!searching && total > limit && <button type="button" className="topology-branch-toggle" aria-expanded={open}
              style={{ left: point.x, top: point.y + cardHeight / 2 + 5 }} onClick={() => onToggle(node.id)}>
              <ChevronDown size={14} aria-hidden="true" />{open ? '접기' : '+' + (total - limit) + unit + ' 더 보기'}
            </button>}
          </div>;
        })}
      </>;
    }}
  </TopologyCanvas>;
}
