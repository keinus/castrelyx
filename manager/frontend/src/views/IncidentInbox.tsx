import { useEffect, useRef, useState } from 'react';
import { incidentApi, incidentPageSize, type IncidentDetail, type IncidentPage, type IncidentStatus, type SecurityIncident } from '../lib/huntApi';
import type { IncidentInboxState } from '../lib/useIncidentInbox';
import type { Asset, Role } from '../lib/types';
import { canMutate } from '../lib/uiModel';
import { CaseFacts, EvidenceTimeline, RecordedTime } from './PriorityCaseDetails';
import './incident-inbox.css';

export const incidentRoutes = { inbox: '#incidents', operational: '#operational-alerts', priority: '#incident-priority-cases' };
export function incidentIdFromHash(hash: string) {
  return /^#incident\/([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})$/i.exec(hash)?.[1];
}
export function isIncidentHash(hash: string) {
  return Boolean(incidentIdFromHash(hash)) || Object.values(incidentRoutes).includes(hash);
}
const statusLabel = { OPEN: '미확인', ACKNOWLEDGED: '확인 완료', RESOLVED: '해결 완료' };
const deliveryLabel = { PENDING: '전송 대기', RETRY: '재전송 대기', SENDING: '전송 중', SENT: '웹훅 전송 완료', INBOX: 'Castrelyx 수신 완료',
  HELD: '귀속 재검토 · 알림 보류', UNCERTAIN: '전달 여부 불명' };
const inboxDeliveryLabel = { PENDING: 'Castrelyx 수신 대기', RETRY: 'Castrelyx 수신 재시도 대기', SENDING: 'Castrelyx 수신 처리 중' };
function destination(page: IncidentPage) {
  if (page.notificationChannel === 'CASTRELYX') return '당직 수신처 Castrelyx';
  if (page.notificationChannel === 'WEBHOOK') return '당직 수신처 웹훅';
  if (page.notificationChannel === 'NONE') return '당직 알림 미설정';
  return page.notificationConfigured ? '당직 알림 설정됨' : '당직 알림 미설정';
}
function delivery(incident: SecurityIncident, page?: IncidentPage) {
  if (incident.notificationStatus === 'INBOX' || incident.notificationStatus === 'SENT'
    || incident.notificationStatus === 'HELD' || incident.notificationStatus === 'UNCERTAIN') return deliveryLabel[incident.notificationStatus];
  if (page?.notificationChannel === 'CASTRELYX') return inboxDeliveryLabel[incident.notificationStatus];
  if (page?.notificationChannel === 'NONE' || page?.notificationConfigured === false) return '당직 알림 미설정';
  return deliveryLabel[incident.notificationStatus];
}

export function IncidentInbox({ inbox, navigate }: { inbox: IncidentInboxState; navigate: (hash: string) => void }) {
  const { page, error, status, offset } = inbox;
  const pageCount = Math.ceil((page?.total ?? 0) / incidentPageSize);
  return <section className="data-panel incident-list" aria-label="공용 사건 목록">
    <header className="incident-list-header">
      <div><h3>사건 목록</h3>{page && <span>미확인 P1 {page.openCount}건 · {destination(page)}</span>}</div>
      <label>사건 상태 <select value={status} onChange={event => inbox.filter(event.target.value as IncidentStatus | '')}>
        <option value="">전체 상태</option>
        {Object.entries(statusLabel).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
      </select></label>
    </header>
    {error ? <p role="alert" className="priority-error">사건 목록을 불러오지 못했습니다. {error} <button type="button" onClick={inbox.refresh}>다시 시도</button></p>
      : !page ? <p role="status">사건 목록을 불러오는 중입니다.</p>
      : !page.items.length ? <p className="incident-empty">{status ? `${statusLabel[status]} 상태의 사건이 없습니다.` : '등록된 공용 보안 사건이 없습니다.'}</p>
      : <div className="table-scroll"><table className="incident-table">
          <thead><tr><th>사건</th><th>관측 자산 · 대상</th><th>처리 상태</th><th>당직 알림</th><th>최근 관측</th></tr></thead>
          <tbody>{page.items.map(item => {
            const href = '#incident/' + item.id;
            const account = item.detectionKind === 'ACCOUNT_SEQUENCE' || item.subjectType === 'account';
            return <tr key={item.id}>
              <td><div className="cc-cell-stack"><span className="priority-labels"><strong className={item.priority === 'P1' ? 'priority-p1' : 'priority-p2'}>{item.priority}</strong>
                {item.evidenceCount != null && <span>근거 {item.evidenceCount.toLocaleString('ko-KR')}건</span>}
                {!account && item.flowCount != null && <span>반복 통신 {item.flowCount.toLocaleString('ko-KR')}건</span>}</span>
                <a href={href} onClick={event => {
                  if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || event.button !== 0) return;
                  event.preventDefault();
                  navigate(href);
                }}>{item.title}</a></div></td>
              <td><div className="cc-cell-stack"><strong>{item.attribution === 'AMBIGUOUS' ? '자산 귀속 재검토' : item.assetName || item.assetUid || '자산 미식별'}</strong>
                <small>{account ? '계정 ' : '목적지 '}<span>{item.subject || (!account && item.destinationIp) || '미확인'}</span></small></div></td>
              <td><span className={'incident-status ' + item.status}>{statusLabel[item.status]}</span></td>
              <td>{delivery(item, page)}</td>
              <td><RecordedTime value={item.lastSeenAt} /></td>
            </tr>;
          })}</tbody>
        </table></div>}
    {page && page.total > 0 && <footer className="priority-page"><span>조회 결과 {page.total.toLocaleString('ko-KR')}건</span>
      {pageCount > 1 && <nav aria-label="공용 사건 페이지">
        <button type="button" aria-label="이전 사건 페이지" disabled={!offset} onClick={() => inbox.setOffset(offset - incidentPageSize)}>이전</button>
        <span aria-live="polite">{Math.floor(offset / incidentPageSize) + 1} / {pageCount}</span>
        <button type="button" aria-label="다음 사건 페이지" disabled={offset + incidentPageSize >= page.total} onClick={() => inbox.setOffset(offset + incidentPageSize)}>다음</button>
      </nav>}</footer>}
  </section>;
}

export function SharedIncidentDetails({ id, inbox, role, assets, onOpenAsset, onBack }: {
  id: string; inbox: IncidentInboxState; role: Role; assets: Asset[]; onOpenAsset: (uid: string) => void; onBack: () => void;
}) {
  const [item, setItem] = useState<IncidentDetail | null>(null);
  const [error, setError] = useState('');
  const [actionError, setActionError] = useState('');
  const [busy, setBusy] = useState(false);
  const read = useRef<AbortController | null>(null);
  const mutation = useRef<AbortController | null>(null);
  useEffect(() => () => mutation.current?.abort(), []);
  useEffect(() => {
    if (mutation.current) return;
    const controller = new AbortController();
    read.current = controller;
    void incidentApi.detail(id, controller.signal).then(detail => {
      if (!controller.signal.aborted) { setItem(detail); setError(''); }
    }).catch((cause: unknown) => {
      if (!controller.signal.aborted) {
        setItem(null);
        setError(cause instanceof Error ? cause.message : '조회 실패');
      }
    });
    return () => controller.abort();
  }, [id, inbox.revision]);
  async function update(action: 'acknowledge' | 'resolve') {
    if (mutation.current || !item) return;
    read.current?.abort();
    const controller = new AbortController();
    mutation.current = controller;
    setBusy(true);
    setActionError('');
    try {
      const updated = await incidentApi.update(item.id, action, controller.signal);
      if (!controller.signal.aborted) { setItem(updated); inbox.refreshList(); }
    } catch (cause) {
      if (!controller.signal.aborted) {
        setActionError('사건 상태를 변경하지 못했습니다. ' + (cause instanceof Error ? cause.message : ''));
        inbox.refresh();
      }
    } finally {
      if (!controller.signal.aborted) { mutation.current = null; setBusy(false); }
    }
  }
  const canManage = canMutate(role, 'incident:update');
  return <section className="data-panel incident-detail" aria-label="공용 사건 상세">
    <div><button type="button" onClick={onBack}>사건 목록으로</button></div>
    {error && <p role="alert" className="priority-error">사건을 불러오지 못했습니다. {error} <button type="button" onClick={inbox.refresh}>다시 시도</button></p>}
    {actionError && <p role="alert" className="priority-error">{actionError}</p>}
    {!item && !error && <p role="status">사건을 불러오는 중입니다.</p>}
    {item && <>
      <header className="priority-case-head"><div>
        <div className="priority-labels"><strong className={item.priority === 'P1' ? 'priority-p1' : 'priority-p2'}>{item.priority}</strong>
          {item.evidenceCount != null && <span>근거 {item.evidenceCount.toLocaleString('ko-KR')}건</span>}
          <span className={'incident-status ' + item.status}>{statusLabel[item.status]}</span></div>
        <h3>{item.title}</h3></div>
        <div className="cc-action-row" aria-busy={busy}>{!canManage ? <span className="muted">읽기 전용</span> : <>
          {item.status === 'OPEN' && <button type="button" className="cc-primary" disabled={busy} onClick={() => void update('acknowledge')}>사건 확인</button>}
          {item.status !== 'RESOLVED' && <button type="button" disabled={busy} onClick={() => void update('resolve')}>사건 해결</button>}
        </>}</div>
      </header>
      {item.initialPriority && item.initialPriority !== item.priority && <div className="incident-correction">
        <strong>자산 귀속 재검토 · 현재 {item.priority}</strong>
        <span>최초 판정 {item.initialPriority}{item.initialAssetUid && ' · ' + item.initialAssetUid}
          {item.assessedAt && <> · 정정 시각 <RecordedTime value={item.assessedAt} /></>}</span>
      </div>}
      <CaseFacts match={item.match} assets={assets} onOpenAsset={onOpenAsset} />
      <dl className="priority-facts incident-delivery"><div><dt>사건 개설</dt><dd><RecordedTime value={item.openedAt} /></dd></div>
        <div><dt>당직 알림</dt><dd>{delivery(item, inbox.page)}
          {item.notificationAttempts > 0 && <small>알림 처리 시도 {item.notificationAttempts}회</small>}
          {item.notifiedAt && <small><RecordedTime value={item.notifiedAt} /></small>}</dd></div>
        {item.acknowledgedBy && <div><dt>확인 담당자</dt><dd>{item.acknowledgedBy}</dd></div>}
        {item.resolvedBy && <div><dt>해결 담당자</dt><dd>{item.resolvedBy}</dd></div>}
      </dl>
      {Boolean(item.assessments?.length) && <section className="incident-assessments" aria-label="사건 판정 이력">
        <h4>사건 판정 이력</h4><ol>{item.assessments?.map(entry => <li key={entry.version}>
          <div><strong>{entry.priority}</strong> · {entry.attribution === 'CONFIRMED' ? '자산 확인' : '귀속 재검토'}
            {entry.assetUid && ' · ' + entry.assetUid} · <RecordedTime value={entry.at} /></div>
          {entry.reason && <p>{entry.reason}</p>}</li>)}</ol>
      </section>}
      <div className="priority-evidence">
        {item.match.reasons.length > 0 && <><h4>탐지 근거</h4><ul>{item.match.reasons.map(reason => <li key={reason}>{reason}</li>)}</ul></>}
        <EvidenceTimeline evidence={item.match.evidence} />
        {item.match.gaps.length > 0 && <><h5>추가 확인 사항</h5><ul>{item.match.gaps.map(gap => <li key={gap}>{gap}</li>)}</ul></>}
      </div>
      <p className="priority-case-id">사건 ID <code>{item.id}</code></p>
    </>}
  </section>;
}
