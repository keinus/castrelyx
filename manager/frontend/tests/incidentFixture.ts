export const incidentId = '6b090328-239d-47df-90e5-aa837d765219';
const at = '2026-11-21T02:41:00Z';
export const incidentFixture = {
  id: incidentId, caseId: 'priority-84', title: '재무 서버의 위협 IP 반복 통신', priority: 'P1', status: 'OPEN',
  assetUid: 'finance-1', assetName: '재무 서버', destinationIp: '203.0.113.40', flowCount: 8,
  firstSeenAt: at, lastSeenAt: at, openedAt: at, acknowledgedBy: null, resolvedBy: null,
  notificationStatus: 'RETRY', notificationAttempts: 1, notifiedAt: null,
};
export const incidentMatch = {
  groupKey: 'g1', title: incidentFixture.title, detectionKind: 'IP_PERIODIC', attribution: 'CONFIRMED',
  sourceIp: '192.0.2.20', observer: '경계 라우터', priority: 'P1', confidence: 'HIGH',
  assetUid: 'finance-1', assetName: '재무 서버', destinationIp: '203.0.113.40', flowCount: 8,
  firstSeenAt: at, lastSeenAt: at, reasons: ['같은 목적지에 반복 연결'], gaps: ['프로세스 기록 확인 필요'],
  evidence: [{ id: 'flow-a', source: 'Router', kind: 'flow', at, summary: '경계 라우터에서 연결 관측', relation: 'DIRECT' }],
};
