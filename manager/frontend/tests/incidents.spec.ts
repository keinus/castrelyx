import { expect, test } from '@playwright/test';
import { mockApi } from './fixtures';
import { incidentId } from './incidentFixture';

test('shared incident link opens evidence and keeps the bell and status filter in sync', async ({ page }) => {
  await mockApi(page, 'OPERATOR');
  await page.goto('/#incident/' + incidentId);
  const detail = page.getByRole('region', { name: '공용 사건 상세' });
  await expect(detail.getByText('경계 라우터에서 연결 관측')).toBeVisible();
  await detail.getByRole('button', { name: '사건 확인' }).click();
  await expect(detail.getByText('확인 담당자')).toBeVisible();
  await expect(page.getByRole('button', { name: /미확인 보안 사건 0건/ })).toBeVisible();
  await detail.getByRole('button', { name: '사건 해결' }).click();
  await expect(detail.getByText('해결 담당자')).toBeVisible();
  await detail.getByRole('button', { name: '사건 목록으로' }).click();
  await page.getByLabel('사건 상태').selectOption('OPEN');
  await expect(page.getByText('미확인 상태의 사건이 없습니다.')).toBeVisible();
  await page.getByLabel('사건 상태').selectOption('RESOLVED');
  await expect(page.getByRole('link', { name: '재무 서버의 위협 IP 반복 통신' })).toBeVisible();
});
