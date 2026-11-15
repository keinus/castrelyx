import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import App from './App';

describe('App shell', () => {
  it('loads the authenticated console from asynchronous bootstrap without changing hook order', async () => {
    mockFetch({
      '/api/setup/status': { body: { required: false } },
      '/api/auth/session': { body: { authenticated: true, user: { role: 'ADMIN', username: 'admin' } } }
    });
    render(<App />);
    expect(await screen.findByRole('button', { name: 'Assets' })).toBeInTheDocument();
  });
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
    window.history.replaceState(null, '', '/');
  });

  it('renders the NMS console as the first authenticated surface', async () => {
    mockFetch();

    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'ADMIN', username: 'admin' } }} />);

    expect(await screen.findByRole('heading', { name: 'Castrelyx' })).toBeInTheDocument();
    expect(await screen.findByRole('heading', { name: '커맨드 센터' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Network' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Hunt' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'CastrelSign' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'LogParser' })).toBeInTheDocument();
  });

  it('opens the hunting workbench and retains access to legacy logs', async () => {
    const fetchMock = mockFetch({
      '/api/security/hunt/v2/fields': { body: [] },
      '/api/security/hunt/v2/scenarios': { body: [] },
      '/api/security/hunt/v2/resources/saved-search': { body: [] },
      '/api/security/hunt/v2/resources/investigation': { body: [] },
      '/api/security/hunt/v2/resources/rule': { body: [] },
      '/api/agent/logs?range=1h&severity=ALL&family=ALL&query=&limit=300': {
        body: [{
          assetUid: 'agent-01',
          eventType: 'auth.login.failure',
          eventCategory: 'auth',
          severity: 'WARNING',
          sourceName: '/var/log/auth.log',
          program: 'sshd',
          message: 'Failed password for invalid user admin',
          observedAt: '2026-06-24T08:15:30Z'
        }]
      }
    });

    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'ADMIN', username: 'admin' } }} />);

    fireEvent.click(await screen.findByRole('button', { name: 'Hunt' }));
    expect(await screen.findByRole('heading', { name: 'Threat Hunting' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '조회 실행' })).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '기존 분석' }));
    fireEvent.click(screen.getByRole('button', { name: '전체 기간 원문 검색' }));
    expect(await screen.findByRole('heading', { name: 'Agent Logs' })).toBeInTheDocument();
    expect(await screen.findByText('Failed password for invalid user admin')).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/agent/logs?range=1h&severity=ALL&family=ALL&query=&limit=300',
      expect.objectContaining({ credentials: 'include' })
    );
  });

  it('opens the topology for a read-only user and inspects a Wi-Fi device joined to its registered asset', async () => {
    const observedAt = new Date().toISOString();
    mockFetch({
      '/api/assets': { body: [
        { id: 1, assetUid: 'gateway', name: 'Test gateway', assetType: 'ROUTER', managementIp: '192.0.2.1', status: 'ACTIVE' },
        { id: 2, assetUid: 'station', name: 'Workstation', assetType: 'LINUX_SERVER', managementIp: '192.0.2.10', status: 'ACTIVE' }
      ] },
      '/api/topology': { body: { routers: [{ assetUid: 'gateway', sections: {
        wireless: { observedAt, data: { radios: [{ interface: 'wl0', ssid: 'Lab' }], stations: [{ interface: 'wl0', mac: 'aa:bb:cc:dd:ee:ff', rssiDbm: -43 }] } },
        dhcp: { observedAt, data: { leases: [{ mac: 'AA:BB:CC:DD:EE:FF', address: '192.0.2.10' }] } },
        routes: { observedAt, data: { routes: [{ destination: 'default', gateway: '198.51.100.1', interface: 'eth4', table: 'main', type: 'unicast' }] } }
      } }] } }
    });
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'VIEWER', username: 'viewer' } }} />);

    fireEvent.click(await screen.findByRole('button', { name: '토폴로지' }));
    const topology = await screen.findByRole('region', { name: '네트워크 연결도' });
    const wifi = await within(topology).findByRole('list', { name: 'Lab 하위 노드' });
    const router = within(topology).getByRole('button', { name: /Test gateway/ });
    fireEvent.click(router);
    fireEvent.click(within(screen.getByRole('region', { name: '선택한 노드' })).getByRole('button', { name: '연결도로 돌아가기' }));
    expect(router).toHaveFocus();
    const station = within(wifi).getByRole('button', { name: /Workstation/ });
    fireEvent.click(station);
    expect(screen.getByRole('region', { name: '선택한 노드' })).toHaveTextContent('-43 dBm');
    expect(screen.getByRole('button', { name: '자산 상세 보기' })).toBeInTheDocument();
    fireEvent.change(screen.getByRole('searchbox', { name: '토폴로지 검색' }), { target: { value: '192.0.2.99' } });
    expect(within(topology).queryByRole('button', { name: /Workstation/ })).not.toBeInTheDocument();
    expect(topology).toHaveTextContent('검색과 일치하는 항목이 없습니다.');
  });

  it('merges reciprocal links while retaining their directions, sources and recorded peers', async () => {
    const untilMs = Date.now();
    const record = { startMs: untilMs - 1000, endMs: untilMs - 700, sourceIp: '192.0.2.10', destinationIp: '198.51.100.4',
      sourcePort: 44000, destinationPort: 443, sourceLocal: true, destinationLocal: false, protocol: 'tcp', state: 'SF', observer: 'sensor-a' };
    const observed = { ...record, captureSource: 'zeek', bytesOut: 300, bytesBack: 90 };
    const asus = { ...record, captureSource: 'connections', observations: 4 };
    const fetchMock = mockFetch({
      '/api/assets': { body: [
        { id: 1, assetUid: 'station', name: 'Workstation', assetType: 'LINUX_SERVER', managementIp: '192.0.2.10', status: 'ACTIVE' },
        { id: 2, assetUid: 'router', name: 'ASUS TUF-AX5400', assetType: 'ROUTER', managementIp: '192.0.2.1', status: 'ACTIVE' }
      ] },
      '/api/topology': { body: { routers: [] } },
      '/api/topology/logical': { body: { source: 'zeek', fromMs: untilMs - 600000, untilMs, limited: false, records: [record,
        { ...record, destinationIp: 'ff02::fb', destinationPort: 5353, protocol: 'udp' }
      ] } },
      '/api/topology/logical?source=combined': { body: { source: 'combined', fromMs: untilMs - 600000, untilMs, limited: false,
        asusCoverage: { samples: 4, firstMs: untilMs - 200000, lastMs: untilMs - 1000 }, records: [observed, asus,
          { ...observed, sourceIp: record.destinationIp, destinationIp: record.sourceIp, sourceLocal: false, destinationLocal: true, bytesOut: 100, bytesBack: 40 },
          { ...observed, destinationIp: 'ff02::fb', destinationPort: 5353, protocol: 'udp' },
          { ...asus, observer: '192.0.2.1', sourceIp: '127.0.0.1', destinationIp: '127.0.1.1' },
          { ...asus, observer: '192.0.2.1', sourceIp: '::1', destinationIp: '::ffff:127.0.0.1' }
        ] } },
      '/api/topology/logical?source=asus': { body: { source: 'asus', fromMs: untilMs - 600000, untilMs, limited: false,
        records: [{ ...record, sourceIp: '203.0.113.50', sourceLocal: false, destinationLocal: false, state: 'DROP', observer: 'router-a', routerInput: true }] } }
    });
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'VIEWER', username: 'viewer' } }} />);

    fireEvent.click(await screen.findByRole('button', { name: '토폴로지' }));
    fireEvent.mouseDown(await screen.findByRole('tab', { name: '논리적 연결도' }), { button: 0 });
    const graph = await screen.findByRole('region', { name: '논리적 통신 연결도' });
    const pair = await within(graph).findByRole('button', { name: /Workstation.*외부 네트워크/ });
    expect(screen.queryByRole('region', { name: '통신 기록' })).not.toBeInTheDocument();
    expect(pair).toHaveAttribute('aria-pressed', 'false');
    expect(pair).toHaveTextContent(/Z 1 · A 1/);
    expect(pair).toHaveTextContent(/Z 1 · A 0/);
    expect(within(graph).getAllByRole('button', { name: /Workstation.*외부 네트워크|외부 네트워크.*Workstation/ })).toEqual([pair]);
    expect(within(graph).getAllByRole('button', { name: /^장비 Workstation/ })).toHaveLength(1);
    const routerLoop = within(graph).getByRole('button', { name: /ASUS TUF-AX5400에서 ASUS TUF-AX5400/ });
    expect(routerLoop).toHaveTextContent('Z 0 · A 2');
    const router = within(graph).getByRole('button', { name: /^장비 ASUS TUF-AX5400/ });
    const workstation = within(graph).getByRole('button', { name: /^장비 Workstation/ });
    expect(within(workstation).getByText('192.0.2.10')).toBeInTheDocument();
    expect(within(workstation).getByText('340 B')).toBeInTheDocument();
    expect(within(workstation).getByText('190 B')).toBeInTheDocument();
    expect(within(graph).queryByRole('button', { name: /^장비 (127\.|::1)/ })).not.toBeInTheDocument();
    fireEvent.click(routerLoop);
    expect(within(await screen.findByRole('region', { name: '통신 기록' })).getByText('127.0.1.1:443')).toBeInTheDocument();
    fireEvent.click(pair);
    const pairDetail = within(await screen.findByRole('region', { name: '통신 기록' }));
    expect(pairDetail.getAllByText('198.51.100.4:443')).toHaveLength(2);
    const directions = pairDetail.getByRole('combobox', { name: '통신 방향' });
    const reverse = within(directions).getByRole('option', { name: /외부 네트워크에서 Workstation/ });
    fireEvent.change(directions, { target: { value: (reverse as HTMLOptionElement).value } });
    expect(pairDetail.getByText('198.51.100.4:44000')).toBeInTheDocument();
    expect(pairDetail.queryByText('198.51.100.4:443')).not.toBeInTheDocument();
    fireEvent.click(router);
    const detail = screen.getByRole('region', { name: '통신 기록' });
    expect(router).toHaveAttribute('aria-pressed', 'true');
    expect(routerLoop).toHaveClass('is-active');
    expect(pair).toHaveClass('is-muted');
    expect(workstation).toHaveClass('is-muted');
    expect(routerLoop).toHaveTextContent('Z 0 · A 2');
    expect(within(detail).getByRole('button', { name: /ASUS TUF-AX5400에서 ASUS TUF-AX5400/ })).toBeInTheDocument();
    expect(within(detail).queryByRole('button', { name: /Workstation.*외부 네트워크/ })).not.toBeInTheDocument();
    fireEvent.click(within(detail).getByRole('button', { name: '통신 기록 닫기' }));
    expect(screen.queryByRole('region', { name: '통신 기록' })).not.toBeInTheDocument();
    expect(router).toHaveFocus();
    expect(pair).not.toHaveClass('is-muted');
    fireEvent.click(workstation);
    expect(within(screen.getByRole('region', { name: '통신 기록' })).getByRole('heading', { name: '장비 상세' })).toBeInTheDocument();
    expect(within(screen.getByRole('region', { name: '통신 기록' })).getByText('340 B')).toBeInTheDocument();
    expect(pair).toHaveClass('is-active');
    expect(pair).toHaveTextContent(/Z 1 · A 1/);
    expect(pair).toHaveTextContent(/Z 1 · A 0/);
    expect(within(graph).getByRole('button', { name: '그룹 외부 네트워크' })).toHaveClass('is-neighbor');
    fireEvent.click(within(graph).getByRole('button', { name: '강조 해제' }));
    expect(pair).not.toHaveClass('is-active');
    fireEvent.click(pair);
    fireEvent.keyDown(screen.getByRole('region', { name: '통신 기록' }), { key: 'Escape' });
    expect(screen.queryByRole('region', { name: '통신 기록' })).not.toBeInTheDocument();
    expect(pair).toHaveFocus();
    expect(within(graph).queryByText('멀티캐스트·브로드캐스트')).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('checkbox', { name: '멀티캐스트·브로드캐스트 포함' }));
    expect(await within(screen.getByRole('region', { name: '논리적 통신 연결도' })).findByText('멀티캐스트·브로드캐스트')).toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalledWith('/api/topology/logical?source=asus', expect.anything());
    fireEvent.click(screen.getByRole('button', { name: 'ASUS 차단 트래픽' }));
    fireEvent.click(await within(screen.getByRole('region', { name: '논리적 통신 연결도' })).findByRole('button', { name: /외부 네트워크.*ASUS 방화벽 입력/ }));
    expect(within(screen.getByRole('region', { name: '통신 기록' })).getByText('DROP')).toBeInTheDocument();
    fireEvent.mouseDown(screen.getByRole('tab', { name: '장비 연결도' }), { button: 0 });
    expect(await screen.findByRole('region', { name: '네트워크 연결도' })).toBeInTheDocument();
  });

  it('opens the LogParser UI in a new tab from the sidebar menu', async () => {
    const fetchMock = mockFetch({
      '/api/integrations/logparser/deep-links': {
        body: [{ label: 'Pipeline', url: 'http://192.168.50.21:8765/' }]
      }
    });
    const popup = { close: vi.fn(), location: { href: '' }, opener: window };
    const openMock = vi.fn(() => popup);
    vi.stubGlobal('open', openMock);

    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'ADMIN', username: 'admin' } }} />);

    fireEvent.click(await screen.findByRole('button', { name: 'LogParser' }));

    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        '/api/integrations/logparser/deep-links',
        expect.objectContaining({ credentials: 'include' })
      );
      expect(openMock).toHaveBeenCalledWith('about:blank', '_blank');
      expect(popup.opener).toBeNull();
      expect(popup.location.href).toBe('http://192.168.50.21:8765/');
    });
    expect(screen.queryByRole('heading', { name: 'LogParser' })).not.toBeInTheDocument();
  });
});

type MockResponse = {
  body?: unknown;
  ok?: boolean;
  status?: number;
  statusText?: string;
};

function mockFetch(overrides: Record<string, MockResponse> = {}) {
  const responses: Record<string, MockResponse> = {
    '/api/dashboards/overview': {
      body: {
        activeAssets: 0,
        criticalAlerts: 0,
        agentHealth: { healthy: 0, stale: 0 },
        snmpPollHealth: { success: 0, failure: 0 },
        trafficTopInterfaces: []
      }
    },
    '/api/dashboards/agent': { body: { heartbeat: { healthy: 0, stale: 0 }, collectors: [], events: [] } },
    '/api/agent/logs?range=15m&severity=ALL&limit=200': { body: [] },
    '/api/agent/logs?range=1h&severity=ALL&limit=8': { body: [] },
    '/api/agent/logs?range=1h&severity=ALL&limit=300': { body: [] },
    '/api/dashboards/snmp': { body: { polls: { success: 0, failure: 0 }, targets: [], interfaces: [] } },
    '/api/traffic/interfaces?range=1h': { body: [] },
    '/api/metrics/assets?range=1h': {
      body: {
        range: '1h',
        summary: { totalAssets: 0, observedAssets: 0, staleAssets: 0, criticalAssets: 0, warningAssets: 0 },
        assets: []
      }
    },
    '/api/metrics/assets?range=15m': {
      body: {
        range: '15m',
        summary: { totalAssets: 0, observedAssets: 0, staleAssets: 0, criticalAssets: 0, warningAssets: 0 },
        assets: []
      }
    },
    '/api/traffic/interfaces?range=15m': { body: [] },
    '/api/assets': { body: [] },
    '/api/alerts': { body: [] },
    ...overrides
  };
  const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
    const path = String(input);
    const response = responses[path] ?? { ok: false, status: 404, statusText: 'Not Found', body: { error: path } };
    const status = response.status ?? 200;
    return {
      ok: response.ok ?? status < 400,
      status,
      statusText: response.statusText ?? 'OK',
      json: async () => response.body
    };
  });
  vi.stubGlobal('fetch', fetchMock);
  return fetchMock;
}
