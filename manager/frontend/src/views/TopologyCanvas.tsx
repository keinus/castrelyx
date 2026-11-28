import { Maximize2, Minus, Plus, RotateCcw } from 'lucide-react';
import { useLayoutEffect, useMemo, useRef, useState, type CSSProperties, type KeyboardEvent, type PointerEvent, type ReactNode } from 'react';
import { Button } from '@/components/ui/button';
import type { Point } from '../lib/logicalLayout';

export type { Point } from '../lib/logicalLayout';
export type CanvasBounds = Point & { width: number; height: number };
export type CanvasScene = { positions: ReadonlyMap<string, Point>; bounds: CanvasBounds; moving: boolean; textScale: number };

type Camera = Point & { zoom: number };
type Gesture = { pointer: number; start: Point; origin: Point; node?: string; moved: boolean };
const zoomStep = 1.23;
const minZoom = .1;
const maxZoom = 2.5;
const emptyPoint = { x: 0, y: 0 };

function readPositions(key: string): Map<string, Point> {
  const positions = new Map<string, Point>();
  try {
    const entries = JSON.parse(sessionStorage.getItem(key) ?? '[]');
    if (Array.isArray(entries)) {
      for (const entry of entries) {
        if (!Array.isArray(entry)) continue;
        const [id, point] = entry;
        if (typeof id === 'string' && Number.isFinite(point?.x) && Number.isFinite(point?.y)) positions.set(id, point);
      }
    }
  } catch { /* The map also works when browser storage is unavailable. */ }
  return positions;
}

function boundingBox(positions: ReadonlyMap<string, Point>, margin: Point): CanvasBounds {
  if (!positions.size) return { ...emptyPoint, width: 1, height: 1 };
  let left = Infinity, top = Infinity, right = -Infinity, bottom = -Infinity;
  for (const { x, y } of positions.values()) {
    left = Math.min(left, x);
    right = Math.max(right, x);
    top = Math.min(top, y);
    bottom = Math.max(bottom, y);
  }
  return { x: left - margin.x, y: top - margin.y, width: right - left + 2 * margin.x, height: bottom - top + 2 * margin.y };
}

function fittedCamera(size: Point, bounds: CanvasBounds, anchor?: Point, readableZoom = .75, ceiling = 1): Camera {
  const fit = Math.min(ceiling, Math.max(1, size.x - 24) / bounds.width, Math.max(1, size.y - 24) / bounds.height);
  const center = anchor && fit < readableZoom ? anchor : { x: bounds.x + bounds.width / 2, y: bounds.y + bounds.height / 2 };
  const zoom = anchor ? Math.max(readableZoom, fit) : fit;
  return { zoom, x: size.x / 2 - center.x * zoom, y: size.y / 2 - center.y * zoom };
}

function zoomAround(camera: Camera, zoom: number, point: Point): Camera {
  zoom = Math.max(Math.min(minZoom, camera.zoom), Math.min(maxZoom, zoom));
  const ratio = zoom / camera.zoom;
  return { zoom, x: point.x - (point.x - camera.x) * ratio, y: point.y - (point.y - camera.y) * ratio };
}

function keepInView(camera: Camera, size: Point, point: Point, width: number, height: number): Camera {
  const x = camera.x + point.x * camera.zoom, y = camera.y + point.y * camera.zoom;
  const padX = Math.min(size.x / 2, (width / 2 + 8) * camera.zoom);
  const padY = Math.min(size.y / 2, (height / 2 + 24) * camera.zoom);
  const dx = Math.min(size.x - padX, Math.max(padX, x)) - x;
  const dy = Math.min(size.y - padY, Math.max(padY, y)) - y;
  return dx || dy ? { ...camera, x: camera.x + dx, y: camera.y + dy } : camera;
}

function wheelPan(delta: number, start: number, end: number, viewportSize: number) {
  return delta > 0 ? -Math.min(delta, Math.max(0, end - viewportSize)) : Math.min(-delta, Math.max(0, -start));
}

const arrows: Record<string, Point> = {
  ArrowLeft: { x: -1, y: 0 }, ArrowRight: { x: 1, y: 0 }, ArrowUp: { x: 0, y: -1 }, ArrowDown: { x: 0, y: 1 }
};

export function TopologyCanvas({ automatic, storageKey, margin, hub, label, frameKey, readableZoom, heading, actions, selection, onClear, children, fixedFrame, onFit }: {
  automatic: ReadonlyMap<string, Point>; storageKey: string; margin: Point; hub?: string; label: string; frameKey: string;
  heading?: ReactNode; actions?: ReactNode; selection?: string; onClear?: () => void; readableZoom?: number;
  fixedFrame?: CanvasBounds; onFit?: () => void;
  children: (scene: CanvasScene) => ReactNode;
}) {
  const key = 'castrelyx.topology.v1.' + storageKey;
  const view = useRef<HTMLDivElement>(null);
  const [saved, setSaved] = useState(() => readPositions(key));
  const [preview, setPreview] = useState<{ id: string; point: Point } | null>(null);
  const [camera, setCamera] = useState<Camera>({ ...emptyPoint, zoom: 1 });
  const [size, setSize] = useState(emptyPoint);
  const previousSize = useRef(emptyPoint);
  const [panning, setPanning] = useState(false);
  const gesture = useRef<Gesture | null>(null);
  const suppressClick = useRef(false);
  const framing = useRef<'initial' | 'fit' | 'manual'>('initial');
  const lastFrame = useRef(frameKey);
  const positions = useMemo(() => {
    const points = new Map(automatic);
    for (const [id, point] of saved) if (points.has(id)) points.set(id, point);
    if (preview && points.has(preview.id)) points.set(preview.id, preview.point);
    return points;
  }, [automatic, saved, preview]);
  const bounds = useMemo(() => fixedFrame ?? boundingBox(positions, margin), [positions, margin, fixedFrame]);
  const anchor = hub ? positions.get(hub) : undefined;
  const moving = Boolean(preview);
  const textScale = Math.max(1, Math.min(1.8, 1 / camera.zoom));
  const drawing = useMemo(() => children({ positions, bounds, moving, textScale }), [children, positions, bounds, moving, textScale]);

  function save(next: Map<string, Point>) {
    setSaved(next);
    try {
      if (next.size) sessionStorage.setItem(key, JSON.stringify([...next]));
      else sessionStorage.removeItem(key);
    } catch { /* Keep the current layout in memory. */ }
  }

  useLayoutEffect(() => {
    const draggedNode = gesture.current?.node;
    if (draggedNode && !automatic.has(draggedNode)) {
      gesture.current = null;
      setPreview(null);
    }
  }, [automatic]);

  useLayoutEffect(() => {
    const element = view.current;
    if (!element) return;
    function measure() {
      const x = element!.clientWidth, y = element!.clientHeight;
      setSize(old => old.x === x && old.y === y ? old : { x, y });
    }
    measure();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    return () => observer.disconnect();
  }, []);

  useLayoutEffect(() => {
    if (lastFrame.current !== frameKey) {
      lastFrame.current = frameKey;
      framing.current = 'initial';
    }
    if (!size.x || !size.y || framing.current === 'manual') return;
    setCamera(fittedCamera(size, bounds, framing.current === 'initial' ? anchor : undefined, readableZoom, fixedFrame ? maxZoom : 1));
  }, [size, bounds, anchor, frameKey, readableZoom, fixedFrame]);

  useLayoutEffect(() => {
    if (!size.x || !size.y || !view.current) return;
    const old = previousSize.current;
    previousSize.current = size;
    const selected = selection ? view.current.querySelector<HTMLElement>('[data-topology-selected="true"]') : null;
    setCamera(current => {
      const resized = old.x && old.y && framing.current === 'manual' && old !== size
        ? { ...current, x: current.x + (size.x - old.x) / 2, y: current.y + (size.y - old.y) / 2 } : current;
      return selected ? keepInView(resized, size, { x: selected.offsetLeft, y: selected.offsetTop }, selected.offsetWidth, selected.offsetHeight) : resized;
    });
  }, [selection, size]);

  useLayoutEffect(() => {
    const element = view.current;
    if (!element) return;
    function wheel(event: WheelEvent) {
      if (gesture.current) return;
      const rect = element!.getBoundingClientRect();
      if (event.ctrlKey || event.metaKey) {
        if (!event.deltaY) return;
        setCamera(current => zoomAround(current, current.zoom * (event.deltaY > 0 ? 1 / zoomStep : zoomStep),
          { x: event.clientX - rect.left, y: event.clientY - rect.top }));
      } else {
        const origin = element!.firstElementChild!.getBoundingClientRect();
        const unit = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? rect.height : 1;
        const horizontal = event.shiftKey && !event.deltaX;
        const x = origin.left - rect.left + bounds.x * camera.zoom, y = origin.top - rect.top + bounds.y * camera.zoom;
        const horizontalDelta = (horizontal ? event.deltaY : event.deltaX) * unit;
        const dx = camera.zoom > 1 ? -horizontalDelta : wheelPan(horizontalDelta, x, x + bounds.width * camera.zoom, rect.width);
        const dy = wheelPan((horizontal ? 0 : event.deltaY) * unit, y, y + bounds.height * camera.zoom, rect.height);
        if (!dx && !dy) return;
        setCamera(current => ({ ...current, x: current.x + dx, y: current.y + dy }));
      }
      event.preventDefault();
      framing.current = 'manual';
    }
    element.addEventListener('wheel', wheel, { passive: false });
    return () => element.removeEventListener('wheel', wheel);
  }, [bounds, camera.zoom]);

  function zoomTo(zoom: number) {
    framing.current = 'manual';
    setCamera(current => zoomAround(current, zoom, { x: size.x / 2, y: size.y / 2 }));
  }

  function start(event: PointerEvent<HTMLDivElement>) {
    if (gesture.current || event.button !== 0 || !event.isPrimary || !(event.target instanceof Element)) return;
    suppressClick.current = false;
    const button = event.target.closest<HTMLElement>('[data-topology-node]');
    const id = button?.dataset.topologyNode;
    if (fixedFrame && event.target.closest('[role="button"]') || !id && event.target.closest('button, [data-topology-link]')) return;
    const origin = id ? positions.get(id) : camera;
    if (!origin) return;
    gesture.current = { pointer: event.pointerId, start: { x: event.clientX, y: event.clientY }, origin, node: id, moved: false };
    (button ?? event.currentTarget).setPointerCapture(event.pointerId);
  }

  function move(event: PointerEvent<HTMLDivElement>) {
    const drag = gesture.current;
    if (!drag || drag.pointer !== event.pointerId) return;
    const dx = event.clientX - drag.start.x, dy = event.clientY - drag.start.y;
    if (!drag.moved && Math.hypot(dx, dy) < 5) return;
    drag.moved = true;
    framing.current = 'manual';
    if (drag.node) {
      setPreview({ id: drag.node, point: { x: drag.origin.x + dx / camera.zoom, y: drag.origin.y + dy / camera.zoom } });
    } else {
      setPanning(true);
      setCamera(current => ({ ...current, x: drag.origin.x + dx, y: drag.origin.y + dy }));
    }
  }

  function finish(event: PointerEvent<HTMLDivElement>, cancel = false) {
    const drag = gesture.current;
    if (!drag || drag.pointer !== event.pointerId) return;
    gesture.current = null;
    suppressClick.current = drag.moved;
    if (!cancel && drag.node && drag.moved && automatic.has(drag.node)) {
      save(new Map(saved).set(drag.node, {
        x: drag.origin.x + (event.clientX - drag.start.x) / camera.zoom,
        y: drag.origin.y + (event.clientY - drag.start.y) / camera.zoom
      }));
    } else if (!cancel && !drag.moved) {
      if (!drag.node) onClear?.();
      else if (event.pointerType === 'touch' && event.target instanceof Element) {
        // A captured touch can end without a compatibility click. Activate a tap exactly once.
        suppressClick.current = true;
        event.target.closest<HTMLButtonElement>('[data-topology-node]')?.click();
      }
    }
    setPreview(null);
    setPanning(false);
  }

  function keyDown(event: KeyboardEvent<HTMLDivElement>) {
    if (event.key === 'Escape') { onClear?.(); return; }
    if (event.altKey || event.ctrlKey || event.metaKey) return;
    const button = (event.target as HTMLElement).closest<HTMLElement>('[data-topology-node]');
    const id = button?.dataset.topologyNode;
    if (id && fixedFrame) return;
    const direction = arrows[event.key];
    if (direction && (id || event.target === event.currentTarget)) {
      event.preventDefault();
      framing.current = 'manual';
      const step = event.shiftKey ? 48 : 16;
      const point = id && positions.get(id);
      if (id && point && button) {
        const next = { x: point.x + direction.x * step, y: point.y + direction.y * step };
        save(new Map(saved).set(id, next));
        setCamera(current => keepInView(current, size, next, button.offsetWidth, button.offsetHeight));
      } else setCamera(current => ({ ...current, x: current.x - direction.x * step, y: current.y - direction.y * step }));
    } else if (event.target === event.currentTarget && ['+', '=', '-'].includes(event.key)) {
      event.preventDefault();
      zoomTo(camera.zoom * (event.key === '-' ? 1 / zoomStep : zoomStep));
    }
  }

  const percent = Math.round(camera.zoom * 100);
  return <>
    <div className="topology-canvas-tools">
      {heading}
      {!fixedFrame && <span className="topology-gesture-hint" title="노드에 초점을 두고 방향키로 이동할 수 있습니다. Shift와 함께 누르면 더 멀리 이동합니다.">노드 끌기 · 빈 곳을 끌어 화면 이동</span>}
      <div className="topology-canvas-actions" role="group" aria-label="그래프 보기 설정">
        {actions}
        <Button type="button" variant="outline" size="icon" aria-label="축소" disabled={camera.zoom <= minZoom} onClick={() => zoomTo(camera.zoom / zoomStep)}><Minus /></Button>
        <Button type="button" variant="ghost" className="topology-scale" aria-label={'현재 ' + percent + '%, 100% 보기'} title="100% 보기" onClick={() => zoomTo(1)}>{percent}%</Button>
        <Button type="button" variant="outline" size="icon" aria-label="확대" disabled={camera.zoom >= maxZoom} onClick={() => zoomTo(camera.zoom * zoomStep)}><Plus /></Button>
        <Button type="button" variant="outline" size="sm" onClick={() => {
          framing.current = 'fit';
          onFit?.();
          setCamera(fittedCamera(size, bounds, undefined, undefined, fixedFrame ? maxZoom : 1));
          view.current?.scrollIntoView?.({ block: 'nearest', inline: 'nearest' });
        }}><Maximize2 />전체 맞춤</Button>
        {!fixedFrame && <Button type="button" variant="ghost" size="sm" aria-label="배치 초기화" title="배치 초기화" disabled={!saved.size}
          onClick={() => { framing.current = 'initial'; save(new Map()); }}><RotateCcw /><span className="topology-control-caption">배치 초기화</span></Button>}
      </div>
    </div>
    <div className={'topology-canvas-viewport' + (panning || preview ? ' is-dragging' : '') + (camera.zoom < .42 ? ' is-overview' : '')} role="region" aria-label={label}
      ref={view} tabIndex={0} onPointerDown={start} onPointerMove={move} onPointerUp={event => finish(event)}
      onPointerCancel={event => finish(event, true)} onLostPointerCapture={event => finish(event, true)} onKeyDown={keyDown}
      onClickCapture={event => {
        if (event.detail && suppressClick.current) { event.stopPropagation(); event.preventDefault(); suppressClick.current = false; }
      }}
      onFocusCapture={event => {
        // Keep keyboard traversal within the viewport without letting native focus scroll the transformed scene.
        const target = event.target;
        if (gesture.current || target === event.currentTarget || !target.matches(':focus-visible')) return;
        const rect = target.getBoundingClientRect(), frame = event.currentTarget.getBoundingClientRect();
        const dx = Math.max(0, frame.left + 4 - rect.left) - Math.max(0, rect.right - frame.right + 4);
        const dy = Math.max(0, frame.top + 4 - rect.top) - Math.max(0, rect.bottom - frame.bottom + 4);
        if (dx || dy) {
          framing.current = 'manual';
          setCamera(current => ({ ...current, x: current.x + dx, y: current.y + dy }));
        }
      }}>
      <div className="topology-canvas-scene" style={{ transform: 'translate(' + camera.x + 'px,' + camera.y + 'px) scale(' + camera.zoom + ')',
        '--topology-inverse-zoom': 1 / camera.zoom, '--topology-text-scale': textScale } as CSSProperties}>
        {drawing}
      </div>
    </div>
  </>;
}
