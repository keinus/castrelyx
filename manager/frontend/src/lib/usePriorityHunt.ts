import { useCallback, useEffect, useRef, useState } from 'react';
import { huntAccessDenied } from './huntApi';

export function usePriorityHunt<T>(read: (signal: AbortSignal) => Promise<T>) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const active = useRef<AbortController | null>(null);
  const refresh = useCallback(async () => {
    if (active.current) return;
    const request = new AbortController();
    active.current = request;
    setLoading(true);
    try {
      const result = await read(request.signal);
      if (!request.signal.aborted) { setData(result); setError(''); }
    } catch (cause) {
      if (!request.signal.aborted) {
        if (huntAccessDenied(cause)) setData(null);
        setError(cause instanceof Error ? cause.message : '서버 응답을 확인하세요.');
      }
    } finally {
      if (!request.signal.aborted) { active.current = null; setLoading(false); }
    }
  }, [read]);
  useEffect(() => {
    void refresh();
    const timer = window.setInterval(() => void refresh(), 60_000);
    return () => {
      window.clearInterval(timer);
      active.current?.abort();
      active.current = null;
    };
  }, [refresh]);
  function clearRestrictedData(message: string) {
    active.current?.abort();
    active.current = null;
    setData(null);
    setError(message);
    setLoading(false);
  }
  return { data, error, loading, refresh, clearRestrictedData };
}
