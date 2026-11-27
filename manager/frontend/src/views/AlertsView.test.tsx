import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../lib/api';
import type { AlertRow } from '../lib/types';
import { AlertsView } from './AlertsView';

const first = '2026-11-20T02:15:00Z';
const lastFailure = '2026-11-21T07:15:00Z';
const recoveredAt = '2026-11-21T08:30:00Z';
const feed = {
  id: 42, stateKey: 'public-feed:source-hash', severity: 'WARNING', status: 'ACTIVE',
  title: '공개 위협 피드 수신 중단', detail: '정상 응답을 받지 못했습니다.',
  firstSeenAt: first, lastSeenAt: lastFailure
} satisfies AlertRow;
const infrastructure = { id: 43, severity: 'WARNING', status: 'ACTIVE', title: 'CPU threshold' } satisfies AlertRow;
const actions = { onAcknowledge: vi.fn(), onResolve: vi.fn(), onAlertsLoaded: vi.fn() };

describe('public feed operational alerts', () => {
  beforeEach(() => { vi.spyOn(api, 'alerts').mockImplementation(() => new Promise(() => {})); });
  afterEach(() => { vi.restoreAllMocks(); vi.useRealTimers(); });

  it('keeps the same numbered row and warning time when a feed recovers, separate from infrastructure alerts', async () => {
    vi.spyOn(api, 'alerts').mockResolvedValue([feed, infrastructure]);
    const { rerender } = render(<AlertsView role="OPERATOR" alerts={[feed, infrastructure]} {...actions} />);
    const active = within(screen.getByRole('row', { name: /공개 위협 피드/ }));
    expect(active.getByText('수신 중단')).toBeVisible();
    expect(active.getByRole('button', { name: '확인' })).toBeEnabled();
    expect(active.queryByRole('button', { name: '해결' })).toBeNull();
    expect(within(screen.getByRole('row', { name: /CPU/ })).getByRole('button', { name: '해결' })).toBeEnabled();

    await act(async () => { fireEvent.click(screen.getByRole('button', { name: '공개 피드 장애·복구' })); });
    const row = screen.getByRole('row', { name: /경보 #42/ });
    expect(row.querySelector('time')?.dateTime).toBe(first);
    expect(screen.queryByText('CPU threshold')).toBeNull();
    rerender(<AlertsView role="OPERATOR" alerts={[{ ...feed, status: 'RESOLVED',
      detail: '정상 수신을 확인했습니다.', resolvedAt: recoveredAt }, infrastructure]} {...actions} />);
    const recovered = within(row);
    expect(screen.getByRole('row', { name: /경보 #42/ })).toBe(row);
    expect(recovered.getByText('자동 복구')).toBeVisible();
    expect([...row.querySelectorAll('time')].map(time => time.dateTime)).toEqual([first, recoveredAt]);
    expect(recovered.queryByRole('button')).toBeNull();
  });

  it('distinguishes acknowledged feed outages from manually resolved infrastructure alerts', () => {
    render(<AlertsView role="VIEWER" alerts={[{ ...feed, status: 'ACKNOWLEDGED' },
      { ...infrastructure, status: 'RESOLVED', resolvedAt: recoveredAt }]} {...actions} />);
    fireEvent.change(screen.getByLabelText('status'), { target: { value: 'ALL' } });
    const acknowledged = within(screen.getByRole('row', { name: /공개 위협 피드/ }));
    expect(acknowledged.getByText('수신 중단 · 확인됨')).toBeVisible();
    expect(acknowledged.queryByRole('button')).toBeNull();
    const legacy = within(screen.getByRole('row', { name: /CPU/ }));
    expect(legacy.getByText('RESOLVED')).toBeVisible();
    expect(legacy.queryByText('자동 복구')).toBeNull();
  });

  it('adds the first new warning to an open default operational list without selecting the feed filter', async () => {
    vi.useFakeTimers();
    vi.mocked(api.alerts).mockResolvedValueOnce([]).mockResolvedValueOnce([feed]);
    function DefaultList() {
      const [rows, setRows] = useState<AlertRow[]>([]);
      return <AlertsView role="VIEWER" alerts={rows} {...actions} onAlertsLoaded={setRows} />;
    }
    await act(async () => { render(<DefaultList />); });
    expect(screen.getByText('표시할 알림 없음')).toBeVisible();
    expect(screen.getByRole('button', { name: '공개 피드 장애·복구' })).toHaveAttribute('aria-pressed', 'false');
    await act(async () => { await vi.advanceTimersByTimeAsync(30_000); });
    const row = within(screen.getByRole('row', { name: /경보 #42/ }));
    expect(row.getByText('WARNING')).toBeVisible();
    expect(row.getByText('수신 중단')).toBeVisible();
  });

  it('retries a failed feed history read, retains the last result, and ignores a response after leaving', async () => {
    vi.useFakeTimers();
    let complete!: (rows: AlertRow[]) => void;
    const load = vi.spyOn(api, 'alerts').mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce([{ ...feed, status: 'RESOLVED', resolvedAt: recoveredAt }])
      .mockImplementationOnce(() => new Promise(resolve => { complete = resolve; }));
    const received = vi.fn();
    const { unmount } = render(<AlertsView role="VIEWER" alerts={[feed]} {...actions} onAlertsLoaded={received} />);
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: '공개 피드 장애·복구' })); });
    expect(screen.getByRole('status')).toHaveTextContent('갱신하지 못했습니다');
    expect(screen.getByRole('row', { name: /경보 #42/ })).toBeVisible();
    await act(async () => { await vi.advanceTimersByTimeAsync(30_000); });
    expect(received).toHaveBeenCalledWith([expect.objectContaining({ id: 42, status: 'RESOLVED' })]);
    expect(screen.queryByRole('status')).toBeNull();
    await act(async () => { await vi.advanceTimersByTimeAsync(30_000); });
    unmount();
    expect(load.mock.calls[2][0]?.aborted).toBe(true);
    await act(async () => { complete([feed]); });
    expect(received).toHaveBeenCalledTimes(1);
  });
});
