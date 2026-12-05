import { useId, useLayoutEffect, useRef, useState } from 'react';
import { Activity, ArrowUpRight, ChevronDown, Clock3, Database, Radar, RefreshCw, ShieldAlert } from 'lucide-react';
import { huntApi, type HuntCoverage, type HuntFollowUp, type HuntOverview, type HuntResource,
  type HuntSourceCoverage, type PriorityCase } from '../lib/huntApi';
import { usePriorityHunt } from '../lib/usePriorityHunt';
import { describeHuntAlert } from '../lib/huntAlertText';
import { CaseFacts, detectorLabels, EvidenceTimeline, followUpLabels, OpenInvestigationButton,
  RecordedTime, type CaseAssets } from './PriorityCaseDetails';
import './priority-cases.css';

const statusLabels: Record<string, string> = {
  READY: '분석 완료', PARTIAL: '부분 분석', DELAYED: '분석 지연', WAITING: '첫 분석 대기',
  NEEDS_CONFIGURATION: '설정 필요', FAILED: '분석 실패', DISABLED: '자동 헌팅 중지',
  NOT_CHECKED: '미검사', MISSING_WINDOW: '검사 구간 미확인', MISSING_SOURCE: '수집원 미확인',
  ASSET_UNVERIFIED: '자산 귀속 미확인', TARGET_UNVERIFIED: '대상 미확인', MISSING_INPUT: '검사 자료 부족',
};
const priorityLabels = { P1: '사건', P2: '조사 후보', P3: '관측' };
const coverageNames: Record<string, string> = {
  IOC_OBSERVATION: '위협 지표 대조', ACCOUNT_SEQUENCE: '계정 접근·권한 추적',
  NEW_DESTINATION_PERIODIC: '신규 목적지 주기 통신', FIREWALL_ACCESS: '방화벽 차단 후 접근 추적',
};
const formatCount = (count: number) => count.toLocaleString('ko-KR');
const pageSize = 5;
type DetailLinks = {
  assets?: CaseAssets; onOpenAsset?: (uid: string) => void;
  onOpenInvestigation?: (resource: HuntResource) => void;
};
type HuntSection = 'results' | 'activity';

async function readOverview(signal: AbortSignal) {
  const value = await huntApi.overview(signal);
  if (!value || !Array.isArray(value.cases) || !Array.isArray(value.activities)
    || !Number.isInteger(value.openP1) || !Number.isInteger(value.recentCount)
    || !value.windowFrom || !value.windowUntil || !value.status) {
    throw new Error('헌팅 현황 응답을 확인할 수 없습니다.');
  }
  return value;
}

export function AutonomousHunt({ section, onSectionChange, ...links }: DetailLinks & { section: HuntSection; onSectionChange: (section: HuntSection) => void }) {
  const { data, loading, error, refresh, clearRestrictedData } = usePriorityHunt(readOverview);
  const results = section === 'results';
  return <div className="hunt-auto">
    <div className="hunt-auto-heading">
      <h3>{results ? '자동 헌팅 현황' : '헌팅 활동'}</h3>
      <button type="button" onClick={() => void refresh()} disabled={loading} aria-label="헌팅 현황 새로고침">
        <RefreshCw size={14} aria-hidden="true" />새로고침
      </button>
    </div>
    {error && <p className="hunt-read-error" role="alert"><strong>헌팅 현황 {data ? '갱신' : '조회'} 실패</strong> {error}
      {data && <span>마지막으로 불러온 결과를 표시합니다.</span>}</p>}
    {!data && !error && <p role="status" className="hunt-read-pending">자동 조사 결과를 불러오는 중입니다.</p>}
    {data && <>
      {results && <OverviewSummary data={data} />}
      <AutomaticCases data={data} section={section} stale={Boolean(error)}
        onSectionChange={onSectionChange} onRestricted={clearRestrictedData} {...links} />
      {results && <CoveragePanel coverage={data.coverage ?? []} />}
    </>}
  </div>;
}

function Status({ value, source = false }: { value: string; source?: boolean }) {
  const label = source && value === 'WAITING' ? '자료 대기' : statusLabels[value] ?? value;
  return <span className="hunt-scan-status" data-status={value}>{label}</span>;
}

function OverviewSummary({ data }: { data: HuntOverview }) {
  return <section className="hunt-run-summary" aria-label="헌팅 요약">
    <div className="hunt-summary-cell">
      <span className="hunt-metric-label"><ShieldAlert size={15} aria-hidden="true" />미해결 P1 사건</span>
      <div className="hunt-metric-value" data-urgent={data.openP1 > 0}>{formatCount(data.openP1)}<small>건</small></div>
      <a href="#incidents">공용 사건함 <ArrowUpRight size={13} aria-hidden="true" /></a>
    </div>
    <div className="hunt-summary-cell">
      <span className="hunt-metric-label"><Activity size={15} aria-hidden="true" />최근 24시간 사건·후보</span>
      <div className="hunt-metric-value">{formatCount(data.recentCount)}<small>건</small></div>
      <span className="hunt-metric-note">새로 열렸거나 근거가 바뀐 P1·P2</span>
    </div>
    <div className="hunt-summary-cell hunt-run-state">
      <span className="hunt-metric-label"><Clock3 size={15} aria-hidden="true" />마지막 분석 완료</span>
      <div className="hunt-last-success"><RecordedTime value={data.lastSuccessAt} /> <Status value={data.status} /></div>
      <span className="hunt-metric-note">최근 시도 <RecordedTime value={data.lastAttemptAt} /></span>
    </div>
    {data.message && <p className="hunt-run-message">{data.message}</p>}
  </section>;
}

function AutomaticCases({ data, section, onSectionChange, stale, ...links }: DetailLinks & {
  data: HuntOverview; section: HuntSection; onSectionChange: (section: HuntSection) => void; stale: boolean; onRestricted: (message: string) => void;
}) {
  const prefix = useId();
  const focus = useRef<string | null>(null);
  const [view, setView] = useState({ section, page: 0, selected: null as string | null });
  const { page, selected } = view.section === section ? view : { page: 0, selected: null };
  const activity = section === 'activity';
  const items = activity ? data.activities : data.cases;
  const total = activity ? (data.activityCount ?? items.length) : data.recentCount;
  const visible = new Map([...data.cases, ...data.activities].map(item => [item.id, item]));
  const pages = Math.ceil(items.length / pageSize);
  const currentPage = Math.min(page, Math.max(0, pages - 1));
  const title = activity ? '최근 헌팅 활동' : '최근 24시간 사건·후보';
  function openRelated(id: string) {
    const index = data.cases.findIndex(item => item.id === id);
    const next = index >= 0 ? 'results' : 'activity';
    const position = index >= 0 ? index : data.activities.findIndex(item => item.id === id);
    if (position < 0) return;
    focus.current = id;
    setView({ section: next, page: Math.floor(position / pageSize), selected: id });
    onSectionChange(next);
  }
  useLayoutEffect(() => {
    if (selected && selected === focus.current) {
      document.getElementById(prefix + selected)?.focus();
      focus.current = null;
    }
  }, [selected, currentPage, section, prefix]);
  return <section className="hunt-auto-results" aria-label={title}>
    <header className="hunt-panel-head">
      <div><h3>{title}</h3><p>{activity ? '약한 관측과 자동 추적에서 확인한 내용을 살펴보세요.' : '우선순위가 높은 순서로 표시합니다.'}</p></div>
      <span className="hunt-window"><RecordedTime value={data.windowFrom} /> ~ <RecordedTime value={data.windowUntil} /></span>
    </header>
    {!items.length && !stale && <div className="hunt-empty">
      <span className="hunt-empty-icon"><Radar size={22} aria-hidden="true" /></span>
      <div><strong>{activity ? '기록된 헌팅 활동이 없습니다.' : '최근 24시간에 기록된 사건과 조사 후보가 없습니다.'}</strong>
        {!activity && <p>탐지별로 실제 검사한 자료와 확인이 어려웠던 범위를 아래에서 볼 수 있습니다.</p>}</div>
    </div>}
    {items.slice(currentPage * pageSize, (currentPage + 1) * pageSize).map(item =>
      <AutomaticCase key={item.id} item={item} activity={activity} selected={selected === item.id} controlId={prefix + item.id}
        related={(item.relatedCaseIds ?? []).flatMap(id => visible.get(id) ?? [])} onRelated={openRelated}
        onSelect={() => setView({ section, page: currentPage, selected: selected === item.id ? null : item.id })} {...links} />)}
    {(pages > 1 || total > items.length) && <footer className="priority-page hunt-list-footer">
      <span>전체 {formatCount(total)}건 중 {formatCount(items.length)}건 조회</span>
      {pages > 1 && <nav aria-label={title + ' 페이지'}>
        <button type="button" disabled={currentPage === 0} onClick={() => setView({ section, page: currentPage - 1, selected: null })}>이전</button>
        <span aria-live="polite">{currentPage + 1} / {pages}</span>
        <button type="button" disabled={currentPage + 1 >= pages} onClick={() => setView({ section, page: currentPage + 1, selected: null })}>다음</button>
      </nav>}
    </footer>}
  </section>;
}

function AutomaticCase({ item, activity, selected, controlId, related, onRelated, onSelect, assets, onOpenAsset, onOpenInvestigation, onRestricted }: DetailLinks & {
  item: PriorityCase; activity: boolean; selected: boolean; controlId: string; related: PriorityCase[]; onRelated: (id: string) => void;
  onSelect: () => void; onRestricted: (message: string) => void;
}) {
  const id = useId();
  const { match } = item;
  const candidate = match.attribution === 'AMBIGUOUS' ? '자산 귀속 재검토' :
    match.attribution === 'CANDIDATE' ? '후보 자산 ' + (match.candidateAssets?.join(', ') || '미상') : '자산 미식별';
  const asset = match.assetUid && (!match.attribution || match.attribution === 'CONFIRMED')
    ? match.assetName || assets?.find(value => value.assetUid === match.assetUid)?.name || match.assetUid : candidate;
  const alert = describeHuntAlert(match);
  const updatedAt = activity && item.followUp ? item.followUp.checkedAt : item.changedAt || match.lastSeenAt;
  const gaps = Array.from(new Set([...match.gaps, ...(item.followUp?.gaps ?? [])]));
  return <article className="hunt-case-row" data-open={selected}>
    <button id={controlId} className="hunt-row-toggle" type="button" aria-expanded={selected} aria-controls={id} onClick={onSelect}>
      <span className={'hunt-priority ' + match.priority}>{match.priority} {priorityLabels[match.priority]}</span>
      <span className="hunt-row-subject"><strong>{alert.title}</strong><span>{alert.actor} → {alert.location} · {alert.action}</span></span>
      <span className="hunt-row-meta"><strong>{asset}</strong><span>{activity && item.followUp ? followUpLabels[item.followUp.status] + ' · ' : '최근 기록 '}<RecordedTime value={updatedAt} /></span></span>
      <ChevronDown className="hunt-row-chevron" size={16} aria-hidden="true" />
    </button>
    <div id={id} hidden={!selected} className="hunt-case-detail">
      {selected && <>
        <div className="hunt-detail-head"><strong>{detectorLabels[match.detectionKind ?? 'IP_PERIODIC']}</strong>
          <div className="hunt-detail-links">
            {item.incidentId && <a href={'#incident/' + encodeURIComponent(item.incidentId)}>공용 사건 열기 <ArrowUpRight size={13} aria-hidden="true" /></a>}
            {onOpenInvestigation && match.priority !== 'P3' && <OpenInvestigationButton id={item.id} label="조사 노트 열기" onOpen={onOpenInvestigation} onRestricted={onRestricted} />}
          </div>
        </div>
        <CaseFacts match={match} assets={assets} onOpenAsset={onOpenAsset} />
        <div className="hunt-detail-evidence">
          <div className="priority-evidence"><details><summary>탐지 규칙과 세부 근거</summary>
            {match.reasons.length ? <ul>{match.reasons.map((line, index) => <li key={index}>{line}</li>)}</ul> : <p>기록된 판정 근거가 없습니다.</p>}
            </details><EvidenceTimeline evidence={match.evidence} />
          </div>
          <div className="hunt-follow-up">
            <h4>자동 추적 결과</h4>
            {item.followUp ? <FollowUpRecord entry={item.followUp} /> : <p>저장된 후속 조회 결과가 없습니다.</p>}
            <h5>빠진 자료·추가 확인 사항</h5>
            {gaps.length ? <ul>{gaps.map(gap => <li key={gap}>{gap}</li>)}</ul> : <p>기록된 자료 공백이 없습니다.</p>}
          </div>
        </div>
        {item.followUpHistory && item.followUpHistory.length > 0 && <FollowUpHistory entries={item.followUpHistory} />}
        {related.length > 0 && <div className="hunt-related"><h5>연관 가능성이 있는 사례</h5>{related.map(other =>
          <button key={other.id} type="button" aria-label={'연관 사례 열기 · ' + other.match.title} onClick={() => onRelated(other.id)}>
            {other.match.priority} · {other.match.title}
          </button>)}</div>}
        <footer className="hunt-detail-foot"><span>사례 ID <code>{item.id}</code></span>
          {item.changeReason && <span>{item.changeReason} · <RecordedTime value={item.changedAt} /></span>}</footer>
      </>}
    </div>
  </article>;
}

function FollowUpHistory({ entries }: { entries: HuntFollowUp[] }) {
  const [open, setOpen] = useState(false);
  return <details className="hunt-trace-history" onToggle={event => setOpen(event.currentTarget.open)}>
    <summary>자동 추적 이력</summary>
    {open && <ol>{entries.map((entry, index) => <li key={entry.version ?? index}><FollowUpRecord entry={entry} historical /></li>)}</ol>}
  </details>;
}

function FollowUpRecord({ entry, historical = false }: { entry: HuntFollowUp; historical?: boolean }) {
  return <div className="hunt-follow-record"><strong>{followUpLabels[entry.status] ?? entry.status}</strong>
    {entry.message && <p>{entry.message}</p>}
    <small>{entry.actor || 'Castrelyx'} · 확인 시각 <RecordedTime value={entry.checkedAt} /></small>
    {entry.windowEnd && <small>{entry.windowFrom ? <>추적 기간 <RecordedTime value={entry.windowFrom} /> ~ </> : '추적 종료 시각 '}<RecordedTime value={entry.windowEnd} /></small>}
    {entry.coverageFrom && entry.coverageUntil && <small>실제 검사 구간 <RecordedTime value={entry.coverageFrom} /> ~ <RecordedTime value={entry.coverageUntil} /></small>}
    {entry.coverageStatus && <small>검사 상태 {statusLabels[entry.coverageStatus] ?? entry.coverageStatus}</small>}
    {entry.source && <small>수집원 {entry.source}</small>}
    {historical && entry.priority && <small>당시 판정 {entry.priority}{entry.assetUid && ' · ' + entry.assetUid}</small>}
    {historical && Boolean(entry.gaps?.length) && <ul>{entry.gaps?.map((gap, index) => <li key={index}>{gap}</li>)}</ul>}
    {entry.evidence && entry.evidence.length > 0 && <details>
      <summary>대조한 기록 {formatCount(entry.evidence.length)}건</summary>
      <ul>{entry.evidence.map((proof, index) => <li key={index}><RecordedTime value={proof.at} /> · {proof.source} · {proof.kind}
        <small>{proof.originId ? '원본 ID' : '기록 ID'} <code>{proof.originId || proof.id}</code></small></li>)}</ul>
    </details>}
  </div>;
}

function CoveragePanel({ coverage }: { coverage: HuntCoverage[] }) {
  return <section className="hunt-coverage-panel" aria-label="자동 조사 범위">
    <header className="hunt-panel-head"><div><h3>자동 조사 범위</h3>
      <p>탐지별 최근 검사 구간과 수집원에서 실제로 확인한 자료입니다.</p></div><Database size={18} aria-hidden="true" /></header>
    {coverage.length ? <div className="hunt-coverage-grid">{coverage.map(lane => <CoverageLane key={lane.detector} lane={lane} />)}</div>
      : <p className="hunt-coverage-pending">저장된 탐지별 검사 기록이 없습니다.</p>}
  </section>;
}

function CoverageLane({ lane }: { lane: HuntCoverage }) {
  const sources = [...(lane.sources ?? [])].sort((a, b) => Number(a.status === 'READY') - Number(b.status === 'READY'));
  const name = coverageNames[lane.detector] ?? detectorLabels[lane.detector] ?? lane.detector;
  return <section className="hunt-lane" aria-label={name}>
    <header><h4>{name}</h4><Status value={lane.status} /></header>
    {lane.message && <p>{lane.message}</p>}
    <div className="hunt-lane-counts">
      {lane.examined != null && <span>자료 {formatCount(lane.examined)}건</span>}
      {lane.matches != null && <span>사건·후보 {formatCount(lane.matches)}건</span>}
    </div>
    <dl className="hunt-lane-times">
      <div><dt>검사 구간</dt><dd>{lane.from && lane.until ? <><RecordedTime value={lane.from} /> ~ <RecordedTime value={lane.until} /></> : '미기록'}</dd></div>
      <div><dt>최근 관측</dt><dd><RecordedTime value={lane.lastObservationAt} /></dd></div>
      {lane.status !== 'READY' && <div><dt>마지막 성공</dt><dd><RecordedTime value={lane.lastSuccessAt} /></dd></div>}
    </dl>
    {sources.length > 0 && <div className="hunt-lane-sources">
      <SourceList sources={sources.slice(0, 2)} />
      {sources.length > 2 && <details><summary>수집원·자산 {formatCount(sources.length - 2)}개 더 보기</summary><SourceList sources={sources.slice(2)} /></details>}
    </div>}
  </section>;
}

function SourceList({ sources }: { sources: HuntSourceCoverage[] }) {
  return <ul>{sources.map((entry, index) => <li key={index}>
    <div><strong>{entry.assetUid || entry.source}</strong>{entry.assetUid && entry.assetUid !== entry.source && <span>{entry.source}</span>}<Status value={entry.status} source /></div>
    {entry.message && <p>{entry.message}</p>}
    {entry.lastObservationAt && <small>최근 관측 <RecordedTime value={entry.lastObservationAt} /></small>}
  </li>)}</ul>;
}
