import { RefreshCw } from 'lucide-react';
import { useEffect, useMemo, useState } from 'react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { NativeSelect } from '@/components/ui/native-select';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { api } from '../lib/api';

const sections = {
  wireless: '무선 상태 및 접속 단말',
  dhcp: 'DHCP 임대 목록',
  ipv6: 'IPv6',
  routes: '라우팅 테이블',
  forwarding: '포트 포워딩',
  connections: 'NAT 연결 목록',
  security: '보안 알림 이력'
} as const;

type Section = keyof typeof sections;
type Entry = Record<string, string | number | null | undefined>;
type InventoryData = {
  radios?: Entry[];
  stations?: Entry[];
  leases?: Entry[];
  addresses?: Entry[];
  routes?: Entry[];
  neighbors?: Entry[];
  rules?: string[];
  configured?: Entry[];
  active?: Entry[];
  connections?: Entry[];
  events?: Entry[];
  mode?: string;
  enabled?: boolean;
  hasMore?: boolean;
  nextOffset?: number;
};
type Snapshot = { observedAt: string | null; data: InventoryData };
type Column = readonly [key: string, label: string, format?: (value: Entry[string]) => string];

const routeColumns: Column[] = [
  ['destination', '목적지'], ['gateway', '게이트웨이'], ['interface', '인터페이스'],
  ['table', '테이블'], ['metric', '메트릭'], ['type', '유형'], ['raw', '라우트']
];

const date = new Intl.DateTimeFormat('ko-KR', { dateStyle: 'medium', timeStyle: 'medium' });
const formatDate = (value: Entry[string]) => {
  const timestamp = typeof value === 'string' ? Date.parse(value) : NaN;
  return Number.isFinite(timestamp) ? date.format(timestamp) : '—';
};
const unit = (suffix: string) => (value: Entry[string]) => value == null ? '—' : `${value}${suffix}`;
const rate = (value: Entry[string]) => typeof value === 'number' ? `${Number((value / 1000).toFixed(2))} Mbps` : '—';
const text = (value: Entry[string]) => value == null || value === '' ? '—' : String(value);

export function AsuswrtInventoryPanel({ assetUid }: { assetUid: string }) {
  const [section, setSection] = useState<Section>('wireless');
  const [offset, setOffset] = useState(0);
  const [reload, setReload] = useState(0);
  const [state, setState] = useState<{ snapshot?: Snapshot; loading: boolean; error: boolean }>({ loading: true, error: false });

  useEffect(() => {
    const controller = new AbortController();
    setState(previous => ({ ...previous, loading: true, error: false }));
    api.asuswrtInventory<InventoryData>(assetUid, section, offset, controller.signal)
      .then(snapshot => {
        if (!controller.signal.aborted) setState({ snapshot, loading: false, error: false });
      })
      .catch(() => {
        if (!controller.signal.aborted) setState(previous => ({ ...previous, loading: false, error: true }));
      });
    return () => controller.abort();
  }, [assetUid, section, offset, reload]);

  useEffect(() => {
    if (offset > 0) return;
    const timer = window.setInterval(() => setReload(value => value + 1), 60_000);
    return () => window.clearInterval(timer);
  }, [offset]);

  const snapshot = state.snapshot;
  const events = snapshot?.data.events ?? [];
  const hasData = Boolean(snapshot?.observedAt || events.length);
  const stale = snapshot?.observedAt ? Date.now() - Date.parse(snapshot.observedAt) > 180_000 : false;

  return (
    <section aria-label="ASUSWRT 장비 상태" className="min-w-0 space-y-3 py-2">
      <div className="flex flex-wrap items-center gap-2">
        <NativeSelect aria-label="조회 항목" className="w-full sm:w-52" value={section} onChange={event => {
          setState({ loading: true, error: false });
          setSection(event.target.value as Section);
          setOffset(0);
        }}>
          {Object.entries(sections).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </NativeSelect>
        <Button variant="outline" size="sm" onClick={() => setReload(value => value + 1)} disabled={state.loading}>
          <RefreshCw size={14} aria-hidden="true" /> 새로고침
        </Button>
        {snapshot?.observedAt && <span className="text-xs text-muted-foreground">마지막 수집 {formatDate(snapshot.observedAt)}</span>}
        {stale && <span className="text-xs text-amber-600" role="status">수집 지연</span>}
      </div>
      {state.error && <p role="alert" className="text-sm text-destructive">장비 상태를 불러오지 못했습니다. 다시 시도하세요.</p>}
      {!hasData && !state.error && <p role="status" className="text-sm text-muted-foreground">
        {state.loading ? '장비 상태를 불러오는 중입니다.' : '이 항목의 수집 기록이 없습니다.'}
      </p>}
      {hasData && snapshot && <InventorySection key={`${section}:${offset}`} section={section} data={snapshot.data} />}
      {section === 'security' && hasData && (
        <div className="flex items-center gap-2">
          <Button variant="outline" size="sm" disabled={!offset || state.loading} onClick={() => setOffset(value => Math.max(0, value - 100))}>최신 쪽</Button>
          <span className="text-xs text-muted-foreground">{Math.floor(offset / 100) + 1} 페이지</span>
          <Button variant="outline" size="sm" disabled={!snapshot?.data.hasMore || state.loading} onClick={() => setOffset(snapshot?.data.nextOffset ?? offset)}>오래된 이력</Button>
        </div>
      )}
    </section>
  );
}

function InventorySection({ section, data }: { section: Section; data: InventoryData }) {
  switch (section) {
    case 'wireless':
      return <>
        <InventoryTable title="무선 상태" entries={data.radios} empty="수집된 무선 인터페이스가 없습니다." columns={[
          ['ssid', 'SSID'], ['interface', '인터페이스'], ['bssid', 'BSSID'], ['channel', '채널'], ['channelSpec', '채널 대역폭'],
          ['noiseDbm', '노이즈', unit(' dBm')], ['utilizationPct', '채널 사용률', unit('%')], ['dfs', 'DFS'], ['raw', '장비 원문']
        ]} />
        <InventoryTable title="접속 단말" entries={data.stations} empty="현재 접속한 무선 단말이 없습니다." columns={[
          ['ssid', 'SSID'], ['hostname', '호스트명'], ['address', 'IP 주소'], ['mac', 'MAC 주소'],
          ['rssiDbm', 'RSSI', unit(' dBm')], ['state', '상태'], ['txKbps', '송신 속도', rate],
          ['rxKbps', '수신 속도', rate], ['connectedSeconds', '접속 시간', unit('초')], ['raw', '장비 원문']
        ]} />
      </>;
    case 'dhcp':
      return <InventoryTable title="DHCP 임대 목록" entries={data.leases} empty="현재 DHCP 임대가 없습니다." columns={[
        ['hostname', '호스트명'], ['address', 'IP 주소'], ['mac', 'MAC 주소'], ['expiresAt', '만료 시각', formatDate]
      ]} />;
    case 'ipv6':
      return <>
        <p className="text-sm">IPv6 {data.mode === 'disabled' ? '비활성화' : text(data.mode)}</p>
        <InventoryTable title="IPv6 주소" entries={data.addresses} empty="할당된 IPv6 주소가 없습니다." columns={[
          ['interface', '인터페이스'], ['address', '주소'], ['scope', '범위']
        ]} />
        <InventoryTable title="IPv6 라우트" entries={data.routes} empty="IPv6 라우트가 없습니다." columns={routeColumns} />
        <InventoryTable title="IPv6 이웃" entries={data.neighbors} empty="관측된 IPv6 이웃이 없습니다." columns={[
          ['address', '주소'], ['interface', '인터페이스'], ['mac', 'MAC 주소'], ['state', '상태']
        ]} />
      </>;
    case 'routes':
      return <>
        <InventoryTable title="IPv4 라우팅 테이블" entries={data.routes} empty="IPv4 라우트가 없습니다." columns={routeColumns} />
        <InventoryTable title="라우팅 정책" entries={data.rules?.map(rule => ({ rule }))} empty="라우팅 정책이 없습니다." columns={[[ 'rule', '규칙' ]]} />
      </>;
    case 'forwarding':
      return <>
        <p className="text-sm">포트 포워딩 {data.enabled ? '활성화' : '비활성화'}</p>
        <InventoryTable title="등록된 포트 포워딩" entries={data.configured} empty="등록된 포트 포워딩 규칙이 없습니다." columns={[
          ['name', '이름'], ['protocol', '프로토콜'], ['externalPort', '외부 포트'], ['destination', '내부 주소'], ['internalPort', '내부 포트'], ['source', '송신지']
        ]} />
        <InventoryTable title="활성 포트 포워딩" entries={data.active} empty="활성 포트 포워딩 규칙이 없습니다." columns={[
          ['chain', '체인'], ['action', '동작'], ['protocol', '프로토콜'], ['source', '송신지'], ['externalPort', '외부 포트'], ['destination', '변환 목적지'], ['internalPort', '내부 포트']
        ]} />
      </>;
    case 'connections':
      return <InventoryTable title="NAT 연결 목록" entries={data.connections?.filter(row => row.nat)} empty="현재 NAT 연결이 없습니다." searchable columns={[
        ['family', 'IP'], ['protocol', '프로토콜'], ['source', '원본 송신지'], ['destination', '원본 목적지'],
        ['translatedSource', '변환 송신지'], ['translatedDestination', '변환 목적지'], ['nat', '변환'],
        ['state', '상태'], ['timeoutSeconds', '만료까지', unit('초')]
      ]} />;
    case 'security':
      return <InventoryTable title="보안 알림 이력" entries={data.events} empty="저장된 보안 알림이 없습니다." pageSize={100} columns={[
        ['eventAt', '발생 시각', formatDate], ['observedAt', '최초 수집', formatDate], ['level', '등급'], ['message', '메시지']
      ]} />;
  }
}

function InventoryTable({ title, entries = [], empty, columns, searchable = false, pageSize = 50 }: {
  title: string; entries?: Entry[]; empty: string; columns: Column[]; searchable?: boolean; pageSize?: number;
}) {
  const [query, setQuery] = useState('');
  const [page, setPage] = useState(0);
  const matches = useMemo(() => {
    const term = query.trim().toLowerCase();
    return term ? entries.filter(entry => Object.values(entry).some(value => String(value ?? '').toLowerCase().includes(term))) : entries;
  }, [entries, query]);
  const lastPage = Math.max(0, Math.ceil(matches.length / pageSize) - 1);
  const currentPage = Math.min(page, lastPage);

  return (
    <section aria-label={title} className="min-w-0 space-y-2 rounded-md border border-border px-3 py-2">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h4 className="text-sm font-semibold">{title} <span className="text-xs font-normal text-muted-foreground">{matches.length}건</span></h4>
        {searchable && entries.length > 0 && <Input aria-label={`${title} 검색`} className="w-full sm:w-56" placeholder="주소, 프로토콜, 상태 검색" value={query} onChange={event => { setQuery(event.target.value); setPage(0); }} />}
      </div>
      {matches.length > 0 ? (
        <div className="overflow-x-auto">
          <Table>
            <TableHeader><TableRow>{columns.map(([key, label]) => <TableHead key={key} scope="col" className="whitespace-nowrap">{label}</TableHead>)}</TableRow></TableHeader>
            <TableBody>{matches.slice(currentPage * pageSize, (currentPage + 1) * pageSize).map((entry, index) => (
              <TableRow key={entry.eventId ?? currentPage * pageSize + index}>
                {columns.map(([key, label, formatter]) => (
                  <TableCell key={key} className={key === 'message' ? 'min-w-52 break-words' : 'whitespace-nowrap'}>
                    {key === 'raw' && label === '장비 원문' && entry.raw ? (
                      <details>
                        <summary className="cursor-pointer text-primary">원문 보기</summary>
                        <pre className="mt-1 max-h-64 min-w-48 max-w-md overflow-auto whitespace-pre-wrap text-xs">{entry.raw}</pre>
                      </details>
                    ) : (formatter ?? text)(entry[key])}
                  </TableCell>
                ))}
              </TableRow>
            ))}</TableBody>
          </Table>
        </div>
      ) : <p className="text-xs text-muted-foreground">{entries.length ? '검색 조건에 맞는 항목이 없습니다.' : empty}</p>}
      {lastPage > 0 && <div className="flex items-center gap-2">
        <Button variant="outline" size="sm" disabled={currentPage === 0} onClick={() => setPage(currentPage - 1)}>이전 {title}</Button>
        <span className="text-xs text-muted-foreground">{currentPage + 1} / {lastPage + 1}</span>
        <Button variant="outline" size="sm" disabled={currentPage === lastPage} onClick={() => setPage(currentPage + 1)}>다음 {title}</Button>
      </div>}
    </section>
  );
}
