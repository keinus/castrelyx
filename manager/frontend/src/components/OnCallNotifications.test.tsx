import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import type { InboxNotification, IncidentPage } from '../lib/huntApi';
import { OnCallNotifications } from './OnCallNotifications';

const page: IncidentPage = { items: [], openCount: 2, total: 2, notificationConfigured: true, notificationChannel: 'CASTRELYX', latestInboxNotification: null };
const received = (id: number): InboxNotification => ({
  incidentId: '02000000-0000-4000-a000-' + String(id).padStart(12, '0'),
  title: '사건 ' + id, receivedAt: '2026-11-22T01:02:03.123456Z',
});

afterEach(() => { window.sessionStorage.clear(); vi.unstubAllGlobals(); });

it('rings only for a subsequent receipt after opting in, orders equal times by ID and disarms when the destination changes', async () => {
  const start = vi.fn();
  const close = vi.fn().mockResolvedValue(undefined);
  class Audio {
    state = 'suspended';
    currentTime = 1;
    resume = async () => { this.state = 'running'; };
    close = close;
    createOscillator = () => ({ frequency: { setValueAtTime: vi.fn() }, connect: vi.fn(), start, stop: vi.fn() });
    createGain = () => ({ gain: { setValueAtTime: vi.fn(), linearRampToValueAtTime: vi.fn(), exponentialRampToValueAtTime: vi.fn() }, connect: vi.fn() });
  }
  vi.stubGlobal('AudioContext', Audio);
  const controls = (value: IncidentPage) => <OnCallNotifications page={value} userKey="sound-operator" onOpen={vi.fn()} />;
  const panel = render(controls(page));
  panel.rerender(controls({ ...page, latestInboxNotification: received(1) }));
  expect(screen.getByRole('alert')).toHaveTextContent('사건 1');
  expect(start).not.toHaveBeenCalled();
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: /당직 알림음 켜기/ })); });
  panel.rerender(controls({ ...page, latestInboxNotification: received(3) }));
  expect(screen.getByRole('alert')).toHaveTextContent('사건 3');
  expect(start).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole('button', { name: '당직 알림 닫기' }));
  panel.rerender(controls({ ...page, latestInboxNotification: received(3) }));
  panel.rerender(controls({ ...page, latestInboxNotification: received(2) }));
  expect(screen.queryByRole('alert')).toBeNull();
  expect(start).toHaveBeenCalledTimes(1);
  panel.rerender(controls({ ...page, notificationChannel: 'WEBHOOK' }));
  expect(close).toHaveBeenCalledTimes(1);
  panel.rerender(controls({ ...page, latestInboxNotification: received(4) }));
  expect(screen.getByRole('button', { name: /당직 알림음 켜기/ })).toHaveAttribute('aria-pressed', 'false');
  expect(start).toHaveBeenCalledTimes(1);
});
