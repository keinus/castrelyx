import { test, expect, type Page } from '@playwright/test';
import { mockApi, routeJson } from './fixtures';
import { incidentId, incidentMatch, incidentFixture } from './incidentFixture';

const at = '2026-11-30T09:00:00Z';
const start = '2026-11-30T08:55:00Z';
const endpoint = '/api/security/hunt/v2/priority-cases/overview';
const account = {
  id: 'case-account', incidentId, changedAt: at, changeReason: '근거 추가 · P1 승격',
  match: { ...incidentMatch, detectionKind: 'ACCOUNT_SEQUENCE', title: '서비스 계정 로그인 후 root 권한 실행과 외부 통신',
    subjectType: 'account', subject: 'svc-report', priority: 'P1', confidence: 'HIGH', observer: 'linux-agent-01',
    assetUid: 'inventory-only', assetName: '업무 서버', sourceIp: null, destinationIp: null, firstSeenAt: start, lastSeenAt: at,
    reasons: ['같은 계정에서 로그인 실패 5건에 이어 성공을 확인했습니다.', 'root 권한 실행 후 같은 세션의 외부 연결을 확인했습니다.'],
    gaps: [], evidence: [{ id: 'sudo-341', originId: 'linux-agent-01/audit-341', source: 'linux-agent-01', kind: 'linux.sudo',
      at, summary: '로그인 세션 281의 root 권한 실행', relation: 'DIRECT' }] },
  followUp: { status: 'CORROBORATED', checkedAt: at, windowFrom: start, windowEnd: at, message: '로그인과 권한 실행, 프로세스 연결을 같은 세션으로 대조했습니다.' },
};
const firewall = {
  id: 'case-firewall', changedAt: start, changeReason: '인증 수집원 재확인',
  match: { ...incidentMatch, detectionKind: 'FIREWALL_ACCESS', title: '방화벽 차단 후 같은 서비스 접근',
    subjectType: 'ip', subject: '192.0.2.30', priority: 'P2', observer: 'branch-router', assetUid: null, assetName: null,
    attribution: 'CANDIDATE', candidateAssets: ['edge-router'], confidence: 'MEDIUM', flowCount: 12, lastSeenAt: start,
    reasons: ['인증된 센서에서 같은 출발지의 TCP 포트 10개 차단을 재확인했습니다.'], gaps: ['연결과 로그인 사이의 세션 식별자 미수집'], evidence: [] },
};
const observed = { ...firewall, id: 'case-observed', match: { ...firewall.match, priority: 'P3', title: '차단된 접근의 후속 관측' },
  followUp: { status: 'NO_ADDITIONAL_EVIDENCE', checkedAt: at, windowFrom: start, windowEnd: at, message: '같은 방향에서 성립한 후속 연결을 찾지 못했습니다.' } };
const partial = {
  status: 'PARTIAL', message: '세 가지 탐지의 대조를 마쳤습니다. 계정 추적에서 프로세스 수집이 부족한 자산이 있습니다.',
  lastAttemptAt: at, lastSuccessAt: start, windowFrom: '2026-11-29T09:00:00Z', windowUntil: at,
  openP1: 0, recentCount: 0, cases: [], activities: [], coverage: [
    { detector: 'ACCOUNT_SEQUENCE', status: 'PARTIAL', message: '로그인 성공 이후 세션과 권한 행사를 대조했습니다.',
      from: start, until: at, examined: 96, matches: 0, lastObservationAt: at,
      sources: [{ source: 'linux-agent-02', assetUid: 'file-server', status: 'PARTIAL', lastObservationAt: start, message: '프로세스 연결 자료가 없습니다.' }] },
    { detector: 'FIREWALL_ACCESS', status: 'READY', message: 'TCP 차단 기록과 인증된 센서의 후속 연결을 대조했습니다.',
      from: start, until: at, examined: 179, matches: 0, lastObservationAt: at, sources: [] },
    { detector: 'NEW_DESTINATION_PERIODIC', status: 'READY', message: '외부 목적지 이력 및 주기적 연결을 비교했습니다.',
      from: start, until: at, examined: 1218, matches: 0, lastObservationAt: at, sources: [] },
    { detector: 'IOC_OBSERVATION', status: 'READY', message: '유효한 IP와 도메인을 수집 기록과 대조했습니다.',
      from: start, until: at, examined: 1240, matches: 0, lastObservationAt: at, sources: [] },
  ],
};

async function openHunt(page: Page) {
  await page.goto('/');
  await expect(page).toHaveTitle('Castrelyx Manager');
  const menu = page.getByRole('button', { name: '메뉴 열기' });
  if (await menu.isVisible()) await menu.click();
  await page.getByRole('button', { name: 'Hunt', exact: true }).click();
  await expect(page.getByRole('heading', { name: '위협 헌팅' })).toBeVisible();
}

test.beforeEach(async ({ page }) => {
  await page.route(/\/api\/agent\/logs\?range=15m&severity=ALL&family=ALL&query=&limit=(?:200|5&assetUid=nas)$/, routeJson([]));
  await page.route('**/favicon.ico', route => route.fulfill({ status: 204 }));
});

test('shows a scoped empty result, partial account collection and no manual searches on entry', async ({ page }, info) => {
  await page.setViewportSize({ width: 1440, height: 1000 });
  const calls: string[] = [];
  page.on('request', request => { if (request.url().includes('/api/security/hunt/')) calls.push(new URL(request.url()).pathname); });
  await mockApi(page, 'VIEWER');
  await page.route(endpoint, routeJson({ ...partial, openP1: 1 }));
  await openHunt(page);
  await expect(page.getByText('최근 24시간에 기록된 사건과 조사 후보가 없습니다.')).toBeVisible();
  await expect(page.getByText('프로세스 연결 자료가 없습니다.')).toBeVisible();
  await expect(page.getByRole('region', { name: '위협 지표 대조' })).toContainText('자료 1,240건');
  expect(calls).toEqual([endpoint]);
  await page.screenshot({ path: info.outputPath('hunt-empty-desktop.png'), fullPage: true });
});

for (const width of [1440, 390]) {
  test('reveals evidence, opens the original incident link and keeps the viewer read-only at ' + width, async ({ page }, info) => {
    const errors: string[] = [];
    page.on('pageerror', error => errors.push(error.message));
    page.on('console', message => { if (message.type() === 'error') errors.push(message.text()); });
    await page.setViewportSize({ width, height: width === 390 ? 844 : 1000 });
    await mockApi(page, 'VIEWER');
    await page.route(endpoint, routeJson({ ...partial, recentCount: 2, openP1: 1, cases: [account, firewall], activities: [observed] }));
    const incident = { ...incidentFixture, title: account.match.title, detectionKind: 'ACCOUNT_SEQUENCE', subjectType: 'account',
      subject: 'svc-report', evidenceCount: 7, destinationIp: null, flowCount: null, initialPriority: 'P1', assessmentVersion: 1,
      match: account.match, assessments: [{ version: 1, priority: 'P1', at, attribution: 'CONFIRMED', assetUid: 'inventory-only', reason: '근거 자동 확인' }] };
    await page.route('/api/security/incidents/' + incidentId, routeJson(incident));
    await openHunt(page);
    const row = page.getByRole('button', { name: /서비스 계정 로그인 후/ });
    await expect(row).toBeVisible();
    const results = page.getByRole('region', { name: '최근 24시간 사건·후보' });
    const panel = (await results.boundingBox())!;
    const rowBox = (await row.boundingBox())!;
    const title = (await results.getByRole('heading', { name: '최근 24시간 사건·후보' }).boundingBox())!;
    expect(title.y + title.height).toBeLessThanOrEqual(rowBox.y);
    expect(rowBox.width).toBeGreaterThan(panel.width * 0.87);
    await expect(page.getByText('차단된 접근의 후속 관측')).toHaveCount(0);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await page.screenshot({ path: info.outputPath('hunt-results-' + width + '.png'), fullPage: true });
    await page.getByRole('button', { name: '헌팅 활동', exact: true }).click();
    await page.getByRole('button', { name: /차단된 접근의 후속 관측/ }).click();
    await expect(page.getByText('같은 방향에서 성립한 후속 연결을 찾지 못했습니다.')).toBeVisible();
    await page.getByRole('button', { name: '자동 헌팅 결과' }).click();
    await row.click();
    await expect(page.getByText('linux-agent-01/audit-341')).toBeVisible();
    await expect(page.getByRole('button', { name: /조사 시작|조사 노트 열기/ })).toHaveCount(0);
    const second = (await results.getByRole('button', { name: /방화벽 차단 후 같은 서비스/ }).boundingBox())!;
    const coverage = (await page.getByRole('region', { name: '자동 조사 범위' }).boundingBox())!;
    expect(second.y + second.height).toBeLessThanOrEqual(coverage.y);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await page.screenshot({ path: info.outputPath('hunt-evidence-' + width + '.png'), fullPage: true });
    await page.getByRole('link', { name: '공용 사건 열기' }).click();
    await expect(page).toHaveURL(new RegExp('#incident/' + incidentId + '$'));
    await expect(page.getByRole('region', { name: '공용 사건 상세' })).toContainText('svc-report');
    await expect(page.getByRole('button', { name: '사건 해결' })).toHaveCount(0);
    await page.route('/api/security/incidents/' + incidentId, routeJson({ ...incident, priority: 'P2', initialAssetUid: 'inventory-only',
      status: 'ACKNOWLEDGED', acknowledgedBy: '당직 분석가', attribution: 'AMBIGUOUS', assetUid: null, assetName: null,
      assessmentVersion: 2, assessedAt: at, notificationStatus: 'HELD',
      match: { ...account.match, priority: 'P2', assetUid: null, assetName: null, attribution: 'AMBIGUOUS', candidateAssets: ['edge-router', 'inventory-only'] },
      assessments: [...incident.assessments, { version: 2, priority: 'P2', at, attribution: 'AMBIGUOUS', assetUid: null, reason: '수집원 자산 연결 기록 충돌' }],
    }));
    await page.reload();
    await expect(page.getByRole('heading', { name: account.match.title })).toBeVisible();
    await expect(page.getByText('수집원 자산 연결 기록 충돌')).toBeVisible();
    await expect(page.getByText('귀속 재검토 · 알림 보류')).toBeVisible();
    await expect(page.getByText('당직 분석가')).toBeVisible();
    await expect(page.getByText('근거 7건')).toBeVisible();
    await expect(page.getByText(/반복 통신 [0-9,]+건/)).toHaveCount(0);
    if (width === 1440) await page.screenshot({ path: info.outputPath('corrected-account-incident.png'), fullPage: true });
    await expect(page.locator('vite-error-overlay')).toHaveCount(0);
    expect(errors).toEqual([]);
  });
}
