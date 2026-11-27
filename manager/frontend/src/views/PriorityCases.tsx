import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { RefreshCw } from 'lucide-react';
import { huntApi, HuntRequestError, type HuntResource, type PriorityCase, type PriorityCaseQueue } from '../lib/huntApi';
import type { Role } from '../lib/types';
import { CaseFacts, detectorLabels, EvidenceTimeline, RecordedTime, type CaseAssets } from './PriorityCaseDetails';
import { HuntHelp } from './HuntHelp';
import './priority-cases.css';

const statusLabels = {
  READY: '분석 완료',
  WAITING: '첫 분석 대기',
  PARTIAL: '일부 데이터만 분석됨',
  DELAYED: '수집 지연',
  NEEDS_CONFIGURATION: 'IOC 설정 필요',
  FAILED: '분석 실패',
};

const pageSize = 5;
function accessDenied(error: unknown) {
  return error instanceof HuntRequestError && (error.status === 401 || error.status === 403);
}
type QueueProps = {
  assetUid?: string;
  assets?: CaseAssets;
  onOpenAsset?: (uid: string) => void;
  role: Role;
  onOpenInvestigation?: (resource: HuntResource) => void;
};

export function PriorityCases(props: QueueProps) {
  return <CaseList key={JSON.stringify([props.assetUid, props.role])} {...props} />;
}

function CaseList({ assetUid, assets, onOpenAsset, role, onOpenInvestigation }: QueueProps) {
  const [queue, setQueue] = useState<PriorityCaseQueue | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const [page, setPage] = useState(0);
  const [target, setTarget] = useState<{ id: string } | null>(null);
  const currentRead = useRef<AbortController | null>(null);
  const refresh = useCallback(async () => {
    if (currentRead.current) return;
    const request = new AbortController();
    currentRead.current = request;
    setLoading(true);
    try {
      const result = await huntApi.priorityCases(assetUid, request.signal);
      if (request.signal.aborted) return;
      if (!result || !Object.hasOwn(statusLabels, result.status) || !Array.isArray(result.cases)) {
        throw new Error('우선 조사 응답 형식을 확인할 수 없습니다.');
      }
      setQueue(result);
      setError('');
    } catch (cause) {
      if (!request.signal.aborted) {
        if (accessDenied(cause)) setQueue(null);
        setError(cause instanceof Error ? cause.message : '서버 응답을 확인하세요.');
      }
    } finally {
      if (!request.signal.aborted) {
        currentRead.current = null;
        setLoading(false);
      }
    }
  }, [assetUid]);

  useEffect(() => {
    void refresh();
    const handle = window.setInterval(() => void refresh(), 60_000);
    return () => {
      window.clearInterval(handle);
      currentRead.current?.abort();
      currentRead.current = null;
    };
  }, [refresh]);

  function clearRestrictedData(message: string) {
    currentRead.current?.abort();
    currentRead.current = null;
    setLoading(false);
    setQueue(null);
    setError(message);
  }
  const cases = (queue?.cases ?? []).filter(({ match }) => !assetUid ||
    (match.assetUid === assetUid && (match.attribution === 'CONFIRMED' || (!match.detectionKind && !match.attribution))));
  const pageCount = Math.ceil(cases.length / pageSize);
  const currentPage = Math.min(page, Math.max(0, pageCount - 1));
  const start = currentPage * pageSize;
  function showRelated(id: string) {
    const index = cases.findIndex(item => item.id === id);
    if (index < 0) return;
    setPage(Math.floor(index / pageSize));
    setTarget({ id });
  }
  return (
    <section className="data-panel priority-cases" aria-label="우선 조사 목록">
      <header className="priority-header">
        <div>
          <h3>{assetUid ? '이 자산의 우선 조사' : '우선 조사 목록'}</h3>
          <p>계정 활동, 주기적 통신, 위협 지표 관측에서 찾은 조사 후보입니다.</p>
        </div>
        <button type="button" disabled={loading} onClick={() => void refresh()} aria-label="우선 조사 새로고침">
          <RefreshCw size={14} aria-hidden="true" />새로고침
        </button>
      </header>
      <div className="priority-status" role="status">
        <strong>{error ? (queue ? '목록 갱신 실패' : '목록 조회 실패') : queue ? statusLabels[queue.status] : '목록을 불러오는 중'}</strong>
        <span>마지막 분석 성공 <RecordedTime value={queue?.lastSuccessAt ?? null} /></span>
        {queue?.lastAttemptAt && <span>최근 시도 <RecordedTime value={queue.lastAttemptAt} /></span>}
      </div>
      {error && <p className="priority-error" role="alert">{error}</p>}
      {error && queue && <p className="priority-message">마지막으로 불러온 결과를 표시합니다. 현재 분석 상태를 확인하려면 새로고침하세요.</p>}
      {!error && queue?.message && <p className="priority-message">{queue.message}</p>}
      {queue?.coverage?.length ? <details className="priority-coverage">
        <summary>탐지별 수집 상태</summary>
        <ul>{queue.coverage.map(lane => <li key={lane.detector}>
          <div><strong>{lane.detector === 'IOC_OBSERVATION' ? '위협 지표 관측 및 지표 일치 IP의 주기적 통신' : detectorLabels[lane.detector] ?? lane.detector}</strong> · {statusLabels[lane.status as keyof typeof statusLabels] ?? lane.status}</div>
          {lane.message && <p>{lane.message}</p>}
          <small>최근 관측 <RecordedTime value={lane.lastObservationAt} /></small>
        </li>)}</ul>
      </details> : null}
      {!error && queue?.status === 'READY' && !cases.length && <p className="priority-empty">분석 범위에서 우선 조사할 사례가 없습니다.</p>}
      {cases.length > 0 && queue && <>
        {['FAILED', 'DELAYED', 'NEEDS_CONFIGURATION', 'WAITING'].includes(queue.status) && <p className="priority-message">이전에 저장된 사례입니다. 각 사례의 최근 관측 시각을 확인하세요.</p>}
        <div className="priority-page">
          <span>저장된 사례 {cases.length}건</span>
          {pageCount > 1 && <nav aria-label="우선 조사 페이지">
            <button type="button" aria-label="이전 사례 페이지" disabled={!currentPage} onClick={() => { setTarget(null); setPage(currentPage - 1); }}>이전</button>
            <span aria-live="polite">{currentPage + 1} / {pageCount}</span>
            <button type="button" aria-label="다음 사례 페이지" disabled={currentPage >= pageCount - 1} onClick={() => { setTarget(null); setPage(currentPage + 1); }}>다음</button>
          </nav>}
        </div>
      </>}
      {cases.slice(start, start + pageSize).map(item => <CaseCard key={item.id} item={item}
        assets={assets} onOpenAsset={onOpenAsset}
        related={cases.filter(other => other.id !== item.id && item.relatedCaseIds?.includes(other.id))}
        onRelated={showRelated} target={target?.id === item.id ? target : null}
        onRestricted={clearRestrictedData} onOpen={role !== 'VIEWER' ? onOpenInvestigation : undefined} />)}
    </section>
  );
}

function CaseCard({ item: { id, match, changedAt, changeReason }, assets, onOpenAsset, related, onRelated, target, onOpen, onRestricted }: {
  item: PriorityCase;
  assets?: CaseAssets;
  onOpenAsset?: QueueProps['onOpenAsset'];
  related: PriorityCase[];
  onRelated: (id: string) => void;
  target: { id: string } | null;
  onOpen?: QueueProps['onOpenInvestigation'];
  onRestricted: (message: string) => void;
}) {
  const request = useRef<AbortController | null>(null);
  const [opening, setOpening] = useState(false);
  const [error, setError] = useState('');
  const heading = useRef<HTMLHeadingElement>(null);
  const details = useRef<HTMLDetailsElement>(null);
  useLayoutEffect(() => {
    if (target && details.current) {
      details.current.open = true;
      heading.current?.focus();
    }
  }, [target]);
  useEffect(() => () => request.current?.abort(), []);
  const periodic = !match.detectionKind || match.detectionKind === 'IP_PERIODIC';
  const agentReason = periodic && match.priority === 'P1' && match.assetUid
    ? match.reasons.find(reason => reason.includes('Agent'))
    : undefined;
  const primaryReason = agentReason ?? (periodic ? match.reasons.find(reason => /간격|반복|주기/.test(reason)) : undefined) ?? match.reasons[0];
  const direct = match.evidence.filter(event => event.relation === 'DIRECT').length;
  const derived = match.evidence.filter(event => event.relation === 'DERIVED').length;
  const contextual = match.evidence.filter(event => event.relation === 'CONTEXT').length;

  async function start() {
    if (request.current || !onOpen) return;
    const controller = new AbortController();
    request.current = controller;
    setOpening(true);
    setError('');
    try {
      const link = await huntApi.startPriorityInvestigation(id, controller.signal);
      if (controller.signal.aborted) return;
      if (!link?.id) throw new Error('연결된 조사 ID를 확인할 수 없습니다.');
      const resource = await huntApi.resource('investigation', link.id, controller.signal);
      if (controller.signal.aborted) return;
      if (resource.id !== link.id || resource.kind !== 'investigation' || !resource.body) throw new Error('연결된 조사 기록을 확인할 수 없습니다.');
      onOpen(resource);
    } catch (cause) {
      if (!controller.signal.aborted) {
        const message = cause instanceof Error ? cause.message : '조사를 열지 못했습니다.';
        if (accessDenied(cause)) onRestricted(message);
        else setError(message);
      }
    } finally {
      if (!controller.signal.aborted) {
        request.current = null;
        setOpening(false);
      }
    }
  }

  return <article className="priority-case">
    <header className="priority-case-head">
      <div>
        <div className="priority-labels">
          <span className="hw-label-with-help">
            <strong className={match.priority === 'P1' ? 'priority-p1' : 'priority-p2'}>우선순위 {match.priority}</strong>
            <HuntHelp label="우선순위">사례를 확인할 순서입니다. P1을 가장 먼저 보고 이어서 P2의 근거를 확인하세요.</HuntHelp>
          </span>
          <span className="hw-label-with-help">
            근거 신뢰도 {match.confidence === 'HIGH' ? '높음' : '중간'}
            <HuntHelp label="근거 신뢰도">수집된 기록이 탐지 이유를 얼마나 뒷받침하는지 나타냅니다. 타임라인에서 실제 증거를 대조하세요.</HuntHelp>
          </span>
          {match.detectionKind && <span>{detectorLabels[match.detectionKind]}</span>}
        </div>
        <h4 tabIndex={-1} ref={heading}>{match.title}</h4>
      </div>
      {onOpen && <button type="button" className="cc-primary" disabled={opening} onClick={() => void start()}>{opening ? '조사 여는 중…' : '조사 시작'}</button>}
    </header>
    {error && <p className="priority-error" role="alert">{error}</p>}
    <CaseFacts match={match} assets={assets} onOpenAsset={onOpenAsset} />
    <dl className="priority-assessment">
      {primaryReason && <div><dt>관측 당시 근거</dt><dd>{primaryReason}</dd></div>}
      {(direct + derived + contextual > 0) && <div><dt>기록 구분</dt><dd>{[
        direct > 0 && `직접 기록 ${direct}건`, derived > 0 && `파생 기록 ${derived}건`, contextual > 0 && `참고 기록 ${contextual}건`,
      ].filter(Boolean).join(' · ')}</dd></div>}
      {match.gaps.length > 0 && <div><dt>확인 필요</dt><dd>{match.gaps[0]}</dd></div>}
    </dl>
    {changeReason && changeReason !== '최초 탐지' && <p className="priority-change">최근 변경 <strong>{changeReason}</strong> · <RecordedTime value={changedAt} /></p>}
    <details className="priority-evidence" ref={details}>
      <summary>근거와 타임라인 {related.length > 0 && <small>· 연관 후보 {related.length}건</small>}</summary>
      <p className="priority-case-id">사례 ID <code>{id}</code></p>
      {changeReason === '최초 탐지' && <p>최초 탐지 · <RecordedTime value={changedAt} /></p>}
      {match.reasons.length > 1 && <><h5>추가 조사 근거</h5>
        <ul>{match.reasons.filter(reason => reason !== primaryReason).map(reason => <li key={reason}>{reason}</li>)}</ul></>}
      <EvidenceTimeline evidence={match.evidence} />
      {match.gaps.length > 1 && <><h5>추가 확인 사항</h5>
        <ul>{match.gaps.slice(1).map(gap => <li key={gap}>{gap}</li>)}</ul></>}
      {!match.gaps.length && <p>보고된 데이터 공백이 없습니다.</p>}
      {related.length > 0 && <><h5>연관 가능성이 있는 사례</h5>
        <ul>{related.map(item => <li key={item.id}><button className="priority-related-link" type="button" onClick={() => onRelated(item.id)}>
          {item.match.title} · {item.id}
        </button></li>)}</ul></>}
    </details>
  </article>;
}
