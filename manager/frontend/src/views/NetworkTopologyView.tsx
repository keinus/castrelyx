import { ArrowUp, ArrowUpRight, ChevronDown, CircleHelp, Globe2, Laptop, Network, RefreshCw, Router, Search, Server, Waypoints, Wifi } from 'lucide-react';
import { lazy, Suspense, useEffect, useMemo, useRef, useState, type ReactNode, type Ref } from 'react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { NativeSelect } from '@/components/ui/native-select';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { ViewFrame } from '../components/ViewFrame';
import { api } from '../lib/api';
import { buildTopology, filterTopology, nodeMatches, searchTopologyAssets, topologyFreshness, topologySectionLabels, type TopologyNode, type TopologySections } from '../lib/networkTopology';
import type { AlertRow, Asset, AssetMetricSummary, InterfaceTraffic } from '../lib/types';
import { formatBps } from '../lib/uiModel';
import { useRemoteData } from '../lib/useRemoteData';
import './network-topology.css';

const LogicalTopologyView = lazy(() => import('./LogicalTopologyView'));
const loadInventory = () => api.topology();
const loadMetrics = () => api.assetMetrics('15m');
const loadInterfaces = () => api.trafficInterfaces('15m');
const emptySections: TopologySections = {};
const metricLabels = { healthy: '정상', warning: '주의', critical: '심각', unknown: '상태 미수집' } as const;
const freshnessLabels = { fresh: '수집 중', stale: '수집 지연', missing: '미수집' } as const;
const icons = { wan: Globe2, router: Router, wifi: Wifi, dhcp: Network, tunnel: Waypoints, station: Laptop, lease: Laptop, route: Waypoints, asset: Server };
const filters = [['all', '전체'], ['wifi', 'Wi-Fi'], ['dhcp', 'DHCP'], ['tunnel', '터널']] as const;
type BranchFilter = typeof filters[number][0];

const timeFormat = new Intl.DateTimeFormat('ko-KR', { hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false, timeZone: 'Asia/Seoul' });
const fullTimeFormat = new Intl.DateTimeFormat('ko-KR', { dateStyle: 'medium', timeStyle: 'medium', timeZone: 'Asia/Seoul' });
function timestamp(value?: string, format = timeFormat) {
  const date = Date.parse(value ?? '');
  return Number.isFinite(date) ? format.format(date) : '—';
}

function setRouterUrl(uid: string) {
  const url = new URL(window.location.href);
  if (uid) url.searchParams.set('router', uid);
  else url.searchParams.delete('router');
  if (url.href !== window.location.href) window.history.replaceState(null, '', url);
}

export default function NetworkTopologyView({ assets, alerts, onOpenAsset }: {
  assets: Asset[]; alerts: AlertRow[]; onOpenAsset: (assetUid: string) => void;
}) {
  const [tab, setTab] = useState(() => new URLSearchParams(window.location.search).get('topology') === 'logical' ? 'logical' : 'devices');

  return <Tabs className={`topology-tabs ${tab === 'logical' ? 'is-logical' : ''}`} value={tab} onValueChange={value => {
    setTab(value);
    const url = new URL(window.location.href);
    if (value === 'logical') url.searchParams.set('topology', 'logical');
    else url.searchParams.delete('topology');
    window.history.replaceState(null, '', url);
  }}>
    <ViewFrame title="네트워크 토폴로지" className="topology-page" actions={<TabsList className="topology-view-tabs" aria-label="토폴로지 보기">
      <TabsTrigger value="devices">장비 연결도</TabsTrigger>
      <TabsTrigger value="logical">논리적 연결도</TabsTrigger>
    </TabsList>}>
      <TabsContent value="devices"><DeviceTopologyView assets={assets} alerts={alerts} onOpenAsset={onOpenAsset} /></TabsContent>
      <TabsContent value="logical" className="topology-logical-panel"><Suspense fallback={<p className="topology-notice" role="status">논리적 연결도를 불러오는 중입니다.</p>}>
        <LogicalTopologyView assets={assets} />
      </Suspense></TabsContent>
    </ViewFrame>
  </Tabs>;
}

function DeviceTopologyView({ assets, alerts, onOpenAsset }: {
  assets: Asset[]; alerts: AlertRow[]; onOpenAsset: (assetUid: string) => void;
}) {
  const inventory = useRemoteData(loadInventory, '공유기 수집 정보에 연결할 수 없습니다.');
  const metrics = useRemoteData(loadMetrics, '자산 메트릭을 불러오지 못했습니다.');
  const interfaces = useRemoteData(loadInterfaces, '인터페이스 트래픽을 불러오지 못했습니다.');
  const [routerUid, setRouterUid] = useState(() => new URLSearchParams(window.location.search).get('router') ?? '');
  const { reload: reloadInventory } = inventory;
  const { reload: reloadMetrics } = metrics;
  const { reload: reloadInterfaces } = interfaces;

  useEffect(() => {
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'hidden') return;
      void reloadInventory();
      void reloadMetrics();
      void reloadInterfaces();
    }, 60_000);
    return () => window.clearInterval(timer);
  }, [reloadInventory, reloadMetrics, reloadInterfaces]);

  const routerAssets = useMemo(() => assets.filter(asset => asset.assetType === 'ROUTER')
    .sort((a, b) => a.name.localeCompare(b.name, 'ko')), [assets]);
  const activeRouter = routerAssets.find(asset => asset.assetUid === routerUid)
    ?? routerAssets.find(asset => inventory.data?.routers.some(router => router.assetUid === asset.assetUid && Object.keys(router.sections).length))
    ?? routerAssets.find(asset => /asus/i.test(asset.name))
    ?? routerAssets[0];
  const sections = inventory.data?.routers.find(router => router.assetUid === activeRouter?.assetUid)?.sections ?? emptySections;
  const metricByUid = useMemo(() => new Map(metrics.data?.assets.map(asset => [asset.assetUid, asset])), [metrics.data]);
  const activeAlerts = useMemo(() => {
    const byAsset = new Map<number, { count: number; critical: boolean }>();
    for (const alert of alerts) {
      if (alert.status !== 'ACTIVE' || alert.assetId == null) continue;
      const previous = byAsset.get(alert.assetId);
      byAsset.set(alert.assetId, { count: (previous?.count ?? 0) + 1, critical: previous?.critical === true || alert.severity === 'CRITICAL' });
    }
    return byAsset;
  }, [alerts]);
  const loading = inventory.loading || metrics.loading || interfaces.loading;
  const errors = [inventory, metrics, interfaces].filter(source => source.error);

  return <>
    <div className="topology-header-actions topology-device-actions">
      {routerAssets.length > 1 && <NativeSelect aria-label="공유기 선택" value={activeRouter?.assetUid ?? ''} onChange={event => {
        setRouterUid(event.target.value);
        setRouterUrl(event.target.value);
      }}>
        {routerAssets.map(asset => <option key={asset.assetUid} value={asset.assetUid}>{asset.name}</option>)}
      </NativeSelect>}
      <Button type="button" variant="outline" disabled={loading} onClick={() => {
        void reloadInventory();
        void reloadMetrics();
        void reloadInterfaces();
      }}><RefreshCw aria-hidden="true" /> 새로고침</Button>
    </div>
      {errors.length > 0 && <p className="topology-notice is-warning" role="alert">
        {errors.map(source => source.error).join(' ')}{errors.some(source => source.data) && ' 마지막 조회 결과가 표시됩니다.'}
      </p>}
      <TopologyWorkspace key={activeRouter?.assetUid ?? 'none'} router={activeRouter} assets={assets} sections={sections}
        metrics={metricByUid} interfaces={interfaces.data ?? []} activeAlerts={activeAlerts}
        loading={inventory.loading && !inventory.data} onOpenAsset={onOpenAsset} />
  </>;
}

function TopologyWorkspace({ router, assets, sections, metrics, interfaces, activeAlerts, loading, onOpenAsset }: {
  router?: Asset; assets: Asset[]; sections: TopologySections; metrics: Map<string, AssetMetricSummary>;
  interfaces: InterfaceTraffic[]; activeAlerts: Map<number, { count: number; critical: boolean }>;
  loading: boolean; onOpenAsset: (uid: string) => void;
}) {
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState<BranchFilter>('all');
  const [selectedId, setSelectedId] = useState('router');
  const [hasSelectedNode, setHasSelectedNode] = useState(false);
  const [expanded, setExpanded] = useState<Set<string>>(() => new Set());
  const inspector = useRef<HTMLElement>(null);
  const lastSelectedButton = useRef<HTMLButtonElement>(null);
  const model = useMemo(() => buildTopology(router, sections, assets), [router, sections, assets]);
  const term = query.trim().toLowerCase();
  const visibleBranches = useMemo(() => filterTopology(model.branches, filter, term), [model.branches, filter, term]);
  const visibleAssets = useMemo(() => searchTopologyAssets(model.unlinked, term), [model.unlinked, term]);
  const visibleNodes = [model.wan, model.router, ...visibleBranches.flatMap(branch => [branch.node, ...branch.children]), ...visibleAssets];
  const selected = visibleNodes.find(node => node?.id === selectedId) ?? model.router ?? visibleAssets[0];
  const otherSearchMatches = Boolean(term && (visibleAssets.length || [model.router, model.wan].some(node => node && nodeMatches(node, term))));
  const sectionTimes = Object.values(sections).map(snapshot => snapshot.observedAt).sort();
  const latestAt = sectionTimes.at(-1);
  const oldestAt = sectionTimes[0];
  const freshness = topologyFreshness(oldestAt);
  const routerMetrics = router ? metrics.get(router.assetUid) : undefined;
  const wanInterface = model.wan?.route?.interface;
  const wanTraffic = interfaces.find(item => item.assetUid === router?.assetUid && item.interfaceName === wanInterface);

  function toggleExpanded(id: string) {
    setExpanded(current => {
      const next = new Set(current);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  }

  function renderNode(node: TopologyNode, detail?: string) {
    const assetAlert = node.asset ? activeAlerts.get(node.asset.id) : undefined;
    const metric = node.asset ? metrics.get(node.asset.assetUid) : undefined;
    return <NodeButton node={node} detail={detail} active={selected?.id === node.id} alert={assetAlert}
      metric={metric} onSelect={button => {
        setSelectedId(node.id);
        setHasSelectedNode(true);
        lastSelectedButton.current = button;
        if (window.matchMedia?.('(max-width: 1030px)').matches) window.requestAnimationFrame(() => inspector.current?.focus());
      }} />;
  }

  function returnToMap() {
    const button = lastSelectedButton.current;
    if (button?.isConnected) button.focus();
    else document.getElementById('topology-search')?.focus();
  }

  return <div className="topology-workspace">
    <dl className="topology-summary" aria-label="네트워크 요약">
      <SummaryItem label="Wi-Fi 접속" value={count(model.stationCount, '대')} detail={model.radioCount == null ? undefined : `무선 인터페이스 ${model.radioCount}개`} />
      <SummaryItem label="DHCP 임대" value={count(model.leaseCount, '건')} detail={model.leaseOnlyCount == null ? undefined : `DHCP에서만 확인 ${model.leaseOnlyCount}대`} />
      <SummaryItem label="NAT 연결" value={count(sections.connections?.data.natCount, '건')} detail="수집 시점 활성 연결" />
      <SummaryItem label="WAN 트래픽" value={wanTraffic ? formatBps(wanTraffic.inBps + wanTraffic.outBps) : '—'}
        detail={wanTraffic ? `RX ${formatBps(wanTraffic.inBps)} / TX ${formatBps(wanTraffic.outBps)}` : undefined} />
    </dl>
    <div className="topology-layout">
      <section className="topology-map" aria-label="네트워크 연결도">
        <div className="topology-toolbar">
          <div className="topology-map-heading">
            <h3>연결도</h3>
            <span className={`topology-freshness is-${freshness}`} role="status" title={latestAt ? `${timestamp(latestAt, fullTimeFormat)} KST` : undefined}>
              <i aria-hidden="true" />{loading ? '수집 정보 조회 중' : freshnessLabels[freshness]}
              {latestAt && <time dateTime={latestAt}>{timestamp(latestAt)} KST</time>}
            </span>
          </div>
          <label className="topology-search"><Search size={16} aria-hidden="true" />
            <Input id="topology-search" type="search" aria-label="토폴로지 검색" placeholder="장비명, IP, MAC, SSID" value={query} onChange={event => setQuery(event.target.value)} />
          </label>
          <div className="topology-filters" role="group" aria-label="연결 유형 필터">
            {filters.map(([value, label]) => <button key={value} type="button" aria-pressed={filter === value} onClick={() => setFilter(value)}>{label}</button>)}
          </div>
        </div>
        {model.router ? <div className="topology-canvas">
          <div className="topology-spine">
            {model.wan && <div className="topology-spine-item">{renderNode(model.wan, model.wan.route?.interface)}</div>}
            <div className="topology-spine-item">{renderNode(model.router)}</div>
          </div>
          {visibleBranches.length > 0 && <div className="topology-branches">
            {visibleBranches.map(({ node, children }) => {
              const allVisible = Boolean(term) || expanded.has(node.id);
              const limit = node.kind === 'wifi' ? 8 : 5;
              const shown = allVisible ? children : children.slice(0, limit);
              return <div className={`topology-branch is-${node.kind}`} key={node.id}>
                {renderNode(node, count(children.length, node.kind === 'tunnel' ? '경로' : '대'))}
                {shown.length > 0 ? <ul className="topology-leaves" aria-label={`${node.label} 하위 노드`}>
                  {shown.map(child => <li key={child.id}>{renderNode(child, child.station?.rssiDbm != null ? `${child.station.rssiDbm} dBm` : undefined)}</li>)}
                </ul> : <p className="topology-branch-empty">{node.kind === 'wifi' ? '관측된 접속 단말 0대' : 'DHCP 임대 단말 0대'}</p>}
                {!term && children.length > limit && <button type="button" className="topology-branch-toggle" aria-expanded={allVisible} onClick={() => toggleExpanded(node.id)}>
                  <ChevronDown size={15} aria-hidden="true" />{allVisible ? '접기' : `+${children.length - limit}대 더 보기`}
                </button>}
              </div>;
            })}
          </div>}
          {visibleBranches.length === 0 && !otherSearchMatches && <p className="topology-map-empty">
            {term ? '검색과 일치하는 항목이 없습니다.' : filter !== 'all' ? '이 유형의 연결이 없습니다.'
              : loading ? '공유기 수집 정보를 불러오는 중입니다.' : '이 공유기의 연결 정보가 아직 수집되지 않았습니다.'}
          </p>}
        </div> : <div className="topology-map-empty topology-no-router">
          <Network size={24} aria-hidden="true" />{loading ? '수집 정보를 불러오는 중입니다.' : '등록된 공유기가 없습니다.'}
        </div>}
        <div className="topology-legend" aria-label="연결선 범례">
          <span><i className="topology-line" />무선 접속 · 기본 경로</span>
          <span><i className="topology-line is-dhcp" />DHCP 임대 · 연결 유형 미확인</span>
          <span><i className="topology-line is-tunnel" />터널 경로</span>
        </div>
        {model.unlinked.length > 0 && <details className="topology-unlinked" open={term && visibleAssets.length ? true : undefined}>
          <summary>연결 근거가 없는 등록 자산 <b>{visibleAssets.length}</b></summary>
          {visibleAssets.length ? <ul>{visibleAssets.map(node => <li key={node.id}>{renderNode(node)}</li>)}</ul> : <p>검색과 일치하는 등록 자산이 없습니다.</p>}
        </details>}
      </section>
      <NodeInspector node={selected} sections={sections} wan={wanTraffic}
        metric={selected?.asset ? metrics.get(selected.asset.assetUid) : routerMetrics}
        alerts={selected?.asset ? activeAlerts.get(selected.asset.id) : undefined} onOpenAsset={onOpenAsset}
        inspectorRef={inspector} onReturn={returnToMap} canReturn={hasSelectedNode} />
    </div>
  </div>;
}

function count(value: number | undefined, suffix: string) {
  return value == null ? '—' : `${value.toLocaleString('ko-KR')}${suffix.length > 1 ? ' ' : ''}${suffix}`;
}

function SummaryItem({ label, value, detail }: { label: string; value: string; detail?: string }) {
  return <div className="topology-summary-item"><dt>{label}</dt><dd>{value}</dd>{detail && <dd>{detail}</dd>}</div>;
}

function NodeButton({ node, active, detail, alert, metric, onSelect }: {
  node: TopologyNode; active: boolean; detail?: string; alert?: { count: number; critical: boolean };
  metric?: AssetMetricSummary; onSelect: (button: HTMLButtonElement) => void;
}) {
  const Icon = node.asset?.assetType === 'LINUX_SERVER' ? Server : icons[node.kind];
  const state = alert?.critical || metric?.health === 'critical' ? 'critical'
    : alert?.count || metric?.health === 'warning' ? 'warning' : '';
  return <button type="button" className={`topology-node is-${node.kind}`} aria-pressed={active} onClick={event => onSelect(event.currentTarget)}
    title={[node.label, node.subtitle, detail].filter(Boolean).join(' · ')}>
    <span className="topology-node-icon"><Icon size={17} strokeWidth={1.8} aria-hidden="true" /></span>
    <span className="topology-node-copy"><strong>{node.label}</strong>{node.subtitle && <small>{node.subtitle}</small>}</span>
    {detail && <span className="topology-node-value">{detail}</span>}
    {state && <i className={`topology-node-alert is-${state}`} title={metricLabels[state]} aria-label={metricLabels[state]} />}
  </button>;
}

const evidence: Record<TopologyNode['kind'], string> = {
  wan: 'IPv4 기본 라우팅 테이블', router: 'Manager 등록 자산', wifi: '공유기 무선 인터페이스',
  dhcp: '공유기 DHCP 임대 목록', tunnel: '공유기 라우팅 테이블', station: '공유기 무선 접속 목록',
  lease: 'DHCP 임대 · 연결 유형 미확인', route: '공유기 라우팅 테이블', asset: 'Manager 등록 자산 · 연결 근거 미수집'
};

function percent(value?: number | null) {
  return typeof value === 'number' && Number.isFinite(value) ? `${value.toFixed(1)}%` : '—';
}

function NodeInspector({ node, sections, wan, metric, alerts, onOpenAsset, inspectorRef, onReturn, canReturn }: {
  node?: TopologyNode; sections: TopologySections; wan?: InterfaceTraffic; metric?: AssetMetricSummary;
  alerts?: { count: number; critical: boolean }; onOpenAsset: (uid: string) => void;
  inspectorRef: Ref<HTMLElement>; onReturn: () => void; canReturn: boolean;
}) {
  if (!node) return <section className="topology-inspector" aria-label="선택한 노드">
    <h3>노드 상세</h3><p className="topology-inspector-empty">노드를 선택하면 수집 정보가 표시됩니다.</p>
  </section>;

  const Icon = icons[node.kind];
  const radio = node.radio;
  const link = node.station;
  const assetUid = node.asset?.assetUid;
  const matchedAsset = assetUid && (node.kind === 'station' || node.kind === 'lease');
  const observedAt = node.observedAt;
  const observedStatus = topologyFreshness(observedAt);
  return <section className="topology-inspector" aria-label="선택한 노드" ref={inspectorRef} tabIndex={-1}>
    {canReturn && <Button variant="ghost" className="topology-return" onClick={onReturn}><ArrowUp aria-hidden="true" /> 연결도로 돌아가기</Button>}
    <div className="topology-inspector-head">
      <span className={`topology-inspector-icon is-${node.kind}`}><Icon size={22} strokeWidth={1.7} aria-hidden="true" /></span>
      <div><h3>{node.label}</h3><p>{evidence[node.kind]}</p></div>
    </div>
    {(node.address || node.mac || observedAt || node.route || node.asset) && <dl className="topology-properties">
      {node.address && <Property label={node.kind === 'wan' ? '게이트웨이' : 'IP 주소'}>{node.address}</Property>}
      {node.mac && <Property label="MAC 주소">{node.mac.toUpperCase()}</Property>}
      {node.route?.interface && <Property label="인터페이스">{node.route.interface}</Property>}
      {node.route?.destination && <Property label="목적지">{node.route.destination}</Property>}
      {node.route?.table && <Property label="라우팅 테이블">{node.route.table}</Property>}
      {node.route?.gateway && node.kind !== 'wan' && <Property label="게이트웨이">{node.route.gateway}</Property>}
      {node.asset?.location && <Property label="위치">{node.asset.location}</Property>}
      {matchedAsset && <Property label="자산 매칭">관리 IP 일치</Property>}
      {observedAt && <Property label="수집 시각"><time dateTime={observedAt}>{timestamp(observedAt)} KST</time>{observedStatus === 'stale' && <b className="topology-delayed"> 지연</b>}</Property>}
    </dl>}
    {radio && <div className="topology-inspector-section">
      <h4>무선 상태</h4>
      <dl className="topology-properties">
        <Property label="SSID">{radio.ssid || radio.interface}</Property>
        {radio.bssid && <Property label="BSSID">{radio.bssid.toUpperCase()}</Property>}
        <Property label="채널">{radio.channelSpec || radio.channel || '—'}</Property>
        <Property label="채널 사용률">{radio.utilizationPct != null ? `${radio.utilizationPct}%` : '—'}</Property>
        {radio.noiseDbm != null && <Property label="노이즈">{radio.noiseDbm} dBm</Property>}
        {radio.dfs && <Property label="DFS">{radio.dfs}</Property>}
        {link && <>
          <Property label="신호 강도">{link.rssiDbm != null ? `${link.rssiDbm} dBm` : '—'}</Property>
          <Property label="링크 RX / TX">{link.rxKbps != null ? formatBps(link.rxKbps * 1_000) : '—'} / {link.txKbps != null ? formatBps(link.txKbps * 1_000) : '—'}</Property>
          {link.connectedSeconds != null && <Property label="접속 시간">{Math.floor(link.connectedSeconds / 60).toLocaleString('ko-KR')}분</Property>}
        </>}
      </dl>
    </div>}
    {node.lease && <div className="topology-inspector-section">
      <h4>DHCP 임대</h4><dl className="topology-properties">
        {node.lease.hostname && <Property label="호스트명">{node.lease.hostname}</Property>}
        <Property label="만료 시각">{node.lease.expiresAt ? timestamp(node.lease.expiresAt, fullTimeFormat) : '—'}</Property>
        {sections.dhcp && <Property label="수집 시각">{timestamp(sections.dhcp.observedAt)} KST</Property>}
      </dl>
    </div>}
    {(node.kind === 'router' || node.asset && (metric || alerts)) && <div className="topology-inspector-section">
      <h4>장비 상태</h4><dl className="topology-properties">
        <Property label="수집 상태">{metric?.stale ? '수집 지연' : metricLabels[metric?.health ?? 'unknown']}</Property>
        <Property label="CPU">{percent(metric?.metrics.cpuUsagePct)}</Property>
        <Property label="메모리">{percent(metric?.metrics.memoryUsagePct)}</Property>
        <Property label="활성 Manager 알림">{count(alerts?.count ?? 0, '건')}</Property>
      </dl>
    </div>}
    {(node.kind === 'wan' || node.kind === 'router') && <div className="topology-inspector-section">
      <h4>WAN 트래픽</h4><dl className="topology-properties">
        <Property label="수신 · RX">{wan ? formatBps(wan.inBps) : '—'}</Property>
        <Property label="송신 · TX">{wan ? formatBps(wan.outBps) : '—'}</Property>
      </dl>
    </div>}
    {node.kind === 'router' && <RouterStatus sections={sections} />}
    {assetUid && <Button variant="outline" className="topology-asset-link" onClick={() => onOpenAsset(assetUid)}>자산 상세 보기 <ArrowUpRight aria-hidden="true" /></Button>}
  </section>;
}

function RouterStatus({ sections }: { sections: TopologySections }) {
  const ipv6 = sections.ipv6?.data;
  const forwarding = sections.forwarding?.data;
  const routes = sections.routes?.data;
  return <>
    <div className="topology-inspector-section"><h4>라우팅 및 보안</h4><dl className="topology-properties">
      <Property label="IPv4 경로 / 정책">{routes ? `${count(routes.routes.length, '건')} / ${count(routes.policyCount, '건')}` : '—'}</Property>
      <Property label="IPv6">{ipv6?.mode === 'disabled' ? '비활성화' : ipv6?.mode || '—'}</Property>
      {ipv6 && ipv6.mode !== 'disabled' && <Property label="IPv6 주소 / 이웃">{count(ipv6.addressCount, '건')} / {count(ipv6.neighborCount, '건')}</Property>}
      <Property label="포트 포워딩 · 등록 / 활성">{forwarding ? `${count(forwarding.configuredCount, '건')} / ${count(forwarding.activeCount, '건')}` : '—'}</Property>
      <Property label="공유기 보안 알림 기록">{count(sections.security?.data.routerRecords, '건')}</Property>
    </dl></div>
    <details className="topology-source-times">
      <summary><CircleHelp size={15} aria-hidden="true" /> 항목별 수집 시각</summary>
      <dl className="topology-properties">{Object.entries(topologySectionLabels).map(([key, label]) => {
        const at = sections[key as keyof TopologySections]?.observedAt;
        const status = topologyFreshness(at);
        return <Property key={key} label={label}>{at ? <time dateTime={at} title={timestamp(at, fullTimeFormat)}>{timestamp(at)} KST</time> : '미수집'}
          {status === 'stale' && <b className="topology-delayed"> 지연</b>}</Property>;
      })}</dl>
    </details>
  </>;
}

function Property({ label, children }: { label: string; children: ReactNode }) {
  return <div><dt>{label}</dt><dd>{children}</dd></div>;
}
