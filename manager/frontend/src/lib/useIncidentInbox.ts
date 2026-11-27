import { useCallback, useEffect, useState } from 'react';
import { incidentApi, incidentPageSize, type IncidentPage, type IncidentStatus } from './huntApi';

export function useIncidentInbox(session: string | null) {
  const [status, setStatus] = useState<IncidentStatus | ''>('');
  const [offset, setOffset] = useState(0);
  const [revision, setRevision] = useState(0);
  const [listRevision, setListRevision] = useState(0);
  const [result, setResult] = useState<{ key: string; session: string; page?: IncidentPage; error?: string } | null>(null);
  const refresh = useCallback(() => setRevision(value => value + 1), []);
  const refreshList = useCallback(() => setListRevision(value => value + 1), []);
  const key = JSON.stringify([session, status, offset]);

  useEffect(() => {
    if (!session) return;
    const timer = window.setInterval(refresh, 30_000);
    return () => window.clearInterval(timer);
  }, [session, refresh]);

  useEffect(() => {
    if (!session) {
      setResult(null);
      setOffset(0);
      setStatus('');
      return;
    }
    const controller = new AbortController();
    void incidentApi.list(status, offset, controller.signal).then(page => {
      if (controller.signal.aborted) return;
      if (offset > 0 && offset >= page.total) {
        setOffset(Math.floor(Math.max(0, page.total - 1) / incidentPageSize) * incidentPageSize);
        return;
      }
      setResult({ key, session, page });
    }).catch((cause: unknown) => {
      if (!controller.signal.aborted) setResult({ key, session, error: cause instanceof Error ? cause.message : '사건을 조회할 수 없습니다.' });
    });
    return () => controller.abort();
  }, [key, session, offset, status, revision, listRevision]);

  function filter(value: IncidentStatus | '') {
    setOffset(0);
    setStatus(value);
  }
  const current = result?.key === key ? result : null;
  return { page: current?.page, notificationPage: result?.session === session ? result.page : undefined,
    error: current?.error, revision, refresh, refreshList, status, filter, offset, setOffset };
}
export type IncidentInboxState = ReturnType<typeof useIncidentInbox>;
