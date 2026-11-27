import {
  ArrowDownUp,
  ArrowRight,
  Check,
  CheckCircle2,
  ChevronDown,
  CircleAlert,
  Cpu,
  HardDrive,
  ListFilter,
  MemoryStick,
  Network,
  RefreshCw,
  Search,
  ShieldAlert,
  Server,
  UserPlus,
  XCircle
} from 'lucide-react';
import {
  useCallback,
  useDeferredValue,
  useEffect,
  useMemo,
  useRef,
  useState
} from 'react';
import { Line, LineChart } from 'recharts';
import { api } from '../lib/api';
import type {
  AgentDashboard,
  AgentLogEvent,
  AgentServiceState,
  AlertRow,
  Asset,
  AssetMetricDetail,
  AssetMetricSummary,
  AssetMetricsOverview,
  AssetStatusReason,
  DashboardSummary,
  InterfaceTraffic
} from '../lib/types';
import { formatBps } from '../lib/uiModel';

type OverviewViewProps = {
  summary: DashboardSummary;
  alerts: AlertRow[];
  assets?: Asset[];
  username?: string;
  navigationItems?: Array<{ id: string; label: string }>;
  onNavigate?: (id: string) => void;
  onAcknowledgeAlert?: (id: number) => Promise<void>;
};

type RangeValue = '15m' | '1h' | '24h';
type Severity = 'CRITICAL' | 'HIGH' | 'MEDIUM';
type ResourceSortKey = 'health' | 'name' | 'cpu' | 'memory' | 'diskIo' | 'network' | 'freshness';
type SortDirection = 'asc' | 'desc';

type ResourceSort = {
  key: ResourceSortKey;
  direction: SortDirection;
};

type LoadResult<T> = {
  ok: boolean;
  value: T;
};

type PriorityRow = {
  asset: AssetMetricSummary;
  severity: Severity;
  reasons: AssetStatusReason[];
  signals: string[];
  actionable: boolean;
  ageSeconds: number;
};

const assetInspectorId = 'operations-asset-inspector';
const missingStatusReason = '판정 사유를 확인할 수 없습니다.';
const statusReasonLabels = new Map([
  ['cpu', 'CPU 사용률'],
  ['memory', 'RAM 사용률'],
  ['disk', '디스크 용량 사용률'],
  ['disk_io', 'Disk I/O 사용률'],
  ['load', '시스템 부하'],
  ['temperature', '온도'],
  ['failed_service', '서비스 실패']
]);
const statusReasonSeverities = new Map([
  ['critical', { rank: 2, label: '위험' }],
  ['warning', { rank: 1, label: '주의' }]
]);

const REQUEST_TIMEOUT_MS = 5000;
const REFRESH_MS = 30_000;
const severityRank: Record<Severity, number> = { CRITICAL: 0, HIGH: 1, MEDIUM: 2 };

const emptyAssetMetrics: AssetMetricsOverview = {
  range: '1h',
  summary: {
    totalAssets: 0,
    observedAssets: 0,
    staleAssets: 0,
    criticalAssets: 0,
    warningAssets: 0
  },
  assets: []
};

export function OverviewView({
  summary,
  alerts,
  assets = [],
  onNavigate,
  onAcknowledgeAlert
}: OverviewViewProps) {
  const [range, setRange] = useState<RangeValue>('15m');
  const [assetMetrics, setAssetMetrics] = useState<AssetMetricsOverview>(emptyAssetMetrics);
  const [agentDashboard, setAgentDashboard] = useState<AgentDashboard>({});
  const [trafficRows, setTrafficRows] = useState<InterfaceTraffic[]>(summary.trafficTopInterfaces ?? []);
  const [events, setEvents] = useState<AgentLogEvent[]>([]);
  const [selectedAssetUid, setSelectedAssetUid] = useState<string | null>(null);
  const [detail, setDetail] = useState<AssetMetricDetail | null>(null);
  const [query, setQuery] = useState('');
  const [resourceSort, setResourceSort] = useState<ResourceSort>({ key: 'health', direction: 'desc' });
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState('');
  const [lastUpdatedAt, setLastUpdatedAt] = useState('');
  const [detailRefreshToken, setDetailRefreshToken] = useState(0);
  const [acknowledged, setAcknowledged] = useState(() => new Set<string>());
  const [toast, setToast] = useState('');
  const metricsRef = useRef(assetMetrics);
  const agentRef = useRef(agentDashboard);
  const eventsRef = useRef(events);
  const trafficRef = useRef(trafficRows);
  const rangeRef = useRef(range);
  const deferredQuery = useDeferredValue(query.trim().toLowerCase());

  useEffect(() => {
    metricsRef.current = assetMetrics;
  }, [assetMetrics]);

  useEffect(() => {
    agentRef.current = agentDashboard;
  }, [agentDashboard]);

  useEffect(() => {
    eventsRef.current = events;
  }, [events]);

  useEffect(() => {
    trafficRef.current = trafficRows;
  }, [trafficRows]);

  useEffect(() => {
    rangeRef.current = range;
  }, [range]);

  const loadOverview = useCallback(async (mode: 'initial' | 'refresh' = 'initial') => {
    const hasKnownData = metricsRef.current.assets.length > 0;
    if (mode === 'refresh' && hasKnownData) {
      setRefreshing(true);
    } else {
      setLoading(true);
    }
    setError('');

    const [metricResult, agentResult, eventResult, trafficResult] = await Promise.all([
      loadWithTimeout(api.assetMetrics(range), metricsRef.current),
      loadWithTimeout(api.agentDashboard(), agentRef.current),
      loadWithTimeout(api.agentLogs(range, 'ALL', 200), eventsRef.current),
      loadWithTimeout(api.trafficInterfaces(range), trafficRef.current)
    ]);

    if (metricResult.ok || !hasKnownData) {
      setAssetMetrics(metricResult.value);
      setDetailRefreshToken((value) => value + 1);
    }
    if (agentResult.ok) {
      setAgentDashboard(agentResult.value);
    }
    if (eventResult.ok) {
      setEvents(eventResult.value);
    }
    if (trafficResult.ok) {
      setTrafficRows(trafficResult.value);
    }
    if ([metricResult, agentResult, eventResult, trafficResult].some((result) => !result.ok)) {
      setError('일부 관제 정보가 지연되고 있습니다. 마지막 정상 수집값을 유지합니다.');
    }
    setLastUpdatedAt(new Date().toISOString());
    setLoading(false);
    setRefreshing(false);
  }, [range]);

  useEffect(() => {
    void loadOverview();
  }, [loadOverview]);

  useEffect(() => {
    const timer = window.setInterval(() => void loadOverview('refresh'), REFRESH_MS);
    return () => window.clearInterval(timer);
  }, [loadOverview]);

  useEffect(() => {
    if (!toast) {
      return undefined;
    }
    const timer = window.setTimeout(() => setToast(''), 2400);
    return () => window.clearTimeout(timer);
  }, [toast]);

  const managedAssets = useMemo(
    () => buildManagedAssets(assetMetrics.assets, assets),
    [assetMetrics.assets, assets]
  );
  const activeAlerts = useMemo(
    () => alerts.filter((alert) => alert.status === 'ACTIVE'),
    [alerts]
  );
  const priorityRows = useMemo(
    () => managedAssets.map((asset) => buildPriorityRow(asset)),
    [managedAssets]
  );
  const actionableCount = useMemo(
    () => priorityRows.filter((row) => row.actionable).length,
    [priorityRows]
  );
  const resourceRows = useMemo(() => {
    const rows = priorityRows.filter((row) => {
      const searchable = [
        row.asset.name,
        row.asset.assetUid,
        row.asset.managementIp,
        row.asset.assetType,
        row.asset.location,
        ...row.signals
      ].filter(Boolean).join(' ').toLowerCase();
      return !deferredQuery || searchable.includes(deferredQuery);
    });
    return rows.sort((left, right) => compareResourceRows(left, right, resourceSort));
  }, [deferredQuery, priorityRows, resourceSort]);

  const fleetSummary = useMemo(
    () => buildFleetResourceSummary(managedAssets),
    [managedAssets]
  );

  const selectedAsset = useMemo(() => {
    const visible = resourceRows.find((row) => row.asset.assetUid === selectedAssetUid)?.asset;
    if (visible) {
      return visible;
    }
    if (resourceRows[0]) {
      return resourceRows[0].asset;
    }
    return managedAssets.find((asset) => asset.assetUid === selectedAssetUid) ?? managedAssets[0] ?? null;
  }, [managedAssets, resourceRows, selectedAssetUid]);
  const selectedDetail = detail?.asset.assetUid === selectedAsset?.assetUid ? detail : null;
  const inspectedAsset = selectedDetail?.range === range && Array.isArray(selectedDetail.asset.signals?.reasons)
    ? selectedDetail.asset
    : selectedAsset;
  const selectedRow = inspectedAsset ? buildPriorityRow(inspectedAsset) : null;

  useEffect(() => {
    if (!selectedAsset) {
      setSelectedAssetUid(null);
      setDetail(null);
      return;
    }
    if (selectedAssetUid !== selectedAsset.assetUid) {
      setSelectedAssetUid(selectedAsset.assetUid);
    }
  }, [selectedAsset, selectedAssetUid]);

  useEffect(() => {
    if (!selectedAsset?.assetUid) {
      return;
    }
    let cancelled = false;
    api.assetMetricDetail(selectedAsset.assetUid, rangeRef.current)
      .then((response) => {
        if (!cancelled) {
          setDetail(response);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setDetail((current) => current?.asset.assetUid === selectedAsset.assetUid ? current : null);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [detailRefreshToken, selectedAsset?.assetUid]);

  function sortResources(key: ResourceSortKey) {
    setResourceSort((current) => ({
      key,
      direction: current.key === key && current.direction === 'desc' ? 'asc' : 'desc'
    }));
  }

  function investigateSelected() {
    if (!selectedAsset) {
      return;
    }
    setToast(`${selectedAsset.name}의 로그·프로세스 증거 화면으로 이동합니다.`);
    onNavigate?.('agentLogs');
  }

  async function acknowledgeSelected() {
    if (!selectedAsset) {
      return;
    }
    const matchingAlert = activeAlerts.find((alert) => {
      const alertText = `${alert.title} ${alert.detail ?? ''}`.toLowerCase();
      return [selectedAsset.name, selectedAsset.assetUid, selectedAsset.managementIp]
        .filter(Boolean)
        .some((needle) => alertText.includes(String(needle).toLowerCase()));
    });
    if (!matchingAlert || !onAcknowledgeAlert) {
      setToast(`${selectedAsset.name}에 연결된 활성 알림을 알림 센터에서 확인합니다.`);
      onNavigate?.('operational-alerts');
      return;
    }
    try {
      await onAcknowledgeAlert(matchingAlert.id);
      setAcknowledged((current) => new Set(current).add(selectedAsset.assetUid));
      setToast(`${selectedAsset.name} 알림을 확인 처리했습니다.`);
    } catch {
      setToast('알림 확인 처리에 실패했습니다. 잠시 후 다시 시도하세요.');
    }
  }

  const coverage = buildCoverage(managedAssets, events);
  const mergedTraffic = mergeTrafficRows([trafficRows, summary.trafficTopInterfaces ?? []]);

  return (
    <section className="overview-action-rail command-overview" aria-label="SOC 및 NMS 운영 대시보드">
      <header className="cc-page-heading">
        <div>
          <h2 tabIndex={-1}>커맨드 센터</h2>
          <p>장비 상태와 주요 이벤트를 한눈에 확인하세요.</p>
        </div>
        <div className="cc-page-controls">
          <label className="ar-range-control">
            <span className="sr-only">시간 범위</span>
            <select value={range} onChange={(event) => setRange(event.target.value as RangeValue)}>
              <option value="15m">최근 15분</option>
              <option value="1h">최근 1시간</option>
              <option value="24h">최근 24시간</option>
            </select>
            <ChevronDown size={14} aria-hidden="true" />
          </label>
          <span className={`cc-live ${error ? 'is-delayed' : ''}`} title={`마지막 업데이트 ${formatTime(lastUpdatedAt)} · 30초 자동 갱신`}><i aria-hidden="true" />{loading ? '연결 중' : error ? '수집 지연' : 'LIVE'}</span>
          <button className="cc-refresh-button" type="button" disabled={loading || refreshing} onClick={() => void loadOverview('refresh')}>
            <RefreshCw size={16} className={refreshing ? 'cc-spinning' : ''} aria-hidden="true" />{refreshing ? '갱신 중' : '수집값 갱신'}
          </button>
        </div>
      </header>

      {error ? <div className="ar-notice" role="status">{error}</div> : null}

      <div className="ar-workspace ar-resource-workspace">
        <FleetResourceSummary
          summary={fleetSummary}
          range={range}
          activeAlerts={activeAlerts.length}
        />
        <FleetResourceMatrix
          rows={resourceRows}
          total={managedAssets.length}
          reporting={fleetSummary.reporting}
          attention={actionableCount}
          selectedUid={selectedAsset?.assetUid ?? null}
          sort={resourceSort}
          loading={loading}
          onSort={sortResources}
          onSelect={setSelectedAssetUid}
          query={query}
          onSearch={setQuery}
        />
        <div className="ar-resource-lower-grid">
          <Inspector
            key={inspectedAsset?.assetUid}
            asset={inspectedAsset}
            row={selectedRow}
            detail={selectedDetail}
            range={range}
            refreshToken={detailRefreshToken}
            traffic={mergedTraffic}
            acknowledged={selectedAsset ? acknowledged.has(selectedAsset.assetUid) : false}
            onInvestigate={investigateSelected}
            onAcknowledge={() => void acknowledgeSelected()}
            onOpenOperationalAlerts={onNavigate ? () => onNavigate('operational-alerts') : undefined}
          />
          <EventPanel events={events} onOpenAll={() => onNavigate?.('agentLogs')} />
        </div>
        <CoveragePanel coverage={coverage} total={managedAssets.length} />
      </div>

      {refreshing ? <div className="ar-refresh-state" role="status">수집값 갱신 중</div> : null}
      {toast ? <div className="ar-toast" role="status"><Check size={17} aria-hidden="true" />{toast}</div> : null}
    </section>
  );
}

function FleetResourceSummary({
  summary,
  range,
  activeAlerts
}: {
  summary: ReturnType<typeof buildFleetResourceSummary>;
  range: RangeValue;
  activeAlerts: number;
}) {
  const totalDiskIops = summary.diskReadIops == null && summary.diskWriteIops == null
    ? null
    : safeNumber(summary.diskReadIops) + safeNumber(summary.diskWriteIops);
  return (
    <section className="ar-panel ar-fleet-summary" aria-labelledby="ar-fleet-summary-title">
      <div className="ar-fleet-summary-heading">
        <div>
          <h3 id="ar-fleet-summary-title">전체 장비 리소스 상태</h3>
          <p>
            CPU·RAM은 선택 범위의 최신 수집값, Disk·Network I/O는 선택 범위에서 계산한 장비별 평균 처리량의 합계입니다.
          </p>
        </div>
        <span className="ar-fleet-range">{rangeLabel(range)} · 30초 갱신</span>
      </div>
      <div className="ar-fleet-summary-grid">
        <div className="ar-fleet-summary-card" aria-label={`수집 장비 ${summary.reporting}대, 전체 ${summary.total}대`}>
          <span><Server size={18} aria-hidden="true" />장비 수집</span>
          <strong>{summary.reporting}<small> / {summary.total}</small></strong>
          <em>지연 {summary.stale} · 미수집 {summary.total - summary.reporting}</em>
        </div>
        <div className={`ar-fleet-summary-card ${metricTone(summary.avgCpuUsagePct)}`} aria-label={`전체 장비 평균 CPU ${formatPercent(summary.avgCpuUsagePct)}`}>
          <span><Cpu size={18} aria-hidden="true" />평균 CPU</span>
          <strong>{formatPercent(summary.avgCpuUsagePct)}</strong>
          <em>{summary.cpuReporting}대 수집</em>
        </div>
        <div className={`ar-fleet-summary-card ${metricTone(summary.avgMemoryUsagePct)}`} aria-label={`전체 장비 평균 RAM ${formatPercent(summary.avgMemoryUsagePct)}`}>
          <span><MemoryStick size={18} aria-hidden="true" />평균 RAM</span>
          <strong>{formatPercent(summary.avgMemoryUsagePct)}</strong>
          <em>{summary.memoryReporting}대 수집</em>
        </div>
        <div className="ar-fleet-summary-card ar-fleet-summary-io" aria-label={`Disk I/O 읽기 ${formatBytesPerSecond(summary.diskReadBps)}, 쓰기 ${formatBytesPerSecond(summary.diskWriteBps)}`}>
          <span><HardDrive size={18} aria-hidden="true" />Disk I/O</span>
          <strong><b>R</b> {formatBytesPerSecond(summary.diskReadBps)}</strong>
          <strong><b>W</b> {formatBytesPerSecond(summary.diskWriteBps)}</strong>
          <em>{formatIops(totalDiskIops)} · {summary.diskReporting}대</em>
        </div>
        <div className="ar-fleet-summary-card ar-fleet-summary-io" aria-label={`Network I/O 수신 ${formatOptionalBps(summary.networkInBps)}, 송신 ${formatOptionalBps(summary.networkOutBps)}`}>
          <span><Network size={18} aria-hidden="true" />Network I/O</span>
          <strong><b>RX</b> {formatOptionalBps(summary.networkInBps)}</strong>
          <strong><b>TX</b> {formatOptionalBps(summary.networkOutBps)}</strong>
          <em>{summary.networkReporting}대 수집 · 활성 알림 {activeAlerts}</em>
        </div>
      </div>
    </section>
  );
}

function FleetResourceMatrix({
  rows,
  total,
  reporting,
  attention,
  selectedUid,
  sort,
  loading,
  onSort,
  onSelect,
  query,
  onSearch
}: {
  rows: PriorityRow[];
  total: number;
  reporting: number;
  attention: number;
  selectedUid: string | null;
  sort: ResourceSort;
  loading: boolean;
  onSort: (key: ResourceSortKey) => void;
  onSelect: (assetUid: string) => void;
  query: string;
  onSearch: (query: string) => void;
}) {
  return (
    <section className="ar-panel ar-resource-matrix" aria-labelledby="ar-resource-matrix-title">
      <div className="ar-resource-matrix-heading">
        <div>
          <h3 id="ar-resource-matrix-title">전체 장비 리소스 매트릭스</h3>
          <p>모든 등록·관측 장비의 CPU, RAM, Disk I/O, Network I/O를 비교합니다.</p>
        </div>
        <label className="ar-global-search">
          <Search size={16} aria-hidden="true" />
          <span className="sr-only">자산, IP, 신호 검색</span>
          <input value={query} onChange={(event) => onSearch(event.target.value)} placeholder="검색 (자산, IP, 신호)" />
        </label>
      </div>

      {loading && total === 0 ? (
        <div className="ar-empty ar-resource-empty"><ListFilter size={28} aria-hidden="true" /><strong>리소스 데이터를 불러오는 중입니다.</strong></div>
      ) : rows.length === 0 ? (
        <div className="ar-empty ar-resource-empty"><Search size={28} aria-hidden="true" /><strong>검색 조건에 맞는 장비가 없습니다.</strong><span>장비 이름, IP 또는 위치로 다시 검색하세요.</span></div>
      ) : (
        <>
          <div className="ar-resource-table-scroll">
            <table className="ar-resource-table">
              <thead>
                <tr>
                  <SortableResourceHeader label="장비" sortKey="name" sort={sort} onSort={onSort} />
                  <SortableResourceHeader label="상태" sortKey="health" sort={sort} onSort={onSort} />
                  <SortableResourceHeader label="CPU" sortKey="cpu" sort={sort} onSort={onSort} />
                  <SortableResourceHeader label="RAM" sortKey="memory" sort={sort} onSort={onSort} />
                  <SortableResourceHeader label="Disk I/O" sortKey="diskIo" sort={sort} onSort={onSort} />
                  <SortableResourceHeader label="Network I/O" sortKey="network" sort={sort} onSort={onSort} />
                  <SortableResourceHeader label="최근 수집" sortKey="freshness" sort={sort} onSort={onSort} />
                </tr>
              </thead>
              <tbody>
                {rows.map((row) => {
                  const selected = selectedUid === row.asset.assetUid;
                  return (
                    <tr
                      key={row.asset.assetUid}
                      className={`${resourceHealthTone(row.asset)} ${selected ? 'selected' : ''}`}
                      aria-label={`${row.asset.name} 리소스 상태`}
                    >
                      <td>
                        <button
                          className="ar-resource-asset-button"
                          type="button"
                          aria-controls={assetInspectorId}
                          aria-pressed={selected}
                          onClick={() => onSelect(row.asset.assetUid)}
                        >
                          <strong>{row.asset.name}</strong>
                          <span>{row.asset.managementIp ?? row.asset.assetUid}</span>
                          <small>{row.asset.assetType} · {row.asset.location ?? '위치 미지정'}</small>
                        </button>
                      </td>
                      <td><ResourceStatus row={row} /></td>
                      <td><ResourcePercent assetName={row.asset.name} label="CPU" value={row.asset.metrics.cpuUsagePct} /></td>
                      <td><ResourcePercent assetName={row.asset.name} label="RAM" value={row.asset.metrics.memoryUsagePct} /></td>
                      <td><DiskIoResource asset={row.asset} /></td>
                      <td><NetworkIoResource asset={row.asset} /></td>
                      <td><ResourceFreshness asset={row.asset} /></td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          <div className="ar-resource-mobile-cards" role="list" aria-label="장비별 리소스 상태">
            {rows.map((row) => {
              const selected = selectedUid === row.asset.assetUid;
              return (
                <article
                  className={`ar-resource-mobile-card ${resourceHealthTone(row.asset)} ${selected ? 'selected' : ''}`}
                  key={row.asset.assetUid}
                  role="listitem"
                  aria-label={`${row.asset.name} 리소스 상태`}
                >
                  <header className="ar-resource-mobile-card-header">
                    <button type="button" aria-controls={assetInspectorId} aria-pressed={selected} onClick={() => onSelect(row.asset.assetUid)}>
                      <strong>{row.asset.name}</strong>
                      <span>{row.asset.managementIp ?? row.asset.assetUid}</span>
                    </button>
                    <ResourceStatus row={row} />
                  </header>
                  <div className="ar-resource-mobile-card-grid">
                    <section><h4>CPU</h4><ResourcePercent assetName={row.asset.name} label="CPU" value={row.asset.metrics.cpuUsagePct} /></section>
                    <section><h4>RAM</h4><ResourcePercent assetName={row.asset.name} label="RAM" value={row.asset.metrics.memoryUsagePct} /></section>
                    <section><h4>Disk I/O</h4><DiskIoResource asset={row.asset} /></section>
                    <section><h4>Network I/O</h4><NetworkIoResource asset={row.asset} /></section>
                  </div>
                  <footer><ResourceFreshness asset={row.asset} /></footer>
                </article>
              );
            })}
          </div>
        </>
      )}
      <footer className="ar-panel-footer ar-resource-matrix-footer">
        <div className="ar-resource-matrix-counts"><span>표시 <strong>{rows.length}</strong> / {total}</span><span>수집 <strong>{reporting}</strong></span><span>확인 필요 <strong>{attention}</strong></span></div>
        <span>미수집 — · 30초 자동 갱신</span>
      </footer>
    </section>
  );
}

function SortableResourceHeader({
  label,
  sortKey,
  sort,
  onSort
}: {
  label: string;
  sortKey: ResourceSortKey;
  sort: ResourceSort;
  onSort: (key: ResourceSortKey) => void;
}) {
  const active = sort.key === sortKey;
  const ariaSort = active ? (sort.direction === 'asc' ? 'ascending' : 'descending') : 'none';
  return (
    <th scope="col" aria-sort={ariaSort}>
      <button type="button" onClick={() => onSort(sortKey)} aria-label={`${label} 기준 ${active && sort.direction === 'desc' ? '오름차순' : '내림차순'} 정렬`}>
        {label}<ArrowDownUp size={13} aria-hidden="true" />
      </button>
    </th>
  );
}

function ResourceStatus({ row }: { row: PriorityRow }) {
  const { asset, reasons } = row;
  if (asset.sources.observed !== true) {
    return <ResourceHealth asset={asset} />;
  }

  const [reason] = reasons;
  const otherReasons = reasons.length - 1;
  const summary = reason ? statusReasonSummary(reason) : hasUnexplainedStatus(row) ? missingStatusReason : null;
  return (
    <div className="ar-resource-status">
      <ResourceHealth asset={asset} showCollectionDelay={!reasons.some((item) => item.code === 'stale')} />
      {summary ? (
        <span className="ar-resource-status-reason">
          <span>{summary}</span>
          {otherReasons > 0 ? <small>외 {otherReasons}건</small> : null}
        </span>
      ) : null}
    </div>
  );
}

function ResourceHealth({ asset, showCollectionDelay = true }: {
  asset: AssetMetricSummary;
  showCollectionDelay?: boolean;
}) {
  const collectionDelayed = asset.stale && showCollectionDelay;
  const label = asset.sources.observed !== true
    ? '미수집'
    : asset.health === 'critical'
      ? collectionDelayed ? '위험 · 수집 지연' : '위험'
      : asset.health === 'warning'
        ? collectionDelayed ? '주의 · 수집 지연' : '주의'
        : asset.stale
          ? '수집 지연'
        : asset.health === 'healthy'
          ? '정상'
          : '미수집';
  return (
    <span className={`ar-resource-health ${resourceHealthTone(asset)}`}>
      <i aria-hidden="true" />{label}
    </span>
  );
}

function ResourcePercent({
  assetName,
  label,
  value
}: {
  assetName: string;
  label: string;
  value?: number | null;
}) {
  const number = finiteNumber(value);
  if (number == null) {
    return <span className="ar-resource-missing" aria-label={`${assetName} ${label} 미수집`}>—<small>미수집</small></span>;
  }
  const bounded = Math.min(Math.max(number, 0), 100);
  return (
    <div className={`ar-resource-percent ${metricTone(number)}`} aria-label={`${assetName} ${label} ${number.toFixed(1)} 퍼센트`}>
      <strong>{number.toFixed(1)}%</strong>
      <span
        className="ar-resource-percent-track"
        role="meter"
        aria-label={`${label} 사용률`}
        aria-valuemin={0}
        aria-valuemax={100}
        aria-valuenow={bounded}
      >
        <i style={{ width: `${bounded}%` }} />
      </span>
    </div>
  );
}

function DiskIoResource({ asset }: { asset: AssetMetricSummary }) {
  const metrics = asset.metrics;
  const readBps = finiteNumber(metrics.diskReadBps);
  const writeBps = finiteNumber(metrics.diskWriteBps);
  const readIops = finiteNumber(metrics.diskReadIops);
  const writeIops = finiteNumber(metrics.diskWriteIops);
  const utilization = finiteNumber(metrics.diskIoUtilizationPct);
  const available = asset.sources.diskIo === true && [readBps, writeBps, readIops, writeIops, utilization].some((value) => value != null);
  if (!available) {
    return <span className="ar-resource-missing" aria-label={`${asset.name} Disk I/O 미수집`}>—<small>미수집</small></span>;
  }
  return (
    <div className="ar-resource-io" aria-label={`${asset.name} Disk I/O 읽기 ${formatBytesPerSecond(readBps)}, 쓰기 ${formatBytesPerSecond(writeBps)}`}>
      <span><b>R</b><strong>{formatBytesPerSecond(readBps)}</strong></span>
      <span><b>W</b><strong>{formatBytesPerSecond(writeBps)}</strong></span>
      <small>R {formatIops(readIops)} · W {formatIops(writeIops)} · util {formatPercent(utilization)}</small>
    </div>
  );
}

function NetworkIoResource({ asset }: { asset: AssetMetricSummary }) {
  const inBps = finiteNumber(asset.metrics.networkInBps);
  const outBps = finiteNumber(asset.metrics.networkOutBps);
  const available = asset.sources.traffic === true && (inBps != null || outBps != null);
  if (!available) {
    return <span className="ar-resource-missing" aria-label={`${asset.name} Network I/O 미수집`}>—<small>미수집</small></span>;
  }
  return (
    <div className="ar-resource-io" aria-label={`${asset.name} Network I/O 수신 ${formatOptionalBps(inBps)}, 송신 ${formatOptionalBps(outBps)}`}>
      <span><b>RX</b><strong>{formatOptionalBps(inBps)}</strong></span>
      <span><b>TX</b><strong>{formatOptionalBps(outBps)}</strong></span>
      <small>interface errors {formatCount(asset.metrics.interfaceErrorCount)}</small>
    </div>
  );
}

function ResourceFreshness({ asset }: { asset: AssetMetricSummary }) {
  return (
    <span className={`ar-resource-freshness ${asset.stale ? 'stale' : ''}`}>
      <strong>{formatAge(asset.lastSeenAt)}</strong>
      <small>{formatTime(asset.lastSeenAt)}</small>
    </span>
  );
}

function Inspector({
  asset,
  row,
  detail,
  range,
  refreshToken,
  traffic,
  acknowledged,
  onInvestigate,
  onAcknowledge,
  onOpenOperationalAlerts
}: {
  asset: AssetMetricSummary | null;
  row: PriorityRow | null;
  detail: AssetMetricDetail | null;
  range: RangeValue;
  refreshToken: number;
  traffic: InterfaceTraffic[];
  acknowledged: boolean;
  onInvestigate: () => void;
  onAcknowledge: () => void;
  onOpenOperationalAlerts?: () => void;
}) {
  const [showFailedServices, setShowFailedServices] = useState(false);
  if (!asset || !row) {
    return (
      <aside id={assetInspectorId} className="ar-panel ar-inspector ar-resource-detail ar-inspector-empty">
        <CheckCircle2 size={32} aria-hidden="true" />
        <strong>표시할 자산이 없습니다.</strong>
        <span>자산을 등록하거나 수집 연결을 확인하세요.</span>
      </aside>
    );
  }

  const assetTrafficRows = [...(detail?.interfaces?.length ? detail.interfaces : traffic.filter((item) => item.assetUid === asset.assetUid))]
    .sort((left, right) => totalTraffic(right) - totalTraffic(left));
  const primaryInterface = assetTrafficRows[0];
  const serviceReason = row.reasons.find(reason => reason.code === 'failed_service');
  const failedServices = serviceReason?.observations ?? detail?.services?.filter(service => isFailedService(service.status)) ?? [];
  const failedCount = asset.security?.failedServices ?? failedServices.length;
  const downInterfaces = detail?.interfaceStates?.filter((item) => !isHealthyInterface(item.operStatus ?? item.status)).length
    ?? safeNumber(asset.security?.interfacesDown ?? asset.signals?.interfacesDown);
  const processes = detail?.processes?.length ?? 0;
  const sockets = detail?.sockets?.length ?? 0;
  const listening = detail?.sockets?.filter((socket) => socket.state?.toUpperCase() === 'LISTEN').length ?? 0;
  const networkInPoints = detail?.series.network?.map((point) => safeNumber(point.inBps)) ?? [];
  const networkOutPoints = detail?.series.network?.map((point) => safeNumber(point.outBps)) ?? [];
  const metrics = detail?.asset.metrics ?? asset.metrics;
  const collectionLabel = asset.sources.syslog && !asset.sources.agent ? 'Syslog 수집' : 'Agent 수집';

  return (
    <aside id={assetInspectorId} className={`ar-panel ar-inspector ar-resource-detail ${row.severity.toLowerCase()}`} aria-label={`${asset.name} 자산 인스펙터`}>
      <div className="ar-drawer-handle" aria-hidden="true" />
      <div className="ar-panel-heading ar-inspector-heading"><h3>자산 인스펙터</h3><span><i aria-hidden="true" /> Live</span></div>
      <div className="ar-inspector-identity">
        <span className="ar-inspector-shield"><Server size={29} strokeWidth={1.7} aria-hidden="true" /></span>
        <div>
          <strong>{asset.name}</strong><span>IP {asset.managementIp ?? '-'}</span>
          <small>{collectionLabel} <i aria-hidden="true" /> {asset.stale ? 'Delayed' : 'Live'} (30s)</small>
        </div>
        <div className="ar-inspector-severity"><span>{formatAge(asset.lastSeenAt)}</span><strong>{acknowledged ? '확인됨' : <ResourceHealth asset={asset} />}</strong></div>
      </div>
      <AssetStatusEvidence row={row} />
      <div className="ar-metric-grid">
        <Metric label="CPU" value={metrics.cpuUsagePct} />
        <Metric label="MEM" value={metrics.memoryUsagePct} />
        <Metric label="DISK CAP" value={metrics.diskUsagePct} />
        <Metric label="DISK I/O" value={asset.sources.diskIo ? metrics.diskIoUtilizationPct : null} />
        <Metric label="TEMP" value={metrics.temperatureCelsius} suffix="°C" />
      </div>
      <div className="ar-state-grid">
        {failedCount > 0 ? (
          <button type="button" className="ar-state-value ar-service-toggle" aria-label={`서비스 실패 ${failedCount}건`}
            aria-expanded={showFailedServices} aria-controls="operations-failed-services"
            onClick={() => setShowFailedServices(current => !current)}>
            <span>서비스 실패</span><strong>{failedCount} <ChevronDown size={13} aria-hidden="true" /></strong>
          </button>
        ) : <StateValue label="서비스 실패" value={0} />}
        <StateValue label="인터페이스 다운" value={downInterfaces} danger={downInterfaces > 0} />
        <StateValue label="프로세스" value={processes} />
        <StateValue label="소켓" value={sockets} />
        <StateValue label="리슨닝" value={listening} />
      </div>
      <div id="operations-failed-services" hidden={!showFailedServices || failedCount === 0}>
        {showFailedServices && failedCount > 0 ? (
          <FailedServices assetUid={asset.assetUid} services={failedServices} onOpenAlerts={onOpenOperationalAlerts} />
        ) : null}
      </div>
      <div className="cc-inspector-evidence">
        <div className="ar-inspector-section">
          <div className="ar-section-title"><h4>네트워크 인터페이스 ({assetTrafficRows.length})</h4></div>
          {primaryInterface ? (
            <div className="ar-interface-row">
              <strong>{primaryInterface.interfaceName}</strong>
              <span>RX</span><b>{formatBps(primaryInterface.inBps)}</b><MiniSparkline values={networkInPoints.length ? networkInPoints : [primaryInterface.inBps]} />
              <span>TX</span><b>{formatBps(primaryInterface.outBps)}</b><MiniSparkline values={networkOutPoints.length ? networkOutPoints : [primaryInterface.outBps]} color="#74a7d9" />
              <em><i aria-hidden="true" /> {primaryInterface.status || 'up'}</em>
            </div>
          ) : <div className="ar-inline-empty">수집된 인터페이스 트래픽이 없습니다.</div>}
        </div>
        <div className="ar-inspector-section ar-resource-detail-io">
          <div className="ar-section-title"><h4>선택 장비 I/O</h4><span>{detail?.range ?? '선택 범위'}</span></div>
          <div className="ar-resource-detail-io-grid">
            <div><span>Disk I/O</span><DiskIoResource asset={detail?.asset ?? asset} /></div>
            <div><span>Network I/O</span><NetworkIoResource asset={detail?.asset ?? asset} /></div>
          </div>
        </div>
        <div className="ar-inspector-section ar-recent-events">
          <div className="ar-section-title"><h4>최근 이벤트</h4><span>최신 5건</span></div>
          <AssetEventList key={range} assetUid={asset.assetUid} range={range} refreshToken={refreshToken} />
        </div>
      </div>
      <div className="ar-inspector-actions">
        <button className="ar-primary-action" type="button" onClick={onInvestigate}><ListFilter size={19} aria-hidden="true" /> 조사</button>
        <button className="ar-secondary-action" type="button" disabled={acknowledged} onClick={onAcknowledge}><UserPlus size={19} aria-hidden="true" /> {acknowledged ? '확인됨' : '확인/할당'}</button>
      </div>
    </aside>
  );
}

function FailedServices({ assetUid, services, onOpenAlerts }: {
  assetUid: string;
  services: AgentServiceState[];
  onOpenAlerts?: () => void;
}) {
  const [selected, setSelected] = useState<string>();
  return (
    <section className="ar-inspector-section ar-failed-services" aria-label="실패 서비스">
      <div className="ar-section-title">
        <h4>실패 서비스</h4>
        {onOpenAlerts ? <button type="button" className="ar-service-alert-link" onClick={onOpenAlerts}>운영 알림 보기 <ArrowRight size={13} aria-hidden="true" /></button> : null}
      </div>
      {services.length ? (
        <ul>
          {services.map(({ name, displayName, status, observedAt }, index) => (
            <li key={name ?? index}>
              {name ? (
                <button type="button" className="ar-service-row" aria-expanded={selected === name}
                  onClick={() => setSelected(current => current === name ? undefined : name)}>
                  <span>{name}</span><ChevronDown size={14} aria-hidden="true" />
                </button>
              ) : <strong>서비스 이름 미수집</strong>}
              <div className="ar-status-evidence-values">
                {status ? <span>수집 상태 {status}</span> : null}
                {displayName && displayName !== name ? <span>{displayName}</span> : null}
                {observedAt ? <time dateTime={observedAt}>마지막 관측 {formatObservationTime(observedAt)}</time> : null}
              </div>
              {name && selected === name ? <div className="ar-service-logs">
                <p>서비스 이름이 포함된 최근 24시간 로그</p>
                <AssetEventList key={name} assetUid={assetUid} range="24h" query={name} />
              </div> : null}
            </li>
          ))}
        </ul>
      ) : <p className="ar-inline-empty">실패 서비스 상세를 불러오지 못했습니다.</p>}
    </section>
  );
}

function AssetEventList({ assetUid, range, refreshToken = 0, query = '' }: {
  assetUid: string;
  range: RangeValue;
  refreshToken?: number;
  query?: string;
}) {
  const [result, setResult] = useState<AgentLogEvent[] | 'error' | null>(null);
  useEffect(() => {
    const controller = new AbortController();
    void api.agentLogs(range, 'ALL', 5, assetUid, 'ALL', query, controller.signal)
      .then(events => {
        if (!controller.signal.aborted) setResult([...events].sort(sortEventsNewestFirst).slice(0, 5));
      })
      .catch(() => {
        if (!controller.signal.aborted) setResult('error');
      });
    return () => controller.abort();
  }, [assetUid, query, range, refreshToken]);

  if (result === null) return <p className="ar-inline-empty" role="status">로그를 불러오는 중입니다.</p>;
  if (result === 'error') return <p className="ar-inline-empty" role="status">로그를 불러오지 못했습니다.</p>;
  if (result.length === 0) return <p className="ar-inline-empty">{query ? '이 서비스 이름으로 수집된 로그가 없습니다.' : '선택한 시간 범위에 수집된 이벤트가 없습니다.'}</p>;
  return result.map((event, index) => {
    const at = event.observedAt ?? event.eventTime;
    const severity = eventSeverity(event);
    return (
      <div className={`ar-mini-event ${severity.toLowerCase()}`} key={`${event.sourceType}-${event.sourceId}-${event.logKey ?? `${at}-${index}`}`}>
        <time dateTime={at}>{formatTime(at)}</time>
        <SeverityIcon severity={severity} size={16} />
        <span>{event.message?.trim() || '메시지 본문 미수집'}</span>
      </div>
    );
  });
}

function AssetStatusEvidence({ row }: { row: PriorityRow }) {
  if (row.asset.sources.observed !== true || (row.reasons.length === 0 && !hasUnexplainedStatus(row))) {
    return null;
  }

  return (
    <section className="ar-inspector-section ar-status-evidence" aria-labelledby="operations-status-evidence-title">
      <div className="ar-section-title"><h4 id="operations-status-evidence-title">상태 판정 근거</h4></div>
      {row.reasons.length ? (
        <ul role="list">
          {row.reasons.map((reason, index) => {
            const { evidence } = reason;
            const severity = reason.severity?.toLowerCase() ?? '';
            const level = statusReasonSeverities.get(severity)?.label;
            const observed = statusReasonValue(reason);
            const lastSeen = reason.code === 'stale'
              ? row.asset.signals?.collectorFreshness?.lastSeenAt ?? row.asset.lastSeenAt
              : null;
            const criterion = evidence ? formatStatusEvidenceValue(evidence.threshold, evidence.unit) : null;
            return (
              <li key={reason.code ?? index}>
                <div className="ar-status-evidence-reason">
                  <strong>{statusReasonLabel(reason)}</strong>
                  {level ? <span className={`ar-resource-health ${severity}`}>{level}</span> : null}
                </div>
                <div className="ar-status-evidence-values">
                  {observed ? <span>{reason.code === 'stale' ? '마지막 수집 후' : '관측값'} {observed}</span> : null}
                  {criterion && evidence ? <span>{level ? `${level} ` : ''}기준 {criterion} {evidence.operator === 'gt' ? '초과' : '이상'}</span> : null}
                  {lastSeen ? <time dateTime={lastSeen}>마지막 수집 {formatObservationTime(lastSeen)}</time> : null}
                </div>
                {reason.code === 'failed_service' && reason.detail ? <p className="ar-status-evidence-values">{reason.detail}</p> : null}
                {reason.observations?.map((observation, observationIndex) => (
                  <div className="ar-status-evidence-values" key={observationIndex}>
                    {observation.name ? <span>{observation.name}</span> : null}
                    {observation.status ? <span>{observation.status}</span> : null}
                    {observation.observedAt ? (
                      <time dateTime={observation.observedAt}>마지막 관측 {formatObservationTime(observation.observedAt)}</time>
                    ) : null}
                  </div>
                ))}
              </li>
            );
          })}
        </ul>
      ) : <p className="ar-inline-empty">{missingStatusReason}</p>}
    </section>
  );
}

function Metric({ label, value, suffix = '%' }: { label: string; value?: number | null; suffix?: string }) {
  const number = finiteNumber(value);
  return (
    <div className={`ar-metric ${suffix === '%' ? metricTone(number) : ''}`}><span>{label}</span><strong>{number == null ? '-' : `${number.toFixed(1)}${suffix}`}</strong><i aria-hidden="true"><b style={{ width: `${Math.min(Math.max(number ?? 0, 0), 100)}%` }} /></i></div>
  );
}

function StateValue({ label, value, danger = false }: { label: string; value: number; danger?: boolean }) {
  return <div className={`ar-state-value ${danger ? 'danger' : ''}`}><span>{label}</span><strong>{value}</strong></div>;
}

function EventPanel({ events, onOpenAll }: { events: AgentLogEvent[]; onOpenAll: () => void }) {
  const visible = events.filter(isImportantEvent).sort(sortEventsNewestFirst).slice(0, 6);
  return (
    <section className="ar-panel ar-event-panel" aria-labelledby="ar-events-title">
      <div className="ar-panel-heading"><h3 id="ar-events-title">이벤트 스트림</h3><span>최신순 · {visible.length}건</span></div>
      <div className="ar-event-list">
        {visible.length ? visible.map((event, index) => (
          <div className="ar-event-row" key={`${event.observedAt ?? event.eventTime}-${event.assetUid}-${index}`}>
            <span className={`cc-event-icon ${eventSeverity(event).toLowerCase()}`}><SeverityIcon severity={eventSeverity(event)} size={18} /></span><div><strong>{event.assetUid ?? '-'}</strong><p>{event.message ?? event.eventType ?? 'event'}</p><span>{event.eventType ?? event.eventCategory ?? 'event'}</span></div><time>{formatTime(event.observedAt ?? event.eventTime)}</time>
          </div>
        )) : <div className="ar-inline-empty">최근 경고 이벤트가 없습니다.</div>}
      </div>
      <button className="ar-all-events" type="button" onClick={onOpenAll}>모든 이벤트 보기 <ArrowRight size={14} aria-hidden="true" /></button>
    </section>
  );
}

function CoveragePanel({ coverage, total }: { coverage: ReturnType<typeof buildCoverage>; total: number }) {
  return (
    <section className="ar-panel ar-coverage-panel" aria-labelledby="ar-coverage-title">
      <div className="ar-panel-heading"><h3 id="ar-coverage-title">수집 커버리지 <small>(현재 자산 {total})</small></h3></div>
      <div className="ar-coverage-grid">
        {coverage.map((source) => (
          <div className={`ar-coverage-source ${source.count > 0 ? 'healthy' : ''}`} key={source.label}>
            {source.count > 0 ? <CheckCircle2 size={22} aria-hidden="true" /> : <XCircle size={22} aria-hidden="true" />}
            <div><strong>{source.label}</strong><span>{source.count > 0 ? '수집 중' : '미수집'}</span></div>
            <b>{source.count} / {total}</b>
          </div>
        ))}
      </div>
      <footer className="ar-coverage-footer">수집 상태는 30초 간격으로 갱신됩니다.</footer>
    </section>
  );
}

function SeverityIcon({ severity, size = 22 }: { severity: Severity; size?: number }) {
  return severity === 'CRITICAL'
    ? <CircleAlert size={size} strokeWidth={1.8} aria-hidden="true" />
    : <ShieldAlert size={size} strokeWidth={1.8} aria-hidden="true" />;
}

function MiniSparkline({ values, color = '#087f8c', max }: { values: number[]; color?: string; max?: number }) {
  const data = normalizeSparkline(values, max).map((value, index) => ({ index, value }));
  return (
    <LineChart className="ar-sparkline" width={52} height={18} data={data} margin={{ top: 2, right: 1, bottom: 2, left: 1 }} aria-hidden="true">
      <Line type="monotone" dataKey="value" stroke={color} strokeWidth={1.3} dot={false} isAnimationActive={false} />
    </LineChart>
  );
}

function buildFleetResourceSummary(assets: AssetMetricSummary[]) {
  const cpuValues = assets.map((asset) => finiteNumber(asset.metrics.cpuUsagePct)).filter((value): value is number => value != null);
  const memoryValues = assets.map((asset) => finiteNumber(asset.metrics.memoryUsagePct)).filter((value): value is number => value != null);
  const diskAssets = assets.filter((asset) => asset.sources.diskIo === true);
  const networkAssets = assets.filter((asset) => asset.sources.traffic === true);
  return {
    total: assets.length,
    reporting: assets.filter((asset) => asset.sources.observed === true).length,
    stale: assets.filter((asset) => asset.sources.observed === true && asset.stale).length,
    attention: assets.filter((asset) => asset.stale || asset.health === 'critical' || asset.health === 'warning' || asset.health === 'unknown').length,
    cpuReporting: cpuValues.length,
    memoryReporting: memoryValues.length,
    diskReporting: diskAssets.length,
    networkReporting: networkAssets.length,
    avgCpuUsagePct: average(cpuValues),
    avgMemoryUsagePct: average(memoryValues),
    diskReadBps: sumPresentMetrics(diskAssets, (asset) => asset.metrics.diskReadBps),
    diskWriteBps: sumPresentMetrics(diskAssets, (asset) => asset.metrics.diskWriteBps),
    diskReadIops: sumPresentMetrics(diskAssets, (asset) => asset.metrics.diskReadIops),
    diskWriteIops: sumPresentMetrics(diskAssets, (asset) => asset.metrics.diskWriteIops),
    networkInBps: sumPresentMetrics(networkAssets, (asset) => asset.metrics.networkInBps),
    networkOutBps: sumPresentMetrics(networkAssets, (asset) => asset.metrics.networkOutBps)
  };
}

function compareResourceRows(left: PriorityRow, right: PriorityRow, sort: ResourceSort) {
  if (sort.key === 'name') {
    const comparison = left.asset.name.localeCompare(right.asset.name, 'ko', { numeric: true, sensitivity: 'base' });
    return (sort.direction === 'asc' ? comparison : -comparison) || left.asset.assetUid.localeCompare(right.asset.assetUid);
  }
  const leftValue = resourceSortValue(left.asset, sort.key);
  const rightValue = resourceSortValue(right.asset, sort.key);
  const comparison = compareOptionalNumbers(leftValue, rightValue, sort.direction);
  return comparison || left.asset.name.localeCompare(right.asset.name, 'ko', { numeric: true, sensitivity: 'base' });
}

function resourceSortValue(asset: AssetMetricSummary, key: ResourceSortKey) {
  switch (key) {
    case 'health':
      return asset.health === 'critical' ? 5 : asset.health === 'warning' ? 4 : asset.sources.observed === true && asset.stale ? 3 : asset.health === 'unknown' ? 2 : 0;
    case 'cpu':
      return finiteNumber(asset.metrics.cpuUsagePct);
    case 'memory':
      return finiteNumber(asset.metrics.memoryUsagePct);
    case 'diskIo':
      return asset.sources.diskIo === true
        ? safeNumber(asset.metrics.diskReadBps) + safeNumber(asset.metrics.diskWriteBps)
        : null;
    case 'network':
      return asset.sources.traffic === true
        ? safeNumber(asset.metrics.networkInBps) + safeNumber(asset.metrics.networkOutBps)
        : null;
    case 'freshness': {
      const timestamp = Date.parse(asset.lastSeenAt ?? '');
      return Number.isFinite(timestamp) ? timestamp : null;
    }
    default:
      return null;
  }
}

function compareOptionalNumbers(left: number | null, right: number | null, direction: SortDirection) {
  if (left == null && right == null) {
    return 0;
  }
  if (left == null) {
    return 1;
  }
  if (right == null) {
    return -1;
  }
  return direction === 'asc' ? left - right : right - left;
}

function sumPresentMetrics(assets: AssetMetricSummary[], select: (asset: AssetMetricSummary) => number | null | undefined) {
  const values = assets.map((asset) => finiteNumber(select(asset))).filter((value): value is number => value != null);
  return values.length ? values.reduce((total, value) => total + value, 0) : null;
}

function average(values: number[]) {
  return values.length ? values.reduce((total, value) => total + value, 0) / values.length : null;
}

function resourceHealthTone(asset: AssetMetricSummary) {
  if (asset.sources.observed !== true) {
    return 'unknown';
  }
  if (asset.health === 'critical' || asset.health === 'warning') {
    return asset.health;
  }
  return asset.stale ? 'stale' : asset.health;
}

function metricTone(value?: number | null) {
  const number = finiteNumber(value);
  if (number == null) {
    return 'missing';
  }
  if (number >= 90) {
    return 'critical';
  }
  if (number >= 80) {
    return 'warning';
  }
  return 'healthy';
}

function rangeLabel(range: RangeValue) {
  return range === '15m' ? '최근 15분' : range === '1h' ? '최근 1시간' : '최근 24시간';
}

function formatPercent(value?: number | null) {
  const number = finiteNumber(value);
  return number == null ? '—' : `${number.toFixed(1)}%`;
}

function formatBytesPerSecond(value?: number | null) {
  const number = finiteNumber(value);
  if (number == null) {
    return '—';
  }
  const absolute = Math.abs(number);
  const units = ['B/s', 'KB/s', 'MB/s', 'GB/s', 'TB/s'];
  let unitIndex = 0;
  let scaled = absolute;
  while (scaled >= 1024 && unitIndex < units.length - 1) {
    scaled /= 1024;
    unitIndex += 1;
  }
  const signed = number < 0 ? -scaled : scaled;
  const digits = unitIndex === 0 || scaled >= 100 ? 0 : scaled >= 10 ? 1 : 2;
  return `${signed.toFixed(digits)} ${units[unitIndex]}`;
}

function formatIops(value?: number | null) {
  const number = finiteNumber(value);
  if (number == null) {
    return '—';
  }
  if (Math.abs(number) >= 1000) {
    return `${(number / 1000).toFixed(Math.abs(number) >= 10000 ? 0 : 1)}K IOPS`;
  }
  return `${number.toFixed(number >= 100 ? 0 : 1)} IOPS`;
}

function formatOptionalBps(value?: number | null) {
  const number = finiteNumber(value);
  return number == null ? '—' : formatBps(number);
}

function formatCount(value?: number | null) {
  const number = finiteNumber(value);
  return number == null ? '—' : Math.round(number).toLocaleString('ko-KR');
}

function buildManagedAssets(metricAssets: AssetMetricSummary[], registeredAssets: Asset[]) {
  const rows = new Map(metricAssets.map((asset) => [asset.assetUid, asset]));
  for (const asset of registeredAssets) {
    if (!rows.has(asset.assetUid)) {
      rows.set(asset.assetUid, {
        id: asset.id,
        assetUid: asset.assetUid,
        name: asset.name,
        assetType: asset.assetType,
        managementIp: asset.managementIp,
        location: asset.location,
        description: asset.description,
        status: asset.status,
        lastSeenAt: asset.lastSeenAt,
        stale: true,
        health: 'unknown',
        sources: { registered: true, observed: false },
        metrics: {},
        signals: { reasons: [{ code: 'not_observed', label: '수집 데이터 없음', severity: 'warning' }] }
      });
    }
  }
  return [...rows.values()];
}

function buildPriorityRow(asset: AssetMetricSummary): PriorityRow {
  const reasons = [...(asset.signals?.reasons ?? [])].sort((left, right) =>
    (statusReasonSeverities.get(right.severity?.toLowerCase() ?? '')?.rank ?? 0)
    - (statusReasonSeverities.get(left.severity?.toLowerCase() ?? '')?.rank ?? 0)
  );
  const critical = asset.health === 'critical' || reasons.some((reason) => reason.severity === 'critical');
  const high = Boolean(asset.stale)
    || safeNumber(asset.security?.failedServices) > 0
    || safeNumber(asset.security?.interfacesDown ?? asset.signals?.interfacesDown) > 0
    || reasons.some((reason) => /stale|sudo|service|interface_down|event_error/i.test(reason.code ?? ''));
  const securityCount = safeNumber(asset.security?.failedServices)
    + safeNumber(asset.security?.firewallDisabled)
    + safeNumber(asset.security?.interfacesDown)
    + safeNumber(asset.security?.securityEvents);
  const severity: Severity = critical ? 'CRITICAL' : high ? 'HIGH' : 'MEDIUM';
  const signals = reasons.map((reason) => [reason.label, reason.detail, statusReasonSummary(reason)].filter(Boolean).join(' · '));
  if (signals.length === 0 && securityCount > 0) {
    signals.push(`보안·운영 신호 ${securityCount}건`);
  }
  if (signals.length === 0 && asset.stale) {
    signals.push('수집 지연');
  }
  if (signals.length === 0) {
    signals.push('활성 위험 신호 없음');
  }
  return {
    asset,
    severity,
    reasons,
    signals,
    actionable: critical || high || asset.health === 'warning' || reasons.length > 0 || securityCount > 0,
    ageSeconds: ageSeconds(asset.lastSeenAt)
  };
}

function hasUnexplainedStatus({ asset, reasons }: PriorityRow) {
  return reasons.length === 0 && asset.sources.observed === true
    && (asset.health === 'warning' || asset.health === 'critical' || asset.stale === true);
}

function statusReasonLabel(reason: AssetStatusReason) {
  return statusReasonLabels.get(reason.code ?? '') ?? (reason.label?.trim() || '판정 사유');
}

function statusReasonSummary(reason: AssetStatusReason) {
  return [statusReasonLabel(reason), statusReasonValue(reason, true)].filter(Boolean).join(' ');
}

function statusReasonValue(reason: AssetStatusReason, compact = false) {
  if (reason.evidence) {
    return formatStatusEvidenceValue(reason.evidence.value, reason.evidence.unit, compact);
  }
  return reason.code === 'stale' ? null : reason.detail?.trim();
}

function formatStatusEvidenceValue(value: number, unit: string, compact = false) {
  if (!Number.isFinite(value)) {
    return null;
  }
  if (unit === 'seconds') {
    return compact ? formatDuration(Math.floor(value)) : formatAssessmentDuration(value);
  }
  const suffix = unit === 'count' ? '건' : unit === 'C' ? '°C' : unit;
  return `${value.toLocaleString('ko-KR', { maximumFractionDigits: compact ? 1 : 3 })}${suffix}`;
}

function buildCoverage(assets: AssetMetricSummary[], events: AgentLogEvent[]) {
  const eventAssets = (pattern: RegExp) => new Set(
    events.filter((event) => pattern.test(`${event.sourceName ?? ''} ${event.program ?? ''} ${event.eventType ?? ''}`))
      .map((event) => event.assetUid)
      .filter((value): value is string => Boolean(value))
  ).size;
  return [
    { label: 'AGENT', count: assets.filter((asset) => asset.sources.agent).length },
    { label: 'SNMP', count: assets.filter((asset) => asset.sources.snmp).length },
    { label: 'Suricata', count: eventAssets(/suricata/i) },
    { label: 'Zeek', count: eventAssets(/zeek/i) }
  ];
}

function mergeTrafficRows(groups: InterfaceTraffic[][]) {
  const rows = new Map<string, InterfaceTraffic>();
  for (const group of groups) {
    for (const row of group) {
      const key = `${row.assetUid}-${row.interfaceName}`;
      const previous = rows.get(key);
      rows.set(key, previous ? {
        ...previous,
        inBps: Math.max(previous.inBps, row.inBps),
        outBps: Math.max(previous.outBps, row.outBps),
        utilizationPct: Math.max(previous.utilizationPct, row.utilizationPct),
        errors: Math.max(previous.errors, row.errors),
        discards: Math.max(previous.discards, row.discards),
        status: row.status || previous.status
      } : row);
    }
  }
  return [...rows.values()];
}

function normalizeSparkline(values: number[], explicitMax?: number) {
  const finite = values.filter(Number.isFinite);
  const source = finite.length > 1 ? finite : [finite[0] ?? 0, finite[0] ?? 0];
  const max = explicitMax ?? Math.max(...source, 1);
  return source.map((value) => Math.max(0, Math.min(100, (value / max) * 100)));
}

function eventSeverity(event: AgentLogEvent): Severity {
  const severity = (event.severity ?? '').toUpperCase();
  if (severity === 'CRITICAL' || severity === 'ERROR') {
    return 'CRITICAL';
  }
  return severity === 'WARNING' || severity === 'WARN' ? 'HIGH' : 'MEDIUM';
}

function isImportantEvent(event: AgentLogEvent) {
  return ['CRITICAL', 'ERROR', 'WARNING', 'WARN'].includes((event.severity ?? '').toUpperCase());
}

function sortEventsNewestFirst(left: AgentLogEvent, right: AgentLogEvent) {
  return Date.parse(right.observedAt ?? right.eventTime ?? '') - Date.parse(left.observedAt ?? left.eventTime ?? '');
}

function isFailedService(status?: string) {
  return ['failed', 'error'].includes((status ?? '').trim().toLowerCase());
}

function isHealthyInterface(status?: string) {
  return ['up', 'active', 'running', 'unknown'].includes((status ?? '').toLowerCase());
}

function totalTraffic(row: InterfaceTraffic) {
  return safeNumber(row.inBps) + safeNumber(row.outBps);
}

function finiteNumber(value?: number | null) {
  return value == null || !Number.isFinite(value) ? null : Number(value);
}

function safeNumber(value?: number | null) {
  return finiteNumber(value) ?? 0;
}

function ageSeconds(value?: string | null) {
  if (!value) {
    return Number.MAX_SAFE_INTEGER;
  }
  const age = Date.now() - Date.parse(value);
  return Number.isFinite(age) ? Math.max(0, Math.round(age / 1000)) : Number.MAX_SAFE_INTEGER;
}

function formatAge(value?: string | null) {
  const seconds = ageSeconds(value);
  if (!Number.isFinite(seconds) || seconds === Number.MAX_SAFE_INTEGER) {
    return '-';
  }
  return `${formatDuration(seconds)} 전`;
}

function formatDuration(seconds: number) {
  if (seconds < 60) {
    return `${seconds}초`;
  }
  if (seconds < 3600) {
    return `${Math.floor(seconds / 60)}분`;
  }
  return `${Math.floor(seconds / 3600)}시간`;
}

function formatAssessmentDuration(ageSeconds: number) {
  const hours = Math.floor(ageSeconds / 3600);
  const minutes = Math.floor(ageSeconds / 60) % 60;
  const remainder = ageSeconds % 60;
  const seconds = remainder < 1 ? Math.round(remainder * 10) / 10 : Math.floor(remainder);
  const parts = [];
  if (hours > 0) parts.push(`${hours}시간`);
  if (minutes > 0) parts.push(`${minutes}분`);
  if (remainder > 0) parts.push(seconds > 0 ? `${seconds}초` : '0.1초 미만');
  return parts.join(' ') || '0초';
}

function formatObservationTime(value: string) {
  const day = new Date(value).toLocaleDateString('ko-KR', { timeZone: 'Asia/Seoul' });
  return `${day} ${formatTime(value)}`;
}

function formatTime(value?: string | null) {
  if (!value) {
    return '--:--:-- KST';
  }
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    return '--:--:-- KST';
  }
  return `${date.toLocaleTimeString('en-GB', { hour12: false, timeZone: 'Asia/Seoul' })} KST`;
}

function loadWithTimeout<T>(request: Promise<T>, fallback: T): Promise<LoadResult<T>> {
  return Promise.race([
    request.then((value) => ({ ok: true, value })).catch(() => ({ ok: false, value: fallback })),
    new Promise<LoadResult<T>>((resolve) => {
      window.setTimeout(() => resolve({ ok: false, value: fallback }), REQUEST_TIMEOUT_MS);
    })
  ]);
}
