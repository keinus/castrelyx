import type { PriorityCase } from './huntApi';

type Match = PriorityCase['match'];
type AlertText = {
  title: string;
  actor: string;
  location: string;
  action: string;
  reason: string;
  sensors: string;
};

export function describeHuntAlert(m: Match): AlertText {
  const src = m.sourceIp || '출발지 IP 미기록';
  const dst = m.destinationIp || '목적지 IP 미기록';
  const asset = m.attribution === 'CONFIRMED' && m.assetUid ? m.assetName || m.assetUid : '';
  const observer = m.observer || '이름 미기록';
  const direct = m.evidence.filter(e => e.relation === 'DIRECT');
  const sensorNames = [...new Set([m.observer, ...direct.map(e => e.source)].filter(Boolean))];
  const base = { title: m.title, actor: src, location: dst, sensors: sensorNames.join(', ') || '미기록' };
  switch (m.detectionKind ?? 'IP_PERIODIC') {
    case 'FIREWALL_ACCESS': {
      const login = m.priority === 'P2' && Boolean(asset) && direct.some(e => e.kind === 'auth.login.success');
      const probe = direct.find(e => ['zeek.conn', 'suricata.drop', 'suricata.alert'].includes(e.kind)
        && e.summary.includes('같은 포트 접근'));
      const block = '5분 안에 한 대상의 서로 다른 TCP 포트 10개 이상에 접속을 시도했고 방화벽이 차단했습니다.';
      const sensor = probe ? ' 센서 ' + probe.source + '에서도 같은 포트 10개 이상으로 향한 접근을 확인했습니다.' : '';
      const loginSensor = login && direct.find(e => e.kind === 'auth.login.success');
      return { ...base, sensors: ['방화벽 ' + observer, ...sensorNames.filter(name => name !== m.observer).map(name => '센서 ' + name)].join(' · '),
        action: block + sensor + (loginSensor ? ' 이후 대상 장비에서 로그인이 성공했습니다.' : ''),
        reason: '여러 포트를 짧은 시간에 확인하는 행동은 열려 있는 서비스를 찾는 포트 스캔과 일치합니다.'
          + (loginSensor ? ' ' + loginSensor.source + '의 로그인 기록이 이후 연결의 주소와 포트에 일치했습니다.' : '') };
    }
    case 'ACCOUNT_SEQUENCE': {
      const account = m.subject || '계정 미기록';
      const network = direct.some(e => e.kind === 'process.network');
      const login = direct.some(e => e.kind === 'auth.login.success');
      const privileged = m.priority === 'P1' && Boolean(asset) && network;
      let action = '같은 계정에서 10분 안에 로그인이 5회 이상 실패했습니다.';
      if (login) action += ' 첫 실패 후 30분 안에 로그인이 성공했습니다.';
      if (privileged) action += direct.some(e => e.kind === 'account.privilege.add') && m.title.includes('그룹')
        ? ' 관리자 그룹에 추가된 뒤 새 로그인 세션에서 외부로 통신했습니다.'
        : direct.some(e => e.kind === 'auth.privilege.sudo') ? ' 관리자 권한으로 명령을 실행한 뒤 외부로 통신했습니다.'
          : ' 권한 사용 후 외부로 통신했습니다.';
      return { ...base, actor: account, location: (asset || '대상 자산 미확인') + (m.destinationIp ? ' · 후속 통신 목적지 ' + dst : m.sourceIp ? ' · 로그인 시도 출발지 ' + src : ''),
        action, reason: privileged ? '반복 실패 후 성공한 계정의 권한 사용과 외부 연결이 이어져 계정 도용 가능성을 조사할 대상입니다.'
          : '같은 계정에서 로그인이 집중적으로 실패해 비밀번호 추측이 의심됩니다. 사용자 재시도도 가능한 원인입니다.' };
    }
    case 'IOC_OBSERVATION': {
      const value = m.subject || '지표 값 미기록';
      const actor = m.sourceIp || asset || '활동 주체 미확인';
      const kinds = new Set(direct.map(e => e.kind));
      if (m.subjectType === 'sha256') {
        const records = [kinds.has('process.start') && '실행된 프로그램', kinds.has('file.hash') && '장비에서 확인한 파일',
          (kinds.has('zeek.files') || kinds.has('suricata.fileinfo')) && '네트워크에서 전송된 파일'].filter(Boolean);
        return { ...base, actor, location: asset || m.destinationIp || '대상 장비 미확인',
          action: (records.join(', ') || '관측된 파일') + '에서 SHA-256 해시 ' + value + ' 값을 확인했습니다.',
          reason: '파일의 식별값이 관측 당시 위협 목록의 파일과 일치했습니다.' };
      }
      if (m.subjectType === 'domain') {
        const fields = [[['zeek.dns','suricata.dns','process.dns'], 'DNS 조회'], [['zeek.ssl','suricata.tls'], 'TLS 서버 이름'],
          [['zeek.http','suricata.http'], 'HTTP 요청'] ] as const;
        const observed = fields.filter(([events]) => events.some(e => kinds.has(e))).map(([,name]) => name);
        return { ...base, actor, location: value, action: (observed.join(', ') || '수집 기록') + '에서 해당 도메인을 확인했습니다.',
          reason: '기록에 나온 도메인이 관측 당시 위협 목록에 등록된 이름과 일치했습니다.' };
      }
      return { ...base, actor, location: m.subject || dst, action: '위협 목록에 등록된 IP로 나가는 연결을 관찰했습니다.',
        reason: '통신 목적지 IP가 관측 당시 유효한 위협 지표와 일치했습니다.' };
    }
    case 'NEW_DESTINATION_PERIODIC': {
      const prior = m.evidence.some(e => e.kind === 'activity.explained' && e.relation === 'COUNTEREVIDENCE')
        || m.title === '이전에도 접속한 외부 IP로 주기적 통신';
      const warning = m.evidence.some(e => e.relation === 'DERIVED' && ['zeek.notice', 'zeek.weird'].includes(e.kind));
      return { ...base, action: '같은 외부 서비스로 일정한 간격의 연결이 반복됐습니다.' + (warning ? ' 그중 한 연결에서 센서 경고도 발생했습니다.' : ''),
        reason: prior ? '추가로 확인한 기록에서 이전 접속을 찾았습니다. 신규 목적지 판정을 정정했습니다.'
          : '직전 7일간의 관측 기록에 없던 목적지로 30분 안에 20회 이상 연결했습니다. 외부 서버에 주기적으로 신호를 보내는 패턴입니다.' };
    }
    case 'IP_PERIODIC': {
      const endpoint = asset && direct.find(e => e.kind === 'process.network');
      return { ...base, action: '위협 목록의 외부 IP로 일정한 간격의 연결이 반복됐습니다.'
          + (endpoint ? ' ' + endpoint.source + '의 프로세스 기록에서도 연결을 확인했습니다.' : ''),
        reason: '30분 안에 20회 이상 규칙적으로 연결했고 목적지 IP가 위협 지표와 일치해 명령·제어 서버와의 통신이 의심됩니다.' };
    }
    default:
      return { ...base, action: m.reasons[0] || '관측 행동 미기록', reason: m.reasons.slice(1).join(' ') || '세부 탐지 근거 미기록' };
  }
}
