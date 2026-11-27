const fieldDescriptions: Record<string, string> = {
  asset_uid: "이벤트를 관측한 자산의 고유 식별자입니다.",
  source_id: "이벤트를 보낸 개별 에이전트나 센서의 식별자입니다.",
  source_type: "Agent나 Security Router처럼 이벤트가 들어온 수집 경로입니다.",
  event_type: "수집원이 기록한 이벤트 종류입니다. 예를 들어 인증 실패와 DNS 질의를 구분할 수 있습니다.",
  provider: "이벤트를 게시한 시스템 구성 요소나 애플리케이션입니다.",
  channel: "이벤트가 기록된 로그 채널입니다. 예를 들어 Windows의 Security 채널이 있습니다.",
  severity: "수집원이 기록한 로그 등급입니다. 예로 INFO와 WARNING이 있습니다.",
  src_ip: "기록에서 통신을 시작한 쪽의 IP 주소입니다.",
  dst_ip: "기록에서 연결 대상이 된 쪽의 IP 주소입니다.",
  src_port: "통신을 시작한 쪽의 포트 번호입니다.",
  dst_port: "연결 대상 쪽의 포트 번호입니다.",
  protocol: "기록된 통신 프로토콜입니다. 예로 tcp와 udp가 있습니다.",
  actor: "이벤트에 기록된 사용자 또는 서비스 계정입니다.",
  realm: "계정이 속한 도메인이나 인증 영역입니다.",
  account_id: "이름이 같은 계정을 구분하는 대상 계정의 식별자입니다.",
  outcome: "성공이나 실패처럼 기록에 남은 실행 결과입니다.",
  action: "로그인이나 연결 차단처럼 관측된 동작입니다.",
  connection_uid: "수집원이 연결에 부여한 식별자입니다. 같은 수집원의 관련 기록을 연결할 때 쓰세요.",
  community_id: "서로 다른 수집원의 네트워크 흐름을 비교할 수 있는 공통 식별자입니다.",
  domain: "DNS 질의나 연결 기록에 나타난 도메인 이름입니다.",
  registered_domain: "관측된 호스트 이름에서 하위 도메인을 제외한 등록 단위입니다. 예를 들어 www.example.com의 등록 도메인은 example.com입니다.",
  dns_type: "A, AAAA처럼 조회한 DNS 레코드의 종류입니다.",
  dns_code: "NOERROR, NXDOMAIN처럼 DNS 서버가 돌려준 응답 코드입니다.",
  dns_answers: "DNS 응답에 들어 있는 주소 목록입니다. 특정 주소를 찾을 때는 문자열 포함을 사용하세요.",
  dns_ttl: "DNS 응답을 캐시에 보관할 수 있는 시간입니다. 단위는 초입니다.",
  bytes_sent: "이벤트가 보고한 송신 데이터 크기입니다. 단위는 바이트입니다.",
  bytes_received: "이벤트가 보고한 수신 데이터 크기입니다. 단위는 바이트입니다.",
  http_method: "GET, POST처럼 HTTP 요청에 기록된 메서드입니다.",
  http_host: "HTTP 요청의 Host 헤더에 기록된 이름입니다.",
  http_body_bytes: "HTTP 요청 본문의 크기입니다. 단위는 바이트입니다.",
  http_uri: "HTTP 요청에 기록된 경로 또는 URL입니다.",
  tls_fingerprint: "TLS 연결 특성을 요약한 JA3, JA4 등의 지문입니다.",
  certificate_status: "수집원이 보고한 TLS 인증서 검증 상태입니다.",
  connection_state: "수집원이 기록한 네트워크 연결 상태 코드입니다.",
  process_id: "이벤트에 기록된 프로세스 식별자입니다. 수집원에 따라 GUID 또는 PID를 사용합니다.",
  parent_id: "현재 프로세스를 시작한 부모 프로세스의 기록된 식별자입니다.",
  process_guid: "수집원이 프로세스 인스턴스에 부여한 고유 식별자입니다.",
  parent_guid: "현재 프로세스를 시작한 부모 프로세스의 고유 식별자입니다.",
  process_pid: "호스트에서 프로세스에 부여한 번호입니다. 번호는 시간이 지나면 재사용될 수 있습니다.",
  parent_pid: "호스트가 부모 프로세스에 부여한 번호입니다.",
  process_started_at: "수집원이 기록한 프로세스 시작 시각입니다.",
  parent_started_at: "수집원이 기록한 부모 프로세스의 시작 시각입니다.",
  boot_id: "이벤트가 발생한 호스트의 부팅 세션을 구분하는 값입니다.",
  network_namespace: "호스트나 컨테이너에서 해당 통신을 관측한 네트워크 영역입니다.",
  connection_started_at: "수집원이 기록한 네트워크 연결의 시작 시각입니다.",
  process_name: "관측된 프로세스의 실행 파일 이름이나 경로입니다.",
  parent_name: "부모 프로세스의 실행 파일 이름이나 경로입니다.",
  command_line: "실행 시 기록된 명령줄과 인수입니다. 열람 범위는 권한에 따라 달라집니다.",
  file_path: "이벤트가 가리키는 파일이나 디렉터리의 경로입니다.",
  file_hash: "수집원이 기록한 파일 해시입니다. 형식은 해당 이벤트에서 확인하세요.",
  registry_path: "이벤트가 가리키는 Windows 레지스트리 키나 값의 경로입니다.",
  service: "이벤트에 기록된 서비스 이름입니다.",
  session_id: "수집원이 로그인 또는 인증 세션을 구분하는 식별자입니다.",
  event_code: "수집원이 이벤트에 부여한 코드입니다. Windows Event ID가 여기에 해당합니다.",
  share: "이벤트에 기록된 파일 또는 네트워크 공유 이름입니다.",
  access_mask: "이벤트에 기록된 접근 권한 값입니다.",
  target_process: "관측된 동작의 대상이 된 프로세스입니다.",
  message: "수집 로그에 기록된 메시지 내용입니다. 열람 범위는 권한에 따라 달라집니다.",
};

export const operatorHelp: Record<string, string> = {
  eq: "입력한 값과 같은 기록을 찾습니다.",
  neq: "입력한 값과 다른 기록을 찾습니다.",
  contains: "입력한 문자열이 필드 값 어디에든 포함된 기록을 찾습니다.",
  prefix: "필드 값이 입력한 문자열로 시작하는 기록을 찾습니다.",
  in: "목록에 있는 값 중 하나와 일치하는 기록을 찾습니다.",
  not_in: "입력한 목록에 해당 값이 없는 기록을 찾습니다.",
  exists: "선택한 필드에 값이 기록된 이벤트만 찾습니다.",
  cidr: "입력한 CIDR IP 대역에 속하는 주소를 찾습니다.",
  gt: "입력한 수보다 큰 값을 찾습니다.",
  gte: "입력한 수와 같거나 큰 값을 찾습니다.",
  lt: "입력한 수보다 작은 값을 찾습니다.",
  lte: "입력한 수와 같거나 작은 값을 찾습니다.",
};

export function huntFieldHelp(name: string | undefined) {
  return (name && fieldDescriptions[name]) || "이벤트에서 비교하거나 집계할 필드를 선택하세요.";
}

export function huntValueHelp(type: string, operator: string) {
  if (operator === "exists") return "값 있음은 선택한 필드에 값이 기록됐는지만 확인합니다.";
  if (operator === "cidr") return "IP 대역과 접두사 길이를 함께 입력하세요. 예로 192.0.2.0/24가 있습니다.";
  const format = type === "number"
    ? "숫자를 입력하세요. 포트 번호는 443처럼 단위 없이 입력하세요."
    : type === "ip"
      ? operator === "contains" || operator === "prefix"
        ? "주소의 일부를 입력하세요. 예로 192.0.2.가 있습니다."
        : "기록에서 확인한 IPv4 또는 IPv6 주소를 입력하세요. 예로 192.0.2.10이 있습니다."
      : "이벤트 상세에서 확인한 값을 입력하세요.";
  return operator === "in" || operator === "not_in"
    ? `${format} 값은 한 줄에 하나씩 입력하세요.`
    : format;
}
