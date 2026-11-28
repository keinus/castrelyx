import { ArrowRight, CircleHelp, RefreshCw, Search, ShieldBan, X } from 'lucide-react';
import { useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode, type Ref } from 'react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { api } from '../lib/api';
import { buildLogicalGraph, edgeAccessLabel, edgeCountLabel, endpointLabel, linkAccessLabel,
  type LogicalLink, type LogicalNode, type LogicalSource, type LogicalTopology } from '../lib/logicalTopology';
import { composeLogicalMap, inferLogicalStructure, relationLabels, type StructureRelation } from '../lib/logicalStructure';
import { formatBytes, logicalNodeTraffic, maxTrafficDiameter, minTrafficDiameter, type NodeTraffic } from '../lib/logicalTraffic';
import type { NetworkTopology } from '../lib/networkTopology';
import type { Asset } from '../lib/types';
import { useRemoteData } from '../lib/useRemoteData';
import { LogicalNetworkGraph } from './LogicalNetworkGraph';
import { LogicalStructureMap } from './LogicalStructureMap';
import './logical-topology.css';

const fetchZeek = () => api.logicalTopology('zeek');
const fetchCombined = () => api.logicalTopology('combined');
const fetchAsus = () => api.logicalTopology('asus');
const fetchInventory = () => api.logicalInventory();
const timeFormat = new Intl.DateTimeFormat('ko-KR', { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23', timeZone: 'Asia/Seoul' });
const number = new Intl.NumberFormat('ko-KR');
const recordsPerPage = 15;

export default function LogicalTopologyView({ assets, username }: { assets: Asset[]; username: string }) {
  const [source, setSource] = useState<LogicalSource>('combined');
  const [group, setGroup] = useState(false);
  const [query, setQuery] = useState('');
  const traffic = useRemoteData(source === 'combined' ? fetchCombined : source === 'zeek' ? fetchZeek : fetchAsus, '통신 기록을 불러오지 못했습니다.');
  const inventory = useRemoteData(fetchInventory, '망 구조 수집값을 불러오지 못했습니다.');
  const { reload } = traffic;
  const { reload: reloadInventory } = inventory;
  useEffect(() => {
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'hidden') return;
      void reload();
      void reloadInventory();
    }, 60_000);
    return () => window.clearInterval(timer);
  }, [reload, reloadInventory]);
  return <div className="topology-workspace logical-topology">
    <div className="logical-controls">
      <div className="logical-source" role="group" aria-label="통신 기록 출처">
        <button type="button" aria-label="Zeek + ASUS Connections" aria-pressed={source === 'combined'} onClick={() => setSource('combined')}>
          Zeek + ASUS<span className="logical-wide-label">Connections</span>
        </button>
        <button type="button" aria-label="Zeek 연결 기록" aria-pressed={source === 'zeek'} onClick={() => setSource('zeek')}>
          Zeek<span className="logical-wide-label">연결 기록</span>
        </button>
        <button type="button" aria-label="ASUS 차단 트래픽" aria-pressed={source === 'asus'} onClick={() => setSource('asus')}>
          <ShieldBan size={15} aria-hidden="true" />ASUS 차단<span className="logical-wide-label">트래픽</span>
        </button>
      </div>
      <label className="topology-search logical-search"><Search size={16} aria-hidden="true" />
        <Input type="search" form="logical-map-search" aria-label="통신 검색" placeholder="장비, IP·대역, 인터페이스, 포트" value={query} onChange={event => setQuery(event.target.value)} />
      </label>
      <label className="logical-group-option">
        <input type="checkbox" aria-label="멀티캐스트·브로드캐스트 포함" checked={group} onChange={event => setGroup(event.target.checked)} />
        <span className="logical-wide-label">멀티캐스트·브로드캐스트 포함</span><span className="logical-narrow-label">그룹 통신 포함</span>
      </label>
    </div>
    <LogicalConnections key={source} source={source} storageKey={JSON.stringify([username, 'logical', source])} assets={assets} query={query.trim().toLowerCase()}
      includeGroups={group} traffic={traffic} inventory={inventory.data} inventoryError={inventory.error} inventoryLoading={inventory.loading}
      reloadInventory={reloadInventory} />
  </div>;
}

function LogicalConnections({ source, storageKey, assets, query, includeGroups, traffic, inventory, inventoryError, inventoryLoading, reloadInventory }: {
  source: LogicalSource; storageKey: string; assets: Asset[]; query: string; includeGroups: boolean;
  traffic: ReturnType<typeof useRemoteData<LogicalTopology>>;
  inventory: NetworkTopology | null; inventoryError: string; inventoryLoading: boolean;
  reloadInventory: () => Promise<void>;
}) {
  const { data: fetched, loading, error, reload } = traffic;
  const data = fetched?.source === source && Date.now() - fetched.untilMs <= 600000 ? fetched : undefined;
  const [selection, setSelection] = useState('');
  const [nodeSelection, setNodeSelection] = useState('');
  const viewKey = 'castrelyx.logical.view.' + storageKey;
  const [view, setView] = useState<'structure' | 'traffic'>(() => {
    try { return sessionStorage.getItem(viewKey) === 'traffic' ? 'traffic' : 'structure'; }
    catch { return 'structure'; }
  });
  const [expanded, setExpanded] = useState(false);
  const detail = useRef<HTMLElement>(null);
  const map = useRef<HTMLElement>(null);
  const lastControl = useRef<Element>(null);
  const focusPending = useRef(false);
  const blocked = source === 'asus';

  const structure = useMemo(() => inferLogicalStructure(inventory, assets, Date.now()), [inventory, assets, fetched, inventoryError, error]);
  const full = useMemo(() => {
    const observations = data ?? { source, records: [], fromMs: 0, untilMs: 0, limited: false };
    return composeLogicalMap(structure, buildLogicalGraph(observations, assets, '', includeGroups, structure), '');
  }, [data, source, assets, includeGroups, structure]);
  const filtered = useMemo(() => {
    if (!query) return full;
    const observations = data ?? { source, records: [], fromMs: 0, untilMs: 0, limited: false };
    return composeLogicalMap(structure, buildLogicalGraph(observations, assets, query, includeGroups, structure), query);
  }, [full, data, source, assets, query, includeGroups, structure]);
  const hasStructure = full.relations.length > 0 || structure.nodes.size > 0;
  const schematic = hasStructure && view === 'structure';
  const graph = schematic ? full : filtered;
  const matches = useMemo(() => new Set(filtered.links.flatMap(l => [l.a.id, l.b.id])), [filtered]);
  const { edges, links, relations } = graph;
  const [overlay, setOverlay] = useState<boolean | null>(null);
  const showTraffic = !relations.length || (overlay ?? (blocked || Boolean(query) || includeGroups));
  const nodes = useMemo(() => {
    if (!schematic && showTraffic) return graph.nodes;
    const attached = new Set(relations.flatMap(r => [r.a.id, r.b.id]));
    return graph.nodes.filter(n => attached.has(n.id) || structure.nodes.has(n.id));
  }, [schematic, showTraffic, graph.nodes, relations, structure]);
  const nodeTraffic = useMemo(() => !blocked ? logicalNodeTraffic(graph.edges) : new Map<string, NodeTraffic>(), [graph, blocked]);
  const totalRecords = edges.reduce((total, edge) => total + edge.records.length, 0);
  const activeNode = (schematic ? graph.nodes : nodes).find(node => node.id === nodeSelection);
  const nearby = activeNode ? links.filter(link => link.a.id === activeNode.id || link.b.id === activeNode.id) : [];
  const selected = links.find(link => link.id === selection);
  const relation = relations.find(r => r.id === selection);
  const structuralPeers = activeNode ? relations.filter(r => r.a.id === activeNode.id || r.b.id === activeNode.id) : [];
  const detailOpen = Boolean(selected || relation || activeNode && (!schematic || expanded));
  const selectedId = selected?.id ?? relation?.id;
  const activeNodeId = activeNode?.id;
  const zeekCount = edges.reduce((sum, edge) => sum + edge.zeekCount, 0);
  const asusCount = edges.reduce((sum, edge) => sum + edge.asusCount, 0);
  const coverage = data?.asusCoverage;

  useLayoutEffect(() => {
    const panel = detail.current;
    if (!detailOpen || !panel || !focusPending.current) return;
    focusPending.current = false;
    panel.focus({ preventScroll: true });
    if (window.matchMedia?.('(max-width: 740px)').matches) panel.scrollIntoView?.({ block: 'nearest' });
  }, [detailOpen, selectedId, activeNodeId]);

  function resetSelection() {
    focusPending.current = false;
    setNodeSelection('');
    setSelection('');
  }

  function closeDetail() {
    if (!detailOpen && !activeNode) return;
    resetSelection();
    const last = lastControl.current;
    const control = last?.isConnected && (last instanceof HTMLElement || last instanceof SVGElement) ? last : map.current;
    control?.focus({ preventScroll: true });
    if (window.matchMedia?.('(max-width: 740px)').matches) control?.scrollIntoView?.({ block: 'nearest' });
  }

  function pickEdge(id: string, control: Element) {
    if (activeNode && !nearby.some(link => link.id === id) && !structuralPeers.some(r => r.id === id)) setNodeSelection('');
    if (selectedId !== id) focusPending.current = true;
    lastControl.current = control;
    setSelection(id);
  }

  function pickNode(id: string, control: Element) {
    setExpanded(false);
    focusPending.current = !schematic && (activeNodeId !== id || Boolean(selectedId));
    lastControl.current = control;
    setNodeSelection(id);
    setSelection('');
  }

  function pickRelatedEdge(id: string) {
    focusPending.current = true;
    setSelection(id);
  }

  function changeView(next: typeof view) {
    resetSelection(); setExpanded(false); setView(next);
    try { sessionStorage.setItem(viewKey, next); } catch { /* The selected view still works in memory. */ }
  }

  const heading = <div className="logical-graph-heading">
    <h3>{relations.length ? '내부 망 구조' : blocked ? '방화벽 차단 그래프' : nodes.length && !links.length ? '관측된 장비' : '관측된 통신'}</h3>
    <div className="logical-legend">
      {relations.some(r => r.kind !== 'member') && <span className="key-structure">수집된 구조</span>}
      {relations.some(r => ['nextHop', 'hostRoute', 'routed'].includes(r.kind)) && <span className="key-route">경로 방향</span>}
      {relations.some(r => r.kind === 'member') && <span className="key-membership">IP 대역 일치</span>}
      {showTraffic && links.length > 0 && <span className="key-flow">{blocked ? '차단 시도' : '관측 통신'}</span>}
    </div>
  </div>;

  return <>
    <div className="logical-window">
      <span><strong>통신 최근 10분</strong>{data && <span className="logical-window-time">{timeFormat.format(data.fromMs)}–{timeFormat.format(data.untilMs)} KST</span>}</span>
      <span className="logical-window-counts">
        {hasStructure && <span className="schematic-modes" role="group" aria-label="논리 연결도 보기">
          <button type="button" aria-pressed={schematic} onClick={() => changeView('structure')}>망 구조도</button>
          <button type="button" aria-pressed={!schematic} onClick={() => changeView('traffic')}>전체 통신 그래프</button>
        </span>}
        {(data || nodes.length > 0) && <>{!schematic && <span><b>{number.format(nodes.length)}</b> 노드</span>}<span>구조 관계 <b>{number.format(relations.length)}</b>개</span>
          {data && <span>통신 링크 <b>{number.format(links.length)}</b>개</span>}
          {data && (blocked ? <span><b>{number.format(totalRecords)}</b> 차단 기록</span> : <>
            <span>Zeek <b>{number.format(zeekCount)}</b>건</span>
            {source === 'combined' && <span>ASUS <b>{number.format(asusCount)}</b>건</span>}
          </>)}
          {!includeGroups && Boolean(graph?.groupRecords) && <span>그룹 통신 <b>{number.format(graph?.groupRecords ?? 0)}</b>건 숨김</span>}
        </>}
      </span>
      <Button className="logical-refresh" variant="outline" type="button" aria-label="새로고침" title="새로고침" disabled={loading} onClick={() => {
        void reload();
        void reloadInventory();
      }}>
        <RefreshCw aria-hidden="true" /><span className="logical-wide-label">새로고침</span>
      </Button>
    </div>
    {error && <p className="topology-notice is-warning" role="alert">{error}{data && ' 마지막으로 조회한 시간 범위가 표시됩니다.'}</p>}
    {inventoryError && <p className="topology-notice is-warning" role="alert">{inventoryError}</p>}
    {Boolean(inventory?.unavailable?.length) && <p className="topology-notice is-warning" role="status">{inventory!.unavailable!.join(', ')} 자료를 불러오지 못했습니다.</p>}
    {structure.staleSections > 0 && <p className="topology-notice" role="status">수집 시각이 유효 범위를 벗어난 망 자료 {structure.staleSections}개를 제외했습니다.</p>}
    {data?.limited && <p className="topology-notice is-warning" role="status">수집원별로 최근 5,000건까지 표시합니다.</p>}
    <div className={`logical-layout${detailOpen ? ' has-detail' : ''}${schematic ? ' is-schematic' : ''}`}>
      <section ref={map} tabIndex={-1} className={`logical-map ${blocked ? 'is-blocked' : ''}`} aria-label="논리적 통신 연결도">
        {schematic ? <LogicalStructureMap nodes={nodes} allNodes={graph.nodes} relations={relations} links={links} query={query} matches={matches}
          selected={activeNode} selectedEdge={selectedId} source={source} storageKey={storageKey} onNode={pickNode} onEdge={pickEdge}
          onClear={closeDetail} onPeer={() => { setSelection(''); setExpanded(false); }} onTrafficView={() => changeView('traffic')}
          onDetails={control => { lastControl.current = control; focusPending.current = true; setSelection(''); setExpanded(true); }} />
        : nodes.length ? <LogicalNetworkGraph heading={heading} query={query} includeGroups={includeGroups} storageKey={storageKey} nodes={nodes} links={showTraffic ? links : []}
          relations={relations} overlayControl={relations.length > 0 && links.length > 0 && <label className="logical-number-toggle">
            <input type="checkbox" checked={showTraffic} onChange={event => { setOverlay(event.target.checked); resetSelection(); }} />통신선 표시
          </label>} traffic={nodeTraffic} source={source} activeEdge={selectedId} activeNode={activeNodeId}
          onEdge={pickEdge} onNode={pickNode} onReset={closeDetail} /> : <>
          <header className="logical-graph-toolbar">{heading}</header>
          <p className="logical-empty" role="status">
            {loading || inventoryLoading ? '최근 망 구조와 통신을 조회하는 중입니다.' : query || (!includeGroups && graph.groupRecords)
              ? '현재 조건에 맞는 망 구조나 통신이 없습니다.' : '최근 10분 동안 표시할 망 구조나 통신 기록이 없습니다.'}
          </p>
        </>}
        {nodes.length > 0 && <div className="logical-coverage">
          {!relations.length && <span>망 소속을 확인할 근거가 없어 관측한 단말만 표시합니다.</span>}
          {Boolean(inventory?.interfaces?.length) && <span>에이전트 인터페이스는 최근 2시간의 최신 상태입니다.</span>}
          {!schematic && !showTraffic && graph.nodes.length > nodes.length && <span>통신선 표시를 켜면 통신에서만 관측된 노드 {graph.nodes.length - nodes.length}개도 보입니다.</span>}
          {!schematic && showTraffic && !blocked && data && <span className="logical-coverage-note" title="조회 시간에 걸친 Zeek 연결의 전체 IP 바이트를 합산합니다. 바이트 미측정은 —로 표시합니다.">
            <CircleHelp size={13} aria-hidden="true" />원 지름 {minTrafficDiameter}–{maxTrafficDiameter}px · Zeek IP 바이트 합계
          </span>}
          {(schematic || showTraffic) && source === 'combined' && data && <span title="ASUS는 1분 간격으로 활성 연결을 관측합니다. 두 수집원에 같은 연결이 포함될 수 있습니다.">
            {coverage?.samples ? `ASUS 스냅샷 ${coverage.samples}회 · ${timeFormat.format(coverage.firstMs ?? data.fromMs)}–${timeFormat.format(coverage.lastMs ?? data.untilMs)} KST` : '최근 10분 ASUS 스냅샷 없음'}
          </span>}
        </div>}
      </section>
      {detailOpen && <CommunicationDetail key={selectedId ?? activeNodeId} link={selected} relation={relation} structuralPeers={structuralPeers}
        notes={graph.notes.get(activeNodeId ?? '') ?? []} source={source} detailRef={detail}
        node={activeNode} traffic={activeNodeId ? nodeTraffic.get(activeNodeId) : undefined} nearby={nearby} onEdge={pickRelatedEdge} onClose={closeDetail} />}
    </div>
  </>;
}

const assetTypeLabels: Record<string, string> = {
  ROUTER: '공유기', FIREWALL: '방화벽', LINUX_SERVER: 'Linux 서버', WINDOWS_SERVER: 'Windows 서버',
  WINDOWS_HOST: 'Windows 호스트', NETWORK_DEVICE: '네트워크 장비'
};

function CommunicationDetail({ link, relation, structuralPeers, notes, source, detailRef, onClose, node, traffic, nearby, onEdge }: {
  link?: LogicalLink; source: LogicalSource; detailRef: Ref<HTMLElement>; onClose: () => void;
  relation?: StructureRelation; structuralPeers: StructureRelation[]; notes: string[];
  node?: LogicalNode; traffic?: NodeTraffic; nearby: LogicalLink[]; onEdge: (id: string) => void;
}) {
  const [direction, setDirection] = useState('');
  const [page, setPage] = useState(0);
  const blocked = source === 'asus';
  const edge = link?.directions.find(item => item.id === direction) ?? link?.directions[0];
  const pages = Math.max(1, Math.ceil((edge?.records.length ?? 0) / recordsPerPage));
  const currentPage = Math.min(page, pages - 1);
  const deviceDetail = node && !edge && !relation;
  const isNetwork = node?.kind === 'subnet' || node?.kind === 'interface' || node?.kind === 'gateway';
  const nodeType = node?.asset?.assetType;
  const nodeDescription = node?.asset?.description?.trim();
  return <section className={`logical-detail ${blocked ? 'is-blocked' : ''}`} aria-label="통신 기록" ref={detailRef} tabIndex={-1}
    onKeyDown={event => {
      if (event.key === 'Escape' && !event.defaultPrevented && !(event.target instanceof HTMLSelectElement)) {
        event.preventDefault();
        onClose();
      }
    }}>
    <header className="logical-panel-header">
      <div><h3>{relation ? '연결 근거' : deviceDetail ? isNetwork ? '망 구조 상세' : '장비 상세' : '통신 기록'}</h3>
        {relation ? <p className="logical-detail-title"><b>{relation.a.label}</b><ArrowRight size={14} aria-hidden="true" /><b>{relation.b.label}</b></p>
        : edge ? <p className="logical-detail-title"><b>{edge.from.label}</b><ArrowRight size={14} aria-hidden="true" /><b>{edge.to.label}</b></p>
        : node && <p className="logical-detail-title"><b>{node.label}</b></p>}</div>
      <Button variant="ghost" size="icon" type="button" aria-label="통신 기록 닫기" title="통신 기록 닫기" onClick={onClose}><X aria-hidden="true" /></Button>
    </header>
    {relation && <div className="logical-proof">
      <strong>{relationLabels[relation.kind]}</strong>
      {relation.kind === 'member' && <p>관측된 IP가 이 대역의 범위에 들어갑니다. 실제 접속 포트는 수집 정보로 확인할 수 없습니다.</p>}
      <ul>{relation.evidence.map(value => <li key={value}>{value}</li>)}</ul>
    </div>}
    {deviceDetail && <>
      <dl className="logical-node-meta">
        {node.address && <DetailValue name="IP 주소">{node.address}</DetailValue>}
        {Boolean(node.aliases?.length) && <DetailValue name="추가 주소">{node.aliases!.join(' / ')}</DetailValue>}
        {node.mac && <DetailValue name="MAC 주소">{node.mac.toUpperCase()}</DetailValue>}
        {node.subtitle && <DetailValue name="관측 위치">{node.subtitle}</DetailValue>}
        {nodeType && <DetailValue name="장비 유형">{assetTypeLabels[nodeType] ?? nodeType}</DetailValue>}
        {node.asset?.location && <DetailValue name="위치">{node.asset.location}</DetailValue>}
        {nodeDescription && <DetailValue name="설명">{nodeDescription}</DetailValue>}
      </dl>
      {notes.length > 0 && <ul className="logical-proof">{notes.map(value => <li key={value}>{value}</li>)}</ul>}
      {structuralPeers.length > 0 && <>
        <h4 className="logical-peer-title">구조 관계 {structuralPeers.length}개</h4>
        <ul className="logical-neighbor-list">{structuralPeers.map(r => <li key={r.id}>
          <button type="button" onClick={() => onEdge(r.id)}><span>{(r.a.id === node.id ? r.b : r.a).label}</span> · {relationLabels[r.kind]}</button>
        </li>)}</ul>
      </>}
      {!structuralPeers.length && !isNetwork && node.kind === 'device' && !notes.length && <p className="logical-proof">망 소속을 확인할 수 있는 인터페이스나 대역 정보가 없습니다.</p>}
      {!blocked && !isNetwork && <div className="logical-device-traffic">
        <dl>
          <DetailValue name="TX · 송신 누적">{formatBytes(traffic?.tx)}</DetailValue>
          <DetailValue name="RX · 수신 누적">{formatBytes(traffic?.rx)}</DetailValue>
        </dl>
        <p>조회 구간에 걸친 Zeek 연결의 전체 IP 바이트 합계</p>
      </div>}
      <h4 className="logical-peer-title">통신 링크 {number.format(nearby.length)}개</h4>
    </>}
    {node && link && <div className="logical-nearby">
      <label>연결 선택 <select value={link.id} onChange={event => onEdge(event.target.value)}>
        <option value="">장비의 링크 {nearby.length}개</option>
        {nearby.map(item => <option key={item.id} value={item.id}>{(item.a.id === node.id ? item.b : item.a).label}</option>)}
      </select></label>
    </div>}
    {link && edge && link.directions.length > 1 && <div className="logical-nearby">
      <label>통신 방향 <select value={edge.id} onChange={event => {
        setDirection(event.target.value);
        setPage(0);
      }}>
        {link.directions.map(item => <option key={item.id} value={item.id}>{edgeAccessLabel(item, source)}</option>)}
      </select></label>
    </div>}
    {edge ? <>
      <dl className="logical-edge-summary">
        {blocked ? <DetailValue name="차단 패킷">{number.format(edge.records.length)}건</DetailValue> : <>
          <DetailValue name="Zeek">{number.format(edge.zeekCount)}건</DetailValue>
          <DetailValue name="ASUS Connections">{number.format(edge.asusCount)}건</DetailValue>
        </>}
        <DetailValue name="프로토콜">{edge.protocols.map(protocol => protocol.toUpperCase()).join(', ') || '—'}</DetailValue>
        {edge.bytes != null && <DetailValue name={blocked ? '차단 패킷 길이 합계' : 'Zeek IP 바이트'}>{formatBytes(edge.bytes)}</DetailValue>}
      </dl>
      <div className="logical-records" tabIndex={0} role="group" aria-label="기록 목록">
        <ul>
          {edge.records.slice(currentPage * recordsPerPage, (currentPage + 1) * recordsPerPage).map((row, index) => {
            const sampled = row.captureSource === 'connections';
            const destination = endpointLabel(row.destinationIp, row.destinationPort, row.protocol);
            const untranslated = row.originalDestinationIp ? endpointLabel(row.originalDestinationIp, row.originalDestinationPort, row.protocol) : destination;
            return <li key={currentPage * recordsPerPage + index}>
              <div className="logical-record-meta"><time>{timeFormat.format(row.startMs)}{row.endMs - row.startMs >= 1000 ? `–${timeFormat.format(row.endMs)}` : ''}</time>
                <span>{sampled ? 'ASUS 관측' : blocked ? 'ASUS 방화벽' : 'Zeek'} · {row.protocol.toUpperCase() || 'IP'}{row.state && <b>{row.state}</b>}</span></div>
              <div className="logical-record-endpoints"><span>{endpointLabel(row.sourceIp, row.sourcePort, row.protocol)}</span><ArrowRight size={13} aria-hidden="true" />
                <span>{destination}</span></div>
              <small>{[row.observer, row.interface, sampled && row.observations != null ? `스냅샷 ${row.observations}회` : '', row.nat,
                untranslated !== destination ? `변환 전 목적지 ${untranslated}` : '', !blocked && (row.bytesOut != null || row.bytesBack != null)
                ? `${row.bytesOut == null ? '—' : formatBytes(row.bytesOut)} 송신 · ${row.bytesBack == null ? '—' : formatBytes(row.bytesBack)} 응답` : ''].filter(Boolean).join(' · ')}</small>
            </li>;
          })}
        </ul>
      </div>
      {pages > 1 && <PageControls label="통신 기록 페이지" page={currentPage} pages={pages} change={setPage} />}
    </> : !relation && <ul className="logical-neighbor-list">
      {nearby.map(item => <li key={item.id}><button type="button" onClick={() => onEdge(item.id)} aria-label={linkAccessLabel(item, source)}>
        {item.directions.map(direction => <span className="logical-neighbor-direction" key={direction.id}>
          <span>{direction.from.label} → {direction.to.label}</span><b>{edgeCountLabel(direction, source)}</b>
        </span>)}
      </button></li>)}
    </ul>}
  </section>;
}

function DetailValue({ name, children }: { name: string; children: ReactNode }) {
  return <div><dt>{name}</dt><dd>{children}</dd></div>;
}

function PageControls({ label, page, pages, change }: { label: string; page: number; pages: number; change: (page: number) => void }) {
  return <nav className="logical-pagination" aria-label={label}>
    <Button variant="outline" size="sm" type="button" disabled={!page} onClick={() => change(page - 1)}>이전</Button>
    <span>{page + 1} / {pages}</span>
    <Button variant="outline" size="sm" type="button" disabled={page + 1 >= pages} onClick={() => change(page + 1)}>다음</Button>
  </nav>;
}
