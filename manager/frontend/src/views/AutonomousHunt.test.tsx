import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { SecurityHuntView } from './SecurityHuntView';
import { incidentId, incidentMatch } from '../../tests/incidentFixture';

const overviewUrl = '/api/security/hunt/v2/priority-cases/overview';
const from = '2026-11-29T09:00:00Z';
const at = '2026-11-30T09:00:00Z';
const scannedFrom = '2026-11-30T08:55:00Z';
const overview = {
  status: 'PARTIAL', message: '계정 추적에 필요한 자료가 일부 부족합니다.',
  windowFrom: from, windowUntil: at, lastAttemptAt: at, lastSuccessAt: scannedFrom,
  recentCount: 0, openP1: 3, cases: [], activities: [], coverage: [
    { detector: 'IOC_OBSERVATION', status: 'READY', message: '유효한 IP와 도메인을 대조했습니다.',
      lastObservationAt: at, from: scannedFrom, until: at, examined: 27, matches: 0, sources: [] },
    { detector: 'ACCOUNT_SEQUENCE', status: 'PARTIAL', message: '인증 기록을 대조했습니다.',
      lastObservationAt: at, from: scannedFrom, until: at, examined: 9, matches: 0,
      sources: [{ source: 'agent-finance', assetUid: 'finance-01', status: 'PARTIAL', lastObservationAt: at,
        message: '프로세스 연결 자료가 없습니다.' }] },
  ],
};
const followUp = { status: 'INSUFFICIENT_DATA', message: '같은 세션의 통신 자료가 부족합니다.', checkedAt: at, windowEnd: at };
const account = {
  id: 'case-account', incidentId, changedAt: at, changeReason: '늦게 도착한 증거로 귀속 재검토', relatedCaseIds: ['case-firewall'],
  match: { ...incidentMatch, title: '관리자 계정 로그인', priority: 'P2', detectionKind: 'ACCOUNT_SEQUENCE',
    subjectType: 'account', subject: 'svc-report', assetName: '회계 서버', assetUid: 'finance-01',
    confidence: 'MEDIUM', reasons: ['같은 계정의 인증 실패를 관측했습니다.', '다섯 번의 실패 뒤 같은 계정이 로그인했습니다.'],
    gaps: ['프로세스 수집 시각 누락'], evidence: [{ id: 'auth-event', originId: 'audit:77', source: 'agent-finance', at,
      kind: 'auth.login.success', relation: 'DIRECT', summary: '인증 성공 원본 기록' }] },
  followUp, followUpHistory: [{ ...followUp, status: 'TRACKING', checkedAt: scannedFrom, message: '후속 통신을 기다리는 중입니다.',
    priority: 'P2', gaps: ['당시 세션 식별자가 없었습니다.'], evidence: [{ id: 'first', source: 'agent-finance', kind: 'login', at: scannedFrom,
      relation: 'DIRECT', originId: 'source-audit:70' }] }],
};
const activity = {
  id: 'case-firewall', changedAt: at, changeReason: '후속 조회 완료',
  match: { ...incidentMatch, title: '방화벽 다중 포트 차단', priority: 'P3', detectionKind: 'FIREWALL_ACCESS',
    subjectType: 'ip', subject: '192.0.2.10', destinationIp: '192.0.2.10', flowCount: 17,
    reasons: ['동일 출발지의 TCP 포트 10개가 차단됐습니다.'], gaps: ['추가 인증 근거 없음'], evidence: [],
  }, followUp: { status: 'NO_ADDITIONAL_EVIDENCE', message: '30분 동안 후속 로그인을 찾지 못했습니다.', checkedAt: at, windowEnd: at },
};

function serveOverview(...responses: Response[]) {
  let index = 0;
  return vi.spyOn(globalThis, 'fetch').mockImplementation(async url =>
    url === overviewUrl ? responses[Math.min(index++, responses.length - 1)].clone() : new Response('{}', { status: 404 }));
}

afterEach(() => { vi.restoreAllMocks(); vi.useRealTimers(); });

describe('automatic Hunt results', () => {
  it('reads a single overview and keeps completed comparisons, zero candidates and a scoped collection gap visible together', async () => {
    const fetcher = serveOverview(new Response(JSON.stringify(overview)));
    render(<SecurityHuntView />);
    expect(await screen.findByText('유효한 IP와 도메인을 대조했습니다.')).toBeVisible();
    expect(screen.getByRole('button', { name: '자동 헌팅 결과' })).toHaveAttribute('aria-current', 'page');
    expect(screen.getByText('미해결 P1 사건').closest('div')).toHaveTextContent('3건');
    expect(screen.getByRole('region', { name: '최근 24시간 사건·후보' })).toHaveTextContent(/기록된 사건과 조사 후보가 없습니다/);
    const scope = within(screen.getByRole('region', { name: '자동 조사 범위' }));
    expect(scope.getByText('자료 27건')).toBeVisible();
    expect(scope.getAllByText('사건·후보 0건')[0]).toBeVisible();
    expect(scope.getByText('finance-01')).toBeVisible();
    expect(scope.getByText('프로세스 연결 자료가 없습니다.')).toBeVisible();
    expect(scope.getAllByText((_, e) => e?.tagName === 'TIME' && e.getAttribute('datetime') === scannedFrom)[0]).toBeVisible();
    expect(screen.queryByRole('region', { name: '공통 조회 조건' })).toBeNull();
    expect(fetcher.mock.calls.map(([url]) => url)).toEqual([overviewUrl]);
  });

  it('opens results and weak observations with their own evidence, follow-up outcomes and native incident links', async () => {
    const fetcher = serveOverview(new Response(JSON.stringify({
      ...overview, recentCount: 1, cases: [account], activities: [activity],
    })));
    render(<SecurityHuntView />);
    const open = await screen.findByRole('button', { name: /관리자 계정 로그인/ });
    expect(open).toHaveTextContent('회계 서버');
    expect(open).toHaveTextContent('svc-report');
    expect(open).toHaveTextContent('첫 실패 후 30분 안에 로그인이 성공했습니다.');
    expect(screen.queryByText('방화벽 다중 포트 차단')).toBeNull();
    fireEvent.click(open);
    expect(screen.getByText('인증 성공 원본 기록')).toBeVisible();
    expect(screen.getByText('audit:77')).toBeVisible();
    expect(screen.getByText('같은 세션의 통신 자료가 부족합니다.')).toBeVisible();
    expect(screen.getByText('프로세스 수집 시각 누락')).toBeVisible();
    expect(screen.getByRole('link', { name: '공용 사건 열기' })).toHaveAttribute('href', '#incident/' + incidentId);
    expect(screen.queryByRole('button', { name: /조사 시작|조사 노트 열기/ })).toBeNull();
    fireEvent.click(screen.getByText('자동 추적 이력', { selector: 'summary' }));
    expect(await screen.findByText('후속 통신을 기다리는 중입니다.')).toBeVisible();
    expect(screen.getByText('당시 세션 식별자가 없었습니다.')).toBeVisible();
    fireEvent.click(screen.getByText('대조한 기록 1건', { selector: 'summary' }));
    expect(screen.getByText('source-audit:70')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /연관 사례 열기.*방화벽 다중 포트 차단/ }));
    expect(screen.getByRole('button', { name: '헌팅 활동' })).toHaveAttribute('aria-current', 'page');
    expect(screen.getByRole('button', { name: /방화벽 다중 포트 차단/ })).toHaveFocus();
    expect(screen.getByText('차단 기록 17건')).toBeVisible();
    expect(screen.getByText('30분 동안 후속 로그인을 찾지 못했습니다.')).toBeVisible();
    expect(screen.queryByText('관리자 계정 로그인')).toBeNull();
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it('distinguishes a failed overview read from zero cases and clears stale evidence after access is revoked', async () => {
    const fetcher = serveOverview(new Response('{}', { status: 503 }),
      new Response(JSON.stringify({ ...overview, recentCount: 1, cases: [account] })),
      new Response(JSON.stringify({ error: '접근 권한이 없습니다.' }), { status: 403 }));
    render(<SecurityHuntView />);
    expect(await screen.findByRole('alert')).toHaveTextContent('503');
    expect(screen.queryByText(/기록된 사건과 조사 후보가 없습니다/)).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '헌팅 현황 새로고침' }));
    expect(await screen.findByRole('button', { name: /관리자 계정 로그인/ })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '헌팅 현황 새로고침' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('접근 권한이 없습니다.');
    expect(screen.queryByText('회계 서버')).toBeNull();
    expect(fetcher).toHaveBeenCalledTimes(3);
  });

  it('shows the evidence that promoted a firewall or new destination observation to a P2 on the result row', async () => {
    const blocked = { ...activity, match: { ...activity.match, priority: 'P2', evidence: [
      { id: 'p', source: 'edge-router', kind: 'zeek.conn', at, relation: 'DIRECT', summary: '인증된 SECURITY_ROUTER · 같은 포트 접근 관측' },
      { id: 't2', source: 'firewall', kind: 'firewall.threshold', at, relation: 'DERIVED', summary: '후속 구간' },
      { id: 't1', source: 'firewall', kind: 'firewall.threshold', at: scannedFrom, relation: 'DERIVED', summary: '최초 구간' },
    ], reasons: [
      '차단 기록의 포트 10개를 묶었습니다.', '인증된 센서 edge-router 한 곳에서 다중 포트 관측을 확인했습니다.',
    ] } };
    const destination = { ...account, id: 'new-ip', match: { ...account.match, detectionKind: 'NEW_DESTINATION_PERIODIC',
      title: '새 목적지 경고', evidence: [{ id: 'z', source: 'router', kind: 'zeek.notice', relation: 'DERIVED', at, summary: 'Router 경고' }], reasons: ['7일 동안 통신했던 목적지와 비교했습니다.', '반복 통신 중 한 연결의 UID가 같은 센서의 Router 경고와 일치했습니다.'] } };
    serveOverview(new Response(JSON.stringify({ ...overview, recentCount: 2, cases: [blocked, destination] })));
    render(<SecurityHuntView />);
    expect(await screen.findByRole('button', { name: /방화벽 다중 포트 차단/ })).toHaveTextContent('센서 edge-router에서도 같은 포트 10개 이상');
    expect(screen.getByRole('button', { name: /새 목적지 경고/ })).toHaveTextContent('그중 한 연결에서 센서 경고');
    fireEvent.click(screen.getByRole('button', { name: /방화벽 다중 포트 차단/ }));
    expect(screen.getByText('10번째 포트 차단').querySelector('time')).toHaveAttribute('datetime', scannedFrom);
  });

  it('refreshes the same results in place without resetting the selected evidence', async () => {
    vi.useFakeTimers();
    serveOverview(new Response(JSON.stringify({
      ...overview, recentCount: 1, cases: [account],
    })));
    await act(async () => { render(<SecurityHuntView />); });
    const row = screen.getByRole('button', { name: /관리자 계정 로그인/ });
    fireEvent.click(row);
    row.focus();
    await act(() => vi.advanceTimersByTimeAsync(60_000));
    expect(row).toHaveFocus();
    expect(row).toHaveAttribute('aria-expanded', 'true');
    expect(globalThis.fetch).toHaveBeenCalledTimes(2);
  });

  it('distinguishes the total activity count from the bounded list and exposes its time range', async () => {
    serveOverview(new Response(JSON.stringify({ ...overview, activityCount: 101, activities: [activity] })));
    render(<SecurityHuntView />);
    fireEvent.click(screen.getByRole('button', { name: '헌팅 활동' }));
    const list = within(await screen.findByRole('region', { name: '최근 헌팅 활동' }));
    expect(list.getByText('전체 101건 중 1건 조회')).toBeVisible();
    expect(list.getByText((_, e) => e?.tagName === 'TIME' && e.getAttribute('datetime') === from)).toBeVisible();
  });
});
