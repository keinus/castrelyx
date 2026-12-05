import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { huntApi, type PriorityCaseQueue } from '../lib/huntApi';
import { PriorityCases } from './PriorityCases';

const at = '2026-11-20T08:00:00Z';
const ready: PriorityCaseQueue = {
  status: 'READY', lastAttemptAt: at, lastSuccessAt: at, message: '', cases: [{
    id: 'one', match: { groupKey: 'group', title: '첫 번째 호스트 연결', assetUid: 'host-a', assetName: null,
      sourceIp: '192.0.2.1', destinationIp: '203.0.113.24', observer: 'sensor-1', priority: 'P2',
      confidence: 'MEDIUM', firstSeenAt: at, lastSeenAt: at, flowCount: 20,
      reasons: ['위협 지표에 등록된 목적지'], gaps: ['Agent 대조 기록 부족'], evidence: [] }
  }],
};

afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

describe('priority case scope and freshness', () => {
  it('only describes a linked sensor warning when it is present in the original evidence', async () => {
    vi.spyOn(huntApi, 'priorityCases').mockResolvedValue({ ...ready, cases: [{ id: 'new-destination', match: {
      ...ready.cases[0].match, title: '새 목적지 반복 관측', detectionKind: 'NEW_DESTINATION_PERIODIC',
      evidence: [{ id: 'connection', at, source: 'router', kind: 'zeek.conn', relation: 'DIRECT', summary: '라우터 연결 기록' }],
    } }] });
    render(<PriorityCases role="VIEWER" />);
    const card = within(await screen.findByRole('article'));
    expect(card.getByText('연결 기록 20건')).toBeVisible();
    expect(card.queryByText(/한 연결에서 센서 경고/)).toBeNull();
  });

  it.each([
    ['ACCOUNT_SEQUENCE', 'account', 'example\\analyst', '누가', '계정 활동 8건'],
    ['IOC_OBSERVATION', 'sha256', 'a'.repeat(64), '무엇을 어떻게 했나', '지표 일치 기록 8건'],
    ['IOC_OBSERVATION', 'domain', 'host.example.test', '어디서 · 대상', '지표 일치 기록 8건'],
    ['IOC_OBSERVATION', 'ip', '203.0.113.8', '어디서 · 대상', '지표 일치 기록 8건'],
  ] as const)('uses the actual subject and observation unit for %s / %s', async (detectionKind, subjectType, subject, label, count) => {
    vi.spyOn(huntApi, 'priorityCases').mockResolvedValue({ ...ready, cases: [{ id: 'one', match: {
      ...ready.cases[0].match, detectionKind, subjectType, subject, flowCount: 8,
      sourceIp: null, destinationIp: null, assetUid: null, attribution: 'UNKNOWN',
    } }] });
    render(<PriorityCases role="VIEWER" />);
    const card = within(await screen.findByRole('article'));
    expect(card.getByText(subject, { exact: subjectType !== 'sha256' })).toBeVisible();
    expect(card.getByText(label, { exact: true })).toBeVisible();
    expect(card.getByText(count, { exact: true })).toBeVisible();
    expect(card.queryByText(/목적지 .*관측 당시의 위협 지표/)).toBeNull();
  });

  it('shows periodic router connections and their matched warning for a new external destination', async () => {
    vi.spyOn(huntApi, 'priorityCases').mockResolvedValue({ ...ready, cases: [{ id: 'new-destination', match: {
      ...ready.cases[0].match, title: '처음 관측한 목적지와 반복 통신', detectionKind: 'NEW_DESTINATION_PERIODIC',
      subjectType: 'ip', subject: '203.0.113.8', sourceIp: '10.0.0.4', destinationIp: '203.0.113.8', observer: 'router-1',
      assetUid: null, attribution: 'UNKNOWN', flowCount: 24, reasons: ['비교 기간에 이 목적지로 향한 연결이 없었습니다.'],
      gaps: [], evidence: [
        { id: 'conn-42', at, source: 'router-1', kind: 'zeek.conn', summary: '주기적으로 반복된 연결', relation: 'DIRECT', originId: 'wire-42' },
        { id: 'notice-42', at, source: 'router-1', kind: 'zeek.notice', summary: '동일 연결에서 기록한 경고', relation: 'DERIVED', originId: 'wire-42' },
      ],
    } }] });
    render(<PriorityCases role="VIEWER" />);
    const card = within(await screen.findByRole('article'));
    expect(card.getByText('우선순위 P2')).toBeVisible();
    expect(card.getByText('신규 외부 목적지 주기 통신')).toBeVisible();
    expect(card.getByText('10.0.0.4')).toBeVisible();
    expect(card.getByText('203.0.113.8')).toBeVisible();
    expect(card.getByText('연결 기록 24건')).toBeVisible();
    expect(card.getByText(/한 연결에서 센서 경고/)).toBeVisible();
    expect(card.getByText('탐지 센서')).toBeVisible();
    expect(card.queryByText(/위협 지표|지표 관측/)).toBeNull();
    fireEvent.click(card.getByText('근거와 타임라인'));
    const source = within(card.getByRole('group', { name: '같은 원본의 기록 2건' }));
    expect(source.getByText('주기적으로 반복된 연결')).toBeVisible();
    expect(source.getByText('동일 연결에서 기록한 경고')).toBeVisible();
  });

  it('shows new destination coverage even when the separate indicator lane needs configuration', async () => {
    vi.spyOn(huntApi, 'priorityCases').mockResolvedValue({ ...ready, status: 'PARTIAL', cases: [], coverage: [
      { detector: 'NEW_DESTINATION_PERIODIC', status: 'READY', message: '목적지 비교를 마쳤습니다.', lastObservationAt: at },
      { detector: 'IOC_OBSERVATION', status: 'NEEDS_CONFIGURATION', message: '등록된 지표가 없습니다.', lastObservationAt: null },
    ] });
    render(<PriorityCases role="VIEWER" />);
    fireEvent.click(await screen.findByText('탐지별 수집 상태'));
    const [destination, indicators] = screen.getAllByRole('listitem');
    expect(destination).toHaveTextContent('신규 외부 목적지 주기 통신 · 분석 완료');
    expect(indicators).toHaveTextContent(/위협 지표 관측.*지표 일치.*IOC 설정 필요/);
    expect(screen.queryByText(/사례가 없습니다/)).toBeNull();
  });

  it('separates the observer, asset candidates and evidence derived from a common origin', async () => {
    const openAsset = vi.fn();
    vi.spyOn(huntApi, 'priorityCases').mockResolvedValue({ ...ready, cases: [{ id: 'one', match: {
      ...ready.cases[0].match, attribution: 'AMBIGUOUS', candidateAssets: ['host-a', 'unknown-candidate'], observer: 'router-02',
      evidence: [
        { id: 'related-alert', at, source: 'manager', kind: 'alert', summary: '원본에서 파생된 규칙 알림', relation: 'DERIVED', originId: 'wire-a' },
        { id: 'trace', at, source: 'router-02', kind: 'zeek.conn', summary: '원본 연결', relation: 'DIRECT', originId: 'wire-a' },
        { id: 'context', at, source: 'manager', kind: 'alert', summary: '동시각 상태 경고', relation: 'CONTEXT', originId: null },
      ],
    } }] });
    render(<PriorityCases role="VIEWER" assets={[{ assetUid: 'host-a', name: '재무 서버' }]} onOpenAsset={openAsset} />);
    const card = within(await screen.findByRole('article'));
    expect(card.getByText('router-02', { exact: true })).toBeVisible();
    expect(card.getByText('복수 후보')).toBeVisible();
    expect(card.queryByText('확인된 자산')).toBeNull();
    fireEvent.click(card.getByRole('button', { name: /재무 서버.*자산 상세/ }));
    expect(openAsset).toHaveBeenCalledWith('host-a');
    expect(card.getByText('unknown-candidate')).toBeVisible();
    expect(card.queryByRole('button', { name: /unknown-candidate/ })).toBeNull();
    fireEvent.click(card.getByText('근거와 타임라인'));
    const group = within(card.getByRole('group', { name: '같은 원본의 기록 2건' }));
    expect(group.getByText('직접 근거')).toBeVisible();
    expect(group.getByText('파생 기록')).toBeVisible();
    expect(group.queryByText('동시각 상태 경고')).toBeNull();
    expect(card.getByText('참고 기록')).toBeVisible();
  });

  it('opens a weakly related case on another page and exposes its recorded material change', async () => {
    const cases = Array.from({ length: 6 }, (_, index) => ({ id: 'id-' + index, match: { ...ready.cases[0].match, title: '조사 후보 ' + index },
      relatedCaseIds: index === 0 ? ['id-5'] : [], changeReason: index === 5 ? '우선순위 상승' : '', changedAt: at }));
    vi.spyOn(huntApi, 'priorityCases').mockResolvedValue({ ...ready, cases });
    render(<PriorityCases role="VIEWER" />);
    await screen.findByRole('heading', { name: '조사 후보 0' });
    fireEvent.click(screen.getAllByText('근거와 타임라인')[0]);
    fireEvent.click(screen.getByRole('button', { name: /조사 후보 5.*id-5/ }));
    const heading = screen.getByRole('heading', { name: '조사 후보 5' });
    expect(heading).toHaveFocus();
    expect(screen.getByText('우선순위 상승')).toBeVisible();
    expect(screen.getByText('id-5', { selector: 'code' })).toBeVisible();
  });

  it('shows detector-level delayed coverage separately from a successfully evaluated empty queue', async () => {
    vi.spyOn(huntApi, 'priorityCases').mockResolvedValue({ ...ready, status: 'DELAYED', cases: [], coverage: [
      { detector: 'ACCOUNT_SEQUENCE', status: 'DELAYED', message: '인증 이벤트 수집이 늦어지고 있습니다.', lastObservationAt: at },
      { detector: 'IP_PERIODIC', status: 'READY', message: '정상 범위를 조사했습니다.', lastObservationAt: at },
    ] });
    render(<PriorityCases role="VIEWER" />);
    expect(await screen.findByText('수집 지연')).toBeVisible();
    expect(screen.queryByText(/사례가 없습니다/)).toBeNull();
    fireEvent.click(screen.getByText('탐지별 수집 상태', { selector: 'summary' }));
    expect(screen.getByText('인증 이벤트 수집이 늦어지고 있습니다.')).toBeVisible();
    expect(screen.getByText('정상 범위를 조사했습니다.')).toBeVisible();
    expect(screen.getByRole('status')).toHaveTextContent('마지막 분석 성공');
  });
  it.each(['P1', 'P2'] as const)('shows the distinguishing evidence for %s before expanding the timeline', async priority => {
    const indicator = '탐지 평가 시점에 유효했던 위협 지표와 목적지 IP가 일치했습니다.';
    const periodic = '30분 이동 구간에서 20건 이상의 외부 연결이 반복됐습니다. 중앙 간격은 10~300초이고 간격 변동계수는 0.2 이하입니다.';
    const retrospective = '지표 수집 전에 발생한 통신을 소급 대조했습니다.';
    const agent = '관측 시점에 자산에 연결된 Agent가 동일한 출발지·목적지 IP, 양쪽 포트, 프로토콜을 5초 이내에 기록했습니다.';
    const endpoint = priority === 'P1';
    vi.spyOn(huntApi, 'priorityCases').mockResolvedValue({ ...ready, cases: [{ id: 'one', match: {
      ...ready.cases[0].match, priority, attribution: endpoint ? 'CONFIRMED' : 'UNKNOWN', assetUid: endpoint ? 'host-a' : null, confidence: endpoint ? 'HIGH' : 'MEDIUM',
      reasons: endpoint ? [indicator, periodic, retrospective, agent] : [indicator, periodic, retrospective],
      evidence: endpoint ? [{ id: 'a1', at, source: 'endpoint1', kind: 'process.network', relation: 'DIRECT', summary: '프로세스 통신' }] : [],
    } }] });
    render(<PriorityCases role="VIEWER" />);
    expect(await screen.findByText(endpoint ? /endpoint1의 프로세스 기록/ : /명령·제어 서버와의 통신/)).toBeVisible();
    expect(screen.getByText(indicator)).not.toBeVisible();
    fireEvent.click(screen.getByText('근거와 타임라인'));
    expect(screen.getByText(indicator)).toBeVisible();
    expect(screen.getByText(retrospective)).toBeVisible();
  });
  it.each([401, 403])('keeps an attributable historical result on temporary failure and drops it on HTTP %i', async status => {
    const fetcher = vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(new Response(JSON.stringify(ready)))
      .mockResolvedValueOnce(new Response('temporarily unavailable', { status: 503 }))
      .mockResolvedValueOnce(new Response('{"error":"인증 상태를 확인하세요."}', { status }));
    render(<PriorityCases role="OPERATOR" onOpenInvestigation={vi.fn()} />);
    const title = await screen.findByRole('heading', { name: '첫 번째 호스트 연결' });
    expect(screen.getByText(/목적지 IP가 위협 지표와 일치/)).toBeVisible();
    expect(screen.getByText('위협 지표에 등록된 목적지')).not.toBeVisible();
    expect(screen.getByText('Agent 대조 기록 부족')).toBeVisible();
    const refresh = screen.getByRole('button', { name: '우선 조사 새로고침' });
    fireEvent.click(refresh);
    expect(await screen.findByText('목록 갱신 실패')).toBeVisible();
    expect(title).toBeVisible();
    expect(screen.getByRole('status').querySelector('time')).toHaveAttribute('datetime', at);
    fireEvent.click(refresh);
    expect(await screen.findByRole('alert')).toHaveTextContent(/인증 상태/);
    expect(screen.queryByRole('heading', { name: '첫 번째 호스트 연결' })).toBeNull();
    expect(screen.getByRole('status').querySelector('time')).toBeNull();
    expect(fetcher).toHaveBeenCalledTimes(3);
  });
  it('uses automatically refreshed scan status and distinguishes a failed read from zero matches', async () => {
    vi.useFakeTimers();
    vi.spyOn(huntApi, 'priorityCases')
      .mockResolvedValueOnce({ ...ready, cases: [] })
      .mockRejectedValueOnce(new Error('세션을 확인하세요.'))
      .mockResolvedValueOnce({ ...ready, status: 'PARTIAL', message: 'Router 기록이 지연되었습니다.' });
    render(<PriorityCases role="VIEWER" onOpenInvestigation={vi.fn()} />);
    expect(screen.getByRole('status')).toHaveTextContent('불러오는 중');
    await act(async () => {});
    expect(screen.getByText('분석 범위에서 우선 조사할 사례가 없습니다.')).toBeVisible();
    await act(() => vi.advanceTimersByTimeAsync(60_000));
    expect(screen.getByRole('alert')).toHaveTextContent('세션을 확인하세요.');
    expect(screen.queryByText(/사례가 없습니다/)).toBeNull();
    expect(screen.getByRole('status').querySelector('time')).toHaveAttribute('datetime', at);
    fireEvent.click(screen.getByRole('button', { name: '우선 조사 새로고침' }));
    await act(async () => {});
    expect(screen.getByText('Router 기록이 지연되었습니다.')).toBeVisible();
    expect(screen.getByText('첫 번째 호스트 연결')).toBeVisible();
    expect(screen.queryByRole('button', { name: '조사 시작' })).toBeNull();
  });

  it('drops both cached and late results on asset change, including a pending investigation handoff', async () => {
    let finishRead!: (value: PriorityCaseQueue) => void;
    let finishStart!: (value: { id: string }) => void;
    vi.spyOn(huntApi, 'priorityCases')
      .mockResolvedValueOnce(ready)
      .mockImplementationOnce(() => new Promise(resolve => { finishRead = resolve; }))
      .mockResolvedValueOnce(ready);
    vi.spyOn(huntApi, 'startPriorityInvestigation').mockImplementation(() => new Promise(resolve => { finishStart = resolve; }));
    const resource = vi.spyOn(huntApi, 'resource');
    const open = vi.fn();
    const panel = render(<PriorityCases role="OPERATOR" assetUid="host-a" onOpenInvestigation={open} />);
    fireEvent.click(await screen.findByRole('button', { name: '조사 시작' }));
    fireEvent.click(screen.getByRole('button', { name: '우선 조사 새로고침' }));
    panel.rerender(<PriorityCases role="OPERATOR" assetUid="host-b" onOpenInvestigation={open} />);
    expect(screen.queryByText('첫 번째 호스트 연결')).toBeNull();
    await act(async () => { finishRead(ready); finishStart({ id: 'old-user-investigation' }); });
    expect(screen.queryByText('첫 번째 호스트 연결')).toBeNull();
    expect(resource).not.toHaveBeenCalled();
    expect(open).not.toHaveBeenCalled();
  });

  it('keeps alert workflows reachable with a long list and exposes the next saved case on demand', async () => {
    vi.spyOn(huntApi, 'priorityCases').mockResolvedValue({
      ...ready, cases: Array.from({ length: 20 }, (_, index) => ({
        id: String(index), match: { ...ready.cases[0].match, title: '관측 사례 ' + (index + 1) },
      })),
    });
    render(<PriorityCases role="VIEWER" />);
    expect(await screen.findByRole('heading', { name: '관측 사례 1' })).toBeVisible();
    expect(screen.queryByRole('heading', { name: '관측 사례 20' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /다음 사례/ }));
    expect(screen.queryByRole('heading', { name: '관측 사례 1' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /이전 사례/ }));
    expect(screen.getByRole('heading', { name: '관측 사례 1' })).toBeVisible();
  });
});
