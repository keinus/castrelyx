import { useEffect, useRef, useState } from 'react';
import { huntApi, huntAccessDenied, type HuntFollowUp, type HuntResource, type PriorityCase } from '../lib/huntApi';
import type { Asset } from '../lib/types';
import { HuntHelp } from './HuntHelp';

type Match = PriorityCase['match'];
type Evidence = Match['evidence'][number];
export type CaseAssets = readonly Pick<Asset, 'assetUid' | 'name'>[];
const dateFormat = new Intl.DateTimeFormat('ko-KR', { dateStyle: 'short', timeStyle: 'medium' });

export function RecordedTime({ value }: { value: string | null | undefined }) {
  if (!value || !Number.isFinite(Date.parse(value))) return <>기록 없음</>;
  return <time dateTime={value}>{dateFormat.format(new Date(value))}</time>;
}

export const detectorLabels: Record<string, string> = {
  IP_PERIODIC: '주기적 IP 통신',
  NEW_DESTINATION_PERIODIC: '신규 외부 목적지 주기 통신',
  ACCOUNT_SEQUENCE: '계정 행위 연속 탐지',
  IOC_OBSERVATION: '위협 지표 관측',
  FIREWALL_ACCESS: '방화벽 차단 후 접근 추적',
};
export const followUpLabels: Record<HuntFollowUp['status'], string> = {
  TRACKING: '후속 관측 중', NO_ADDITIONAL_EVIDENCE: '추가 근거 없음', INSUFFICIENT_DATA: '필수 자료 부족',
  CORROBORATED: '추가 근거 확인', EXPLAINED: '정상 활동으로 설명됨',
};
export function caseReason(match: Match) {
  const periodic = !match.detectionKind || match.detectionKind === 'IP_PERIODIC';
  if (periodic && match.priority === 'P1' && match.assetUid) {
    const agent = match.reasons.find(reason => reason.includes('Agent'));
    if (agent) return agent;
  }
  if (periodic) return match.reasons.find(reason => /간격|반복|주기/.test(reason)) ?? match.reasons[0];
  let verdict: RegExp | undefined;
  if (match.detectionKind === 'ACCOUNT_SEQUENCE' && match.priority !== 'P3')
    verdict = match.priority === 'P1' ? /외부.*(통신|연결)/ : /로그인.*성공|성공.*로그인|로그인했습니다/;
  if (match.detectionKind === 'FIREWALL_ACCESS' && match.priority === 'P2') verdict = /인증된 센서|인증 성공/;
  if (match.detectionKind === 'NEW_DESTINATION_PERIODIC' && match.priority === 'P2') verdict = /경고/;
  return (verdict && match.reasons.find(reason => verdict.test(reason))) || match.reasons[0];
}
const subjectLabels: Record<string, string> = { ip: 'IP 주소', domain: '도메인', sha256: 'SHA-256', account: '계정' };
const relationLabels = { DIRECT: '직접 근거', DERIVED: '파생 기록', CONTEXT: '참고 기록' };

function AssetReference({ uid, name, assets, onOpen }: {
  uid: string; name?: string | null; assets?: CaseAssets; onOpen?: (uid: string) => void;
}) {
  const asset = assets?.find(item => item.assetUid === uid);
  const label = name || asset?.name || uid;
  return <>
    {asset && onOpen
      ? <button className="priority-asset-link" type="button" onClick={() => onOpen(uid)} aria-label={label + ' 자산 상세'}>{label}</button>
      : <span>{label}</span>}
    {label !== uid && <small>{uid}</small>}
  </>;
}

export function CaseFacts({ match, assets, onOpenAsset }: { match: Match; assets?: CaseAssets; onOpenAsset?: (uid: string) => void }) {
  const kind = match.detectionKind || 'IP_PERIODIC';
  const newDestination = kind === 'NEW_DESTINATION_PERIODIC';
  const periodic = kind === 'IP_PERIODIC' || newDestination;
  const account = kind === 'ACCOUNT_SEQUENCE';
  const firewall = kind === 'FIREWALL_ACCESS';
  const attribution = match.attribution ?? 'UNKNOWN';
  const confirmed = attribution === 'CONFIRMED' && Boolean(match.assetUid);
  const legacyUid = !match.detectionKind && !match.attribution ? match.assetUid : null;
  const candidates = Array.from(new Set(match.candidateAssets ?? []));
  const count = match.flowCount.toLocaleString('ko-KR');
  const destination = match.destinationIp || match.subject || '미확인';
  const source = match.sourceIp || '미확인';
  const linkedWarning = newDestination && match.evidence.some(event =>
    event.relation === 'DERIVED' && (event.kind === 'zeek.notice' || event.kind === 'zeek.weird'));
  return <>
    {periodic
      ? <p className="priority-summary">{newDestination
          ? <>라우터가 출발지 {source}에서 신규 외부 목적지 {destination}로 향한 주기적 연결 {count}건을 관측했습니다.{linkedWarning && ' 이 중 한 연결에서 경고도 확인했습니다.'}</>
          : <>목적지 {destination}는 관측 당시의 위협 지표와 일치했습니다. 출발지 {source}에서 이 주소로 향한 연결 {count}건을 관측했습니다.</>}</p>
      : <div className="priority-subject">
          {firewall ? <div><span>접근 경로</span> <strong>{source} → {destination}</strong></div>
            : <div><span>{subjectLabels[(match.subjectType ?? '').toLowerCase()] || (account ? '계정' : '관측 지표')}</span> <strong>{match.subject || '미확인'}</strong></div>}
          <span>{firewall ? '차단 기록' : account ? '관측 이벤트' : '지표 관측'} {count}건</span>
        </div>}
    <dl className="priority-facts">
      <div><dt className="hw-label-with-help">
        영향 조사 대상
        <HuntHelp label="영향 조사 대상">실제로 활동했을 가능성이 있어 확인할 자산입니다. 후보로 표시되면 관측 기록의 매핑 근거부터 확인하세요.</HuntHelp>
      </dt><dd>
        {confirmed && match.assetUid ? <><span className="priority-attribution">확인된 자산</span>
          <AssetReference uid={match.assetUid} name={match.assetName} assets={assets} onOpen={onOpenAsset} /></>
          : <><span className="priority-unverified">{attribution === 'AMBIGUOUS' ? '복수 후보' : attribution === 'CANDIDATE' ? '자산 후보' : legacyUid ? '이전 기록의 연관 자산' : '자산 미식별'}</span>
            {legacyUid && <AssetReference uid={legacyUid} name={match.assetName} assets={assets} onOpen={onOpenAsset} />}
            {candidates.length > 0 && <ul className="priority-candidates">{candidates.map(uid => <li key={uid}>
              <AssetReference uid={uid} assets={assets} onOpen={onOpenAsset} />
            </li>)}</ul>}</>}
      </dd></div>
      <div><dt className="hw-label-with-help">
        {periodic ? '관측 장비' : '관측 수집원'}
        <HuntHelp label={periodic ? '관측 장비' : '관측 수집원'}>로그를 기록한 장비나 수집원입니다. 실제 활동이 발생한 자산은 영향 조사 대상에서 확인하세요.</HuntHelp>
      </dt><dd>{match.observer || '미확인'}</dd></div>
      <div><dt>최초 관측</dt><dd><RecordedTime value={match.firstSeenAt} /></dd></div>
      <div><dt>최근 관측</dt><dd><RecordedTime value={match.lastSeenAt} /></dd></div>
    </dl>
  </>;
}

export function OpenInvestigationButton({ id, label = '조사 시작', onOpen, onRestricted }: {
  id: string; label?: string; onOpen: (item: HuntResource) => void; onRestricted: (message: string) => void;
}) {
  const request = useRef<AbortController | null>(null);
  const [opening, setOpening] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => () => request.current?.abort(), []);
  async function open() {
    if (request.current) return;
    const controller = new AbortController();
    request.current = controller;
    setOpening(true);
    setError('');
    try {
      const link = await huntApi.startPriorityInvestigation(id, controller.signal);
      if (controller.signal.aborted) return;
      if (!link?.id) throw new Error('연결된 조사 ID를 확인할 수 없습니다.');
      const resource = await huntApi.resource('investigation', link.id, controller.signal);
      if (controller.signal.aborted) return;
      if (resource.id !== link.id || resource.kind !== 'investigation' || !resource.body) throw new Error('연결된 조사 기록을 확인할 수 없습니다.');
      onOpen(resource);
    } catch (cause) {
      if (!controller.signal.aborted) {
        const message = cause instanceof Error ? cause.message : '조사를 열지 못했습니다.';
        if (huntAccessDenied(cause)) onRestricted(message);
        else setError(message);
      }
    } finally {
      if (!controller.signal.aborted) { request.current = null; setOpening(false); }
    }
  }
  return <><button type="button" className="cc-primary" disabled={opening} onClick={() => void open()}>{opening ? '조사 여는 중…' : label}</button>
    {error && <p className="priority-error" role="alert">{error}</p>}</>;
}

export function EvidenceTimeline({ evidence }: { evidence: Evidence[] }) {
  const groups = new Map<string, Evidence[]>();
  const chronological = [...evidence].sort((a, b) => Date.parse(a.at) - Date.parse(b.at));
  for (const [index, event] of chronological.entries()) {
    const key = event.originId ? 'origin-' + event.originId : 'record-' + index;
    const group = groups.get(key);
    if (group) group.push(event);
    else groups.set(key, [event]);
  }
  return <>
    <h5 className="hw-label-with-help">
      관측 타임라인
      <HuntHelp label="관측 타임라인">직접 근거는 탐지에 사용한 기록입니다. 파생 기록은 원본에서 만든 기록이고 참고 기록은 주변 맥락을 제공합니다.</HuntHelp>
    </h5>
    {groups.size ? <ol>{Array.from(groups, ([key, records]) => <li key={key}>
      <div role="group" aria-label={records.length > 1 ? '같은 원본의 기록 ' + records.length + '건' : '관측 기록'}>
        {records.length > 1 && <strong>같은 원본의 기록 {records.length}건</strong>}
        {records.map((event, index) => <div className="priority-event" key={JSON.stringify([event.id, event.kind, event.source, index])}>
          <div><span className={'priority-relation ' + (event.relation || '')}>{event.relation ? relationLabels[event.relation] : '관계 미기록'}</span>
            <RecordedTime value={event.at} /> · {event.source} · {event.kind}</div>
          <p>{event.summary}</p>
        </div>)}
        {records[0].originId && <small>원본 ID <code>{records[0].originId}</code></small>}
      </div>
    </li>)}</ol> : <p>표시할 관측 기록이 없습니다.</p>}
  </>;
}
