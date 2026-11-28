import { Cable, ChevronRight, Download, Expand, Globe2, HardDrive, Laptop, Monitor, Network, Radio, Router, Server, Shield, Waypoints, Wifi, X, ZoomIn } from 'lucide-react';
import { useLayoutEffect, useMemo, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import { ancestorRelations, isDevice, layoutSchematic, railX, rowRailY, zoneNames, type Box, type Lane, type Zone } from '../lib/logicalSchematic';
import { feedPath, structureWire, trafficWire } from '../lib/schematicWires';
import { relationLabels, type StructureRelation } from '../lib/logicalStructure';
import { linkAccessLabel, nodeAccessLabel, type LogicalLink, type LogicalNode, type LogicalSource } from '../lib/logicalTopology';
import { TopologyCanvas } from './TopologyCanvas';
import svgStyle from './schematic-diagram.css?inline';

const margin = { x: 12, y: 12 };
const ink = { wan: '#536e80', lan: '#21745f', wifi: '#396c92', vpn: '#755b97', observed: '#60717b', flow: '#ae501e' };
const compare = new Intl.Collator('ko', { numeric: true }).compare;
const routeKinds = new Set(['nextHop', 'hostRoute', 'routed']);
const short = (s: string, max: number) => s.length > max ? s.slice(0, max - 1) + '…' : s;
const searchable = (node: LogicalNode) => [node.label, node.address, node.mac, node.subtitle, ...(node.aliases ?? [])];
const peerOf = (link: LogicalLink, id: string) => link.a.id === id ? link.b : link.a;
const amount = (link: LogicalLink) => link.directions.reduce((n, e) => n + e.records.length, 0);
const activate = (e: KeyboardEvent<SVGElement>) => {
  if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); e.currentTarget.dispatchEvent(new MouseEvent('click', { bubbles: true })); }
};
function protocol(link: LogicalLink) {
  const rows = link.directions[0].records;
  const label = (r: typeof rows[number]) => [r.protocol?.toUpperCase() || 'IP', r.destinationPort].filter(v => v != null).join('/');
  const services = new Set(rows.map(label));
  return label(rows[0]) + (services.size > 1 ? ' 외 ' + (services.size - 1) : '');
}
function glyph(n: LogicalNode, zone: Zone | 'core') {
  if (n.kind === 'router' || n.kind === 'wan') return Router;
  if (n.kind === 'subnet') return Network;
  if (n.kind === 'gateway') return Waypoints;
  if (n.kind === 'interface') return zone === 'wifi' ? Wifi : Cable;
  if (n.kind === 'external') return Globe2;
  if (n.kind === 'group') return Radio;
  if (n.asset?.assetType === 'FIREWALL') return Shield;
  if (/\bnas\b/i.test(n.label)) return HardDrive;
  if (n.asset?.assetType?.endsWith('SERVER')) return Server;
  if (n.asset?.assetType === 'WINDOWS_HOST') return Monitor;
  return Laptop;
}

type Props = {
  nodes: LogicalNode[]; allNodes: LogicalNode[]; links: LogicalLink[]; relations: StructureRelation[];
  query: string; matches: ReadonlySet<string>; source: LogicalSource; selected?: LogicalNode; selectedEdge?: string;
  storageKey: string; onNode: (id: string, control: Element) => void; onEdge: (id: string, control: Element) => void;
  onClear: () => void; onDetails: (control: Element) => void; onTrafficView: () => void; onPeer: () => void;
};

export function LogicalStructureMap({ nodes, allNodes, links, relations, query, matches, source, selected, selectedEdge, storageKey,
  onNode, onEdge, onClear, onDetails, onTrafficView, onPeer }: Props) {
  const model = useMemo(() => layoutSchematic(nodes, relations), [nodes, relations]);
  const [zone, setZone] = useState<Zone | 'all'>('all');
  const [showTraffic, setShowTraffic] = useState(true);
  const [enlarged, setEnlarged] = useState(false);
  const [choice, setChoice] = useState({ node: '', link: '' });
  const svg = useRef<SVGSVGElement>(null);
  useLayoutEffect(() => {
    const section = svg.current?.closest('section');
    if (!enlarged || !section) return;
    section.setAttribute('popover', 'manual');
    section.showPopover();
    const escape = (event: globalThis.KeyboardEvent) => {
      if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); setEnlarged(false); }
    };
    document.addEventListener('keydown', escape, true);
    return () => {
      document.removeEventListener('keydown', escape, true);
      if (section.matches(':popover-open')) section.hidePopover();
      section.removeAttribute('popover');
    };
  }, [enlarged]);
  function inspect(id: string, control: Element) { setEnlarged(false); onEdge(id, control); }
  const nearby = useMemo(() => selected ? links.filter(l => l.a.id === selected.id || l.b.id === selected.id)
    .sort((a, b) => compare(peerOf(a, selected.id).label, peerOf(b, selected.id).label)) : [], [links, selected]);
  const overview = useMemo(() => {
    const inside = links.filter(l => l.a.id !== l.b.id && model.positions.has(l.a.id) && model.positions.has(l.b.id));
    const preferred = (l: LogicalLink) => Number(Boolean(l.a.asset && l.b.asset)) * 2 + Number(l.a.kind === 'device' && l.b.kind === 'device');
    return inside.sort((a, b) => preferred(b) - preferred(a)
      || amount(b) - amount(a) || compare(a.id, b.id))[0];
  }, [links, model]);
  const inspected = links.find(l => l.id === selectedEdge);
  const flow = showTraffic ? inspected ?? (selected ? nearby.find(l => choice.node === selected.id && l.id === choice.link)
    ?? nearby.find(l => peerOf(l, selected.id).asset && l.a.id !== l.b.id) ?? nearby[0] : overview) : undefined;
  const selectedRelation = relations.find(r => r.id === selectedEdge);
  const focused = Boolean(selected || selectedRelation || inspected);
  const seeds = [selected?.id, ...(flow && focused ? [flow.a.id, flow.b.id] : []), selectedRelation?.a.id, selectedRelation?.b.id].filter((id): id is string => !!id);
  if (selected && !isDevice(selected)) for (const r of relations) if (r.a.id === selected.id) seeds.push(r.b.id);
  const highlighted = ancestorRelations(model, seeds);
  const lit = new Set(seeds);
  for (const r of relations) if (highlighted.has(r.id)) { lit.add(r.a.id); lit.add(r.b.id); }
  const spare = allNodes.filter(n => !model.positions.has(n.id));
  const dock = spare.filter(n => seeds.includes(n.id));
  const points = new Map(model.positions);
  dock.forEach((n, i) => points.set(n.id, { x: 510 + i * 260, y: model.bounds.height + 22 }));
  const bounds = useMemo(() => ({ ...model.bounds, height: model.bounds.height + (spare.length ? 71 : 0) }), [model, spare.length > 0]);
  const panel = model.panels.find(p => p.zone === zone);
  const frame: Box = panel ?? bounds;
  const byPath = useMemo(() => new Map(model.panels.flatMap(p => p.lanes.map(l => [l.id, l] as const))), [model]);
  const wires = useMemo(() => relations.map(r => ({ r, line: structureWire(r, model, byPath) })), [relations, model, byPath]);
  const overviewAliases = wires.filter(w => w.line?.caption);
  const arrow = flow && trafficWire(flow, points, model);
  const matching = useMemo(() => {
    if (!query) return [];
    const withName = allNodes.filter(n => searchable(n).some(s => s?.toLowerCase().includes(query)));
    return (withName.length ? withName : allNodes.filter(n => matches.has(n.id))).sort((a, b) =>
      Number(searchable(b).some(s => s?.toLowerCase() === query)) - Number(searchable(a).some(s => s?.toLowerCase() === query)) || compare(a.label, b.label));
  }, [allNodes, query, matches]);
  const matchingIds = new Set(matching.map(n => n.id));
  const panelName = (p: typeof model.panels[number]) => p.zone === 'vpn' && p.lanes.every(l => /^wg/i.test(l.iface ?? '')) ? 'WireGuard' : zoneNames[p.zone];
  function pickResult(id: string, control: Element) {
    const home = model.homes.get(id);
    setZone(home?.zone ?? 'all'); onNode(id, control);
  }
  function exportMap() {
    if (!svg.current) return;
    const copy = svg.current.cloneNode(true) as SVGSVGElement;
    copy.setAttribute('xmlns', 'http://www.w3.org/2000/svg');
    const url = URL.createObjectURL(new Blob([new XMLSerializer().serializeToString(copy)], { type: 'image/svg+xml;charset=utf-8' }));
    const a = document.createElement('a'); a.href = url; a.download = 'castrelyx-logical-map.svg'; a.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 1500);
  }
  function rails(l: Lane): ReactNode {
    if (l.zone === 'wan' || l.zone === 'observed' || l.compact) return null;
    const head = { x: l.x + 78, y: l.y + 20 }, trunk = railX(l), railY = rowRailY(l, 0);
    const alias = overviewAliases.some(w => w.r.path?.owner === l.owner && w.r.path?.iface === l.iface && (!focused || highlighted.has(w.r.id)));
    const active = l.head && lit.has(l.head.id) || l.members.some(n => lit.has(n.id)) || alias;
    const owner = l.owner && model.positions.get(l.owner);
    return <g key={l.id} className={'zone-' + l.zone + (focused && !active ? ' muted' : '')}>
      {!l.head && <><text className="lane-note" x={head.x} y={head.y + 23} textAnchor="middle">{l.iface}</text>
        <Waypoints x={head.x - 12} y={head.y - 12} size={24} color={ink[l.zone]} />
        {owner && <path className="wire" d={feedPath(owner, l, head)} />}</>}
      {(l.rows.length > 0 || alias) && <path className="wire" d={`M${head.x + (l.zone === 'vpn' ? -19 : 19)} ${head.y} H${trunk} V${railY} M${trunk} ${railY} V${rowRailY(l, Math.max(0, l.rows.length - 1))}`} />}
      {model.multiRouter && l.owner && <text className="lane-note" x={head.x} y={head.y + 54} textAnchor="middle">
        {short(model.routers.find(n => n.id === l.owner)?.label ?? '', 18)}</text>}
      {l.rows.map((row, i) => {
        const attached = row.filter(n => {
          const parent = model.primary.get(n.id)?.a;
          return parent && (parent.id === l.head?.id || !l.head && parent.kind === 'router');
        });
        return attached.length > 0 && <g key={i}><path className="wire" d={`M${trunk} ${rowRailY(l, i)} H${points.get(attached[attached.length - 1].id)!.x}`} />
          {attached.map(n => <circle className="dot" key={n.id} cx={points.get(n.id)!.x} cy={rowRailY(l, i)} r="2.5" />)}</g>;
      })}
    </g>;
  }
  function station(n: LogicalNode) {
    const pt = points.get(n.id)!;
    const home = model.homes.get(n.id), main = n.kind === 'router';
    const color = main ? 'core' : home?.zone ?? 'observed', Icon = glyph(n, color);
    const size = main ? 40 : n.asset || home?.head?.id === n.id ? 28 : 23;
    const address = n.address && n.address !== n.label ? n.address : home?.head?.id === n.id ? home.iface ?? n.subtitle : undefined;
    const rawMac = /^(?:[\da-f]{2}:){5}[\da-f]{2}$/i.test(n.label);
    const ipLabel = n.address === n.label || rawMac;
    const description = [nodeAccessLabel(n), ...(n.aliases ?? [])].join(' · ');
    const related = focused && flow && (flow.a.id === n.id || flow.b.id === n.id);
    const classes = [n.id === selected?.id ? 'selected' : related ? 'peer' : '', focused && !lit.has(n.id) ? 'muted' : '', matchingIds.has(n.id) ? 'match' : ''].join(' ');
    return <g key={n.id} className={`station zone-${color} ${classes}`} transform={`translate(${pt.x} ${pt.y})`}
      role="button" tabIndex={0} data-topology-node={n.id} data-interface={home?.iface} aria-label={nodeAccessLabel(n)} aria-pressed={n.id === selected?.id}
      onClick={e => onNode(n.id, e.currentTarget)} onKeyDown={activate}>
      <title>{description}</title><rect className="hitbox" x={home?.compact ? -18 : main ? -90 : -51} y={-size / 2 - 3}
        width={home?.compact ? 380 : main ? 180 : 102} height={home?.compact ? 30 : size / 2 + 47} />
      <Icon className="symbol" x={-size / 2} y={-size / 2} size={size} strokeWidth={main ? 2.1 : 1.7} />
      {home?.compact ? <text className="ip" x="20" y="5">{n.label} · {n.subtitle}</text> : <>
        <text className={main ? 'core-name' : ipLabel ? 'ip' : 'name'} textAnchor="middle" y={size / 2 + 15}>
          {rawMac ? n.label.slice(0, 9).toUpperCase() : short(n.label, main ? 25 : 18)}</text>
        {(rawMac || address) && <text className="ip" textAnchor="middle" y={size / 2 + 31}>{rawMac ? n.label.slice(9).toUpperCase() : short(address!, 19)}</text>}
      </>}
    </g>;
  }
  const category = selected && model.homes.get(selected.id);
  return <>
    <TopologyCanvas automatic={model.positions} storageKey={storageKey + '.schematic'} fixedFrame={frame} margin={margin}
      frameKey={panel?.zone ?? 'all'} label="망 구조도 배치 영역" onFit={() => setZone('all')} onClear={focused ? onClear : undefined}
      heading={<div className="schematic-heading"><h3>망 구조도</h3><span>장비 {nodes.filter(isDevice).length}대</span></div>}
      actions={<><label className="schematic-view">보기 <select aria-label="지도 구역" value={panel?.zone ?? 'all'} onChange={e => setZone(e.target.value as Zone | 'all')}>
        <option value="all">전체 망</option>{model.panels.map(p => <option key={p.zone} value={p.zone}>{panelName(p)}</option>)}</select></label>
        <label className="logical-number-toggle"><input type="checkbox" checked={showTraffic} onChange={e => setShowTraffic(e.target.checked)} />통신선 표시</label></>}>
      {() => <svg ref={svg} className="net-map" viewBox={`0 0 ${bounds.width} ${bounds.height}`} width={bounds.width} height={bounds.height}
        role="group" aria-label="인터페이스별 논리 망 구조"><style>{svgStyle}</style>
        <defs>{Object.entries(ink).map(([key, c]) => <marker key={key} id={'net-arrow-' + key} viewBox="0 0 8 8" refX="7" refY="4" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
          <path d="M1 1 L7 4 L1 7" fill="none" stroke={c} strokeWidth="1.5" /></marker>)}</defs>
        {model.panels.map(p => <g className={'zone-' + p.zone} key={p.zone} data-zone={p.zone}>
          <rect className="zone-back" x={p.x} y={p.y} width={p.width} height={p.height} rx="12" />
          <g className="section-action" role="button" tabIndex={0} aria-label={panelName(p) + ' 구역 확대'} onClick={() => setZone(p.zone)} onKeyDown={activate}>
            <rect className="zone-hit" x={p.x + 5} y={p.y + 4} width={p.width - 10} height="37" rx="6" />
            <rect x={p.x + 18} y={p.y + 15} width="3.5" height="16" fill={ink[p.zone]} rx="2" />
            <text className="zone-title" x={p.x + 30} y={p.y + 30}>{panelName(p)}</text>
            <text className="zone-info" x={p.x + p.width - 37} y={p.y + 28} textAnchor="end">{p.zone === 'wan' ? '외부 경로' + (p.count ? ' · ' + p.count + '대' : '') : p.count + '대'}</text>
            <ZoomIn x={p.x + p.width - 30} y={p.y + 16} size={14} color={ink[p.zone]} />
          </g>
        </g>)}
        {model.panels.flatMap(p => p.lanes.map(rails))}
        {wires.map(({ r, line }) => {
          if (!line || line.secondary && !highlighted.has(r.id) && !(line.caption && overviewAliases.length <= 3)) return null;
          const label = [relationLabels[r.kind], r.a.label, r.b.label].join(' · ');
          return <g key={r.id} role="button" tabIndex={0} aria-label={label} className={`wire-group structure-wire is-${r.kind} zone-${line.zone}${focused && !highlighted.has(r.id) ? ' muted' : ''}`}
            data-topology-link="" onClick={e => inspect(r.id, e.currentTarget)} onKeyDown={activate}>
            <title>{label}</title><path className={'wire' + (r.kind === 'member' ? ' member' : '')} d={line.d} markerEnd={routeKinds.has(r.kind) ? `url(#net-arrow-${line.zone})` : undefined} />
            <path className="wire-hit" d={line.d} />
            {line.caption && <text className="alias" textAnchor="end" x={line.caption.x} y={line.caption.y}>{r.path?.address}/{r.path?.address?.includes(':') ? 128 : 32}</text>}
          </g>;
        })}
        {spare.length > 0 && <g className="section-action zone-observed" role="button" tabIndex={0} aria-label="통신에서만 관측된 노드 보기" onClick={onTrafficView} onKeyDown={activate}>
          <rect className="zone-back" x="12" y={model.bounds.height} width={bounds.width - 24} height="66" rx="9" />
          <text className="lane-note" x="31" y={model.bounds.height + 29}>통신에서만 관측 · {spare.length}개 노드</text>
          <text className="lane-note" x="31" y={model.bounds.height + 48}>전체 통신 그래프 열기 ↗</text>
        </g>}
        {flow && arrow && <g><path className="flow-halo" d={arrow.d} /><path data-selected-flow={flow.id} className="flow-path" d={arrow.d}
          markerStart={flow.directions.length > 1 ? 'url(#net-arrow-flow)' : undefined} markerEnd="url(#net-arrow-flow)" /></g>}
        {[...nodes, ...dock].map(station)}
        {flow && arrow && <g className="flow-tag" tabIndex={0} role="button" aria-label={linkAccessLabel(flow, source)} onKeyDown={activate}
          onClick={e => inspect(flow.id, e.currentTarget)} transform={`translate(${arrow.label.x} ${arrow.label.y})`}>
          <title>{linkAccessLabel(flow, source)}</title><rect x="-58" y="-9" width="116" height="19" rx="4" /><text textAnchor="middle" y="4">{protocol(flow)}</text>
        </g>}
      </svg>}
    </TopologyCanvas>
    {query && <form className="schematic-search-results" id="logical-map-search" onSubmit={e => { e.preventDefault(); if (matching[0]) pickResult(matching[0].id, e.currentTarget); }}>
      <span role="status">검색 결과 {matching.length}개</span>{matching.slice(0, 6).map(n => <button key={n.id} type="button" onClick={e => pickResult(n.id, e.currentTarget)}>{n.label}</button>)}
      <button type="submit" hidden>첫 검색 결과 선택</button>
    </form>}
    <div className="schematic-legend"><div className="logical-legend"><span className="key-structure">인터페이스·접속</span><span className="key-membership">IP 대역 일치</span>
      <span className="key-route">경로 방향</span>{showTraffic && <span className="key-flow">{source === 'asus' ? '차단 시도' : '관측 통신'}</span>}</div>
      <div className="schematic-file-actions">{'showPopover' in HTMLElement.prototype && <button type="button" aria-pressed={enlarged} onClick={() => setEnlarged(v => !v)}>
        <Expand size={13} />{enlarged ? '전체 화면 닫기' : '전체 화면'}</button>}<button type="button" onClick={exportMap}><Download size={13} />도면 저장</button></div></div>
    {selected ? <div className="schematic-inspector" aria-label="선택한 장비">
      <div><small>{category ? zoneNames[category.zone] : selected.kind === 'router' ? '라우터' : '통신에서만 관측'}</small><strong>{selected.label}</strong>
        <span>{[selected.address, ...(selected.aliases ?? [])].filter(Boolean).join(' / ') || selected.subtitle}</span></div>
      <div className="schematic-location">{(model.parents.get(selected.id) ?? []).map(r =>
        <span key={r.id}>{r.a.label} <ChevronRight size={12} /> {r.path?.iface ? r.path.iface + ' · ' : ''}{relationLabels[r.kind]} {r.path?.address}</span>)}</div>
      {showTraffic && nearby.length > 0 && <label>통신 상대 <select aria-label="통신 상대" value={flow?.id ?? ''} onChange={e => { onPeer(); setChoice({ node: selected.id, link: e.target.value }); }}>
        {nearby.map(l => <option key={l.id} value={l.id}>{peerOf(l, selected.id).label} · {protocol(l)}</option>)}</select></label>}
      {showTraffic && flow && <button type="button" onClick={e => inspect(flow.id, e.currentTarget)}>통신 기록 보기</button>}
      <button type="button" onClick={e => { setEnlarged(false); onDetails(e.currentTarget); }}>상세 보기</button><button type="button" aria-label="선택 해제" onClick={onClear}><X size={15} /></button>
    </div> : <div className="schematic-inspector"><div><small>전체 망</small><strong>장비 {nodes.filter(isDevice).length}대</strong></div>
      <span>구역 이름을 누르면 확대됩니다. 장비를 선택해 접속 경로와 통신 상대를 확인하세요.</span></div>}
  </>;
}
