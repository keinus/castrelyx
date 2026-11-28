import { expect, test, type Locator, type Page } from '@playwright/test';
import { readFile } from 'node:fs/promises';
import { mockApi, routeJson } from './fixtures';

test.beforeEach(async ({ page }) => {
  await mockApi(page, 'VIEWER');
  const observedAt = new Date().toISOString();
  const inventory = { routers: [{ assetUid: 'edge-router', sections: {
    wireless: { observedAt, data: { radios: [{ interface: 'wl0', ssid: 'Office Wi-Fi' }],
      stations: [{ interface: 'wl0', mac: '02:00:00:00:00:10', rssiDbm: -50 }] } },
    dhcp: { observedAt, data: { leases: [{ mac: '02:00:00:00:00:10', address: '10.0.0.10', hostname: '노트북' }] } },
    routes: { observedAt, data: { policyCount: 0, routes: [
      { destination: 'default', gateway: '192.0.2.1', interface: 'wan0', table: 'main', type: 'unicast' },
      { destination: '10.0.0.0/24', interface: 'port.7', table: 'main', type: 'unicast' }
    ] } }
  } }] };
  await page.route('/api/topology', routeJson(inventory));
  await page.route('/api/topology/structure', routeJson(inventory));
  const untilMs = Date.now();
  const record = { startMs: untilMs - 1000, endMs: untilMs, sourceIp: '10.0.0.1', sourceLocal: true,
    destinationIp: '10.0.0.99', destinationLocal: true, protocol: 'tcp', destinationPort: 443,
    captureSource: 'zeek', bytesOut: 8000, bytesBack: 12000 };
  await page.route('/api/topology/logical?source=combined', routeJson({
    source: 'combined', fromMs: untilMs - 600000, untilMs, limited: false,
    records: [record, { ...record, destinationIp: '198.51.100.42', destinationLocal: false }]
  }));
});

async function dragNode(page: Page, node: Locator) {
  await node.scrollIntoViewIfNeeded();
  const box = (await node.boundingBox())!;
  const x = box.x + box.width / 2;
  const y = box.y + box.height / 2;
  await page.mouse.move(x, y);
  await page.mouse.down();
  await page.mouse.move(x + 64, y + 32, { steps: 8 });
  await page.mouse.up();
  const moved = (await node.boundingBox())!;
  expect(moved.x - box.x).toBeCloseTo(64, 0);
  expect(moved.y - box.y).toBeCloseTo(32, 0);
  return box;
}

test('draws forty unique devices on interface rails and follows one real peer at a time', async ({ page }) => {
  const now = Date.now(), observedAt = new Date(now).toISOString();
  const addr = (i: number) => '192.168.50.' + i;
  const managed = ['x86host', 'nas', 'controller', 'node1', 'security'];
  const assets = ['router', ...managed].map((name, i) => ({ id: i + 1, assetUid: name, name, assetType: i ? 'LINUX_SERVER' : 'ROUTER',
    managementIp: addr(i ? 20 + i : 1), status: 'ACTIVE' }));
  const leases = Array.from({ length: 28 }, (_, i) => ({ mac: '02:00:00:00:00:' + (i + 1).toString(16).padStart(2, '0'),
    hostname: (i < 16 ? 'pc-' : 'wifi-') + (i + 1), address: addr(i + 100) }));
  const stations = leases.slice(16).map((l, i) => ({ ...l, address: i ? l.address : undefined, hostname: i ? l.hostname : undefined,
    interface: i < 6 ? 'radio0' : 'radio1' }));
  const vpn = [3, 4, 5, 6, 7, 8, 9].map(i => ({ destination: '10.6.0.' + i + '/32', interface: 'wgs1' }));
  const routes = [{ destination: 'default', interface: 'eth4', gateway: '203.0.113.1' },
    { destination: '203.0.113.0/25', interface: 'eth4' }, { destination: '192.168.50.0/24', interface: 'br0' },
    { destination: '192.168.50.248/29', interface: 'wgs1' }, ...vpn];
  await page.route('/api/assets', routeJson(assets));
  await page.route('/api/topology/structure', routeJson({ routers: [{ assetUid: 'router', sections: {
    wireless: { observedAt, data: { radios: [{ interface: 'radio0', ssid: 'Office' }, { interface: 'radio1', ssid: 'Office 5G' }], stations } },
    dhcp: { observedAt, data: { leases: leases.filter((_, i) => i !== 16) } }, routes: { observedAt, data: { policyCount: 0, routes } }
  } }], interfaces: assets.slice(1).flatMap(a => [
    { assetUid: a.assetUid, sourceId: a.name, name: 'lan0', observedAt, addresses: [a.managementIp + '/24', 'fd12:3456:789a::' + a.id + '/64'] },
    ...(a.name === 'controller' ? [{ assetUid: a.assetUid, sourceId: a.name, name: 'wg0', observedAt, addresses: ['10.6.0.5/32'] }] : [])
  ]) }));
  const records = ['10.6.0.5', addr(121)].map(sourceIp => ({ startMs: now - 2000, endMs: now, protocol: 'tcp', sourceIp,
    sourceLocal: true, destinationIp: addr(22), destinationLocal: true, destinationPort: 445, captureSource: 'zeek' }));
  await page.route('/api/topology/logical?source=combined', routeJson({ source: 'combined', fromMs: now - 600000, untilMs: now, records }));
  await page.goto('/?view=topology');
  const map = page.getByRole('region', { name: '논리적 통신 연결도' });
  await expect(map.locator('.schematic-heading')).toContainText('장비 40대');
  await map.getByRole('button', { name: '전체 화면', exact: true }).click();
  await expect(map.getByRole('button', { name: '전체 화면 닫기' })).toBeVisible();
  expect((await map.boundingBox())!.width).toBe(page.viewportSize()!.width);
  await page.keyboard.press('Escape');
  await expect(map.getByRole('button', { name: '전체 화면', exact: true })).toHaveAttribute('aria-pressed', 'false');
  const devices = map.locator('.station[aria-label^="장비 "]');
  await expect(devices).toHaveCount(40);
  for (const device of await devices.all()) await expect(device).toBeInViewport({ ratio: .99 });
  await map.screenshot({ path: test.info().outputPath('40-device-overview.png') });
  const nas = map.getByRole('button', { name: /^장비 nas / });
  await expect(nas).toHaveAttribute('data-interface', 'br0');
  await expect(map.getByRole('button', { name: /^장비 02:00:00:00:00:11/ }).locator('text')).toHaveCount(2);
  const coords = await devices.evaluateAll(items => items.map(n => n.getAttribute('transform')));
  await nas.click();
  const peers = map.getByRole('combobox', { name: '통신 상대', exact: true });
  await expect(peers.locator('option')).toHaveCount(2);
  await peers.selectOption({ label: 'wifi-22 · TCP/445' });
  await expect(map.locator('[data-selected-flow]')).toHaveCount(1);
  await expect(map.locator('.station.peer')).toContainText('wifi-22');
  await map.screenshot({ path: test.info().outputPath('wireless-peer.png') });
  expect(await devices.evaluateAll(items => items.map(n => n.getAttribute('transform')))).toEqual(coords);
  await map.getByRole('button', { name: '통신 기록 보기' }).click();
  await expect(page.getByRole('region', { name: '통신 기록' })).toContainText(addr(22) + ':445');
  await page.getByRole('button', { name: '통신 기록 닫기' }).click();
  const search = page.getByRole('searchbox', { name: '통신 검색' });
  await search.fill('10.6.0.5'); await search.press('Enter');
  await expect(map.locator('.station.selected')).toContainText('controller');
  await expect(map.locator('.schematic-inspector')).toContainText('192.168.50.23');
  await expect(map.locator('.schematic-inspector')).toContainText('10.6.0.5');
  await map.getByRole('button', { name: '전체 맞춤' }).click();
  await expect(map.getByRole('combobox', { name: '지도 구역' })).toHaveValue('all');
  const [file] = await Promise.all([page.waitForEvent('download'), map.getByRole('button', { name: '도면 저장' }).click()]);
  const xml = await readFile((await file.path())!, 'utf8');
  expect(await page.evaluate(text => {
    const doc = new DOMParser().parseFromString(text, 'image/svg+xml');
    return { valid: !doc.querySelector('parsererror'), devices: doc.querySelectorAll('.station[aria-label^="장비 "]').length };
  }, xml)).toEqual({ valid: true, devices: 40 });
  await page.setViewportSize({ width: 390, height: 844 });
  await map.getByRole('combobox', { name: '지도 구역' }).selectOption('wifi');
  await expect(map.getByRole('button', { name: '무선 접속 구역 확대' })).toBeInViewport();
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
});

test('opens the inferred map first and explains collected routes even with no assets or communications', async ({ page }) => {
  const observedAt = new Date().toISOString();
  await page.route('/api/assets', routeJson([]));
  await page.route('/api/topology/logical?source=combined', routeJson({ source: 'combined', fromMs: Date.now() - 600000,
    untilMs: Date.now(), limited: false, records: [] }));
  await page.route('/api/topology/structure', routeJson({ routers: [
    { sourceId: 'reporter-a', assetUid: null, sections: { routes: { observedAt, data: { policyCount: 0, routes: [
      { destination: '10.42.32.0/20', interface: 'fabric.27' },
      { destination: '172.18.0.0/16', interface: 'transit', gateway: '192.0.2.9', table: '42' }
    ] } } } },
    { sourceId: 'reporter-b', assetUid: null, sections: { routes: { observedAt, data: { policyCount: 0, routes: [
      { destination: '192.0.2.9', type: 'local', interface: 'peer' }, { destination: '10.42.32.0/20', interface: 'other' }
    ] } } } }
  ], interfaces: [] }));
  await page.goto('/?view=topology');
  await expect(page.getByRole('tab', { name: '논리적 연결도' })).toHaveAttribute('aria-selected', 'true');
  const map = page.getByRole('region', { name: '논리적 통신 연결도' });
  await expect(map.getByRole('button', { name: /^대역 10\.42\.32\.0\/20 / })).toHaveCount(2);
  const route = map.getByRole('button', { name: '다음 홉 · reporter-a · reporter-b', exact: true });
  await route.focus();
  await route.press('Enter');
  const detail = page.getByRole('region', { name: '통신 기록' });
  await expect(detail.getByRole('heading', { name: '연결 근거' })).toBeVisible();
  await expect(detail).toContainText('transit · 표 42');
  await expect(detail).toContainText('172.18.0.0/16 · via 192.0.2.9');
  await detail.getByRole('button', { name: '통신 기록 닫기' }).click();
  await expect(route).toBeFocused();
  await page.getByRole('searchbox', { name: '통신 검색' }).fill('fabric.27');
  await expect(map.locator('.station.match')).toHaveCount(1);
  await expect(map.getByRole('button', { name: /^대역 10\.42\.32\.0\/20 / })).toHaveCount(2);
  await page.getByRole('searchbox', { name: '통신 검색' }).clear();
  await expect(map.getByRole('button', { name: /^대역 10\.42\.32\.0\/20 / })).toHaveCount(2);
});

test('derives an address range from agents alone and distinguishes it from observed traffic', async ({ page }) => {
  const observedAt = new Date().toISOString();
  await page.route('/api/topology/structure', routeJson({ routers: [], interfaces: [
    { sourceId: 'probe-a', assetUid: 'host-a', name: 'inside', observedAt, addresses: ['10.14.2.9/22'] },
    { sourceId: 'probe-b', assetUid: 'host-b', name: 'front', observedAt, addresses: ['10.14.3.8/22'] }
  ] }));
  await page.goto('/?view=topology');
  const map = page.getByRole('region', { name: '논리적 통신 연결도' });
  await expect(map.getByRole('button', { name: /^대역 10\.14\.0\.0\/22 / })).toBeVisible();
  await expect(map.locator('.structure-wire.is-assigned')).toHaveCount(2);
  await expect(map.locator('.logical-link-line')).toHaveCount(0);
  await page.getByRole('button', { name: '전체 통신 그래프', exact: true }).click();
  await map.getByRole('checkbox', { name: '통신선 표시' }).check();
  await expect(map.locator('.logical-link-line')).toHaveCount(2);
  await expect(map.locator('.structure-wire.is-assigned')).toHaveCount(2);
  await expect(map.getByRole('button', { name: /다음 홉/ })).toHaveCount(0);
  await map.getByRole('checkbox', { name: '통신선 표시' }).uncheck();
  await expect(map.locator('[data-topology-node]')).toHaveCount(3);
});

test('moves a device independently of selection and restores its automatic layout', async ({ page }) => {
  await page.goto('/?view=topology&topology=devices');
  const map = page.getByRole('region', { name: '네트워크 연결도' });
  const node = map.getByRole('button', { name: /Office Wi-Fi/ });
  const wire = map.locator('.device-wires .is-wifi path').first();
  const path = await wire.getAttribute('d');
  const origin = await dragNode(page, node);
  await expect(wire).not.toHaveAttribute('d', path!);
  await expect(node).toHaveAttribute('aria-pressed', 'false');
  await map.getByRole('button', { name: '배치 초기화' }).click();
  expect((await node.boundingBox())!.x).toBeCloseTo(origin.x, 0);
  await node.click();
  await expect(page.getByRole('region', { name: '선택한 노드' })).toContainText('Office Wi-Fi');
});

test('moves a logical node with its link and keeps the position when data refreshes', async ({ page }) => {
  await page.goto('/?view=topology&topology=logical');
  await page.getByRole('button', { name: '전체 통신 그래프', exact: true }).click();
  const map = page.getByRole('region', { name: '논리적 통신 연결도' });
  await map.getByRole('checkbox', { name: '통신선 표시' }).check();
  const node = map.getByRole('button', { name: /^장비 edge-router/ });
  const line = map.locator('.logical-link-line').first();
  const originalPath = await line.getAttribute('d');
  await expect(node).toContainText('edge-router');
  await expect(node).toContainText('10.0.0.1');
  await map.getByRole('button', { name: '확대', exact: true }).click();
  await dragNode(page, node);
  await expect(line).not.toHaveAttribute('d', originalPath!);
  await expect(page.getByRole('region', { name: '통신 기록' })).toHaveCount(0);
  const position = await node.getAttribute('style');
  await Promise.all([page.waitForResponse('**/api/topology/logical?source=combined'),
    page.getByRole('button', { name: '새로고침', exact: true }).last().click()]);
  await expect(node).toHaveAttribute('style', position!);
  await page.reload();
  await expect(node).toHaveAttribute('style', position!);
  await node.click();
  const detail = page.getByRole('region', { name: '통신 기록' });
  await expect(detail).toContainText('장비 상세');
  await detail.getByRole('button', { name: /edge-router에서 inventory-only/ }).click();
  await expect(detail).toContainText('10.0.0.99:443');
});

test('brings logical search results back into view after the operator pans away', async ({ page }) => {
  await page.goto('/?view=topology&topology=logical');
  await page.getByRole('button', { name: '전체 통신 그래프', exact: true }).click();
  const canvas = page.getByRole('region', { name: '통신 그래프 배치 영역' });
  await page.getByRole('checkbox', { name: '통신선 표시' }).check();
  const area = (await canvas.boundingBox())!;
  const result = canvas.getByRole('button', { name: /^장비 inventory-only/ });
  await expect(result).toBeInViewport();
  await page.mouse.move(area.x + 20, area.y + 16);
  await page.mouse.down();
  await page.mouse.move(area.x + area.width - 20, area.y + 16, { steps: 6 });
  await page.mouse.up();
  await expect(result).not.toBeInViewport();
  await page.getByRole('searchbox', { name: '통신 검색' }).fill('inventory-only');
  await expect(result).toBeInViewport({ ratio: 1 });
  await expect(canvas.getByRole('button', { name: '그룹 외부 네트워크' })).toHaveCount(0);
  await result.focus();
  const left = await result.evaluate(element => parseFloat(element.style.left));
  await page.keyboard.press('ArrowLeft');
  await expect.poll(() => result.evaluate(element => parseFloat(element.style.left))).toBe(left - 16);
});

test('pans a magnified logical map with a trackpad and zooms around the pointer', async ({ page }) => {
  await page.goto('/?view=topology&topology=logical');
  await page.getByRole('button', { name: '전체 통신 그래프', exact: true }).click();
  const map = page.getByRole('region', { name: '논리적 통신 연결도' });
  const canvas = map.getByRole('region', { name: '통신 그래프 배치 영역' });
  const node = canvas.getByRole('button', { name: /^장비 edge-router/ });
  const zoomIn = map.getByRole('button', { name: '확대', exact: true });
  for (let i = 0; i < 3; i++) await zoomIn.click();
  const box = (await node.boundingBox())!;
  const x = box.x + box.width / 2, y = box.y + box.height / 2;
  await page.mouse.move(x, y);
  await page.mouse.wheel(80, 0);
  await expect.poll(async () => (await node.boundingBox())!.x - box.x).toBeCloseTo(-80, 0);
  await page.mouse.move(x - 80, y);
  await page.keyboard.down('Control');
  await page.mouse.wheel(0, -100);
  await page.keyboard.up('Control');
  await expect.poll(async () => (await node.boundingBox())!.width).toBeGreaterThan(box.width);
  const larger = (await node.boundingBox())!;
  expect(larger.x + larger.width / 2).toBeCloseTo(x - 80, 0);
  expect(larger.y + larger.height / 2).toBeCloseTo(y, 0);
});

test.describe('narrow logical graph', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true });
  test('keeps a dense map readable and moves a node by touch', async ({ page, browserName }) => {
    test.skip(browserName !== 'chromium', 'Uses Chrome touch input');
    const untilMs = Date.now();
    const records = Array.from({ length: 16 }, (_, index) => ({
      startMs: untilMs - 1000, endMs: untilMs, sourceIp: '10.0.0.1', sourceLocal: true,
      destinationIp: '10.0.0.' + (index + 20), destinationLocal: true, protocol: 'tcp',
      destinationPort: 443, captureSource: 'zeek', bytesOut: 950000, bytesBack: 320000
    }));
    await page.route('/api/topology/logical?source=combined', routeJson({
      source: 'combined', fromMs: untilMs - 600000, untilMs, limited: false, records
    }));
    await page.goto('/?view=topology&topology=logical');
    await page.getByRole('button', { name: '전체 통신 그래프', exact: true }).click();
    const canvas = page.getByRole('region', { name: '통신 그래프 배치 영역' });
    await page.getByRole('checkbox', { name: '통신선 표시' }).check();
    const node = canvas.getByRole('button', { name: /^장비 edge-router/ });
    const numbers = page.getByRole('checkbox', { name: '통신 수치 표시' });
    await expect(numbers).not.toBeChecked();
    const badge = canvas.locator('.logical-edge').first();
    await expect(badge).toHaveCSS('opacity', '0');
    await numbers.check();
    await expect(badge).toHaveCSS('opacity', '1');
    await numbers.uncheck();
    await expect(node).toBeInViewport({ ratio: 1 });
    const box = (await node.boundingBox())!;
    const x = box.x + box.width / 2, y = box.y + box.height / 2;
    const touch = await page.context().newCDPSession(page);
    await touch.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x, y }] });
    await touch.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: [{ x: x + 40, y: y + 22 }] });
    await touch.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
    expect((await node.boundingBox())!.x - box.x).toBeCloseTo(40, 0);
    await expect(page.getByRole('region', { name: '통신 기록' })).toHaveCount(0);
    await page.getByRole('button', { name: '전체 맞춤' }).click();
    for (const button of await canvas.locator('[data-topology-node]').all()) await expect(button).toBeInViewport({ ratio: .99 });
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
    await node.tap();
    const detail = page.getByRole('region', { name: '통신 기록' });
    await expect(detail.getByRole('heading', { name: '장비 상세' })).toBeInViewport();
    await detail.getByRole('button', { name: '통신 기록 닫기' }).tap();
    await expect(node).toBeFocused();
  });
});
