import { Cable, Globe2, Laptop, Monitor, Network, Radio, Router, Server, Shield, X } from 'lucide-react';
import { useMemo, useRef, useState, type ReactNode } from 'react';
import { Button } from '@/components/ui/button';
import { layoutLogicalNodes, logicalLayoutKey, placeLogicalLabel, type Point } from '../lib/logicalLayout';
import { formatBytes, trafficDiameter, type NodeTraffic } from '../lib/logicalTraffic';
import { edgeCountLabel, linkAccessLabel, nodeAccessLabel, type LogicalLink, type LogicalNode, type LogicalSource } from '../lib/logicalTopology';
import { relationLabels, type StructureRelation } from '../lib/logicalStructure';
import { TopologyCanvas, type CanvasScene } from './TopologyCanvas';

const assetIcons = { LINUX_SERVER: Server, WINDOWS_SERVER: Server, WINDOWS_HOST: Monitor, ROUTER: Router, FIREWALL: Shield, NETWORK_DEVICE: Network };
const margin = { x: 96, y: 132 };
type GraphData = {
  nodes: LogicalNode[]; links: LogicalLink[]; relations: StructureRelation[]; traffic: ReadonlyMap<string, NodeTraffic>; source: LogicalSource;
  activeEdge?: string; activeNode?: string; onEdge: (id: string, control: Element) => void; onNode: (id: string, control: Element) => void;
};

function linkGeometry(a: Point, b: Point, loop: boolean, diameter: number) {
  if (loop) {
    const top = a.y - diameter / 2;
    return {
      path: 'M ' + (a.x - 24) + ' ' + (top + 12) + ' C ' + (a.x - 70) + ' ' + (top - 75)
        + ' ' + (a.x + 70) + ' ' + (top - 75) + ' ' + (a.x + 24) + ' ' + (top + 12),
      candidates: [{ x: a.x, y: top - 53 }, { x: a.x - 32, y: top - 36 }, { x: a.x + 32, y: top - 36 }]
    };
  }
  return {
    path: 'M ' + a.x + ' ' + a.y + ' L ' + b.x + ' ' + b.y,
    candidates: [.54, .64, .42, .73, .31, .81, .19].map(ratio => ({
      x: a.x + (b.x - a.x) * ratio, y: a.y + (b.y - a.y) * ratio
    }))
  };
}

export function LogicalNetworkGraph({ heading, overlayControl, query, includeGroups, storageKey, onReset, ...graph }: GraphData & {
  heading: ReactNode; overlayControl: ReactNode; query: string; includeGroups: boolean; storageKey: string; onReset: () => void;
}) {
  const key = useMemo(() => logicalLayoutKey(graph.nodes, graph.links, graph.relations), [graph.nodes, graph.links, graph.relations]);
  const layout = useMemo(() => layoutLogicalNodes(key), [key]);
  const [numbers, setNumbers] = useState<boolean | null>(null);
  const showNumbers = graph.links.length > 0 && (numbers ?? (graph.links.length <= 12 && graph.nodes.length <= 12));
  const selection = graph.activeEdge ?? graph.activeNode;
  const match = query && graph.nodes.find(node => [node.label, node.address, node.subtitle].some(s => s?.toLowerCase().includes(query)));
  return <TopologyCanvas key={storageKey} automatic={layout.positions} hub={match ? match.id : layout.hub} margin={margin}
    readableZoom={graph.relations.length && graph.nodes.length <= 14 ? .53 : .75}
    storageKey={storageKey} frameKey={JSON.stringify([query, includeGroups])}
    label="통신 그래프 배치 영역" heading={heading} selection={selection} onClear={selection ? onReset : undefined}
    actions={<>
      {overlayControl}
      {graph.links.length > 0 && <label className="logical-number-toggle" title="끄면 선택한 장비와 연결의 수치만 표시합니다."><input type="checkbox" aria-label="통신 수치 표시" checked={showNumbers}
        onChange={event => setNumbers(event.target.checked)} /><span><span className="logical-wide-label">통신 </span>수치 표시</span></label>}
      {selection && <Button type="button" variant="ghost" size="sm" aria-label="강조 해제" title="강조 해제" onClick={onReset}>
        <X /><span className="topology-control-caption">강조 해제</span></Button>}
    </>}>
    {scene => <LogicalScene {...graph} {...scene} showNumbers={showNumbers} />}
  </TopologyCanvas>;
}

function LogicalScene({ nodes, links, relations, traffic, source, activeEdge, activeNode, onEdge, onNode,
  positions, bounds, moving, textScale, showNumbers }: GraphData & CanvasScene & { showNumbers: boolean }) {
  const linkButtons = useRef(new Map<string, HTMLButtonElement>());
  const diameters = useMemo(() => new Map(nodes.map(node => [node.id, node.kind === 'subnet' ? 146 : trafficDiameter(traffic.get(node.id))])), [nodes, traffic]);
  const sortedLinks = useMemo(() => [...links].sort((a, b) => a.id.localeCompare(b.id)), [links]);
  const geometry = useMemo(() => {
    const occupied = [...positions].map(([id, point]) => {
      const diameter = diameters.get(id)!;
      const footer = showNumbers || id === activeNode ? 26 * textScale : 0;
      return { ...point, y: point.y + footer / 2, width: Math.max(diameter, footer ? 146 * textScale : 0), height: diameter + footer };
    });
    return sortedLinks.map(link => {
      const { path, candidates } = linkGeometry(positions.get(link.a.id)!, positions.get(link.b.id)!, link.a.id === link.b.id, diameters.get(link.a.id)!);
      const counts = link.directions.map(direction => edgeCountLabel(direction, source));
      const active = link.id === activeEdge || link.a.id === activeNode || link.b.id === activeNode;
      const label = (showNumbers || active) && !moving ? placeLogicalLabel(candidates, {
        width: (Math.max(...counts.map(count => count.length * 7), 28) + 42) * textScale, height: (15 * counts.length + 12) * textScale
      }, occupied, bounds) : { ...candidates[0], anchor: candidates[0] };
      return { link, path, counts, label, active };
    });
  }, [positions, bounds, sortedLinks, diameters, source, activeEdge, activeNode, showNumbers, moving, textScale]);

  const focusActive = Boolean(activeNode || activeEdge);
  const selectedLink = links.find(link => link.id === activeEdge);
  const neighbors = new Set<string>();
  const selectedRelation = relations.find(r => r.id === activeEdge);
  for (const r of relations) if (r.id === activeEdge || r.a.id === activeNode || r.b.id === activeNode) {
    neighbors.add(r.a.id);
    neighbors.add(r.b.id);
  }
  for (const { active, link } of geometry) {
    if (active) { neighbors.add(link.a.id); neighbors.add(link.b.id); }
  }

  return <div className={'logical-drawing' + (showNumbers ? '' : ' hide-numbers')}>
    {relations.length > 0 && <svg className="topology-wires logical-structure-layer" width="1" height="1" role="group" aria-label="망 구조 관계">
      {relations.map(r => {
        const a = positions.get(r.a.id)!, b = positions.get(r.b.id)!;
        const path = 'M ' + a.x + ' ' + a.y + ' L ' + b.x + ' ' + b.y;
        const active = r.id === activeEdge || r.a.id === activeNode || r.b.id === activeNode;
        const label = [relationLabels[r.kind], r.a.label, r.b.label].join(' · ');
        return <g key={r.id} className={'structure-wire is-' + r.kind + (active ? ' is-active' : focusActive ? ' is-muted' : '')}>
          <path className="structure-line" d={path} vectorEffect="non-scaling-stroke" />
          {['nextHop', 'hostRoute', 'routed'].includes(r.kind) && <path className="structure-arrow" d="M -6 -4 L 0 0 L -6 4"
            transform={'translate(' + (a.x + (b.x - a.x) * .55) + ' ' + (a.y + (b.y - a.y) * .55) + ') rotate(' + Math.atan2(b.y - a.y, b.x - a.x) * 180 / Math.PI + ')'}
            vectorEffect="non-scaling-stroke" />}
          <path className="logical-link-hit" d={path} data-topology-link="" role="button" tabIndex={0} aria-label={label}
            aria-pressed={r.id === activeEdge} vectorEffect="non-scaling-stroke" onClick={event => onEdge(r.id, event.currentTarget)}
            onKeyDown={event => {
              if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); onEdge(r.id, event.currentTarget); }
            }}><title>{label}</title></path>
        </g>;
      })}
    </svg>}
    <svg className="topology-wires logical-link-layer" width="1" height="1" aria-hidden="true">
      {geometry.map(({ link, path, label, active }) => <g key={link.id} className={'logical-link is-' + (active ? 'active' : focusActive ? 'muted' : 'normal')}>
        <path className="logical-link-line" d={path} vectorEffect="non-scaling-stroke" />
        <path className="logical-link-hit" data-topology-link="" d={path} onClick={() => {
          const button = linkButtons.current.get(link.id);
          if (button) onEdge(link.id, button);
        }} />
        {(label.x !== label.anchor.x || label.y !== label.anchor.y) && <line className="logical-label-guide"
          x1={label.anchor.x} y1={label.anchor.y} x2={label.x} y2={label.y} />}
      </g>)}
    </svg>
    {geometry.map(({ link, counts, label, active }) => <button key={link.id} type="button"
      className={'logical-edge is-' + (active ? 'active' : focusActive ? 'muted' : 'normal')}
      style={{ left: label.x, top: label.y }} aria-pressed={link.id === activeEdge} data-topology-selected={link.id === activeEdge}
      ref={control => {
        if (control) linkButtons.current.set(link.id, control);
        else linkButtons.current.delete(link.id);
      }}
      aria-label={linkAccessLabel(link, source)} title={linkAccessLabel(link, source)} onClick={event => onEdge(link.id, event.currentTarget)}>
      {counts.map((count, index) => {
        const { id, from, to } = link.directions[index];
        const direction = from.id === to.id ? '내부' : from.id === activeNode ? '발신' : '수신';
        return <span key={id}>{activeNode && active && <small>{direction}</small>}{count}</span>;
      })}
    </button>)}
    {nodes.map(node => {
      const type = node.asset?.assetType as keyof typeof assetIcons | undefined;
      const Icon = node.kind === 'external' ? Globe2 : node.kind === 'group' ? Radio : node.kind === 'subnet' ? Network
        : node.kind === 'interface' ? Cable : ['wan', 'router', 'gateway'].includes(node.kind) ? Router
        : type ? assetIcons[type] ?? Laptop : Laptop;
      const point = positions.get(node.id)!;
      const summary = traffic.get(node.id);
      const diameter = diameters.get(node.id)!;
      const selected = node.id === activeNode || node.id === selectedLink?.a.id || node.id === selectedLink?.b.id
        || node.id === selectedRelation?.a.id || node.id === selectedRelation?.b.id;
      const state = selected ? ' is-highlighted' : neighbors.has(node.id) ? ' is-neighbor' : focusActive ? ' is-muted' : '';
      const description = nodeAccessLabel(node);
      const totals = 'TX ' + formatBytes(summary?.tx) + ' · RX ' + formatBytes(summary?.rx);
      return <button key={node.id} type="button" data-topology-node={node.id} data-topology-selected={!activeEdge && node.id === activeNode}
        className={'logical-node is-' + node.kind + (type === 'ROUTER' || type === 'FIREWALL' ? ' is-gateway' : '') + state}
        style={{ left: point.x, top: point.y, width: diameter, height: node.kind === 'subnet' ? 72 : diameter }}
        aria-label={description} aria-pressed={node.id === activeNode} title={description + (links.length && summary && source !== 'asus' ? ' · ' + totals : '')}
        onClick={event => onNode(node.id, event.currentTarget)}>
        <Icon size={18} strokeWidth={1.8} aria-hidden="true" />
        <strong className="logical-node-name">{node.label}</strong>
        {node.address && node.address !== node.label && <span className="logical-node-address">{node.address}</span>}
        {node.subtitle && <span className="logical-node-address" title={node.subtitle}>{node.subtitle}</span>}
        {source !== 'asus' && links.length > 0 && (summary || node.kind === 'device' && neighbors.has(node.id)) && <span className="logical-node-traffic">
          <span>TX <b>{formatBytes(summary?.tx)}</b></span><span>RX <b>{formatBytes(summary?.rx)}</b></span>
        </span>}
      </button>;
    })}
  </div>;
}
