import { fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { AsuswrtInventoryPanel } from './AsuswrtInventoryPanel';

afterEach(() => vi.unstubAllGlobals());

it('shows wireless clients and distinguishes an empty forwarding list from missing data', async () => {
  vi.stubGlobal('fetch', vi.fn(async (input: string) => {
    const section = input.split('/').at(-1);
    const data = section === 'wireless'
      ? { radios: [{ interface: 'eth5', ssid: 'QA network', channel: 2 }], stations: [{ interface: 'eth5', mac: '02:00:00:00:00:01', hostname: 'qa-client', rssiDbm: -39 }] }
      : { enabled: true, configured: [], active: [] };
    return { ok: true, status: 200, json: async () => ({ observedAt: '2026-11-14T04:35:00Z', data }) };
  }));
  render(<AsuswrtInventoryPanel assetUid="qa-router" />);
  expect(await screen.findByText('qa-client')).toBeInTheDocument();
  expect(screen.getByText('-39 dBm')).toBeInTheDocument();
  fireEvent.change(screen.getByRole('combobox', { name: '조회 항목' }), { target: { value: 'forwarding' } });
  expect(await screen.findByText('등록된 포트 포워딩 규칙이 없습니다.')).toBeInTheDocument();
  expect(screen.getByText('활성 포트 포워딩 규칙이 없습니다.')).toBeInTheDocument();
});
