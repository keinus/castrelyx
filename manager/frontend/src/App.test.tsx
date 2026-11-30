import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import { incidentFixture, incidentId, incidentMatch } from '../tests/incidentFixture';

describe('App shell', () => {
  const incidentRoot = '/api/security/incidents';
  const firstPage = incidentRoot + '?limit=50&offset=0';
  it('opens a corrected account incident at its original link with the account, assessment history and held notice', async () => {
    window.history.replaceState(null, '', '/#incidents');
    const item = { ...incidentFixture, detectionKind: 'ACCOUNT_SEQUENCE', subjectType: 'account', subject: 'svc-reports',
      title: '서비스 계정의 권한 행사', evidenceCount: 7, priority: 'P2', initialPriority: 'P1',
      assetUid: null, assetName: null, initialAssetUid: 'finance-1', attribution: 'AMBIGUOUS',
      destinationIp: null, flowCount: null, notificationStatus: 'HELD', status: 'ACKNOWLEDGED', acknowledgedBy: 'oncall' };
    mockFetch({
      [firstPage]: { body: { items: [item], openCount: 0, total: 1, notificationConfigured: true, notificationChannel: 'CASTRELYX' } },
      [incidentRoot + '/' + incidentId]: { body: { ...item,
        match: { ...incidentMatch, ...item, flowCount: 7, candidateAssets: ['finance-1', 'host-b'] },
        assessments: [
          { version: 1, priority: 'P1', attribution: 'CONFIRMED', assetUid: 'finance-1', at: item.openedAt, reason: '최초 자산 귀속 확인' },
          { version: 2, priority: 'P2', attribution: 'AMBIGUOUS', assetUid: null, at: '2026-11-23T02:00:00Z', reason: '자산 연결 기록 충돌' },
        ] } },
    });
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { username: 'reader', role: 'VIEWER' } }} />);
    const list = within(await screen.findByRole('region', { name: '공용 사건 목록' }));
    expect(await list.findByText('svc-reports')).toBeVisible();
    expect(list.getByText('근거 7건')).toBeVisible();
    expect(list.getByText('귀속 재검토 · 알림 보류')).toBeVisible();
    expect(list.queryByText(/반복 통신/)).toBeNull();
    fireEvent.click(list.getByRole('link', { name: item.title }));
    const detail = within(await screen.findByRole('region', { name: '공용 사건 상세' }));
    expect(await detail.findByText('자산 연결 기록 충돌')).toBeVisible();
    expect(detail.getByText('최초 자산 귀속 확인')).toBeVisible();
    expect(detail.getByText('oncall')).toBeVisible();
    expect(detail.getByText('귀속 재검토 · 알림 보류')).toBeVisible();
    expect(window.location.hash).toBe('#incident/' + incidentId);
  });
  it('shows the Castrelyx destination and preserves the delivery history of each incident', async () => {
    window.history.replaceState(null, '', '/#incidents');
    const inboxItem = { ...incidentFixture, notificationStatus: 'INBOX', notificationAttempts: 0, notifiedAt: '2026-11-22T01:00:00Z' };
    mockFetch({
      [firstPage]: { body: { items: [
        inboxItem, { ...incidentFixture, id: 'pending', notificationStatus: 'PENDING' },
        { ...incidentFixture, id: 'webhook', notificationStatus: 'SENT' },
      ], openCount: 3, total: 3, notificationConfigured: true, notificationChannel: 'CASTRELYX', latestInboxNotification: null } },
      [incidentRoot + '/' + incidentId]: { body: { ...inboxItem, match: incidentMatch } },
    });
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { username: 'channel-viewer', role: 'VIEWER' } }} />);
    expect(await screen.findByText(/당직 수신처 Castrelyx/)).toBeVisible();
    expect(screen.getByText('Castrelyx 수신 완료')).toBeVisible();
    expect(screen.getByText('Castrelyx 수신 대기')).toBeVisible();
    expect(screen.getByText('웹훅 전송 완료')).toBeVisible();
    fireEvent.click(screen.getAllByRole('link', { name: incidentFixture.title })[0]);
    expect(await screen.findByRole('heading', { name: incidentFixture.title })).toBeVisible();
    expect(screen.getByText('Castrelyx 수신 완료')).toBeVisible();
  });

  it.each(['WEBHOOK', 'NONE'] as const)('keeps a Castrelyx receipt visible after the destination changes to %s', async channel => {
    window.history.replaceState(null, '', '/#incidents');
    mockFetch({ [firstPage]: { body: {
      items: [{ ...incidentFixture, notificationStatus: 'INBOX' }], openCount: 1, total: 1,
      notificationConfigured: channel === 'WEBHOOK', notificationChannel: channel,
      latestInboxNotification: { incidentId, title: incidentFixture.title, receivedAt: '2026-11-22T01:00:00Z' },
    } } });
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { username: 'past-delivery', role: 'VIEWER' } }} />);
    expect(await screen.findByText('Castrelyx 수신 완료')).toBeVisible();
    expect(screen.queryByRole('complementary', { name: '새 P1 당직 알림' })).toBeNull();
    expect(screen.queryByRole('button', { name: /당직 알림음/ })).toBeNull();
  });

  it('alerts once outside the inbox, opens the incident, and ignores an earlier open record after acknowledgement and relogin', async () => {
    vi.useFakeTimers();
    try {
      const current = { incidentId, title: '신규 P1 수신 사례', receivedAt: '2026-11-22T02:00:00.000002Z' };
      const previous = { incidentId: 'ffffffff-ffff-4fff-afff-eeeeeeeeeeee', title: '이전 당직 사건', receivedAt: '2026-11-22T02:00:00.000001Z' };
      const body = { items: [], openCount: 3, total: 3, notificationConfigured: true, notificationChannel: 'CASTRELYX', latestInboxNotification: previous };
      const user = { username: 'oncall-replay', role: 'OPERATOR' as const };
      mockFetch({
        [firstPage]: { body }, [incidentRoot + '/' + incidentId]: { body: { ...incidentFixture, title: current.title, match: incidentMatch } },
        '/api/auth/login': { body: { user } }, '/api/auth/logout': { body: {} },
      });
      await act(async () => { render(<App bootstrap={{ setupRequired: false, authenticated: true, user }} />); });
      expect(screen.queryByRole('complementary', { name: '새 P1 당직 알림' })).toBeNull();
      body.latestInboxNotification = current;
      await act(() => vi.advanceTimersByTimeAsync(30_000));
      const notification = within(screen.getByRole('complementary', { name: '새 P1 당직 알림' }));
      expect(notification.getByRole('alert')).toHaveTextContent(current.title);
      expect(notification.getByRole('link', { name: /미확인 사건 3건/ })).toBeVisible();
      await act(async () => { fireEvent.click(notification.getByRole('link', { name: current.title })); });
      expect(screen.getByRole('heading', { name: current.title })).toBeVisible();
      expect(screen.queryByRole('complementary', { name: '새 P1 당직 알림' })).toBeNull();
      await act(() => vi.advanceTimersByTimeAsync(30_000));
      body.latestInboxNotification = previous;
      await act(() => vi.advanceTimersByTimeAsync(30_000));
      expect(screen.queryByRole('complementary', { name: '새 P1 당직 알림' })).toBeNull();
      await act(async () => { fireEvent.click(screen.getByRole('button', { name: '로그아웃' })); });
      await act(async () => { fireEvent.click(screen.getByRole('button', { name: '로그인' })); });
      body.latestInboxNotification = current;
      await act(() => vi.advanceTimersByTimeAsync(30_000));
      expect(screen.queryByRole('complementary', { name: '새 P1 당직 알림' })).toBeNull();
    } finally { vi.useRealTimers(); }
  });

  it('discards a late on-call response after logout without announcing it', async () => {
    const requests = mockFetch({ '/api/auth/logout': { body: {} } });
    const normal = requests.getMockImplementation()!;
    let finish!: (value: Awaited<ReturnType<typeof normal>>) => void;
    requests.mockImplementation(async input => String(input) === firstPage ? new Promise(resolve => { finish = resolve; }) : normal(input));
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { username: 'old-session', role: 'VIEWER' } }} />);
    await waitFor(() => expect(finish).toBeTypeOf('function'));
    fireEvent.click(screen.getByRole('button', { name: '로그아웃' }));
    await screen.findByRole('button', { name: '로그인' });
    await act(async () => { finish({ ok: true, status: 200, statusText: 'OK', json: async () => ({
      items: [], total: 1, openCount: 1, notificationConfigured: true, notificationChannel: 'CASTRELYX',
      latestInboxNotification: { incidentId, title: '이전 사용자의 P1', receivedAt: '2026-11-22T00:00:00Z' },
    }) }); });
    expect(screen.queryByText('이전 사용자의 P1')).toBeNull();
    expect(screen.queryByRole('button', { name: /당직 알림음/ })).toBeNull();
  });

  it('opens the shared inbox from the bell using the full open count and shows case evidence', async () => {
    mockFetch({
      [firstPage]: { body: { items: [incidentFixture], openCount: 53, total: 54, notificationConfigured: true } },
      [incidentRoot + '?limit=50&offset=50']: { body: { items: [{ ...incidentFixture, title: '지점 서버 사건' }], openCount: 53, total: 54, notificationConfigured: true } },
      [incidentRoot + '/' + incidentId]: { body: { ...incidentFixture, match: incidentMatch } },
    });
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'VIEWER', username: 'viewer' } }} />);
    fireEvent.click(await screen.findByRole('button', { name: /미확인 보안 사건 53건/ }));
    expect(await screen.findByRole('heading', { name: '공용 보안 사건함' })).toBeVisible();
    expect(screen.getByText('재전송 대기')).toBeVisible();
    fireEvent.click(screen.getByRole('link', { name: incidentFixture.title }));
    expect(await screen.findByText('경계 라우터에서 연결 관측')).toBeVisible();
    expect(window.location.hash).toBe('#incident/' + incidentId);
    expect(screen.queryByRole('button', { name: '사건 확인' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '사건 목록으로' }));
    fireEvent.click(screen.getByRole('button', { name: '다음 사건 페이지' }));
    expect(await screen.findByText('2 / 2')).toBeVisible();
    expect(screen.getByRole('link', { name: '지점 서버 사건' })).toBeVisible();
  });

  it('retains a webhook link through login and updates a shared incident outside the first page', async () => {
    window.history.replaceState(null, '', '/#incident/' + incidentId);
    const path = incidentRoot + '/' + incidentId;
    const acknowledged = { ...incidentFixture, status: 'ACKNOWLEDGED', acknowledgedBy: 'oncall', match: incidentMatch };
    const fetchMock = mockFetch({
      '/api/auth/login': { body: { authenticated: true, user: { role: 'OPERATOR', username: 'oncall' } } },
      '/api/security/hunt/v2/session': { body: { csrfToken: 'session-token' } },
      [path]: { body: { ...incidentFixture, match: incidentMatch } },
      [path + '/acknowledge']: { body: acknowledged },
      [path + '/resolve']: { body: { ...acknowledged, status: 'RESOLVED', resolvedBy: 'oncall' } },
    });
    render(<App bootstrap={{ setupRequired: false, authenticated: false }} />);
    expect(fetchMock.mock.calls.some(([input]) => String(input).startsWith(incidentRoot))).toBe(false);
    fireEvent.click(screen.getByRole('button', { name: '로그인' }));
    const confirm = await screen.findByRole('button', { name: '사건 확인' });
    expect(screen.getByText('경계 라우터에서 연결 관측')).toBeVisible();
    fireEvent.click(confirm);
    expect(await screen.findByText('확인 담당자')).toBeVisible();
    expect(screen.getByText('oncall', { selector: 'dd' })).toBeVisible();
    expect(fetchMock).toHaveBeenCalledWith(path + '/acknowledge', expect.objectContaining({
      method: 'POST', headers: expect.objectContaining({ 'X-Hunt-CSRF': 'session-token' }),
    }));
    fireEvent.click(screen.getByRole('button', { name: '사건 해결' }));
    expect(await screen.findByText('해결 담당자')).toBeVisible();
    expect(screen.queryByRole('button', { name: '사건 해결' })).toBeNull();
  });

  it('follows native incident links and polls shared state without moving keyboard focus', async () => {
    vi.useFakeTimers();
    try {
      const page = { body: { items: [incidentFixture], openCount: 1, total: 1, notificationConfigured: true } };
      const detail = { body: { ...incidentFixture, match: incidentMatch, acknowledgedBy: '' } };
      mockFetch({
        [firstPage]: page,
        [incidentRoot + '/' + incidentId]: detail,
      });
      await act(async () => {
        render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'ADMIN', username: 'admin' } }} />);
      });
      const search = screen.getByRole('textbox', { name: '메뉴 검색' });
      search.focus();
      await act(async () => {
        window.history.pushState(null, '', '/#incident/' + incidentId);
        window.dispatchEvent(new HashChangeEvent('hashchange'));
      });
      expect(screen.getByRole('button', { name: '사건 확인' })).toBeVisible();
      detail.body = { ...detail.body, status: 'ACKNOWLEDGED', acknowledgedBy: 'other-analyst' };
      page.body = { ...page.body, openCount: 0 };
      await act(async () => { await vi.advanceTimersByTimeAsync(30_000); });
      expect(screen.getByText('other-analyst')).toBeVisible();
      expect(screen.queryByRole('button', { name: '사건 확인' })).toBeNull();
      expect(screen.getByRole('button', { name: /미확인 보안 사건 0건/ })).toBeVisible();
      expect(search).toHaveFocus();
    } finally { vi.useRealTimers(); }
  });

  it('discards a previous session’s pending incident detail after logout', async () => {
    window.history.replaceState(null, '', '/#incident/' + incidentId);
    const path = incidentRoot + '/' + incidentId;
    const requests = mockFetch({ '/api/auth/logout': { body: {} } });
    const normal = requests.getMockImplementation()!;
    let finishDetail!: (value: Awaited<ReturnType<typeof normal>>) => void;
    requests.mockImplementation(async input => String(input) === path
      ? new Promise(resolve => { finishDetail = resolve; })
      : normal(input));
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'ADMIN', username: 'admin' } }} />);
    await waitFor(() => expect(finishDetail).toBeTypeOf('function'));
    fireEvent.click(screen.getByRole('button', { name: '로그아웃' }));
    await screen.findByRole('button', { name: '로그인' });
    await act(async () => { finishDetail({ ok: true, status: 200, statusText: 'OK', json: async () => ({ ...incidentFixture, match: incidentMatch }) }); });
    expect(screen.queryByText(incidentFixture.title)).toBeNull();
    expect(screen.getByRole('button', { name: '로그인' })).toBeVisible();
    expect(window.location.hash).toBe('');
  });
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
    expect(await screen.findByRole('heading', { name: '위협 헌팅' })).toBeInTheDocument();
    expect(screen.getByRole('navigation', { name: '탐색 경로' })).toHaveTextContent(/^Hunt$/);
    expect(screen.getByRole('button', { name: '자동 헌팅 결과' })).toHaveAttribute('aria-current', 'page');
    expect(screen.queryByLabelText('공통 조회 조건')).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '분석 도구' }));
    expect(await screen.findByRole('button', { name: '조회 실행' }, { timeout: 5000 })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /헌팅 시나리오/ })).toBeVisible();
    expect(screen.getByRole('button', { name: '조사 노트' })).toBeVisible();
    expect(screen.getByRole('button', { name: '규칙·운영' })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '기존 분석' }));
    fireEvent.click(screen.getByRole('button', { name: '전체 기간 원문 검색' }));
    expect(await screen.findByRole('heading', { name: 'Agent Logs' })).toBeInTheDocument();
    expect(await screen.findByText('Failed password for invalid user admin')).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/agent/logs?range=1h&severity=ALL&family=ALL&query=&limit=300',
      expect.objectContaining({ credentials: 'include' })
    );
  });

  it.each(['Incidents', 'Hunt'])('opens the assigned investigation with its evidence from %s', async entry => {
    const base = '/api/security/hunt/v2';
    const at = new Date().toISOString();
    const fetchMock = mockFetch({
      [base + '/priority-cases' + (entry === 'Hunt' ? '/overview' : '')]: { body: { status: 'PARTIAL', message: '일부 Agent 기록이 지연되었습니다.', lastAttemptAt: at, lastSuccessAt: at,
        openP1: 0, recentCount: 1, windowFrom: at, windowUntil: at, activities: [],
        cases: [{ id: 'priority-42', match: { groupKey: 'group-1', title: '반복된 의심 통신', assetUid: 'host-a', assetName: '재무 서버', sourceIp: '192.0.2.9',
          destinationIp: '203.0.113.25', observer: '경계 라우터', priority: 'P2', confidence: 'MEDIUM', firstSeenAt: at, lastSeenAt: at, flowCount: 3,
          reasons: ['등록된 IOC와 목적지 일치'], gaps: ['프로세스 기록 없음'], evidence: [{ id: 'flow1', source: 'Router', kind: 'flow', at, summary: '연결이 관측됨' }] } }] } },
      [base + '/session']: { body: { csrfToken: 'session-token' } },
      [base + '/priority-cases/priority-42/investigation']: { body: { id: 'investigation-9' } },
      [base + '/resources/investigation/investigation-9']: { body: { id: 'investigation-9', kind: 'investigation', title: '기존 조사 기록', ownerId: 1, version: 2, shared: false, body: { hypothesis: '연결 경로 확인' }, updatedAt: at } },
      [base + '/investigations/investigation-9/audit']: { body: [] },
      [base + '/investigations/investigation-9/evidence']: { body: [] },
    });
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'OPERATOR', username: 'analyst' } }} />);
    fireEvent.click(await screen.findByRole('button', { name: entry }));
    if (entry === 'Incidents') {
      fireEvent.click(screen.getByRole('button', { name: '운영 알림' }));
      expect(screen.getByRole('heading', { name: '알림 목록' })).toBeInTheDocument();
      fireEvent.click(screen.getByRole('button', { name: '우선 조사' }));
      expect(await screen.findByText('반복된 의심 통신')).toBeVisible();
      fireEvent.click(screen.getByText('근거와 타임라인'));
    } else {
      fireEvent.click(await screen.findByRole('button', { name: /반복된 의심 통신/ }));
    }
    expect(screen.getByText('일부 Agent 기록이 지연되었습니다.')).toBeVisible();
    expect(screen.getByText('프로세스 기록 없음')).toBeVisible();
    expect(screen.getByText('연결이 관측됨')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: entry === 'Hunt' ? '조사 노트 열기' : '조사 시작' }));
    expect(await screen.findByDisplayValue('기존 조사 기록', {}, { timeout: 5000 })).toBeVisible();
    expect(screen.getByLabelText('조사 가설')).toHaveValue('연결 경로 확인');
    expect(screen.getByLabelText('공통 조회 조건')).not.toBeVisible();
    const conditions = screen.getByText('검색 조건', { selector: 'summary' });
    expect(screen.getByRole('heading', { name: '조사 기록' }).compareDocumentPosition(conditions) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    fireEvent.click(conditions);
    expect(screen.getByRole('region', { name: '공통 조회 조건' })).toBeVisible();
    expect(fetchMock).toHaveBeenCalledWith(base + '/priority-cases/priority-42/investigation', expect.objectContaining({
      method: 'POST', headers: expect.objectContaining({ 'X-Hunt-CSRF': 'session-token' })
    }));
  });

  it.each(['Hunt', 'Incidents'])('opens the confirmed endpoint from %s without confusing the observer with the asset', async entry => {
    const at = new Date().toISOString();
    const fetchMock = mockFetch({
      '/api/assets': { body: [{ id: 1, assetUid: 'server-a', name: '재무 서버', assetType: 'LINUX_SERVER', status: 'ACTIVE' }] },
      ['/api/security/hunt/v2/priority-cases' + (entry === 'Hunt' ? '/overview' : '')]: { body: { status: 'READY', message: '', lastAttemptAt: at, lastSuccessAt: at,
        windowFrom: at, windowUntil: at, recentCount: 1, openP1: 0, activities: [], cases: [{
        id: 'observed-domain', match: { groupKey: 'g1', title: '도메인 지표 관측', detectionKind: 'IOC_OBSERVATION',
          subjectType: 'domain', subject: 'files.example.test', observer: '경계 관측 센서', attribution: 'CONFIRMED', candidateAssets: [],
          assetUid: 'server-a', assetName: '재무 서버', priority: 'P2', confidence: 'MEDIUM', firstSeenAt: at, lastSeenAt: at,
          flowCount: 1, reasons: ['구조화된 도메인 일치'], gaps: [], evidence: [] },
      }] } },
    });
    render(<App bootstrap={{ setupRequired: false, authenticated: true, user: { role: 'VIEWER', username: 'viewer' } }} />);
    fireEvent.click(await screen.findByRole('button', { name: entry }));
    if (entry === 'Incidents') fireEvent.click(screen.getByRole('button', { name: '우선 조사' }));
    else fireEvent.click(await screen.findByRole('button', { name: /도메인 지표 관측/ }));
    const card = within(await screen.findByRole('article'));
    expect(card.queryByRole('button', { name: '조사 시작' })).toBeNull();
    expect(card.getByText('경계 관측 센서')).toBeVisible();
    fireEvent.click(card.getByRole('button', { name: '재무 서버 자산 상세' }));
    expect(await screen.findByRole('heading', { name: '자산 관리' })).toBeVisible();
    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith('/api/metrics/assets/server-a?range=1h&bucket=auto',
      expect.objectContaining({ credentials: 'include' })));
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
    fireEvent.mouseDown(await screen.findByRole('tab', { name: '장비 연결도' }), { button: 0 });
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
      '/api/topology/structure': { body: { routers: [], interfaces: [] } },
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
    '/api/security/incidents?limit=50&offset=0': { body: { items: [], openCount: 0, total: 0, notificationConfigured: false } },
    '/api/security/hunt/v2/priority-cases': { body: { status: 'READY', message: '', lastAttemptAt: null, lastSuccessAt: null, cases: [] } },
    '/api/security/hunt/v2/priority-cases/overview': { body: { status: 'WAITING', message: '', lastAttemptAt: null, lastSuccessAt: null,
      windowFrom: '2026-11-29T09:00:00Z', windowUntil: '2026-11-30T09:00:00Z', recentCount: 0, openP1: 0, cases: [], activities: [], coverage: [] } },
    '/api/security/hunt/v2/fields': { body: [] },
    '/api/security/hunt/v2/scenarios': { body: [] },
    '/api/security/hunt/v2/resources/saved-search': { body: [] },
    '/api/security/hunt/v2/resources/investigation': { body: [] },
    '/api/security/hunt/v2/resources/rule': { body: [] },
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
