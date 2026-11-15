import { ArrowRight, CircleHelp, RefreshCw, Search, ShieldBan, X } from 'lucide-react';
import { useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode, type Ref } from 'react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { api } from '../lib/api';
import { buildLogicalGraph, edgeAccessLabel, edgeCountLabel, endpointLabel, linkAccessLabel, logicalBroadcasts,
  type LogicalLink, type LogicalNode, type LogicalSource, type LogicalTopology } from '../lib/logicalTopology';
import { formatBytes, logicalNodeTraffic, maxTrafficDiameter, minTrafficDiameter, type NodeTraffic } from '../lib/logicalTraffic';
import type { NetworkTopology } from '../lib/networkTopology';
import type { Asset } from '../lib/types';
import { useRemoteData } from '../lib/useRemoteData';
import { LogicalNetworkGraph } from './LogicalNetworkGraph';
import './logical-topology.css';

const fetchZeek = () => api.logicalTopology('zeek');
const fetchCombined = () => api.logicalTopology('combined');
const fetchAsus = () => api.logicalTopology('asus');
const fetchInventory = () => api.topology();
const timeFormat = new Intl.DateTimeFormat('ko-KR', { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23', timeZone: 'Asia/Seoul' });
const number = new Intl.NumberFormat('ko-KR');
const recordsPerPage = 15;

export default function LogicalTopologyView({ assets }: { assets: Asset[] }) {
  const [source, setSource] = useState<LogicalSource>('combined');
  const [group, setGroup] = useState(false);
  const [query, setQuery] = useState('');
  const traffic = useRemoteData(source === 'combined' ? fetchCombined : source === 'zeek' ? fetchZeek : fetchAsus, '통신 기록을 불러오지 못했습니다.');
  const inventory = useRemoteData(fetchInventory, '공유기 주소 목록을 불러오지 못했습니다.');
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
  const { broadcasts, wanInterfaces } = useMemo(() => {
    const routes = inventory.data?.routers.flatMap(router => router.sections.routes?.data.routes ?? []) ?? [];
    const addresses = new Map(assets.filter(asset => asset.managementIp).map(asset => [asset.assetUid, asset.managementIp!]));
    const wan = new Map<string, Set<string>>();
    for (const router of inventory.data?.routers ?? []) {
      const address = addresses.get(router.assetUid);
      const interfaces = (router.sections.routes?.data.routes ?? [])
        .filter(route => route.table === 'main' && route.type === 'unicast' && route.gateway && route.interface
          && (route.destination === 'default' || route.destination === '0.0.0.0/0'))
        .map(route => route.interface!);
      if (address && interfaces.length) wan.set(address, new Set(interfaces));
    }
    return { wanInterfaces: wan, broadcasts: logicalBroadcasts(
      routes.filter(route => route.table === 'main' && route.type === 'unicast' && !route.gateway && route.interface?.startsWith('br'))
        .map(route => route.destination),
      routes.filter(route => route.type === 'broadcast').map(route => route.destination)
    ) };
  }, [assets, inventory.data]);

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
        <Input type="search" aria-label="통신 검색" placeholder="장비명, IP, 포트, 프로토콜" value={query} onChange={event => setQuery(event.target.value)} />
      </label>
      <label className="logical-group-option">
        <input type="checkbox" aria-label="멀티캐스트·브로드캐스트 포함" checked={group} onChange={event => setGroup(event.target.checked)} />
        <span className="logical-wide-label">멀티캐스트·브로드캐스트 포함</span><span className="logical-narrow-label">그룹 통신 포함</span>
      </label>
    </div>
    <LogicalConnections key={`${source}:${group}:${query}`} source={source} assets={assets} query={query.trim().toLowerCase()}
      broadcasts={broadcasts} wanInterfaces={wanInterfaces} includeGroups={group} traffic={traffic} inventory={inventory.data}
      reloadInventory={reloadInventory} />
  </div>;
}

function LogicalConnections({ source, assets, query, broadcasts, wanInterfaces, includeGroups, traffic, inventory, reloadInventory }: {
  source: LogicalSource; assets: Asset[]; query: string; broadcasts: Set<number>; wanInterfaces: ReadonlyMap<string, Set<string>>; includeGroups: boolean;
  traffic: ReturnType<typeof useRemoteData<LogicalTopology>>;
  inventory: NetworkTopology | null;
  reloadInventory: () => Promise<void>;
}) {
  const { data: fetched, loading, error, reload } = traffic;
  const data = fetched?.source === source ? fetched : undefined;
  const [selection, setSelection] = useState('');
  const [nodeSelection, setNodeSelection] = useState('');
  const detail = useRef<HTMLElement>(null);
  const map = useRef<HTMLElement>(null);
  const lastControl = useRef<Element>(null);
  const focusPending = useRef(false);
  const blocked = source === 'asus';

  const graph = useMemo(() => data ? buildLogicalGraph(data, assets, broadcasts, wanInterfaces, query, includeGroups, inventory) : undefined,
    [data, assets, broadcasts, wanInterfaces, query, includeGroups, inventory]);
  const nodes = graph?.nodes ?? [];
  const edges = graph?.edges ?? [];
  const links = graph?.links ?? [];
  const nodeTraffic = useMemo(() => graph && !blocked ? logicalNodeTraffic(graph.edges) : new Map<string, NodeTraffic>(), [graph, blocked]);
  const totalRecords = edges.reduce((total, edge) => total + edge.records.length, 0);
  const activeNode = nodes.find(node => node.id === nodeSelection);
  const nearby = activeNode ? links.filter(link => link.a.id === activeNode.id || link.b.id === activeNode.id) : [];
  const selected = links.find(link => link.id === selection);
  const detailOpen = Boolean(selected || activeNode);
  const selectedId = selected?.id;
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
    if (!detailOpen) return;
    resetSelection();
    const last = lastControl.current;
    const control = last?.isConnected && (last instanceof HTMLElement || last instanceof SVGElement) ? last : map.current;
    control?.focus({ preventScroll: true });
    if (window.matchMedia?.('(max-width: 740px)').matches) control?.scrollIntoView?.({ block: 'nearest' });
  }

  function pickEdge(id: string, control: Element) {
    if (activeNode && !nearby.some(link => link.id === id)) setNodeSelection('');
    if (selectedId !== id) focusPending.current = true;
    lastControl.current = control;
    setSelection(id);
  }

  function pickNode(id: string, control: Element) {
    if (activeNodeId !== id || selectedId) focusPending.current = true;
    lastControl.current = control;
    setNodeSelection(id);
    setSelection('');
  }

  function pickRelatedEdge(id: string) {
    focusPending.current = true;
    setSelection(id);
  }

  const heading = <div className="logical-graph-heading">
    <h3>{blocked ? '방화벽 차단 그래프' : '통신 그래프'}</h3>
    <p>{blocked ? '점선 · ASUS 방화벽 DROP' : <>
      <span className="logical-source-key">Z Zeek{source === 'combined' && ' · A ASUS Connections'}</span>
    </>}
    </p>
  </div>;

  return <>
    <div className="logical-window">
      <span><strong>최근 10분</strong>{data && <span className="logical-window-time">{timeFormat.format(data.fromMs)}–{timeFormat.format(data.untilMs)} KST</span>}</span>
      <span className="logical-window-counts">
        {data && <><span><b>{number.format(nodes.length)}</b> 노드</span><span><b>{number.format(links.length)}</b> 링크</span>
          {blocked ? <span><b>{number.format(totalRecords)}</b> 차단 기록</span> : <>
            <span>Zeek <b>{number.format(zeekCount)}</b>건</span>
            {source === 'combined' && <span>ASUS <b>{number.format(asusCount)}</b>건</span>}
          </>}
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
    {data?.limited && <p className="topology-notice is-warning" role="status">수집원별로 최근 5,000건까지 표시합니다.</p>}
    <div className={`logical-layout${detailOpen ? ' has-detail' : ''}`}>
      <section ref={map} tabIndex={-1} className={`logical-map ${blocked ? 'is-blocked' : ''}`} aria-label="논리적 통신 연결도">
        {links.length ? <LogicalNetworkGraph heading={heading} nodes={nodes} links={links} traffic={nodeTraffic} source={source} activeEdge={selectedId} activeNode={activeNodeId}
          onEdge={pickEdge} onNode={pickNode} onReset={closeDetail} /> : <>
          <header className="logical-graph-toolbar">{heading}</header>
          <p className="logical-empty" role="status">
            {loading ? '최근 10분 통신을 조회하는 중입니다.' : error && !data ? '통신 기록을 표시할 수 없습니다.'
              : query || (!includeGroups && graph?.groupRecords) ? '현재 조건에 맞는 통신이 없습니다.' : '최근 10분 동안 수집된 기록이 없습니다.'}
          </p>
        </>}
        {!blocked && data && <div className="logical-coverage">
          <span className="logical-coverage-note" title="조회 시간에 걸친 Zeek 연결의 전체 IP 바이트를 합산합니다. 바이트 미측정은 —로 표시합니다.">
            <CircleHelp size={13} aria-hidden="true" />원 지름 {minTrafficDiameter}–{maxTrafficDiameter}px · Zeek IP 바이트 합계
          </span>
          {source === 'combined' && <span title="ASUS는 1분 간격으로 활성 연결을 관측합니다. 두 수집원에 같은 연결이 포함될 수 있습니다.">
            {coverage?.samples ? `ASUS 스냅샷 ${coverage.samples}회 · ${timeFormat.format(coverage.firstMs ?? data.fromMs)}–${timeFormat.format(coverage.lastMs ?? data.untilMs)} KST` : '최근 10분 ASUS 스냅샷 없음'}
          </span>}
        </div>}
      </section>
      {detailOpen && <CommunicationDetail key={selectedId ?? activeNodeId} link={selected} source={source} detailRef={detail}
        node={activeNode} traffic={activeNodeId ? nodeTraffic.get(activeNodeId) : undefined} nearby={nearby} onEdge={pickRelatedEdge} onClose={closeDetail} />}
    </div>
  </>;
}

const assetTypeLabels: Record<string, string> = {
  ROUTER: '공유기', FIREWALL: '방화벽', LINUX_SERVER: 'Linux 서버', WINDOWS_SERVER: 'Windows 서버',
  WINDOWS_HOST: 'Windows 호스트', NETWORK_DEVICE: '네트워크 장비'
};

function CommunicationDetail({ link, source, detailRef, onClose, node, traffic, nearby, onEdge }: {
  link?: LogicalLink; source: LogicalSource; detailRef: Ref<HTMLElement>; onClose: () => void;
  node?: LogicalNode; traffic?: NodeTraffic; nearby: LogicalLink[]; onEdge: (id: string) => void;
}) {
  const [direction, setDirection] = useState('');
  const [page, setPage] = useState(0);
  const blocked = source === 'asus';
  const edge = link?.directions.find(item => item.id === direction) ?? link?.directions[0];
  const pages = Math.max(1, Math.ceil((edge?.records.length ?? 0) / recordsPerPage));
  const currentPage = Math.min(page, pages - 1);
  const deviceDetail = node && !edge;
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
      <div><h3>{deviceDetail ? '장비 상세' : '통신 기록'}</h3>{edge ? <p className="logical-detail-title"><b>{edge.from.label}</b><ArrowRight size={14} aria-hidden="true" /><b>{edge.to.label}</b></p>
        : node && <p className="logical-detail-title"><b>{node.label}</b></p>}</div>
      <Button variant="ghost" size="icon" type="button" aria-label="통신 기록 닫기" title="통신 기록 닫기" onClick={onClose}><X aria-hidden="true" /></Button>
    </header>
    {deviceDetail && <>
      <dl className="logical-node-meta">
        {node.address && <DetailValue name="IP 주소">{node.address}</DetailValue>}
        {nodeType && <DetailValue name="장비 유형">{assetTypeLabels[nodeType] ?? nodeType}</DetailValue>}
        {node.asset?.location && <DetailValue name="위치">{node.asset.location}</DetailValue>}
        {nodeDescription && <DetailValue name="설명">{nodeDescription}</DetailValue>}
      </dl>
      {!blocked && <div className="logical-device-traffic">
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
    </> : <ul className="logical-neighbor-list">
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
