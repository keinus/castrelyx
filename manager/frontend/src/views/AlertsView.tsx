import { useEffect, useMemo, useState } from 'react';
import { MetricCards } from '../components/MetricCards';
import { api } from '../lib/api';
import type { AlertRow, Role } from '../lib/types';
import { canMutate, filterAlerts } from '../lib/uiModel';
import { RecordedTime } from './PriorityCaseDetails';

type AlertsViewProps = {
  role: Role;
  alerts: AlertRow[];
  onAlertsLoaded: (rows: AlertRow[]) => void;
  onAcknowledge: (id: number) => Promise<void>;
  onResolve: (id: number) => Promise<void>;
};

const isPublicFeed = (alert: AlertRow) => alert.stateKey?.startsWith('public-feed:') === true;
const isServiceFailure = (alert: AlertRow) => alert.stateKey?.startsWith('service-failure:') === true;
const feedStatus = { ACTIVE: '수신 중단', ACKNOWLEDGED: '수신 중단 · 확인됨', RESOLVED: '자동 복구', MERGED: '병합됨' };

export function AlertsView({ role, alerts, onAlertsLoaded, onAcknowledge, onResolve }: AlertsViewProps) {
  const [severity, setSeverity] = useState<AlertRow['severity'] | 'ALL'>('ALL');
  const [status, setStatus] = useState<AlertRow['status'] | 'ALL'>('ACTIVE');
  const [feedOnly, setFeedOnly] = useState(false);
  const scope = useMemo(() => feedOnly ? alerts.filter(isPublicFeed) : alerts, [alerts, feedOnly]);
  const filtered = useMemo(() => filterAlerts(scope, { severity, status }), [scope, severity, status]);
  const canManage = canMutate(role, 'alert:update');
  const [pending, setPending] = useState<number | null>(null);
  const [error, setError] = useState('');
  const [pollFailed, setPollFailed] = useState(false);

  useEffect(() => {
    if (pending !== null) return;
    const controller = new AbortController();
    let timer: number;
    async function refresh() {
      try {
        const rows = await api.alerts(controller.signal);
        if (controller.signal.aborted) return;
        onAlertsLoaded(rows);
        setPollFailed(false);
      } catch {
        if (!controller.signal.aborted) setPollFailed(true);
      } finally {
        if (!controller.signal.aborted) timer = window.setTimeout(refresh, 30_000);
      }
    }
    void refresh();
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [onAlertsLoaded, pending]);

  function toggleFeedHistory() {
    setFeedOnly(!feedOnly);
    setStatus(feedOnly ? 'ACTIVE' : 'ALL');
    setSeverity('ALL');
  }

  async function update(id: number, action: 'acknowledge' | 'resolve') {
    if (pending !== null) return;
    setPending(id); setError('');
    try { await (action === 'acknowledge' ? onAcknowledge(id) : onResolve(id)); }
    catch (cause) { setError(`알림을 처리하지 못했습니다. ${cause instanceof Error ? cause.message : ''}`); }
    finally { setPending(null); }
  }

  return (
    <>
        <div className="segmented cc-alert-filters">
          <button type="button" aria-pressed={feedOnly} className={feedOnly ? 'cc-primary' : undefined} onClick={toggleFeedHistory}>공개 피드 장애·복구</button>
          <select aria-label="severity" value={severity} onChange={(event) => setSeverity(event.target.value as AlertRow['severity'] | 'ALL')}>
            <option value="ALL">전체 심각도</option>
            <option value="CRITICAL">Critical</option>
            <option value="WARNING">Warning</option>
            <option value="INFO">Info</option>
          </select>
          <select aria-label="status" value={status} onChange={(event) => setStatus(event.target.value as AlertRow['status'] | 'ALL')}>
            <option value="ALL">전체 상태</option>
            <option value="ACTIVE">진행 중</option>
            <option value="ACKNOWLEDGED">확인됨</option>
            <option value="RESOLVED">해결·복구</option>
            <option value="MERGED">병합됨</option>
          </select>
        </div>
      {error && <div className="notice error" role="alert">{error}</div>}
      {pollFailed && <div className="notice error" role="status">운영 알림을 갱신하지 못했습니다. 30초 후 다시 조회합니다.</div>}
      <MetricCards items={feedOnly ? [
        ['수신 중단', String(scope.filter(alert => alert.status === 'ACTIVE' || alert.status === 'ACKNOWLEDGED').length)],
        ['확인 대기', String(scope.filter(alert => alert.status === 'ACTIVE').length)],
        ['확인한 장애', String(scope.filter(alert => alert.status === 'ACKNOWLEDGED').length)],
        ['자동 복구', String(scope.filter(alert => alert.status === 'RESOLVED').length)]
      ] : [
        ['활성 알림', String(alerts.filter((alert) => alert.status === 'ACTIVE').length)],
        ['Critical · 미해결', String(alerts.filter((alert) => alert.severity === 'CRITICAL' && ['ACTIVE', 'ACKNOWLEDGED'].includes(alert.status)).length)],
        ['확인 완료', String(alerts.filter((alert) => alert.status === 'ACKNOWLEDGED').length)],
        ['해결 완료', String(alerts.filter((alert) => alert.status === 'RESOLVED').length)]
      ]} />
      <section className="data-panel"><div className="panel-heading"><h3>{feedOnly ? '공개 피드 경보 이력' : '알림 목록'}</h3><span>{filtered.length} / {scope.length}건</span></div>
      <div className="table-scroll"><table className={feedOnly ? 'cc-alert-table cc-feed-history' : 'cc-alert-table'}>
        <thead>
          <tr>
            <th>Severity</th>
            <th>Status</th>
            <th>Title</th>
            <th>경보 시각</th>
            <th>Action</th>
          </tr>
        </thead>
        <tbody>
          {filtered.map((alert) => {
            const feed = isPublicFeed(alert);
            const serviceFailure = isServiceFailure(alert);
            return <tr key={alert.id}>
              <td><span className={`badge ${alert.severity.toLowerCase()}`}>{alert.severity}</span></td>
              <td><span className={`badge ${alert.status === 'RESOLVED' ? 'success' : alert.status === 'ACTIVE' ? 'warning' : 'info'}`}>{feed ? feedStatus[alert.status] : alert.status}</span></td>
              <td><div className="cc-cell-stack"><strong>{alert.title}</strong>{feed && <small>경보 #{alert.id}</small>}{alert.detail && <small>{alert.detail}</small>}</div></td>
              <td>{feed || serviceFailure ? <div className="cc-cell-stack">
                <span>경고 발생 <RecordedTime value={alert.firstSeenAt} /></span>
                {alert.status === 'RESOLVED' && <span>복구 시각 <RecordedTime value={alert.resolvedAt} /></span>}
              </div> : alert.lastSeenAt ? new Date(alert.lastSeenAt).toLocaleString('ko-KR') : '—'}</td>
              <td>
                <div className="cc-action-row" aria-busy={pending === alert.id}>
                {canManage && alert.status === 'ACTIVE' && (
                  <button type="button" disabled={pending !== null} onClick={() => void update(alert.id, 'acknowledge')}>확인</button>
                )}
                {canManage && !feed && !serviceFailure && ['ACTIVE', 'ACKNOWLEDGED'].includes(alert.status) && (
                  <button type="button" disabled={pending !== null} onClick={() => void update(alert.id, 'resolve')}>해결</button>
                )}
                {!canManage && <span className="muted">읽기 전용</span>}
                </div>
              </td>
            </tr>;
          })}
          {filtered.length === 0 && <tr><td colSpan={5} className="cc-empty">표시할 알림 없음</td></tr>}
        </tbody>
      </table></div></section>
    </>
  );
}
