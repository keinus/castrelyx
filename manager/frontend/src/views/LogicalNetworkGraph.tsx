import { Globe2, Laptop, Maximize2, Minus, Monitor, Network, Plus, Radio, Router, Server, Shield, X } from 'lucide-react';
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type PointerEvent, type ReactNode } from 'react';
import { Button } from '@/components/ui/button';
import { layoutLogicalNodes, logicalLayoutKey, placeLogicalLabel, type Point } from '../lib/logicalLayout';
import { formatBytes, trafficDiameter, type NodeTraffic } from '../lib/logicalTraffic';
import { edgeCountLabel, linkAccessLabel, nodeAccessLabel, type LogicalLink, type LogicalNode, type LogicalSource } from '../lib/logicalTopology';

const assetIcons = { LINUX_SERVER: Server, WINDOWS_SERVER: Server, WINDOWS_HOST: Monitor, ROUTER: Router, FIREWALL: Shield, NETWORK_DEVICE: Network };
const minZoom = .1;
const maxZoom = 2.25;
const zoomStep = 1.23;

type ZoomAnchor = { point: Point; x: number; y: number };
type Drag = { id: number; x: number; y: number; left: number; top: number; moved: boolean };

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

function initialZoom() {
  return window.matchMedia?.('(max-width: 740px)').matches ? .8 : .92;
}

export function LogicalNetworkGraph({ heading, nodes, links, traffic, source, activeEdge, activeNode, onEdge, onNode, onReset }: {
  heading: ReactNode; nodes: LogicalNode[]; links: LogicalLink[]; traffic: ReadonlyMap<string, NodeTraffic>; source: LogicalSource;
  activeEdge?: string; activeNode?: string; onEdge: (id: string, control: Element) => void;
  onNode: (id: string, control: Element) => void; onReset: () => void;
}) {
  const viewport = useRef<HTMLDivElement>(null);
  const scrollSize = useRef<HTMLDivElement>(null);
  const linkButtons = useRef(new Map<string, HTMLButtonElement>());
  const zoomAnchor = useRef<ZoomAnchor | null>(null);
  const drag = useRef<Drag | null>(null);
  const [zoom, setZoom] = useState(initialZoom);
  const [panning, setPanning] = useState(false);
  const key = logicalLayoutKey(nodes, links);
  const layout = useMemo(() => layoutLogicalNodes(key), [key]);
  const diameters = useMemo(() => new Map(nodes.map(node => [node.id, trafficDiameter(traffic.get(node.id))])), [nodes, traffic]);
  const geometry = useMemo(() => {
    const occupied = [...layout.positions].map(([id, point]) => {
      const diameter = diameters.get(id)!;
      return { ...point, y: point.y + 13, width: Math.max(diameter, 140), height: diameter + 26 };
    });
    // Place badges in a stable order so recurring snapshots do not reshuffle them based on counts.
    const sorted = [...links].sort((a, b) => a.id.localeCompare(b.id));
    return sorted.map(link => {
      const loop = link.a.id === link.b.id;
      const { path, candidates } = linkGeometry(layout.positions.get(link.a.id)!, layout.positions.get(link.b.id)!, loop, diameters.get(link.a.id)!);
      const counts = link.directions.map(direction => edgeCountLabel(direction, source));
      const label = placeLogicalLabel(candidates, {
        width: Math.max(...counts.map(count => count.length * 6), 28) + 42,
        height: 13 * counts.length + 12
      }, occupied, layout);
      return { link, path, counts, label };
    });
  }, [diameters, layout, links, source]);

  const focusActive = Boolean(activeNode || activeEdge);
  const selectedLink = links.find(link => link.id === activeEdge);
  const neighbors = new Set<string>();
  const highlightedLinks = new Set<string>();
  for (const { id, a, b } of links) {
    if (id === activeEdge || a.id === activeNode || b.id === activeNode) {
      highlightedLinks.add(id);
      neighbors.add(a.id);
      neighbors.add(b.id);
    }
  }

  const positionViewport = useCallback((anchor: ZoomAnchor, scale: number) => {
    const view = viewport.current;
    const area = scrollSize.current;
    if (!view || !area) return;
    view.scrollLeft = area.offsetLeft + anchor.point.x * scale - anchor.x;
    view.scrollTop = area.offsetTop + anchor.point.y * scale - anchor.y;
  }, []);

  useLayoutEffect(() => {
    const anchor = zoomAnchor.current;
    if (!anchor) return;
    zoomAnchor.current = null;
    positionViewport(anchor, zoom);
  }, [zoom, positionViewport]);

  const firstLayout = useRef(true);
  useLayoutEffect(() => {
    if (!firstLayout.current) return;
    firstLayout.current = false;
    const view = viewport.current;
    const hub = layout.hub && layout.positions.get(layout.hub);
    if (view && hub) positionViewport({ point: hub, x: view.clientWidth / 2, y: view.clientHeight / 2 }, initialZoom());
  }, [layout, positionViewport]);

  useLayoutEffect(() => {
    const view = viewport.current;
    const area = scrollSize.current;
    const point = activeNode ? layout.positions.get(activeNode) : geometry.find(item => item.link.id === activeEdge)?.label;
    if (!view || !area || !point || !view.clientWidth) return;
    const scale = area.clientWidth / layout.width;
    const padding = Math.min(96 * scale, view.clientWidth / 4);
    const x = area.offsetLeft + point.x * scale - view.scrollLeft;
    const y = area.offsetTop + point.y * scale - view.scrollTop;
    view.scrollLeft += x - Math.max(padding, Math.min(x, view.clientWidth - padding));
    view.scrollTop += y - Math.max(padding, Math.min(y, view.clientHeight - padding));
  }, [activeEdge, activeNode, geometry, layout]);

  const zoomAt = useCallback((next: number, clientX?: number, clientY?: number) => {
    const view = viewport.current;
    const area = scrollSize.current;
    const scale = Math.max(minZoom, Math.min(maxZoom, next));
    if (!view || !area || zoom === scale) return;
    const rect = view.getBoundingClientRect();
    const x = clientX == null ? view.clientWidth / 2 : clientX - rect.left;
    const y = clientY == null ? view.clientHeight / 2 : clientY - rect.top;
    zoomAnchor.current = { x, y, point: { x: (view.scrollLeft + x - area.offsetLeft) / zoom, y: (view.scrollTop + y - area.offsetTop) / zoom } };
    setZoom(scale);
  }, [zoom]);

  useEffect(() => {
    const view = viewport.current;
    if (!view) return;
    function wheel(event: WheelEvent) {
      if ((!event.ctrlKey && !event.metaKey) || !event.deltaY) return;
      event.preventDefault();
      zoomAt(zoom * (event.deltaY > 0 ? 1 / zoomStep : zoomStep), event.clientX, event.clientY);
    }
    view.addEventListener('wheel', wheel, { passive: false });
    return () => view.removeEventListener('wheel', wheel);
  }, [zoom, zoomAt]);

  function fitGraph() {
    const view = viewport.current;
    if (!view?.clientWidth || !view.clientHeight) return;
    const scale = Math.max(minZoom, Math.min(1, (view.clientWidth - 8) / layout.width, (view.clientHeight - 8) / layout.height));
    const anchor = { point: { x: layout.width / 2, y: layout.height / 2 }, x: view.clientWidth / 2, y: view.clientHeight / 2 };
    if (scale === zoom) positionViewport(anchor, scale);
    else {
      zoomAnchor.current = anchor;
      setZoom(scale);
    }
  }

  function startPan(event: PointerEvent<HTMLDivElement>) {
    if (event.pointerType !== 'mouse' || event.button !== 0 || !(event.target instanceof Element)
      || event.target.closest('button, .logical-link-hit')) return;
    const view = event.currentTarget;
    const bounds = view.getBoundingClientRect();
    if (event.clientX - bounds.left >= view.clientWidth || event.clientY - bounds.top >= view.clientHeight) return;
    drag.current = { id: event.pointerId, x: event.clientX, y: event.clientY,
      left: view.scrollLeft, top: view.scrollTop, moved: false };
    view.setPointerCapture(event.pointerId);
  }

  function movePan(event: PointerEvent<HTMLDivElement>) {
    const state = drag.current;
    if (!state || state.id !== event.pointerId) return;
    const dx = event.clientX - state.x;
    const dy = event.clientY - state.y;
    if (!state.moved && Math.hypot(dx, dy) < 4) return;
    if (!state.moved) {
      state.moved = true;
      setPanning(true);
    }
    event.currentTarget.scrollLeft = state.left - dx;
    event.currentTarget.scrollTop = state.top - dy;
  }

  function stopPan() {
    if (!drag.current) return;
    drag.current = null;
    setPanning(false);
  }

  function finishPan(event: PointerEvent<HTMLDivElement>) {
    const state = drag.current;
    if (state?.id === event.pointerId && !state.moved && focusActive) onReset();
    stopPan();
  }

  const percent = Math.round(zoom * 100);
  return <>
    <header className="logical-graph-toolbar">
      {heading}
      <div className="logical-graph-actions" role="group" aria-label="그래프 확대 및 축소">
        <Button type="button" variant="outline" size="icon" aria-label="축소" disabled={zoom <= minZoom} onClick={() => zoomAt(zoom / zoomStep)}><Minus /></Button>
        <Button type="button" variant="ghost" className="logical-scale" aria-label={'현재 ' + percent + '%, 100% 보기'} title="100% 보기" onClick={() => zoomAt(1)}>{percent}%</Button>
        <Button type="button" variant="outline" size="icon" aria-label="확대" disabled={zoom >= maxZoom} onClick={() => zoomAt(zoom * zoomStep)}><Plus /></Button>
        <Button type="button" variant="outline" size="sm" aria-label="전체 맞춤" onClick={fitGraph}><Maximize2 /> 전체 맞춤</Button>
        {focusActive && <Button type="button" variant="ghost" size="sm" onClick={onReset}><X /> 강조 해제</Button>}
      </div>
    </header>
    <div ref={viewport} className={'logical-graph-viewport' + (panning ? ' is-panning' : '')} role="region"
      aria-label="스크롤 가능한 네트워크 그래프" tabIndex={0}
      onPointerDown={startPan} onPointerMove={movePan} onPointerUp={finishPan} onPointerCancel={stopPan} onLostPointerCapture={stopPan}
      onKeyDown={event => {
        if (event.key === 'Escape' && focusActive) onReset();
        if (event.target !== event.currentTarget || !['+', '=', '-'].includes(event.key)) return;
        event.preventDefault();
        zoomAt(zoom * (event.key === '-' ? 1 / zoomStep : zoomStep));
      }}>
      <div className="logical-scroll-size" ref={scrollSize} style={{ width: layout.width * zoom, height: layout.height * zoom }}>
        <div className="logical-graph-scene" style={{ width: layout.width, height: layout.height, transform: 'scale(' + zoom + ')' }}>
          <svg className="logical-link-layer" width={layout.width} height={layout.height} aria-hidden="true">
            {geometry.map(({ link, path, label }) => {
              const state = highlightedLinks.has(link.id) ? 'active' : focusActive ? 'muted' : 'normal';
              return <g key={link.id} className={'logical-link is-' + state}>
                <path className="logical-link-line" d={path} vectorEffect="non-scaling-stroke" />
                <path className="logical-link-hit" d={path} onClick={() => {
                  const button = linkButtons.current.get(link.id);
                  if (button) onEdge(link.id, button);
                }} />
                {(label.x !== label.anchor.x || label.y !== label.anchor.y) && <line className="logical-label-guide"
                  x1={label.anchor.x} y1={label.anchor.y} x2={label.x} y2={label.y} />}
              </g>;
            })}
          </svg>
          {geometry.map(({ link, counts, label }) => {
            const state = highlightedLinks.has(link.id) ? 'active' : focusActive ? 'muted' : 'normal';
            return <button key={link.id} type="button" className={'logical-edge is-' + state}
              style={{ left: label.x, top: label.y }} aria-pressed={link.id === activeEdge}
              ref={control => {
                if (control) linkButtons.current.set(link.id, control);
                else linkButtons.current.delete(link.id);
              }}
              aria-label={linkAccessLabel(link, source)} title={linkAccessLabel(link, source)} onClick={event => onEdge(link.id, event.currentTarget)}>
              {counts.map((count, index) => {
                const { id, from, to } = link.directions[index];
                const direction = from.id === to.id ? '내부' : from.id === activeNode ? '발신' : '수신';
                return <span key={id}>
                  {activeNode && state === 'active' && <small>{direction}</small>}{count}
                </span>;
              })}
            </button>;
          })}
          {nodes.map(node => {
            const type = node.asset?.assetType as keyof typeof assetIcons | undefined;
            const Icon = node.kind === 'external' ? Globe2 : node.kind === 'group' ? Radio : node.kind === 'wan' ? Router
              : type ? assetIcons[type] ?? Laptop : Laptop;
            const point = layout.positions.get(node.id)!;
            const summary = traffic.get(node.id);
            const diameter = diameters.get(node.id)!;
            const label = node.address || node.label;
            const ipv6 = node.address?.includes(':');
            const fontSize = Math.min(15, diameter * .88 / (Math.max(7, ipv6 ? 13 : label.length) * .61));
            const selected = node.id === activeNode || node.id === selectedLink?.a.id || node.id === selectedLink?.b.id;
            const state = selected ? ' is-highlighted' : neighbors.has(node.id) ? ' is-neighbor' : focusActive ? ' is-muted' : '';
            const totals = 'TX ' + formatBytes(summary?.tx) + ' · RX ' + formatBytes(summary?.rx);
            const description = nodeAccessLabel(node);
            return <button key={node.id} type="button" className={'logical-node is-' + node.kind + (type === 'ROUTER' || type === 'FIREWALL' ? ' is-gateway' : '') + state}
              style={{ left: point.x, top: point.y, width: diameter, height: diameter }}
              aria-label={description} aria-pressed={node.id === activeNode} title={description + (source === 'asus' ? '' : ' · ' + totals)}
              onClick={event => onNode(node.id, event.currentTarget)}>
              <Icon size={16} strokeWidth={1.8} aria-hidden="true" />
              <strong className={'logical-node-address' + (node.address ? ' is-ip' : '')} style={{ fontSize }}>
                {ipv6 ? label.split(/(?<=:)(?!:)/).map((part, index) => <span key={index}>{index > 0 && <wbr />}{part}</span>) : label}
              </strong>
              {source !== 'asus' && <span className="logical-node-traffic">
                <span>TX <b>{formatBytes(summary?.tx)}</b></span><span>RX <b>{formatBytes(summary?.rx)}</b></span>
              </span>}
            </button>;
          })}
        </div>
      </div>
    </div>
  </>;
}
