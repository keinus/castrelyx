# 위협 헌팅 시험결과 보고서

## 2026-11-22 피드 수신 주기와 운영 경고 복구

21번 운영 Manager에 Flyway V22를 적용했다. 16:42:03.443 KST에 공개 피드를 조회해 16:42:04.101에 지표 14개를 정상 수신했다. HTTPS로 제공되는 콘솔 자산 7개가 릴리스와 일치하고 다른 서비스 5개의 컨테이너는 유지됐다. 운영 Chrome의 **Incidents → 운영 알림 → 공개 피드 장애·복구**에서 피드 경고 0건, 인증 API에서 `WARNING` 규칙 #9 활성 상태를 확인했다. [운영 배포](../output/public-feed-server21-20261122/published.json) · [첫 피드 수신](../output/public-feed-server21-20261122/first-receipt.json) · [운영 콘솔 확인](../output/public-feed-ui-20261122/production-chrome.json)

두 번째 정기 조회는 16:57:03.465 KST에 시작했고 16:57:04.298에 정상 수신했다. 두 조회 시작 사이 간격은 **900.022초**였고 이 구간에는 추가 피드 조회가 없었다. 저장된 지표 14개를 두고 자동 헌팅이 **15회**, 59.999~60.319초 간격으로 실행됐다. 두 번째 수신 직후에도 열린 피드 경고는 0건이었다. [운영 주기 검증](../output/public-feed-server21-20261122/cadence-summary.json)

같은 15분 동안 ClickHouse에 기록된 실시간 대조 15건과 소급 대조 15건은 모두 저장된 IP 14개의 정확한 집합을 사용했다. 총 1,222,371행을 읽었고 일치와 쿼리 오류는 각각 0건이었다. 16:57의 헌팅 종합 상태는 계정의 프로세스 연결 자료 부족, IOC 소급 분석 진행, 신규 목적지의 연결 조회 한도로 부분 분석이었다. 피드 수신과 장애 경고 규칙은 정상이었다. [운영 종합 검증](../output/public-feed-server21-20261122/production-verification.json) · [실제 대조 쿼리 집계](../output/public-feed-server21-20261122/query-evidence.json)

기본값을 사용한 상태 저장 시험에서 한 번도 정상 수신하지 못한 구독은 최초 관측 후 29분 59.999초에 운영 경고 0건, 30분에 `WARNING` 1건이었다. 동시에 실행한 작업자 8개 중 하나만 피드 조회를 맡았고, 같은 소스를 점검해도 경고는 1건이었다. 운영자 확인과 Manager 재시작 뒤에도 같은 경고 ID를 유지했다. 유효한 갱신 응답을 받자 그 행에 복구 시각이 기록됐고, 다음 독립된 장애에서 새 경고가 생겼다. [상태 저장·경계값 시험](../manager/src/test/java/org/castrelyx/manager/hunt/v2/PriorityFeedStateTest.java)

21번의 별도 MariaDB와 루프백 HTTPS 피드에서 최종 배포 파일을 실행했다. 시간을 60배로 단축한 시험에서 연속 503 응답 3회, 운영자 확인, Manager 재시작을 거쳐도 경고는 **#1 한 건**이었다. 304 응답을 받자 #1에 복구 시각이 기록됐다. 다음 장애는 #2로 열렸고, 새 판본의 200 응답으로 #2가 복구됐다. 안정된 수신 간격 두 구간(14.998초, 14.977초)에는 각각 1초 주기의 헌팅이 15회 실행됐다. [21번 격리 장애·복구 검증](../output/feed-outage-qa-20261122/candidate.json)

별도 경계 시험에서는 15분 수신 주기와 30분 장애 임계값을 제품 기본값 그대로 사용했다. 시험 DB의 마지막 정상 수신 시각을 29분 53초 전으로 준비했고 상태 점검 간격만 200ms로 줄였다. 인증된 운영 알림 API에서 경과 **29분 59.956초에 0건**, **30분 0.174초에 경고 #1 한 건**을 확인했다. 시험용 다음 수신을 앞당겨 503을 다시 받은 뒤에도 #1 한 건이었고, 이어서 304를 받자 같은 #1에 복구 시각이 표시됐다. [21번 기본값 경계 시험](../output/feed-outage-qa-20261122/boundary.json)

응답을 보류한 공급처를 사용해 진행 중인 수신 작업과 별개로 상태 점검이 계속되는지 확인했다. 외부 URL을 사용하지 않는 헌팅 작업, 유효한 빈 번들, 잘린 번들, 오래된 판본과 일치하지 않는 304도 시험했다. [수신 작업 독립성 시험](../manager/src/test/java/org/castrelyx/manager/hunt/v2/PriorityFeedWorkerTest.java) · [피드 판본 시험](../manager/src/test/java/org/castrelyx/manager/hunt/v2/PriorityHuntIntelTest.java)

격리 Chrome의 데스크톱·모바일 화면에서 운영 알림 목록이 빈 상태로 시작했다. 다음 자동 조회에서 피드 경고가 표시됐고, 운영자가 확인한 뒤 같은 행과 번호에 ‘자동 복구’와 복구 시각이 표시됐다. [Chrome 동작 검증](../output/public-feed-ui-20261122/isolated-chrome.json) · [복구된 경고 화면](../output/public-feed-ui-20261122/desktop-recovered.png)

Manager 회귀 시험 1,376개와 프런트엔드 시험 165개는 건너뜀 없이 통과했다. Manager의 시나리오 시험 815개는 별도 빌드에서 실행하고, 그 JVM에 로드된 프로젝트 클래스 51개가 최종 빌드와 바이트 단위로 같음을 확인했다. 21번의 MariaDB 백업을 격리 복원해 V22 마이그레이션을 적용했으며, 새·이전 Manager에서 사건함과 헌팅·운영 알림 API를 각각 조회했다. [Manager 회귀 결과](../output/feed-cadence-qa-20261122/full-manager-result.json) · [프런트엔드 회귀 결과](../output/public-feed-ui-20261122/vitest-results.json) · [MariaDB 복원 및 마이그레이션 검증](../output/public-feed-server21-20261122/rehearsed.json)

## 2026-11-22 Castrelyx 당직 수신처

격리된 Manager에서 `castrelyx://inbox`를 당직 수신처로 지정하고, 로그인 세션이 없는 상태로 정기 탐지와 알림 발송을 실행했다. 위협 IP로 반복 통신한 Router 연결 21건에 자산이 확인된 Agent 관측 1건을 더하자 공용 P1 사건과 Castrelyx 수신 기록이 각각 1건 생겼다. 원본 22행을 다시 입력해 총 44행이 되고 다음 자동 처리 시각이 전진한 뒤에도 사건 ID, 알림 수신 시각·본문, 수신 횟수 1회가 유지됐다. P2 대조군의 당직 수신은 0건이었다. [무인 수신과 재입력 통합 시험](../output/unlisted-e2e-20261122/native-green.json)

11월 22일 15:57 KST에 21번 Manager가 수신처 `CASTRELYX`로 기동했다. HTTPS가 제공하는 콘솔 자산 7개가 배포본과 일치했고, 나머지 서비스 5개는 기존 컨테이너로 동작했다. 15:57:33 정기 헌팅에서 신규 목적지 분석은 완료됐고 활성 IOC의 소급 위치는 직전보다 6시간 전진했다. 이 시점의 공용 사건과 내부 수신은 각각 0건이었다. [21번 적용 결과](../output/castrelyx-oncall-server21-20261122/published.json)

운영 Chrome의 **Incidents → 보안 사건**에서 ‘당직 수신처 Castrelyx’와 미확인 0건을 확인했다. 로그인한 세션의 사건함 API도 `notificationConfigured=true`, `notificationChannel=CASTRELYX`를 반환했다. [운영 Chrome 확인](../output/castrelyx-oncall-server21-20261122/authenticated-chrome-verification.json)

16:03 KST에 기존 로그인 Chrome 프로필에서 전용 사건함 탭 하나를 열고 해당 탭의 당직 알림음을 켰다. 버튼의 선택 상태와 ‘이 탭의 당직 알림음 끄기’ 표시를 확인하고 탭을 열어 두었다. [운영 탭 알림음 설정 기록](../output/castrelyx-oncall-ui-20261122/production-sound.json)

격리된 데스크톱·모바일 Chrome에서는 당직 탭이 Hunt를 보는 동안 도착한 P1 배너에서 해당 사건 상세와 미확인 목록으로 이동할 수 있었다. 사용자가 알림음을 켠 뒤 새 수신에 Web Audio 재생 1회가 기록됐다. 사건 확인 후 두 번 더 조회해도 재생 횟수는 1회였다. [Chrome 시험 결과](../output/castrelyx-oncall-ui-20261122/isolated-chrome.json) · [P1 배너 화면](../output/castrelyx-oncall-ui-20261122/desktop-oncall-alert.png)

15:58:47 KST에 공개 피드의 활성 IPv4 14개와 운영 수신 기록 14개가 일치했다. 구독 시작 후 공개 판본은 같았고 조건부 요청은 304였다. 마지막 두 자동 주기의 현재·소급 IP 조회 4건에 모두 14개가 반영됐고 일치와 오류는 각각 0건이었다. 신규 목적지 분석은 완료됐고, 위협 지표의 소급 분석은 약 10일 전까지 진행됐다. 계정 행위는 최근 Agent 프로세스 연결 수집이 부족해 부분 분석 상태였다. [21번 피드와 실제 탐지 상태](../output/stix-scheduler-qa-20261122/server21-final.json)

Manager는 시나리오 시험 815개와 나머지 회귀 시험 540개, 프런트엔드는 161개가 통과했다. Manager는 두 차례에 나눠 확인했다. 첫 전체 실행에서 Agent 소유권 변경 시험의 두 입력이 같은 밀리초가 될 수 있어, 나중에 발생한 입력에 1ms 차이를 명시했다. 최종 실행에서는 해당 시험을 포함한 540개를 다시 검증하고, 앞서 통과한 815개에 사용된 시나리오 구현·시험 클래스 35개의 해시가 동일함을 대조했다. 두 배포에서 변경한 Java 클래스 45개는 운영 JAR의 바이트와 일치했다. [최종 회귀 결과](../output/castrelyx-oncall-server21-20261122/regression.json)

## 2026-11-22 공개 피드 자동 갱신과 신규 목적지 헌팅

21번 Manager가 14:58 KST에 공개 STIX 번들의 IPv4 지표 14개를 처음 수신했다. 공급자 지표 ID와 변경 시각으로 계산한 버전 14개가 모두 Manager의 수신 기록에 대응했다. 14:58과 14:59에 자동 생성된 실시간 ClickHouse 쿼리는 14개 IP를 모두 포함했고 두 실행에서 각각 30,664행과 31,218행을 읽어 일치 0건을 반환했다.

배포 후보 Manager의 정기 수집기에 공급처가 실제로 게시한 10:06과 12:29 KST의 두 판본을 격리 HTTPS로 제공했다. 두 판본 모두 IP 14개였지만 8개가 빠지고 8개가 추가됐다. 200 → 304 → 200 → 304 네 주기의 실시간·소급 쿼리 8건 모두 해당 판본의 IP 집합과 정확히 일치했다. 별도의 통제된 판본으로 동일 ID의 값 변경과 철회도 검증했다. [공개 판본 교체 시험](../output/stix-scheduler-qa-20261122/candidate-public-revisions.json) · [변경·삭제·철회 시험](../output/stix-scheduler-qa-20261122/candidate-scheduler.json)

| 격리 ClickHouse·Manager의 입력 | 검증한 결과 |
| --- | --- |
| 평소 방문한 목적지 또는 별도 연결 UID에서만 발생한 경고 | 신규 목적지 P2 후보 0건 |
| IP 지표 미등록, 처음 보는 목적지로 성립한 주기적 연결 21건, 그중 11번째 연결에서 발생한 Zeek 경고 | P2 후보 1건. 경고의 원본 ID와 해당 연결의 원본 ID가 일치 |
| 같은 69개 원천 행을 재전송하고 다음 자동 처리 완료까지 대기 | 저장 행은 138개, 후보는 같은 ID 1건, 고유 연결 21건. 로그인 세션·공용 사건·당직 알림 수신은 모두 0건 |
| 별도의 알려진 위협 IP와 일치하고 Agent로 자산 귀속까지 확인한 대조군 | 공용 P1 사건 1건, 재전송 후에도 당직 웹훅 수신 1회 |
| 두 공개 판본에 모두 있는 IP 하나의 STIX ID가 교체된 뒤, 같은 Router·Agent 원본 22행을 다시 입력 | 새 지표의 헌팅 진행 시각이 전진했다. 두 STIX ID가 같은 조사 후보의 근거에 남았고 공용 P1 사건 1건, 당직 웹훅 수신 1회, 고유 연결 21건을 유지했다. [공개 판본 교체·P1 재처리 시험](../output/unlisted-e2e-20261122/revision/public-rotation-result.json) |

자동 처리 시험은 실제 타이머와 루프백 웹훅 수신기를 사용했다. 저장된 P2 근거를 Chrome에서 열어 부모 연결과 경고의 Zeek UID·경고 이름을 확인했다. [P2·P1 통합 시험 결과](../output/unlisted-e2e-20261122/green.json) · [격리 시험의 P2 근거 화면](../output/priority-destination-ui-20261122/desktop-integration-evidence.png) · [공개 피드 업데이트 운영 계획](threat-intel-feed-operations.md)

21번에는 Manager만 교체했다. 실행 JAR과 HTTPS로 제공한 콘솔 자산 7개의 해시를 대조했고 나머지 서비스 5개의 컨테이너 ID를 확인했다. 15:19 KST 자동 주기에서 활성 IP 14개의 과거 조회가 이전에 멈춘 위치에서 6시간 전진했다. 조회 대상 수집 상태 집계는 238,323행·54.14 MiB, 해당 지표의 이벤트 조회는 177,082행·53.60 MiB로 완료됐다. 같은 주기의 신규 목적지 분석은 경고가 연결된 조합 5개에서 플로우 19행을 읽고 완료됐다. Chrome의 **Hunt → 우선 조사**에서 신규 목적지 분석 완료와 후보 0건을 확인했다. 위협 지표의 소급 분석과 계정 행위의 프로세스 연결 수집 부족은 별도로 표시됐다.

15:20 KST 주기도 같은 14개 IP를 자동 조회했고 소급 위치는 배포 전보다 총 12시간 전진했다. 신규 목적지 조회는 경고가 연결된 조합 5개에서 18행을 확인했다. 두 주기 모두 단일 조합의 주기성 판정에 필요한 20건에 이르지 않았다. [21번 실제 헌팅 쿼리·사건 수](../output/stix-scheduler-qa-20261122/server21-stix-hunt.json) · [Manager 배포 확인](../output/novel-hunt-server21-20261122/published.json)

15:28 KST에 같은 배포본의 7일 이력 쿼리를 실제 경고 연결 한 쌍으로 별도 읽기 검증했다. 2,661,678행을 33.23초, 최대 76.49 MiB로 대조했고 과거 방문을 확인했다. 이 조합은 신규 목적지 조건을 충족하지 않았다. [7일 이력 단발 검증](../output/stix-scheduler-qa-20261122/server21-seven-day-history.json)

## 2026-11-22 21번 서버 공용 사건함 운영 확인

21번 Manager의 기존 DB 버전은 V11이었다. MariaDB 백업을 네트워크가 격리된 같은 버전의 임시 인스턴스에 복원해 V21 마이그레이션과 Manager 기동을 확인하고 운영 Manager를 교체했다. HTTPS 응답, 실행 JAR와 콘솔 자산의 해시가 릴리스와 일치했다. 다른 서비스의 컨테이너 ID는 유지됐다.

Chrome에서 공용 사건 0건과 당직 알림 미설정을 확인했다. 한국 시각 12:48과 12:49에 자동 분석이 연속 실행됐으며, 계정 행위는 부분 분석, 위협 지표 분석은 설정 필요로 표시됐다. 조직 공유 IOC는 0개였고 외부 피드는 비어 있었다.

같은 날 11:45~12:45에 ClickHouse가 기록한 Router 연결(`zeek.conn`)은 12,953행이었다. Router 자체 `incident.open`은 고유 경고 55건으로, QUIC 헤더 관련 경고 25건과 TLS ClientHello 확장 관련 경고 12건이 포함됐다. 12:45까지 24시간 동안 Agent의 `process.network`는 0건이었다. 이 관측 범위에서는 위협 IP 일치와 자산의 프로세스 연결을 함께 요구하는 공용 P1 판정을 확인할 수 없었다.

## 2026-11-21 공용 P1 사건과 당직 알림

격리한 ClickHouse 24.8.14.39와 MariaDB 11.4.10에서 조직 공유 위협 IP, 시험 자산과 합성 센서 관측을 사용했다. 로그인 세션이 없는 상태로 Manager의 정기 탐지와 정기 발송을 실행하고, 로컬 HTTP 수신기가 실제로 받은 요청과 저장된 사건·발송 기록을 대조했다.

| 입력과 확인 시점 | 공용 사건 | 최초 알림 기록 | HTTP 수신 누계 |
| --- | ---: | ---: | ---: |
| Router에서 같은 위협 IP로 보낸 주기적 연결 21건이 P2로 탐지됨 | 0 | 0 | 0 |
| 당시 자산에 귀속되는 Agent 프로세스 연결 1건을 추가해 P1으로 승격 | 1 | 1건 전송 완료 | 1회 |
| 같은 22건을 모두 다시 넣고 해당 IOC의 다음 처리 완료까지 대기 | 같은 사건 1건 | 같은 기록 1건 | 1회 |

재입력 후 원천 데이터는 44행, 사건에 집계된 고유 연결은 21건이었다. 세 단계 모두 로그인 세션과 선행 운영 경보는 0건이었다. 같은 통합 시험을 H2와 실제 ClickHouse 조합에서도 통과했다. [무인 탐지·재처리 통합 시험](../manager/src/test/java/org/castrelyx/manager/hunt/v2/UnattendedIncidentIntegrationTest.java)

배포용 Manager JAR에서도 같은 입력으로 사건을 만들었다. 설치된 Chrome에서 수신한 웹훅 링크로 접속해 로그인한 뒤 해당 사건의 근거와 전송 시도 1회를 확인했다. 사건함에서 같은 사건을 열어 확인·해결한 후 페이지를 다시 열었을 때 해결 상태와 전송 시도 1회가 유지됐다.

실제 데이터베이스를 연결한 Manager 전체 시험 1,329개가 건너뜀 없이 통과했다. 이 중 21개가 사건 저장·발송·권한과 무인 재처리를 다룬다. 동시 재처리, 발송 요청 저장 실패 시 사건 생성 롤백, 전송 실패 후 같은 키·본문으로 재시도, 해결한 사건의 재처리를 포함한다. 프런트엔드 시험 143개와 설치된 Chrome의 브라우저 회귀 시험 28개도 통과했다.

재실행할 때는 기존 헌팅 시험용 ClickHouse의 주소를 `HUNT_TEST_CLICKHOUSE_URL`에 지정하고 `manager` 디렉터리에서 `.\gradlew.bat test --tests "*UnattendedIncidentIntegrationTest" -PskipFrontend=true`를 실행한다. 기본 사건 저장소는 시험용 H2다. MariaDB로 검증할 때는 `HUNT_TEST_MARIADB_BASE_URL`(데이터베이스 이름을 제외한 JDBC 주소), `HUNT_TEST_MARIADB_USER`, `HUNT_TEST_MARIADB_PASSWORD`도 지정한다. 시험은 임의 이름의 데이터베이스와 루프백 수신기를 생성하고 끝나면 정리한다.

## 2026-11-21 자동 우선 조사 탐지 검증

검증 대상은 Manager가 백그라운드에서 계정·네트워크·위협 지표·자산 이력을 결합해 Hunt의 우선 조사 목록을 만드는 경로다. 입력마다 기대하는 탐지 유형과 유무를 먼저 정하고, 관측 데이터를 넣은 다음 인증된 API에서 나온 사건과 대조했다. 우선순위·영향 자산·연결 수·근거 관계도 별도로 확인했다.

| 입력 환경 | 탐지해야 할 사례를 탐지 | 제외해야 할 사례를 제외 | 오탐 | 미탐 |
| --- | ---: | ---: | ---: | ---: |
| Agent·Router·IOC·운영 경보 혼합 | 21 | 20 | 0 | 0 |
| IOC·경보 없이 계정 행위만 수집 | 5 | 6 | 0 | 0 |
| IOC·경보 없이 정상 활동만 수집 | 0 | 6 | 0 | 0 |
| **합계** | **26** | **32** | **0** | **0** |

58건에는 동일한 대조군을 여러 환경에서 반복한 횟수가 포함된다. 혼합 환경의 목록에는 28개 사건이 표시됐다. 이 중 7개는 시험용 네트워크 기록에서 함께 충족된 단일 IP 관측이며, 위 표는 미리 지정한 탐지 유형과 기대값을 기준으로 집계했다. 운영 트래픽에서의 탐지율·오탐률은 별도 측정 대상이다.

| 확인한 동작 | 관측 결과 |
| --- | --- |
| 경보·IOC 없는 계정 탐지 | Windows 로그인 실패·성공, 특수 권한 또는 관리자 그룹 추가, 세션·프로세스 GUID를 통해 확인한 외부 연결이 조사 후보가 됐다. Linux에서는 실제 sudo 호출자와 root 실행 대상을 연결했다. 실패 4건, 다른 계정·Agent, 권한 단계 누락, 일반 그룹 추가, root로 실행하지 않은 sudo는 계정 연쇄를 만들지 않았다. |
| 관측 시각의 영향 자산 | 당시 소유자와 변경 전 소유자를 구별했다. 동일 통신에 복수 단말이 대응하면 확정 귀속과 P1을 해제했다. 과거 보조 인터페이스 주소만 일치하는 도메인 관측은 자산 후보로 표시했다. |
| 단일·소급 IOC 관측 | 실제 ClickHouse에서 DNS·HTTP·TLS 이름과 구조화된 파일·실행 해시를 읽었다. 기본 실시간 조회 범위 밖의 95분 전 DNS 질의도 새 지표로 소급 검출했다. 만료·비공개 지표와 무관한 값은 조사 대상으로 나오지 않았다. |
| 경보와 원본 근거 | 성립한 Router 연결 24건에 대응하는 Agent 프로세스와 Router의 파생 알림을 보존하면서 연결 수는 24로 유지했다. 수신 측 Agent만 일치하면 P2와 자산 후보로 남았고, 거부·거절된 소켓은 발신 연결 근거에서 제외됐다. CPU 운영 경보가 단독 보안 사건을 만들지 않았다. |
| 상태와 조사 인계 | 정상 입력만 있는 환경은 계정 탐지 완료 0건, IOC가 없는 분석은 설정 필요로 표시했다. 수집 공백·지연·조회 실패에서는 이전 성공과 근거를 보존했다. Chrome에서 타임라인, 약한 연관 후보 이동, SHA-256 사례의 조사 생성·증거 고정을 확인했다. |

검증 환경은 Java 21, Spring Boot 3.5.10, ClickHouse 24.8.14.39다. 혼합 환경은 MariaDB 11.4.10에 Flyway V1~V20을 적용했고, IOC 없는 두 환경은 각각 격리한 H2 2.3.232와 실제 ClickHouse를 사용했다. 검증에 사용한 식별자·계정·데이터는 모두 시험용이다. Chrome 화면은 같은 UI 빌드에서 수신·거절 소켓 대조군을 추가하기 전에 기록했다. [최종 사례별 판정과 기대값](../output/hunt-automation-qa-20261121/matrix.json) · [우선 조사 화면](../output/hunt-automation-qa-20261121/priority-queue.jpg) · [계정 근거 타임라인](../output/hunt-automation-qa-20261121/account-timeline.jpg)

외부 피드 연동은 실제 Manager HTTP 클라이언트와 로컬 HTTPS STIX 서버로 검증했다. 테스트 JVM에만 신뢰 인증서를 설정해 TLS 1.3으로 세 종류의 지표를 받았다. 변경 없음(304), 교체 번들의 철회·삭제, 공급 중단(503) 때 조직 공유 IOC 유지, 수집기 재생성 후 최초 수신 시각 보존을 확인했다. [HTTPS 연동 검증 기록](../output/hunt-automation-qa-20261121/stix-https.json)

Manager 회귀는 실제 ClickHouse에서 실행한 시나리오 815개와 최종 코드에서 실행한 나머지 493개, 총 **1,308개 통과**다. 실패·오류·건너뜀은 0건이다. 마지막 등록 수집원 지연 표시 수정 전 전체 실행도 1,306개가 통과했고, 두 빌드의 시나리오 시험 클래스가 일치하는 것을 대조했다. 최종 탐지·저장·자산·권한 집중 회귀 129개에는 소급 분석 도중 한도를 넘은 새 구간의 재처리, 첫 실시간 조회가 잘린 신규 IOC의 과거 조회, 등록 수집원의 지연·미수집을 나누는 사례가 포함된다. 프런트엔드 테스트 **139개**, TypeScript 및 Vite 배포 빌드도 통과했다. JAR에 들어간 정적 파일 7개와 Flyway 마이그레이션 20개를 소스와 대조했다. [회귀 집계와 JAR SHA-256](../output/hunt-automation-qa-20261121/regression.json)

코드에 포함된 자동 헌팅 회귀는 `manager` 디렉터리에서 `HUNT_TEST_CLICKHOUSE_URL`을 격리된 시험용 ClickHouse 주소로 설정한 뒤 `.\gradlew.bat test --tests "*PriorityHunt*" -PskipFrontend=true`로 실행한다. Manager 전체 회귀에서 Router 및 통합 텔레메트리의 실제 SQL까지 실행하려면 `ROUTER_TEST_CLICKHOUSE_URL`과 `TELEMETRY_TEST_CLICKHOUSE_URL`도 같은 시험 서버로 지정한다.

## 현재 판정

**제품 적합 미입증 · 전체 목표 진행 중.** [시험 계획서](threat-hunting-test-plan.md)의 전체 범위를 시험 대상으로 유지한다. 이전 1차 구현에서 통과한 선택 시험은 참고 기록이며 전체 제품 합격 회차가 아니다.

최신 전체 자동 회귀 **TH-R059**는 Manager 1,200개(시나리오 815건 포함)·Logparser 525개·프런트엔드 106개·Linux Agent 240개·Windows Agent 239개, 합계 **2,310개 통과**다. Windows symlink 권한 시험 1개는 건너뛰었고 7개 단계·프런트엔드/Windows 빌드·Manager JAR 대조가 성공했다. episode 실행·병합 증거를 추가하고, 실제 SQL이 분리된 구간을 하나로 합치던 결함을 수정한 뒤 새 환경에서 전체 시험을 실행했다. 고정 소스 입력은 603개이며 변경 0건을 확인했다. 자동시험 통과는 제품 전체 적합 판정과 구분한다.

**현재 요구사항 심사는 PASS 5개·NOT_RUN 11개·NOT_IMPLEMENTED 13개·BLOCKED 3개, 총 32개이며 제품 판정은 `NOT_VERIFIED`다.** TH-M0-02와 TH-M2-02/03/04/06은 근거를 재대조했다. 이전 TH-R055에서 PASS였던 TH-M2-05는 이번 Chrome 파일 이벤트가 시간 초과되어 현재 회차를 BLOCKED로 기록한다. 이전 실제 파일 수신 증거는 보존하며, 다운로드 시작 안내를 파일 수신 성공으로 대체하지 않는다. [요구사항 심사](../output/hunt-acceptance/TH-R059/requirements.json), [시나리오 심사](../output/hunt-acceptance/TH-R059/m0-scenario-review.json), [예외·episode 부분 심사](../output/hunt-acceptance/TH-R059/m4-exception-review.json)에 근거와 한계를 연결했다. 오탐 피드백·개별 알림 억제/해제를 포함한 원래 M0~M6 전체 범위를 유지한다.

## 회차 기록

| 회차 | 범위 | 결과 | 판정 |
| --- | --- | --- | --- |
| TH-R001 | 실제 ClickHouse의 48개 × 6개 정상화 의미 변형 | 288건 중 18건 실패 | FAIL |
| TH-R001/debug-sql | 실패 원인 추적용 선택 실행 | F05/G03의 RE2 구문 오류와 H03 provider 오탐 재현 | 디버깅 증거, 합격 회차 아님 |
| TH-R002 | 수정 후 환경 초기화부터 48개 × 6개 재실행 | 288건 통과, 건너뜀 0 | 이 부분 범위 PASS, 제품 적합 미입증 |
| TH-R003 | 연관 시각 역전·무관 맥락·동일 이벤트 재사용·밀리초 경계를 추가해 처음부터 실행 | 309건 중 12건 실패 | FAIL |
| TH-R004 | 구현 수정 후 전체 309건 처음부터 재실행 | 309건 통과, 건너뜀 0 | 이 부분 범위 PASS, 제품 적합 미입증 |
| TH-R005 | Manager·Logparser 전체, 모든 ClickHouse 통합, 프런트엔드 전체/빌드, Windows·Linux Agent 전체 자동 시험 | Manager 423·Logparser 525·프런트엔드 41·Linux Agent 240 통과. Windows Agent 239 통과·1 건너뜀. 양쪽 배포 빌드 성공 | 자동 시험 부분 PASS, Windows 권한 시험 BLOCKED, 제품 적합 미입증 |
| TH-R006 | 물리 조회 모델 디버깅용 통합 시험 | 2개 중 1개 실패. 시험의 BASIC_ISO_DATE가 Instant의 UTC offset `Z`까지 출력해 파티션 입력 형식 위반 | FAIL, 전체 합격 회차 아님 |
| TH-R007 | 파티션 시험 입력을 실제 system.parts의 8자리 ID 형식으로 정정 후 통합/권한 단위 시험 | 6개 통과 | 선택 진단 PASS, 전체 합격 회차 아님 |
| TH-R008 | 물리 조회 모델·백필·관리 UI를 포함해 처음부터 전체 자동 회귀. 306개 의미 변형을 JSON/물리 열 각각 실행하고 별도 경계 3개 추가 | Manager 737개 중 1개 실패, 나머지 구성요소 단계 통과. 615개 의미/경계 시험 통과 | FAIL, 백필 상태 불일치와 중복 행을 Chrome에서도 재현 |
| TH-R009 | 백필 상태 조회 순서·mutation ID 집계를 수정하고 환경 준비부터 전체 자동 회귀 및 Chrome 검증 재실행 | Manager 737·Logparser 525·프런트엔드 44·Linux 240 통과. Windows 239 통과·1 건너뜀. Chrome 백필 중복 결함 해소, 조사 화면의 증거 목록 갱신 누락 발견 | 자동 구성요소 PASS, Chrome 조사 흐름 FAIL |
| TH-R010 | 조사 증거 갱신 회귀 시험 보강 중 선택 진단 | exportUrl 시험 mock 누락으로 4개 중 1개 실패. mock 보강 후 4개 통과 | 진단 기록, 전체 합격 회차 아님 |
| TH-R011 | 증거 목록 갱신과 다른 조사에 대한 늦은 응답 차단 후 환경 준비부터 전체 자동 회귀 및 Chrome 조사 흐름 재실행 | Manager 737·Logparser 525·프런트엔드 46·Linux 240 통과. Windows 239 통과·1 건너뜀. 프런트엔드 배포 빌드가 새 시험 코드의 지원하지 않는 exact 옵션 타입 오류로 실패 | FAIL, Chrome 증거 갱신·메모 보존·JSON 다운로드/독립 해시 검증은 부분 통과 |
| TH-R012 | Testing Library 시험 코드의 옵션 형식을 수정하고 환경 준비부터 전체 자동 회귀·배포 빌드 재실행 | Manager 737·Logparser 525·프런트엔드 46·Linux 240 통과. Windows 239 통과·1 권한 건너뜀. 프런트엔드/Windows 빌드 성공 | 자동 구성요소 PASS, 전체 제품 적합 미입증 |
| TH-R013 | 형식 있는 AST 연산자를 실제 ClickHouse의 독립 이벤트 집합과 대조 | 51개 중 4개 실패. 빈 주소가 섞인 IPv4/IPv6 CIDR 조회가 양쪽 조회 모델에서 예외 발생 | FAIL, 선택 진단 |
| TH-R014 | 주소 검증 수정 후 AST 행렬·B04 추가 회귀 | 57개 중 2개 실패. B04 시험이 정의에 없는 445 포트를 사용해 후보가 없었음 | FAIL, 시험 입력 계약 오류 |
| TH-R015 | B04 입력을 정의의 3389로 정정하고 저장 검색 API 회귀 추가 | 63개 중 1개 실패. 새 생성 API 시험이 실제 201 대신 200을 기대했음 | FAIL, 시험 기대 상태 오류 |
| TH-R016 | 생성 상태 기대값 정정 후 저장 검색 API 전수·프런트엔드 선택·Chrome 진단 | API 6개·프런트엔드 16개 통과, 강제 타입 검사 성공. Chrome 중첩 조회 15건→편집 조건 저장/복원 5건, 30일 조회 17건 확인 | 선택 진단 PASS, 전체 회귀 아님 |
| TH-R017 | 복합 조건 편집·저장 검색·CIDR 수정을 포함해 환경 준비부터 전체 자동 회귀·빌드 재실행 | Manager 782·Logparser 525·프런트엔드 57·Linux 240 통과. Windows 239 통과·1 권한 건너뜀. 프런트엔드/Windows 빌드 성공 | 자동 구성요소 PASS, 전체 제품 적합 미입증 |
| TH-R018 | 편집 중인 조건과 마지막 실행 결과의 차이 안내를 추가하고 환경 준비부터 전체 자동 회귀·빌드 재실행 | 자동 구성요소 통과. Chrome에서 100→6노드 검색 복원 후 이전 한도 경고 잔존 재현 | 자동 부분 PASS, Chrome 복원 흐름 FAIL |
| TH-R019 | 잔여 한도 경고의 새 회귀를 수정 전·후에 실행 | 수정 전 4개 중 1개 실패 재현, 경고를 현재 조건에 귀속하도록 수정 후 4개 통과·강제 타입 검사 성공 | 선택 진단, 전체 합격 회차 아님 |
| TH-R020 | 조건 복원 시 경고 초기화 수정 후 환경 준비부터 전체 자동 회귀·빌드·Chrome 흐름 재실행 | Manager 782개 중 1개 실패. E04 입력 INSERT가 ClickHouse 전체 메모리 한도로 거부됨. Logparser 525·프런트엔드 59·Linux 240 통과, Windows 239 통과·1 권한 건너뜀, 양쪽 빌드 성공 | FAIL, 저장소 진단 로그 병합의 자원 부족 확인 |
| TH-R021 | 같은 ClickHouse 이미지·3GB/2CPU의 새 시험 저장소에서 진단 metric_log를 Compact part로 유지하고 환경 준비부터 전체 회귀·빌드 재실행 | Manager 782·Logparser 525·프런트엔드 59·Linux 240 통과. Windows 239 통과·1 권한 건너뜀. 프런트엔드/Windows 빌드 성공. Chrome 복원 5건·100노드 조회 3건, 경고 재발 없음. 저장소 메모리 초과 0건 | 자동 구성요소 PASS, TH-M2-03 PASS, 전체 제품 적합 미입증 |
| TH-R022 | 관계 모델의 의미와 SQL 계약 선택 진단 | 15개 통과. 부모 GUID·PID/부팅/시작 세대·수명·순환·센서·NAT·한도 검증 | 선택 진단 PASS, 전체 회귀 아님 |
| TH-R023 | 관계 분석·3개 필드 집계·원천 근거 API를 추가하고 환경 준비부터 전체 회귀·빌드 | Manager 799·Logparser 525·프런트엔드 66·Linux 240 통과. Windows 239 통과·1 권한 건너뜀. 양쪽 빌드 성공. Chrome 비동기 결과 도착 후 초기 노드 상세 선택 누락 발견 | 자동 구성요소 PASS, Chrome 초기 선택 흐름 FAIL |
| TH-R024 | 비동기 결과 도착 시의 초기 노드 선택을 새 회귀로 수정 전·후 검증 | 수정 전 5개 중 1개 실패 재현. 현재 그래프에서 유효한 선택을 파생하도록 수정 후 5개 통과·강제 타입 검사 성공 | 선택 진단, 전체 합격 회차 아님 |
| TH-R025 | 초기 노드 선택 수정 후 환경 준비부터 전체 회귀·빌드·Chrome 관계 흐름 | Manager 799·Logparser 525·프런트엔드 67·Linux 240 통과. Windows 239 통과·1 권한 건너뜀. 양쪽 빌드 성공. Chrome 초기 선택·첫 페이지 밖 근거·SVG 키보드·16→10건 조합 제외 확인. 390px에서 복합 집계 표가 문서 폭을 752px로 늘리는 결함 발견 | 자동 구성요소 PASS, Chrome 반응형 흐름 FAIL |
| TH-R026 | 복합 집계 표에 키보드 접근 가능한 내부 스크롤을 적용하고 환경 준비부터 전체 회귀·빌드 | 자동 구성요소 전부 통과. Chrome 390×844에서 문서 373=373px·표 내부 343/737px, 모바일 SVG 키보드 선택 확인. 별도 실제 production 클래스 완전성 검사 5개 중 4개 실패 | 자동 부분 PASS, 데이터 완전성 상태 FAIL |
| TH-R027 | 누락 연결 필드·GUID 시작 충돌·시작 전 관측의 새 회귀를 수정 전·후 실행 | 관계 단위 시험 수정 전 11개 중 1개 실패, 수정 후 11개 통과. 별도 완전성/대표 근거 검사 5개 모두 통과. 관계 정의 1.0.1 | 선택 진단, 전체 합격 회차 아님 |
| TH-R028 | 관계 완전성 수정과 2,500개 관측의 관계 한도 검사를 포함해 환경 준비부터 전체 회귀·빌드·API·Chrome 재실행 | Manager 802·Logparser 525·프런트엔드 67·Linux 240 통과. Windows 239 통과·1 권한 건너뜀. 양쪽 빌드 성공. 실제 API/Chrome 품질·근거·모바일 검사 통과. 추가 숫자 조합 제외 검사에서 예상 13/15건 대신 0/14건 반환 | 자동 구성요소 PASS, 숫자 조합 제외 FAIL |
| TH-R029 | SQL NULL의 세 값 논리로 숫자 조합 제외를 수정 전·후 검증 | 수정 전 10개 중 1개 실패. 각 값 비교에 EXISTS를 함께 적용한 뒤 10개 통과·타입 검사 성공. 실제 API의 단일/복합 제외도 예상 13/15건과 일치 | 선택 진단, 전체 합격 회차 아님 |
| TH-R030 | 누락값 조합 보존 수정 후 환경 준비부터 전체 회귀·빌드·API·Chrome 재실행 | Manager 802개 중 1개 실패: VIEWER 요청의 작업을 다른 캐시 앱 context가 처리해 실제 저장소 연결 오류로 종료. 나머지 자동 단계 통과, 프런트엔드 68개. 독립 집계 12가지·숫자 제외·품질·Chrome 동작 통과 | FAIL, 시험 DB 간섭 수정 필요 |
| TH-R031 | 캐시 앱 context의 작업 대기열 간섭 재현·헌팅 시험 DB 분리 | production 작업 실행기 두 개로 공유 DB에서 타 실행기가 처리함을 재현, 분리 후 자기 실행기만 처리. 컨트롤러·규칙 선택 시험 통과 | 선택 진단, 전체 합격 회차 아님 |
| TH-R032 | 시험 context DB 분리 후 환경 준비부터 전체 회귀·빌드·요구사항 증거 심사 재실행 | Manager 802개와 프런트엔드 68개·Agent·빌드 통과. Logparser 525개 중 SNMPv3 재전송 ACK 시험 1개 실패: 정상 ACK에도 200ms 무응답 관측 창 사용 | FAIL, ACK 대기 예산 검토 |
| TH-R033 | SNMP 전체 transport 18개 선택 시험 | 18개 통과. 의도한 큐 포화 무응답만 200ms로 관측하고 정상 ACK는 기존 1500ms 예산 사용. 재시도 0 유지, ACK 종류·요청 ID·중복 이벤트 0건 검사 추가 | 선택 진단, 전체 합격 회차 아님 |
| TH-R034 | SNMP 시험 대기 예산 분리 후 환경 준비부터 전체 자동 회귀 재실행 | Manager 802·Logparser 525·프런트엔드 68·Linux 240·Windows 239 통과, Windows 권한 시험 1개 건너뜀. 배포 빌드·Manager JAR 성공. 실제 집계·숫자 제외·품질·조건 한도·원천 정리 후 고정 사본 API 통과 | 자동 구성요소 PASS, TH-M2-02/03 심사 PASS, 전체 제품 미입증 |
| TH-R035 | 조사 협업·검토 API 초기 선택 진단 | 새 workflow 11개·기존 컨트롤러 8개 통과 | 선택 진단 PASS, 전체 회귀 아님 |
| TH-R036 | 협업 권한·근거 버전·화면 통합 선택 진단 | workflow 12개·컨트롤러 8개·규칙 2개, 프런트엔드 16개와 강제 타입 검사 통과 | 선택 진단 PASS, 전체 회귀 아님 |
| TH-R037 | 협업 구현 후 환경 준비부터 전체 자동 회귀와 실제 MariaDB/API/Chrome 검증 | Manager 814·Logparser 525·프런트엔드 76·Linux 240·Windows 239 통과·1 권한 건너뜀. 별도 관리자 공유→비공개 저장이 200 대신 403으로 실패 | 자동 구성요소 PASS, 추가 기능 검증 FAIL |
| TH-R038 | 관리자 비공개 저장·자기 담당 해제·다른 조사에 늦게 도착한 저장 응답 회귀 | 수정 전 backend 14개 중 2개·프런트엔드 12개 중 3개 실패 재현. 수정 후 backend 22개·프런트엔드 19개와 강제 타입 검사 통과 | 선택 진단, 전체 합격 회차 아님 |
| TH-R039 | 결함 수정 후 새 MariaDB/V8 fixture부터 전체 자동 회귀·API·Chrome 재실행 | Manager 816·Logparser 525·프런트엔드 79·Linux 240·Windows 239 통과·1 권한 건너뜀. 실제 API 102개·Chrome 이후 접근 차단 12경로·배포 빌드·Manager JAR 검증 통과 | TH-M2-02/03/04 심사 PASS, 제품 미입증 |
| TH-R040 | 정확한 증거 문자열·전체 이력·손상·보존 경계·파일 자원 제한 선택 진단 | 시험 준비의 helper 이름/미래 시각 오류를 고친 뒤 기존 구현의 새 의미 시험 7개 실패 재현. 구현 보강 후 backend 45개·프런트엔드 25개·강제 타입 검사 통과 | 선택 진단, 전체 합격 회차 아님 |
| TH-R041 | 증거 보강 후 새 환경부터 전체 자동 회귀·Chrome 다운로드 | Manager 833·Logparser 525·프런트엔드 85·Linux 240·Windows 239, 합계 1,922개 통과·1 건너뜀. Chrome Blob 다운로드 완료 이벤트가 시간 초과해 실제 파일을 입증하지 못함 | 자동 구성요소 PASS, 다운로드 인수 실패 |
| TH-R042 | 버전·CSRF·사용자/역할·만료/재사용 검사와 native HTTP 다운로드 선택 진단 | 미구현 native 경로로 새 시험 13개 중 3개 실패 재현. 서버 임시 파일과 일회 링크로 구현 후 backend 48개·프런트엔드 27개·강제 타입 검사 통과 | 선택 진단, 전체 합격 회차 아님 |
| TH-R043 | native 다운로드 구현 후 새 환경부터 전체 자동 회귀·Chrome | 전체 1,927개 통과·1 건너뜀, 두 빌드 성공. 실제 파일은 다운로드했으나 390px에서 SHA-256 안내가 문서 폭 373→451px로 확장 | 자동 구성요소 PASS, 모바일 기능 검증 FAIL |
| TH-R044 | 내보내기 안내의 줄바꿈·최소 폭 수정 선택 진단 | 390×844에서 문서 373=373px·안내 343=343px와 실제 파일 확인. 프런트엔드 27개·강제 타입 검사 통과 | 선택 진단, 전체 합격 회차 아님 |
| TH-R045 | 수정 후 새 MariaDB/V8·18행 원천 fixture부터 전체 자동 회귀·API·Chrome·보존 재시험 | 전체 1,927개 통과·1 권한 건너뜀. 협업 API 117개·증거 API 115개, 실제 TTL/UTC 보존 경계·Chrome 실제 파일/해시·390px 오류/초안·배포 패키지 검증 통과 | TH-M2-02/03/04/05 심사 PASS, 전체 제품 미입증 |
| TH-R046 | 조회 조건·저장 검색의 역할별 마스킹과 v2 CSRF 전수 선택 진단 | 저장소 비공개 메서드를 직접 검사한 시험 준비 오류 정정 후, 새 의미 시험 16개 중 3개 실패 재현. 수정 후 backend 52개·프런트엔드 29개·강제 타입 검사 통과. 프런트엔드 첫 진단의 버튼 이름 기대값 오류도 보존 | 선택 진단, 전체 합격 회차 아님 |
| TH-R047 | 마스킹 보강 후 새 환경부터 전체 자동 회귀·실제 역할 행렬 | Manager 840·Logparser 525·프런트엔드 88·Linux 240·Windows 239 통과, 프런트엔드 100노드 경고 복원 시험 1개가 5초 제한으로 실패·Windows 1 건너뜀. 별도 실제 API에서 비활성 계정의 기존 세션이 401 대신 200 반환 | FAIL |
| TH-R048 | 비활성 세션 차단과 시험 자원 예산 선택 진단 | 인증 시험 5개 중 새 역할별 3개가 수정 전 실패. enabled 조건 보강 후 기존 조사 시험의 비활성 상태 기대값을 403→401로 정합화해 backend 44개 통과. worker 최대 4개에서 전체 프런트엔드 89개가 같은 5초 제한으로 통과 | 선택 진단, 전체 합격 회차 아님 |
| TH-R049 | 수정 후 고정 클래스·새 MariaDB/V8·18행 원천부터 전체 회귀·API·Chrome·보존 재시험 | 전체 1,936개 통과·1 권한 건너뜀. 협업 101개·증거 110개·권한 498개·보충 27개 검증 통과. Chrome 실제 파일/키보드/마스킹 복원 거부/390px 한도 오류·실제 TTL·제어 UTC 보존 경계·Manager JAR 대조 통과 | TH-M2-02/03/04/05 심사 PASS, TH-M2-06 추가 사례 검토 중, 제품 미입증 |

| TH-R050 | 선택값 생략·인증 헤더 마스킹 선택 진단 | 마스킹 선택 시험 25개(신규 20개) 중 19개 실패 재현. 수정 후 관련 backend 69개 통과. r15 연결 한도 초과와 r17 준비 전 연결 실패, 보충 스크립트의 201 기대값 오류를 별도 보존 | 선택 진단, 전체 합격 회차 아님 |
| TH-R051 | 수정 후 새 환경의 전체 회귀·API·Chrome와 긴 값 추가 검사 | 자동 1956개 통과·1 권한 건너뜀. 4KB 인용 비밀값의 production 마스킹에서 StackOverflowError 발견 | 자동 구성요소 PASS, 추가 기능 검증 FAIL |
| TH-R052 | 긴 인용 값 처리 선택 진단 | 1/4/32/64KB 회귀 4개 중 3개가 수정 전 실패. possessive 반복으로 수정 후 관련 backend 73개·독립 긴 값 probe 4종 통과 | 선택 진단, 전체 합격 회차 아님 |
| TH-R053 | 수정 후 고정 클래스·새 MariaDB/V8·18행 원천부터 전체 회귀·API·Chrome·보존 재시험 | 전체 1,960개 통과·1 권한 건너뜀. 협업 101개·증거 115개·권한 507개·보충 27개·경계 53개 통과. 실제 64KB 값과 역할별 파일·Chrome 생략형 복원 거부/공개 조회·TTL·보존 경계·패키지 대조 통과 | TH-M2-02/03/04/05/06 심사 PASS, 전체 제품 미입증 |
| TH-R054 | 승인 예외 구현 선택 진단 | 초기 요청 API 404와 미승인 철회 요청의 조직 노출을 수정 전 시험에서 재현. 요청·상태·정책·권한·원자적 감사 등 backend 182개와 프런트엔드 선택 36개 통과. 시험 provider 준비 오류도 보존 | 선택 진단, 전체 합격 회차 아님 |
| TH-R055 | 고정 클래스·새 MariaDB/V8·18행 원천부터 승인 예외 포함 전체 회귀·API·Chrome·보존 재시험 | 전체 2,177개 통과·1 권한 건너뜀. 실제 SQL 612+96건·별도 경계 3개, 승인 예외 API 응답/동작 검사 182개, 신규 2개 변경 경로 포함 CSRF 거부 288건 통과. 독립 승인·실시간 만료·OBSERVE·적용 감사·갱신·철회·실제 파일 대조 | TH-M0-02 추가 PASS, 기존 5개 인수 근거 재대조. 시각 캡처 BLOCKED, 전체 제품 미입증 |
| TH-R056 | 연결 episode의 대표 선택·이력 보존·알림 통합 선택 진단 | 기존 publisher가 연결 구간 2개를 남기는 실패 재현. 구현 후 관련 backend 84개·frontend 선택 17개 통과. 생성키·밀리초 fixture·테스트 격리 준비 오류와 수정 기록 보존 | 선택 진단, 전체 합격 회차 아님 |
| TH-R057 | episode 구현 후 새 환경의 전체 자동 회귀와 실제 원천 probe | 자동 2,204개 통과·1 권한 건너뜀. 실제 A01 원천 12행의 분리된 2구간이 upstream SQL에서 후보 1개로 합쳐지는 결함 발견 | 자동 구성요소 PASS, 기능 FAIL |
| TH-R058 | SQL 구간 분리와 정의 2.2.0 선택 진단 | 과거 시각의 A01/D01×JSON/물리 열 4건에서 수정 전 실패 재현. 수정 후 전체 48개 분리 구간 96건·경계 8건, backend 선택 206개·frontend 선택 17개 통과 | 선택 진단, 전체 합격 회차 아님 |
| TH-R059 | 수정 후 새 환경에서 전체 회귀·실제 ACTIVE 발행/병합·Chrome 증거 검증 | 자동 2,310개 통과·1 권한 건너뜀. 실제 탐지/알림 2→1, 실행 증거 3개·병합 이력 1개 및 권한/보존 검사 통과. Chrome 1440/390px 증거 원문·해시 확인 | 자동 구성요소·episode 기능 PASS, 화면 캡처/현재 native 파일 수신 BLOCKED, 제품 미입증 |

회차별 `manifest.json`, 시나리오 입력, 결과 JSONL과 JUnit XML은 `output/hunt-acceptance/<회차>/`에 보존한다. TH-R001~TH-R004의 소스/fixture SHA-256은 각 회차의 manifest에 있다. 시나리오 309건 통과에는 승인 예외 48건이나 원천→실장비 전체 경로가 포함되지 않는다.

## 확인한 실패와 수정

| 결함 | 실패 증거 | 원인과 수정 | 재시험 |
| --- | --- | --- | --- |
| C02 정상 DNS 오탐 | TH-R001 C02/BENIGN이 후보 1개 반환 | 원본 IP만 묶어 서로 다른 등록 도메인의 긴 이름 30개를 합산했다. 등록 도메인별로 묶고 이름을 소문자로 비교 | TH-R004 정상·의심·재전송·도착 역순 통과 |
| C05 배열 누락·카디널리티 | TH-R001 C05 네 변형이 PARTIAL | scalar JSON_VALUE가 실제 답변 배열을 읽지 못했다. 배열·직렬화 배열을 보존하고 실제 A/AAAA IP의 고유 개수를 계산한다. 배열 순서와 동일 IP 반복은 개수를 늘리지 않음 | TH-R004 여섯 변형 통과 |
| F05/G03 경로 실행 오류 | TH-R001/debug-sql의 ClickHouse Code 427 CANNOT_COMPILE_REGEXP | SQL과 정규식의 역슬래시 이스케이프가 겹쳐 실제 경로가 있을 때 RE2 컴파일이 실패했다. 경로 구분자를 정규화한 후 경로 조건을 적용 | TH-R004 여섯 변형 통과 |
| G02 시험 입력 오류 | TH-R001 G02 네 변형이 PARTIAL | fixture가 정상화 별칭 event_code를 원천 event_id로 변환하지 않았다. 실제 원천 계약에 맞게 입력을 수정했다. 기대 결과는 유지 | TH-R002 이후 통과 |
| H03 동일 숫자 코드 오탐 | 수정한 실제 event_id 입력의 TH-R001/debug-sql H03/BENIGN이 후보 1개 반환 | 다른 provider의 104도 감사 삭제로 취급했다. provider/channel 맥락을 검사하고 Agent에서도 같은 분류 오류 수정 | TH-R004 및 Agent provider 회귀 통과 |
| H06 한 파일 반복 오탐 | TH-R001 H06/BENIGN이 후보 1개 반환 | 작업 수를 파일 수로 간주했다. 고유 파일 100개와 고유 rename 파일 20개를 검사 | TH-R004 정상·의심·재전송 통과 |
| 연관 후보 시간 확대 | TH-R003의 연관 시나리오 9개 UNRELATED_CONTEXT 실패 | 조회 전체의 최소/최대 시각을 근거 구간으로 사용했다. 실제 앞·뒤 일치 사건을 엄격한 ASOF 연관으로 연결하고 일치 chain별 시각을 반환 | TH-R004 9개 무관 맥락 사례 통과 |
| 한 사건의 두 단계 재사용 | TH-R003 F02/F03 단일 이벤트 시험 실패 | 동일 이벤트가 실행과 이후 통신 조건을 동시에 만족했다. 엄격히 더 이른 사건만 앞 단계로 사용 | TH-R004 두 회귀 통과 |
| 300.001초 경계 오탐 | TH-R003 밀리초 경계 시험 실패 | 초 단위 버림으로 5분 밖 이벤트를 포함했다. 저장 정밀도에 맞춰 밀리초 창을 계산 | TH-R004 경계 시험 통과 |
| 백필 상태 불일치·중복 행 | TH-R008 완료 건수 0과 상세 is_done=0이 동시에 관측됨. Chrome에서 같은 mutation ID 46개와 React key 경고 재현 | system.mutations가 한 mutation을 열별 행으로 반환했다. ID별 집계·고유 ID 건수로 수정하고 완료 건수를 상세보다 먼저 읽어 완료 직전의 오래된 상세로 polling이 중단되지 않게 함 | TH-R009 통합·Chrome 실제 접수 1개→완료, 새 경고 0건 |
| 고정 증거 목록 갱신 누락 | TH-R009 Chrome에서 증거 고정 성공 후 조사 탭은 0개, 조사를 다시 선택하면 1개 | pin 이후 열려 있는 조사의 증거/감사를 다시 읽지 않았다. 목록만 갱신해 미저장 메모를 보존하고 선택 ID·요청 세대로 이전 조사의 늦은 응답을 차단 | TH-R011 Chrome에서 재선택 없이 2건·미저장 메모 유지 확인, 새 동작 회귀 2개 통과. 전체 빌드는 TH-R012 재실행 |
| 새 시험의 타입 오류 | TH-R011 프런트엔드 배포 빌드 TS2769 6곳 | 브라우저 API의 exact 옵션을 Testing Library의 getByRole에 사용했다. 문자열 name의 기본 정확 일치를 사용하도록 시험 코드 수정 | TH-R012 전체 시험·빌드 대상 |
| CIDR 전체 조회 실패 | TH-R013 IPv4/IPv6 × JSON/물리 열 4개가 ClickHouse Code 6 | 빈 주소를 isIPAddressInRange에 전달했다. 유효 주소 검사와 안전한 함수 입력을 함께 적용하고 기본 경로에서도 잘못된 주소가 후보에 포함되지 않게 했다. B04 내부망 룩업도 2.1.1로 갱신 | TH-R015의 42개 연산 변형·B04 2개 통과. TH-R021 전체 회귀 통과 |
| 저장 검색의 이전 조건·정밀도 | 코드 검토에서 마지막 실행 query를 우선 저장하고 로컬 입력을 분 단위로 잘라 복원함을 확인 | 현재 편집 AST를 저장하고 절대 ISO 시각을 내부에 유지한다. 30일 프리셋은 같은 시계를 사용하고 복원한 페이지 크기도 유지 | 프런트엔드 회귀와 TH-R016 Chrome에서 15건 결과 이후 미실행 편집을 저장해 5건 재현 |
| 이전 조건의 한도 경고 잔존 | TH-R018 Chrome에서 100노드의 추가 차단 후 6노드 저장 검색을 복원해도 한도 경고가 남음. TH-R019 새 회귀에서 재현 | 편집기 상태에 경고 문자열만 저장해 부모가 조건을 교체해도 유지됐다. 경고와 해당 조건을 함께 관리하고 외부 조건 복원 시 표시 전에 초기화한다. 이전 조건을 다시 선택해도 경고를 되살리지 않음 | TH-R019 수정 전 실패·후 통과, TH-R021 전체 회귀·Chrome 복원/재선택 통과 |
| 시험 저장소 진단 로그의 메모리 부족 | TH-R020 E04/ARRIVAL_REVERSED/JSON의 fixture INSERT에 Code 241, 2.88GiB 요청/2.70GiB 한도. system.metric_log의 Wide part 병합에서도 같은 오류 확인 | 기존 오류 로그와 실패 회차를 보존했다. 같은 이미지·3GB/2CPU의 새 시험 서버에서 metric_log의 작은 파트를 Compact 형식으로 유지한다. metric/query/error 로그를 끄거나 fixture를 재시도·건너뛰지 않는다. 운영 배포 설정에는 적용하지 않음 | TH-R021 전체 회귀 통과, 메모리 초과 카운터 0 |
| 비동기 그래프의 초기 선택 누락 | TH-R023 Chrome에서 노드 19개를 표시하지만 상세 inspector는 0개. TH-R024의 로딩→결과 props 전환 시험에서 재현 | 대기 작업에 graph 없이 mount할 때 선택 state를 빈 문자열로 초기화했다. 결과가 나중에 도착해도 초기화 값이 유지됐다. 선택이 현재 노드에 없으면 현재 그래프의 첫 노드를 사용하도록 파생하고 노드 목록·관계·SVG 선택에 동일하게 적용 | TH-R024 수정 전 실패·후 통과. TH-R034 전체 회귀와 동일 production 소스의 TH-R032 Chrome 증거 통과 |
| 모바일 복합 집계 표의 문서 넘침 | TH-R025 Chrome 390×844에서 문서 clientWidth 373px·scrollWidth 752px. 집계 표 737px가 overflow:visible인 section의 직접 자식으로 나타남 | 설치된 프로젝트 Table은 스크롤 wrapper 없이 table만 반환했다. 표를 키보드 접근 가능한 별도 내부 스크롤 영역으로 감쌌다 | TH-R032에서 문서 373=373px·표 343/737px·키보드 스크롤 44.44px. TH-R034 동일 production 소스·전체 회귀 대조 |
| 부족·충돌 데이터의 완전성 과장 | TH-R026 실제 production 클래스 검사에서 연결 필드 없는 process.network, 일부 tuple만 있는 flow, 동일 GUID의 여러 시작, 관측보다 늦은 시작 시각 4개가 complete=true | 알려진 통신 이벤트의 연결 식별 누락과 고립된 노드의 시작·수명 충돌도 품질 사유에 포함한다. 관계 정의 1.0.1로 기록하고 상세의 충돌 표시와 전체 불완전 상태를 일치시킨다 | TH-R027 수정 전·후 보존. TH-R034 전체 회귀와 실제 API의 품질/대표 근거 5개 사례 통과 |
| 숫자 조합 제외 시 다른 누락값도 사라짐 | TH-R028 실제 API에서 dst_port=443 제외는 예상 13건 대신 0건, process.network/qa-linux/443 제외는 15건 대신 14건 | 숫자 누락 비교의 SQL NULL을 NOT으로 감싸도 NULL이어서 WHERE에서 제거됐다. 값이 있는 각 항을 EXISTS AND 동등 비교로 구성해 다른 누락값 조합을 유지한다. 누락값 조합 자체는 NOT EXISTS로 선택한다 | TH-R029 수정 전 실패·후 통과. TH-R034 전체 회귀·실제 API 13/15건, 동일 소스 Chrome 15건과 누락 그룹 유지 확인 |
| 캐시된 시험 앱의 대기열 간섭 | TH-R030 컨트롤러 VIEWER 시험에서 mock 응답 대신 실제 저장소 연결 오류 발생. 공통 H2 DB와 여러 활성 scheduler context를 확인 | 통제된 두 production 실행기의 공유 DB에서 타 실행기 처리를 재현했다. 헌팅 컨트롤러·규칙 시험을 클래스별 H2 DB로 분리한다. 제품은 단일 Manager 인스턴스 전제를 유지한다 | TH-R031 공유/분리 재현과 선택 시험 10개 통과. TH-R032·TH-R034 Manager 전체 802개 통과 |
| SNMP 재전송 ACK 시험의 짧은 대기 예산 | TH-R032 SNMPv3 큐 포화 후 재전송의 getResponse가 200ms 안에 도착하지 않아 null. 첫 ACK·큐 포화 무응답·큐 비우기는 통과 | 정상 ACK에도 큐 포화용 짧은 관측 창을 사용했다. 정상 응답은 기존 1500ms 예산으로 복원하고 의도한 무응답 검사만 200ms로 유지한다. 자동 재시도는 0이며 ACK 종류·요청 ID·중복 이벤트 검사도 추가한다 | TH-R033 transport 18개와 TH-R034 Logparser 전체 525개 통과. 실제 UDP 지연 원인을 별도 추정으로 단정하지 않음 |
| 관리자 비공개 저장의 rollback | TH-R037 실제 MariaDB에서 접근 가능한 공유 조사의 관리자가 비공개 저장 시 403. TH-R038 새 시험 2개 실패 | 허용된 쓰기 뒤 `get`으로 재확인하면서 사라진 읽기 권한이 전체 저장을 rollback했다. 쓰기 결과에 `casePermissions.read=false`를 반환하고 이후 읽기는 거부한다. 자기 담당 해제도 같은 권한 회수 응답을 사용 | TH-R039 전체 회귀·새 DB 실제 API와 Chrome에서 저장 완료·목록 제거·편집창 초기화·후속 12경로 거부 확인 |
| 이전 저장 응답의 다른 조사 초안 덮어쓰기 | TH-R038에서 첫 조사의 저장을 기다리며 두 번째 조사를 편집하면 늦은 첫 응답이 제목·메모를 교체 | 저장 시작 시 선택을 캡처하고 현재 선택이 같은 경우에만 편집창에 반영한다. 접근 회수 결과는 해당 조사만 제거한다 | 수정 전 프런트엔드 3개 실패·수정 후 통과, TH-R039 전체 79개 포함 |
| 비관리자 증거 사본의 시험 해시 기대 오류 | 첫 실제 API fixture에서 마스킹된 snapshot의 계산값을 원본 고정 해시와 비교해 실패 | 원본 `sha256`과 마스킹된 `exportSha256`은 각각 다른 bytes의 해시다. production을 바꾸지 않고 사본 계산값을 사본 해시와 비교하도록 검증을 정정 | 실패 결과 보존 후 별도 새 DB에서 전체 API를 재실행. TH-R039의 102개 검증에 두 해시 계약 포함 |
| 증거 숫자 재직렬화·전체 내보내기 누락·손상 허용·만료 경계 | TH-R040의 새 의미 시험 7개가 수정 전 실패 | 원래 저장한 `snapshotJson`의 UTF-8 bytes를 검증·전달하고 권한 사본 문자열/해시를 별도로 생성한다. 전체 검토/감사를 잠근 동일 버전의 반복 읽기에서 파일로 작성하며, 손상은 거부한다. 조회·정리는 `expires_at <= now`를 만료로 일치시킨다 | TH-R045 backend 13개 export·6개 파일 시험, 실제 23개 검토/200건 초과 감사·TTL·MariaDB 경계 통과 |
| 만료 증거 재고정의 오래된 식별자 재사용 | TH-R040의 재고정/생명주기 진단 | 원래 작업 소유권·이벤트 범위를 다시 검증한 뒤 만료된 동일 근거를 새 ID로 고정하고 조사 버전을 올린다. 유효한 중복 고정은 기존 검증된 사본을 유지한다 | TH-R045 단위·실제 API의 새 ID/버전/해시 대조 통과 |
| 다운로드 준비 성공과 파일 수신 증거 혼동 | TH-R041 Chrome에서 UI 성공 안내 뒤 Blob download 이벤트 20초 시간 초과 | 준비 POST와 버전·CSRF 검증, 사용자/역할에 묶인 15분 일회성 HTTP 링크를 구현했다. UI는 시작을 안내하고 파일 SHA-256을 표시한다. 실제 수신 판정은 Chrome이 반환한 파일의 bytes로 검증한다 | TH-R045 desktop/mobile/VIEWER 실제 파일 길이·전체 해시·정확한 증거 문자열 대조 통과 |
| 390px 다운로드 해시 안내의 가로 넘침 | TH-R043 실제 문서 client 373px/scroll 451px | 안내 텍스트 span과 min-width/overflow-wrap을 적용한다. 고정 해시 문자열도 좁은 폭에서 줄바꿈한다 | TH-R044 선택 확인 뒤 TH-R045 새 환경에서 native 다운로드·한도 오류 모두 문서 373=373px·안내 343=343px |
| 증거 시험 자체의 준비 오류 | TH-R040 helper 메서드 `post` 이름 충돌, UTC 미래 fixture, jsdom Blob/Response·Blob.text·시험 타입 문제. 별도 r4의 오래된 표 전체 복사는 예상 18행 대신 74행 | 테스트 helper를 분명히 구분하고 과거 고정 UTC 시각을 사용했다. 테스트 런타임의 실제 FileReader/문자열 계약으로 바꾸고, 새 원천은 최초 18행 JSONL에서만 준비한다. 제품의 미래 시각·행 수 검증은 유지 | 실패 로그와 r4 실패 manifest 보존. TH-R045 새 r8/r9 환경과 전체 회귀 통과 |
| VIEWER 원문 전체 검색·조회 조건의 민감값 노출 | TH-R046의 새 의미 시험 3개 실패. VIEWER 자유 검색은 raw JSON을 조회했고 typed query 및 공유 저장 검색은 조건의 원래 비밀값을 반환 | VIEWER는 공개 필드 조건을 사용하고 raw 전체 검색을 거부한다. 시작/시나리오/취소 결과와 저장 자료 목록/상세/저장 응답의 조회 메타데이터도 역할별 처리한다. 가려진 조건은 redacted로 표시하고 화면이 재실행을 거부한다 | TH-R049 전체 회귀·실제 역할 행렬과 Chrome의 공개 필드 2건·VIEWER/OPERATOR 복원 거부/초안 유지 통과. 기본값 생략형과 추가 비밀 표현식은 별도 잔여 검토 |
| 비활성 계정의 기존 세션 허용 | 실제 MariaDB의 case-other를 비활성화했는데 v2 session이 200 반환. TH-R048 새 역할별 세션 시험 3개 실패 | 로그인은 enabled를 검사했지만 기존 세션 조회에는 해당 조건이 없었다. 세션과 사용자 JOIN에 enabled=true를 적용해 모든 보호 API의 인증 전에 차단한다 | 인증·헌팅 44개 선택 통과 후 TH-R049 전체 회귀. 실제 기존 세션의 역할 변경·비활성 401과 QA 계정 원상 복구 통과 |
| 전체 프런트엔드의 실행 자원 경합 | TH-R047 100노드 경고 복원 시험이 5초 제한으로 실패, 전체 jsdom 실행 28.89초 | 모든 시험과 5초 제한을 유지하며 검증 runner의 worker를 최대 4개로 제한한다. 기능 판정이나 fixture 크기를 줄이지 않는다 | TH-R048 전체 89개 10.40초 통과. TH-R049 환경 준비부터 모든 자동 단계를 재실행해 통과. 이 결과를 실제 브라우저 렌더링 성능 SLO로 해석하지 않음 |

TH-R021 당시 수정된 시나리오는 2.1.0으로 식별했고 CIDR 회귀를 보강한 B04는 2.1.1이었다. 현재 TH-R059의 48개 정의는 모두 2.2.0이다. 이전 문맥을 새 정의로 조용히 재해석하지 않으며, 규칙 정의 버전이 바뀌면 일시 중지하고 새 관찰 기간을 요구하도록 추가 보강했다. 이 버전 승격 방지는 TH-R021까지 전체 회귀에서 통과했다.

DNS 등록 도메인은 ClickHouse에 내장된 목록을 사용하는 [등록 도메인 함수](https://clickhouse.com/docs/reference/functions/regular-functions/url-functions#cuttofirstsignificantsubdomainrfc)를 사용한다. 연관은 [엄격한 ASOF 비교](https://clickhouse.com/docs/reference/statements/select/join#asof-join-usage)를 밀리초 정수 시각에 적용한다. 온라인 DNS/외부 피드를 조회하는 구현은 아니다.

| 결함 | 실패 증거 | 원인과 수정 | 재시험 |
| --- | --- | --- | --- |
| 연결 episode의 부분 병합 | TH-R056 수정 전 실행에서 2개 root가 남음 | 단일 후보만 찾던 publication을 연결 구간의 고정점 탐색으로 변경. 가장 이른 대표 ID를 유지하고 흡수 후보·알림과 원래 실행/병합 증거를 보존. 감사나 연결 알림의 오류는 같은 transaction 전체 rollback | TH-R059 HuntEpisodes 18개·HuntRules 4개 및 실제 ACTIVE SQL→MariaDB→API 경로 통과 |
| upstream SQL의 분리 구간 합산 | TH-R057 실제 A01 12행: 11분 떨어진 6건 burst 2개를 후보 1개로 반환. TH-R058 A01/D01×두 저장 형식 4개 실패 재현 | qualified window를 엔터티만으로 GROUP BY하지 않고, 앞선 구간의 누적 끝과 밀리초 간격으로 episode를 나눈 뒤 각각 집계. BEACON에도 적용하고 전체 정의를 2.2.0으로 올림 | TH-R059 48개×2저장 형식 분리 데이터 96개·추가 경계 8개·기존 711개, 총 815건 통과 |
| 현재 Chrome의 파일 수신 관측 불가 | TH-R059 다운로드 시작·파일 SHA-256 안내 후 download 이벤트 20초 시간 초과 | 서버 내보내기 API/원문 검증과 Chrome 파일 수신을 별도 판정. 원인을 제품 결함이나 브라우저 문제로 단정하지 않음. 내장 브라우저·내부 다운로드 화면·대체 파일로 우회하지 않음 | 현재 파일 수신 BLOCKED. 이전 R055 수신 파일은 역사적 증거로 유지 |

## 최신 재시험 TH-R059와 episode 증거

- 전체 회귀는 **2026-10-23 12:28:40~12:51:33 KST**에 실행했다. 소스 SHA-256은 `7000A460ACF23496C99A1F79125D85310A8C4007F49967A4241534FBB592D181`이다. [구성요소 집계](../output/hunt-acceptance/TH-R059/component-summary.json), [현재 요구사항 심사](../output/hunt-acceptance/TH-R059/requirement-review-summary.json), [소스·참조 최종 대조](../output/hunt-acceptance/TH-R059/final-source-and-evidence-audit.json)를 연결한다. 원래 32개 요구사항을 유지한다.
- **실패를 보존하고 새 회차로 다시 실행했다.** [R057 기능 실패](../output/hunt-acceptance/TH-R057/functional-verdict.json)는 자동 7단계가 녹색이어도 실제 분리 구간을 잃는 문제를 보여준다. 수정 전 603개 입력이 원래 manifest와 같은 상태였음을 [수정 전 대조](../output/hunt-acceptance/TH-R057/pre-repair-source-audit.json)에 남겼다. 미래 구간을 넣어 API 준비 단계에서 거부된 첫 fixture와, 과거 구간으로 정정해 실제 후보 수 실패를 재현한 [4개 회귀](../output/hunt-acceptance/TH-R058/disjoint-before-past.xml)를 구분한다.
- [시나리오 자료](../output/hunt-acceptance/TH-R059/scenarios/)는 일반 612건·승인 예외 96건·분리된 두 episode 96건·동일 시각/5분 동일/5분+1ms/분리 BEACON 8건·기존 경계 3건, 총 815건이다. 48개 정의 모두 2.2.0이며 오래된 저장 실행 문맥을 새 정의로 실행하지 않는다. 합성 데이터의 의미 검증이며 실제 센서 수집·운영 오탐률 인수는 별도다.
- 새 MariaDB를 V8 fixture에서 **V11까지** 올려 기존 두 조사를 보존했다. r25 Manager 18809와 r26 한도 Manager 18810의 **219개 고정 클래스**를 전체 시험 산출물과 대조했다. [migration](../output/hunt-case-workflow-20261023-r25/migration-after.json), [클래스 대조](../output/hunt-case-workflow-20261023-r25/source-match-full-run.json), [패키지 대조](../output/hunt-acceptance/TH-R059/package-artifacts.json)에 근거가 있다.
- [실제 발행 시험](../output/hunt-case-workflow-20261023-r25/episode-publication-results.json)은 ClickHouse 원천→시나리오 SQL→스케줄러→MariaDB→API 경로를 사용했다. 분리된 2개 root와 활성 알림 2개가 생성되고 연결 원천을 추가한 뒤 대표 1개·활성 알림 1개·MERGED 알림 1개가 됐다. 대표 ID는 유지되고 원래 실행 증거 3개와 병합 전 증거 1개를 해시로 검증했다. 흡수된 알림의 acknowledge/resolve는 409로 거부했다. 58개의 응답·동작 검사가 통과했다. **활성화 자격과 스케줄 간격은 [제어 fixture](../output/hunt-case-workflow-20261023-r25/episode-clock-fixtures.jsonl)를 썼으므로 실제 7일 관찰 또는 활성화 전 정상 10회 인수로 주장하지 않는다.**
- [새 읽기 API 권한](../output/hunt-case-workflow-20261023-r25/episode-access-results.json) 24개 검사에서 detail/occurrences/merges마다 비공개 소유권·다른 ADMIN 거부·공유 읽기를 확인했다. [기존 권한 행렬](../output/hunt-case-workflow-20261023-r25/authorization-results.json) 529개, [권한 보충](../output/hunt-case-workflow-20261023-r25/authorization-supplement.json) 25개, [마스킹 경계](../output/hunt-case-workflow-20261023-r25/masking-boundary-results-v2.json) 52개를 재실행했다. 변경 템플릿 16개·확장 경로 24개·CSRF 거부 288건은 [소스 경로 대조](../output/hunt-acceptance/TH-R059/authorization-route-coverage.json)와 일치한다. 응답/polling 횟수는 그 자체로 인수 기준이 아니다.
- 기존 [조사 협업 API](../output/hunt-case-workflow-20261023-r25/api-results.json) 102개·[증거 API](../output/hunt-case-workflow-20261023-r25/evidence-api-results.json) 115개와 [승인 예외 API](../output/hunt-case-workflow-20261023-r25/approved-exception-results.json) 245개의 응답·동작 검사가 통과했다. 예외의 실제 25초 만료, 23개 실행 감사 페이지와 OBSERVE 실행, 철회 후 새 결과/기존 결과의 구분을 다시 확인했다. 이전 R055의 상세 승인 UI 흐름은 역사적 근거이며 이번에 전부 다시 조작한 것으로 표시하지 않는다.
- [Chrome 검증](../output/hunt-acceptance/TH-R059/ui-detailed-evidence.json)은 Hunt→규칙·운영→실제 병합 episode→원문/해시→VIEWER 재로그인 흐름이다. 1440×900에서는 문서 1423=1423px, 390×844에서는 373=373px로 가로 넘침이 없고 framework overlay·관련 콘솔 오류 0을 확인했다. 원문 문자열과 권한 사본 해시를 실제 API 사본과 대조했다. 저장 검색은 3건→실행 전 편집/저장→8건으로 재현했고 관계 분석은 첫 페이지 1건 밖의 노드와 대표 근거를 표시했다. 실제 UI는 실행 증거 3개·병합 1개를 사용했으며, 20건 이상 페이지 시험은 backend/frontend 회귀 근거다.
- **캡처와 native 수신은 BLOCKED**다. [스크린샷 오류](../output/hunt-case-workflow-20261023-r25/chrome/episode-capture-errors.json)는 Page.captureScreenshot 5초 시간 초과다. [다운로드 기록](../output/hunt-case-workflow-20261023-r25/chrome/native-download-blocker.json)은 시작 안내·해시·초안 유지까지만 증명하며 실제 로컬 파일은 받지 못했다. 따라서 TH-M2-05를 현재 BLOCKED로 두고 R055의 이전 PASS 기록을 유지한다. 현재 화면 캡처나 소유자/모바일/VIEWER 3종 파일 성공을 만들어내지 않는다. QA Operations 요약 upstream 404/502도 전역 앱 건강 판정의 한계로 남긴다.
- [실제 원천 TTL](../output/hunt-case-workflow-20261023-r25/source-ttl-results.json), [제어 UTC 보존 경계](../output/hunt-case-workflow-20261023-r25/retention-results.json), [예외 증거 유지](../output/hunt-case-workflow-20261023-r25/exception-retention-results.json), [episode 실행·병합 증거 유지](../output/hunt-case-workflow-20261023-r25/episode-retention-results.json)가 통과했다. 원래 작업 만료 후 세 역할의 정확한 원문/사본과 해시가 유지된다. episode 이력의 설정 가능한 보존 정책 전체를 구현한 것은 아니며 TH-M1-05는 남아 있다. Manager 중단 시험은 재시도하지 않았다.
- [보존한 Manager JAR](../output/hunt-acceptance/TH-R059/artifacts/castrelyx-manager-0.1.0.jar)은 **89,171,107bytes**, SHA-256 `78F12B18EC55C7C003C34CFE5CC8B3CBBD56A5388DEA99080F214DE0DC7E0ECF`다. HTML/JS/CSS·episode/lineage/규칙/시나리오 클래스·컨트롤러·V11을 패키지 bytes와 대조했다. QA ClickHouse 메모리 한도 오류는 0건이다. 오프라인 설치·백업/복원·rollback 인수를 대신하지 않는다.
- TH-M4-03은 **부분 구현**이다. 승인 예외와 중복 episode/알림 통합·불변 증거는 구현했으며, 오탐 피드백·개별 알림의 기간 지정 억제/해제는 다음 구현 대상으로 유지한다. 현재 요구사항 판정은 이를 NOT_IMPLEMENTED로 표시해 전체 기능 완료와 혼동하지 않는다.

## 이전 재시험 TH-R055와 승인 예외

- 전체 회귀: 2026-10-23 10:36:25~10:50:13 KST. 소스 SHA-256 `48C61D889D709010B753283F9BE05E4209156BEAF551E3610F1B4C090E10B81F`, 입력 596개. [구성요소 결과](../output/hunt-acceptance/TH-R055/component-summary.json), [32개 요구사항 판정](../output/hunt-acceptance/TH-R055/requirement-review-summary.json), [최종 소스·참조 대조](../output/hunt-acceptance/TH-R055/final-source-and-evidence-audit.json)를 보존한다. Manager 1,074·Logparser 525·프런트엔드 99·Linux 240·Windows 239개 통과, Windows 권한 시험 1개 건너뜀이다.
- 새 주 환경 r21은 Manager localhost:18805, r22는 localhost:18806과 16KiB 파일 한도다. 원래 18행과 V8 기존 조사 2개로 준비하고 고정 production 클래스 214개로 실행했다. [V10 전환 사전 검사](../output/hunt-case-workflow-20261023-r21/migration-after.json)는 조사 재개 전에 원래 소유권·본문·버전 7 보존을 확인했다. [실행 클래스·최종 빌드 대조](../output/hunt-case-workflow-20261023-r21/source-match-full-run.json)에 변경 0건을 기록했다.
- [48개 시나리오 데이터셋 심사](../output/hunt-acceptance/TH-R055/m0-scenario-review.json)는 의심·정상·누락·지연·재전송·도착 역순과 연관 경계의 실제 ClickHouse SQL 612건에 승인 작업 96건(JSON/물리 열 각각 48개)을 추가한다. 승인 작업은 실제 H2 요청·다른 관리자 승인·원자적 적용 감사·철회와 정확한 원문 해시를 사용한다. 승인 전/범위 불일치/만료/철회 이후와 과거 실행 문맥 보존을 검사했다. 입력·기대·결과는 [원본 시나리오 자료](../output/hunt-acceptance/TH-R055/scenarios/)에 있다. 실센서 수집과 운영 오탐률의 인수는 별도다.
- [승인 예외 API 시험](../output/hunt-case-workflow-20261023-r21/approved-exception-results.json)은 실제 소유 작업에서 요청하고 다른 ADMIN이 검토하도록 한다. 미승인 요청/갱신/취소의 비공개, 자기 승인 차단, 정확한 후보 인덱스, 다른 원천의 동일 엔터티 유지, 실제 25초 만료 후 후보 재등장, 23회 수동 실행과 실제 OBSERVE 실행, 적용 이력 페이지 이동, 철회 이후 새 결과와 과거 결과의 분리를 검증했다. 182개에는 조회 polling 응답 검사도 포함하며, 횟수 자체를 기능 범위로 간주하지 않는다. [조회 만료 후 근거 보존](../output/hunt-case-workflow-20261023-r21/exception-retention-results.json)은 세 역할의 정확한 원문·해시·검토 이력이 유지되는 것을 확인했다. 적용 감사는 기존 365일 감사 보존을 따른다.
- [현재 경로/CSRF 대조](../output/hunt-acceptance/TH-R055/authorization-route-coverage.json)는 변경/읽기 POST 템플릿 16개·확장 경로 24개에 역할 3종×잘못된 토큰 4종의 288건 거부를 확인했다. [권한 API](../output/hunt-case-workflow-20261023-r21/authorization-results.json) 529개·역할/비활성 보충 27개·마스킹 경계 53개가 통과했다. 새 예외의 근거 원문에도 역할 사본과 해시를 적용한다. 현재 v2와 명시한 보호 필드·패턴의 인수이며 전체 저장소 보안 인증은 아니다.
- [Chrome 기능 시험](../output/hunt-acceptance/TH-R055/ui-detailed-evidence.json)은 1440×900에서 요청→독립 승인→후보 1→0→별도 갱신을, 실제 390×844에서 철회→새 후보 1개·적용 이력 20→24개·VIEWER 비공개/읽기 전용을 검증했다. 기존 복합 조건도 3건을 복원하고 실행 전 조건을 수정·저장한 뒤 8건으로 복원했다. [범위와 저장 시각 대조](../output/hunt-case-workflow-20261023-r21/scope-and-saved-results.json)는 원래 from/to와 필드 설정 보존·다른 작업의 근거 거부를 확인한다. 원래 상세 협업/관계 UI 인수 근거의 재사용 범위는 각 심사표에 명시했다.
- [실제 Chrome 다운로드](../output/hunt-case-workflow-20261023-r21/chrome/owner-native-download-result.json)는 소유자 데스크톱·390px 소유자·VIEWER 모두 검토 23개·근거 1개·감사 200개 초과를 포함한다. 파일과 snapshot 문자열의 독립 해시가 일치하고 미저장 메모/읽기 전용 상태가 유지됐다. [16KiB 초과 UI](../output/hunt-case-workflow-20261023-r22/chrome/export-limit-result.json)는 오류를 표시하며 미저장 메모와 문서 폭 373=373px를 보존한다. 실제 30일 source TTL과 제어 UTC의 365일 읽기/정리 경계도 새 환경에서 재시험했다.
- 스크린샷은 기존/새 Chrome 탭·크기 해제 후에도 캡처가 시간 초과됐다. DOM의 의미 있는 화면, 콘솔 오류 0, 모바일 넘침 없음과 기능 조작은 별도 증거다. **스크린샷 기반 시각·전체 접근성 인수는 계속 BLOCKED**다. QA Operations 요약 upstream 404/502도 한계로 남긴다. [준비/캡처 기록](../output/hunt-acceptance/TH-R055/review-preparation-notes.json)에 브라우저 편집 자료를 만들기 전에 검사기를 호출한 순서 오류와 동일 검사기의 후속 통과를 포함했다.
- [검증한 Manager JAR](../output/hunt-acceptance/TH-R055/artifacts/castrelyx-manager-0.1.0.jar)은 89,154,624bytes·SHA-256 `94180DF9FAE65BD1C3C8D45780B267F3717502B04601C757A8370BCC03F03F09`다. [패키지 대조](../output/hunt-acceptance/TH-R055/package-artifacts.json)는 HTML/JS/CSS, 승인 예외/정책/원자적 완료 클래스·컨트롤러·V10 SQL을 포함한다. 저장소 메모리 한도 오류는 0건이다. OS 임시 파일 검사는 전용 64MiB helper JVM만 사용했고 Manager 중단을 재시도하지 않았다. 설치·복구·rollback이나 7일 규칙 운영의 인수는 아니다.
- **TH-M4-03은 부분 구현**이다. 승인 예외의 요청/독립 검토/갱신/철회와 후보 억제는 제공하지만, 오탐 피드백·개별 알림 억제/해제·완전한 episode 병합은 남아 있다. [부분 구현 심사](../output/hunt-acceptance/TH-R055/m4-exception-review.json)에 미완료 범위를 명시했고 원래 전체 M0~M6 요구사항을 유지한다.

## 이전 재시험 TH-R053와 권한 인수

- 전체 회귀: 2026-10-23T09:00:12.1691067+09:00 ~ 2026-10-23T09:16:20.3146674+09:00. 소스 SHA-256 `F986F2CF85D8AA1F6180D990B1E27CA80EEAA0B2CA3A5BC530F614F09080177D`, 입력 585개. [구성요소 결과](../output/hunt-acceptance/TH-R053/component-summary.json), [요구사항 심사](../output/hunt-acceptance/TH-R053/requirement-review-summary.json), [소스·참조 대조](../output/hunt-acceptance/TH-R053/final-source-and-evidence-audit.json)를 보존한다. 자동 시험 통과를 전체 제품 합격으로 해석하지 않는다.
- 새 주 환경 r18은 Manager localhost:18802·MariaDB `hunt_case_bfe4b68fbb7c4c5096e945e39d8ba07e`·ClickHouse `hunt_ui_export_b50208ed427b46898c0f152d6d9ba409`다. r19는 별도 DB와 16KiB 파일 한도를 사용한다. 두 환경 모두 원래 18행과 V8 기존 조사 2개부터 준비하고 196개 고정 클래스로 실행했다. 전체 빌드와 실행 클래스·소스 해시를 대조했다. 마이그레이션 사전 상태 검사기를 재개 시험 뒤에 호출한 준비 오류는 보존하고, 별도 새 r20 V8 데이터베이스에서 원래 소유권·본문·버전 7 보존과 V9 전환을 직접 검증했다. r18의 API는 별도로 원본 버전/본문 확인 후 버전 8 재개를 검증한다. [준비 오류 기록](../output/hunt-acceptance/TH-R053/review-preparation-errors.json)과 [별도 물리 전환 검사](../output/hunt-case-workflow-20261023-r20/migration-after.json)에 범위를 구분했다. 앞선 로컬 QA DB 연결 수 151 한도 초과는 실패 로그를 보존한 뒤 시험 컨테이너만 256으로 조정했다. 운영 배포 설정은 바꾸지 않았다.
- 수정 전 [선택값·헤더 실패 19건](../output/hunt-acceptance/TH-R050/redaction-before.xml)과 [긴 값 실패 3건](../output/hunt-acceptance/TH-R052/long-before.xml)을 보존했다. [TH-R051 추가 기능 판정](../output/hunt-acceptance/TH-R051/functional-verdict.json)은 녹색 자동 시험과 긴 값 처리 실패를 구분한다. 최종 소스는 선택값 생략/null에서도 가려진 조건을 표시하고 Bearer/Basic·인용 키/값·이스케이프를 마스킹한다. 반복을 되돌리지 않는 정규식으로 수정한 후 1/4/32/64KB 회귀 4종과 실제 64KB 이상 ClickHouse 이벤트를 재시험했다.
- [권한·CSRF·마스킹 심사](../output/hunt-acceptance/TH-R053/m2-authorization-review.json)는 현재 v2의 14개 변경/읽기 POST 템플릿·22개 확장 경로, 3개 역할×4개 잘못된 토큰 유형의 264건 거부를 소스와 대조했다. 권한 API 507개·보충 27개·[경계 검증 53개](../output/hunt-case-workflow-20261023-r18/masking-boundary-results-v2.json)가 통과했다. 개인 자료/작업 소유·비인증·현재 역할/비활성 세션·저장 조건·원문 제외와 역할별 정확한 증거/legacy/native 파일을 포함한다. polling 횟수 자체는 합격 기준이 아니다. QA finding fixture는 규칙의 실제 탐지 실행 증거가 아니며, 마스킹은 문서에 명시한 필드와 알려진 패턴 범위다.
- Chrome에서 OPERATOR와 VIEWER 각각 생략/null 조합·자유 검색어 5종의 복원 거부를 확인했다. OPERATOR의 미저장 검색 초안은 유지하고 VIEWER는 원문 전체 검색 비활성·공개 필드 안내를 제공했다. 최소 공개 조건은 390×844에서 2건으로 정상 실행했다. 중첩 검색 3→8건·미실행 편집 저장, 관계 16건/19노드/9관계와 첫 페이지 밖 원천도 다시 확인했다. 로딩 중 첫 DOM 관측은 별도 보존하고 완료된 원천 상세로 대조했다.
- Chrome 실제 소유자 파일 78,827bytes·SHA-256 `c6521ab833d1b83fe0eb42111a178e9d73a5214d4ab3b7f2fd60a87a74954c5e`, 모바일 키보드 파일 78,992bytes·`707016451be222d76fa2c465c7a37e3ebbc8d66663fb79d7802f47dca4d75938`, VIEWER 파일 79,155bytes·`4332b333dc483248a28ec3cc2f58ef8b1f8b8dd0dbef3809f7d93f874ee53cab`다. 모두 버전 49·증거 1개·검토 23개·감사 200개 이상과 정확한 문자열 해시를 확인했다. 390px에서 문서 373=373px·안내 343=343px, 초안 보존과 한도 오류도 재검증했다. [현재 부분 PNG](../output/hunt-case-workflow-20261023-r18/chrome/final-desktop.png)는 우측/하단 검정 여백이 있어 전체 시각 품질 합격으로 사용하지 않는다. 최종 화면의 overlay와 수집된 콘솔 경고/오류는 0개지만, QA Operations의 기존 upstream 404/502 안내는 환경 한계로 남는다. 전체 시각 품질·접근성 합격은 별도 요구사항으로 유지한다.
- 실제 변경하지 않은 30일 TTL 후 원천 0행·다른 20행 불변과 고정 사본/파일 유지를 확인했다. 실제 MariaDB의 제어 UTC 시험에서 작업 정리 후 사본 유지, 365일 직전/동일/직후 2→1→0의 조회/물리 정리·감사 경계, 검토 23개 불변을 확인했다. 자동 merge/scheduler 지연과 운영 부하·보존 설정을 입증한 것은 아니다. 별도 작은 helper JVM의 종료 시 임시 파일 정리도 통과했으며 Manager를 중단하지 않았다.
- [검증한 Manager JAR](../output/hunt-acceptance/TH-R053/artifacts/castrelyx-manager-0.1.0.jar)은 89,111,921bytes·SHA-256 `CB3B4F002A167D795BE81AF70CBE0F1B731385C4DD083397B3A7C9DA1BBA5549`다. [패키지 대조](../output/hunt-acceptance/TH-R053/package-artifacts.json)는 HTML/JS/CSS와 현재 인증·권한·내보내기·보존·협업 클래스·V9 SQL을 포함한다. 설치·복원·rollback 합격을 의미하지 않는다. 이전 실패 회차와 전체 M0~M6 범위를 유지한다.

## 이전 재시험 TH-R049와 권한 검증 진척

- 전체 회귀는 2026-10-23 07:57:44~08:09:51 KST, 소스 SHA-256 `C7F9DB174DDFC2F84A0F16FDE50CB93F5C0755E2B752A48CE8126A64BF2D8411`, 입력 585개다. [구성요소 결과](../output/hunt-acceptance/TH-R049/component-summary.json), [요구사항 심사](../output/hunt-acceptance/TH-R049/requirement-review-summary.json), [소스·참조 대조](../output/hunt-acceptance/TH-R049/final-source-and-evidence-audit.json)를 보존한다. 모든 단계가 통과해도 전체 제품 판정은 `NOT_VERIFIED`다.
- 새 주 환경 r13은 Manager localhost:18797·MariaDB `hunt_case_52d09f807baf4094a81f1624fdde5858`·ClickHouse `hunt_ui_export_d4b2d9349a12439eb3d863108284f5dc`다. r14는 별도 DB와 16KiB 내보내기 한도를 사용한다. 각 환경을 원래 18행과 V8 기존 조사 2개부터 준비했다. QA 서버는 클래스/리소스 고정 복사본으로 실행했고, [196개 클래스가 최종 빌드와 일치](../output/hunt-case-workflow-20261023-r13/class-snapshot-match-full-build.json)한다.
- 앞선 r10은 전체 재컴파일과 겹쳐 시작한 앱이 원래 SecurityConfig 대신 기본 Basic 인증을 적용했다. DB의 시험 암호는 정상이었다. 동시 클래스 스캔을 원인으로 보는 것은 현재의 설명이며 운영 결함으로 확정하지 않았다. r11은 helper에 QA 폴더 환경값을 전달하지 않아 다른 fixture DB에서 대상 조사를 찾지 못했다. 이름·범위 검증이 쓰기 전에 거부했으며 실패 자료를 유지한다. 고정 클래스와 자기 폴더를 명시한 helper를 사용해 r13/r14에서 환경 준비부터 다시 시작했다.
- 현재 v2 변경/읽기 POST의 [14개 URL 템플릿·22개 확장 경로](../output/hunt-acceptance/TH-R049/authorization-route-coverage.json)를 소스와 대조했다. ADMIN/OPERATOR/VIEWER의 누락·잘못된·다른 사용자·같은 사용자의 다른 세션 토큰 264건이 모두 403이다. [실제 권한 API 498개](../output/hunt-case-workflow-20261023-r13/authorization-results.json)는 비인증 읽기/쓰기, 개인 자료·작업 소유, 그룹/상세/페이지/취소/시나리오, 관리 전용 쓰기와 저장 조건 마스킹을 포함한다. 조회 polling 수가 달라지므로 요청 수 자체를 합격 기준으로 사용하지 않는다.
- [권한 보충 27개](../output/hunt-case-workflow-20261023-r13/authorization-supplement.json)는 표기된 shared/private finding fixture와 runtime의 가시성, 실제 ADMIN 열 설치/백필, 기존 세션의 역할 변경·비활성 401, QA 계정 복구를 확인했다. 저장 finding fixture는 실제 규칙 탐지/알림 실행의 증거가 아니다. 현재 권한 경로는 통과했지만, 선택적 기본 필드를 생략한 저장 조건의 가려짐 표시/복원 거부와 추가 다중 단어 authorization 표현식 사례를 더 검증해야 하므로 TH-M2-06은 `NOT_RUN`을 유지한다.
- 협업 API 101개·증거 API 110개, 23회의 실제 검토, 현재 12개 집계 모드·숫자 제외 13/15건·조건 한도·범위 밖 원천 거부를 재실행했다. Chrome에서도 공개 저장 조건 복원 3→8건과 미실행 편집 저장, 16이벤트/19노드/9관계와 첫 페이지 밖 근거를 확인했다. VIEWER의 raw 검색은 비활성 상태와 안내를 제공하면서 공개 필드 조회 2건을 유지했다. VIEWER와 OPERATOR는 가려진 공유 저장 검색을 재실행하지 않으며 현재 초안을 보존했다.
- 현재 고정 원본 문자열 해시는 `f5d1537a12411a4b98566a85684965296b50bedc2f6206eee2698789a68a3435`다. Chrome 실제 VIEWER 파일은 78,819bytes·감사 264개·해시 `9d662445d853f4fc7b5da543ad6963c54aa3f2192f7581707e05996e3313ad16`, 소유자 desktop 파일은 78,993bytes·감사 265개·해시 `03239f58b4c3d9c909203fda0aafab1dace38dea90bb11ac95361099071a3555`, 모바일 키보드 파일은 79,161bytes·감사 266개·해시 `662fde082284fb5552b30fc21299b885230919e1549e3fe7829c68a92855eff2`다. 모두 검토 23개·유효 증거 1개·동일 버전 49를 담고, 표시된 전체 파일 해시와 정확한 증거 문자열 해시가 일치했다. 미저장 조사 메모도 보존했다.
- 현재 Chrome의 1440×900은 문서 1423=1423px, 390×844는 373=373px이며 피드백 343=343px다. 새 r14에서도 큰 파일의 준비가 409로 거부되고 [오류·초안·화면 폭](../output/hunt-case-workflow-20261023-r14/chrome/export-limit-result.json)을 유지했다. VIEWER 입력 안내와 마스킹 복원 거부도 모바일에서 확인했다. [최종 페이지](../output/hunt-case-workflow-20261023-r13/chrome/final-page-health.json)의 오류 overlay와 수집한 콘솔 경고/오류는 0개다. 이번에는 [부분 PNG](../output/hunt-case-workflow-20261023-r13/chrome/final-desktop.png)를 받았지만 캡처 프레임 우측/하단의 검정 여백이 있어 전체 시각 품질 합격으로 사용하지 않았다. 이전 회차의 모든 캡처가 시간 초과였다는 기록과 구분한다. 내장 브라우저는 사용하지 않았다.
- 실제 30일 TTL 후 원천은 0행이고, 별도 권한 fixture 2행을 포함한 다른 20행은 유지됐다. 고정 사본 해시 `b37e2d1f81fb181d70f595ac73f8c56a799ce2a750fb95af4e3a9ce3cf68c97c`와 내보내기는 불변이다. [실제 TTL 결과](../output/hunt-case-workflow-20261023-r13/source-ttl-results.json)는 변경하지 않은 TTL과 강제 merge의 범위다. [제어 UTC 보존 시험](../output/hunt-case-workflow-20261023-r13/retention-results.json)도 실제 MariaDB에서 다시 실행해 작업 정리 후 사본 유지, 365일 직전/동일/직후 2→1→0의 조회/정리·검토 23개 불변을 확인했다. 자동 merge/scheduler 지연과 운영 보존 설정·부하 적합성은 별도 범위다.
- [검증한 Manager JAR](../output/hunt-acceptance/TH-R049/artifacts/castrelyx-manager-0.1.0.jar)은 89,111,646bytes·SHA-256 `BD737EAB4692B005B4635504644429FD893906D3174F37EBB06A494DE31F10FE`다. [패키지 대조](../output/hunt-acceptance/TH-R049/package-artifacts.json)는 현재 HTML/JS/CSS, 인증/권한·내보내기·보존·협업 클래스와 V9 SQL을 포함한다. 설치·복원·rollback 합격을 의미하지 않는다. 모든 M0~M6 요구사항과 실패 회차는 유지한다.

## 이전 증거·내보내기·보존 인수 시험 TH-R045

- 기준 소스는 `4A06D41AD62D1EEAE9D220F3301E3D57D5134BF94FF98F599DF64C9A36AAA15D`, 입력 585개다. 전체 자동 회귀는 2026-10-23 06:57:45~07:08:11 KST에 실행했다. [구성요소 결과](../output/hunt-acceptance/TH-R045/component-summary.json), [115개 증거 참조와 최종 소스 대조](../output/hunt-acceptance/TH-R045/final-source-and-evidence-audit.json), [요구사항 심사 결과](../output/hunt-acceptance/TH-R045/requirement-review-summary.json)를 보존한다. 참조는 파일 또는 디렉터리 내용 해시까지 확인했고 입력 소스 변경은 0건이다.
- 새 환경 r8은 MariaDB `hunt_case_184d39ea0214439f83f6c411cce91121`·Manager localhost:18792, ClickHouse `hunt_ui_export_9536c61fa1f5436a9714124bc57ad542`를 사용한다. 최초 18행 원천 JSONL만 복사한 독립 환경이고 V8의 이전 조사 2개를 V9로 이행했다. 협업 API 117개·증거 API 115개는 모두 통과했다. 조회 polling 수에 따라 요청 개수는 달라질 수 있으며, 합격은 개수만으로 판단하지 않는다. [전체 API](../output/hunt-case-workflow-20261023-r8/api-results.json), [증거 API](../output/hunt-case-workflow-20261023-r8/evidence-api-results.json), [다른 사용자 작업·실재하지만 범위 밖인 원천·저장 조건 대조](../output/hunt-case-workflow-20261023-r8/scope-and-saved-results.json)에 정확한 상태와 의미 검증을 기록했다.
- 실제 독립 검토 23회와 감사 fixture 207건을 만들었다. ADMIN·OPERATOR·VIEWER 내보내기는 화면의 검토 20건·감사 200건 한도를 넘는 전체 이력과 유효 증거를 담는다. 고정 원본 문자열 해시는 `c036f6e7c90ce54410e520562c9725f611ef8cc9e27dbca8c0a2a8c58b3678bc`다. 원본의 `9007199254740993`·`1.0`·한글/유니코드를 재직렬화해서 검증하지 않고 저장한 정확한 UTF-8 문자열을 사용한다. 권한 사본은 원문을 제거한 정확한 `snapshotJson`과 별도 `exportSha256`으로 검증했다. 손상된 근거·검토는 읽기/내보내기/승인 전에 거부한다.
- 서버는 기본 256MiB 파일 한도·동시 준비 2개·60초 준비 예산을 적용해 임시 파일을 완성하고 해시를 계산한 후 응답한다. 파일 준비 실패의 감사 INSERT는 rollback하며, 전송 종료·미사용 15분 만료 때 임시 파일과 슬롯을 정리한다. 파일 생성 실패·정확한 크기 경계·시간/동시성/불변성은 production 클래스 시험으로 검증했다. 별도 최소 helper JVM 하나만 정상 정리 hook 없이 종료해 OS의 `DELETE_ON_CLOSE` 결과도 확인했다. [종료 후 임시 파일 0개](../output/hunt-case-workflow-20261023-r8/abrupt-file-cleanup.json)는 Manager 중단/재시작이나 대규모 다운로드 부하 시험을 대신하지 않는다.
- 준비 POST는 조사 버전·같은 세션의 CSRF를 요구한다. 발급 링크는 사용자/역할에 묶인 15분 일회성 HTTP URL이며 소비 시 조사 접근을 다시 확인한다. 다른 사용자 요청 403은 원래 사용자의 링크를 소비하지 않고, 역할/비공개 접근 회수·만료·재사용·오래된 버전은 거부한다. 관리자 공유 내보내기 준비 뒤 소유자가 비공개로 전환한 실제 API 사례에서도 다운로드를 거부했다. 전체 API의 모든 경로에 대한 권한 행렬은 별도 TH-M2-06 대상이다.
- Chrome이 반환한 실제 다운로드 경로의 파일을 별도로 복사·해시 계산했다. desktop 소유자 파일은 78,827bytes·검토 23개·감사 264개·버전 49, 전체 SHA-256 `c64c0b03b17aac51577ba41af349c46cd7a9805b89fe8e383b5e48da205d0a64`다. 모바일 키보드 Enter 다운로드는 78,995bytes·감사 265개·해시 `31d6ee2bda4231a8fcbff788209f48b2190d8ea4ada2b0b54f48b7d2e58ad4dd`다. VIEWER는 79,152bytes·감사 266개·해시 `1d553875027bf80868dac117668eaf5c090da67b1e89713b2f39d6d310d76621`로 원문이 마스킹된 읽기 전용 사본을 받았다. 세 파일 모두 화면의 안내 해시와 일치했고 소유자 미저장 초안을 보존했다. 감사 수가 증가하므로 파일 전체 해시는 다운로드마다 달라진다. [desktop](../output/hunt-case-workflow-20261023-r8/chrome/owner-native-download-result.json), [390px·키보드](../output/hunt-case-workflow-20261023-r8/chrome/mobile-native-download-result.json), [VIEWER](../output/hunt-case-workflow-20261023-r8/chrome/viewer-native-download-result.json)에 파일·내용·해시를 연결했다.
- 실제 390×844에서 문서 373=373px·피드백 343=343px다. 16KiB 한도로 별도 r9 환경을 만들어 100,000자 저장 메모의 내보내기를 요청하면 OPERATOR/VIEWER 준비 POST와 ADMIN 직접 GET이 모두 409이며 성공 링크/파일 해시를 발급하지 않는다. Chrome도 한도 오류를 인라인 표시하고 미저장 초안과 화면 폭을 유지했다. [실제 API](../output/hunt-case-workflow-20261023-r9/limit-api-results.json), [Chrome 오류/초안](../output/hunt-case-workflow-20261023-r9/chrome/export-limit-result.json).
- 기본 canonical `observed_at + 30일` TTL을 변경하지 않은 새 ClickHouse 표에서 만료 약 45초 전의 합성 원천 행을 고정했다. 실제 만료 시각을 지난 뒤 해당 전용 표의 `OPTIMIZE ... FINAL` merge로 TTL을 적용해 원천 0행·다른 18행 불변을 확인했다. 원천 상세는 400이지만 고정 사본/내보내기 해시 `3a2e640cdaf94001e8b77dca9343421aa8d2bcabbe288b549a86c652dc1e5ba3`는 유지됐다. [TTL 정의와 입력](../output/hunt-case-workflow-20261023-r8/source-ttl-fixture.json), [원천 만료 후 검증](../output/hunt-case-workflow-20261023-r8/source-ttl-results.json), [마지막 Chrome 열람](../output/hunt-case-workflow-20261023-r8/chrome/final-ttl-page.txt)을 보존한다. [ClickHouse TTL은 merge에서 적용된다](https://clickhouse.com/docs/concepts/features/operations/delete/ttl). 이 강제 merge 시험은 자동 merge 지연·설정 가능한 보존·180일 집계·용량 경보 적합성을 뜻하지 않는다.
- 실제 MariaDB에서 production `HuntRetention`·증거 읽기를 제어된 UTC Clock으로 트랜잭션 실행했다. 고정 시각+2일의 작업 정리 뒤 사본을 유지했고, 기본 365일 만료 직전/동일/직후에는 경계용 사본·감사가 2→1→0개로 조회/물리 정리 모두 일치했다. 기존 검토 23개의 원래 snapshot/해시/참조는 불변이다. 만료 사본은 유효한 원천 범위를 다시 확인해 새 ID로 재고정했다. [보존 경계 결과](../output/hunt-case-workflow-20261023-r8/retention-results.json). 365일의 실제 시간 경과나 자동 scheduler 지연을 측정한 것은 아니다.
- 새 Chrome 탭에서 조건 복원 3→8건·실행 전 저장·관계 16건/19노드/9관계·첫 페이지 밖 근거·공유 조사 읽기·실제 다운로드를 다시 확인했다. 전체 다중 사용자 협업/충돌/비공개 회수의 UI 전수 흐름은 TH-R039의 명시된 증거를 유지하며 이번 회차에서 모두 재실행했다고 주장하지 않는다. 현재 workflow 15개 회귀·새 실제 API 전수로 호환성을 대조했다. 최종 페이지의 오류 overlay·콘솔 경고/오류는 0개다.
- Chrome 연결 시간 초과 후 같은 Chrome의 새 탭으로 복구했다. 내장 브라우저로 전환하지 않았다. 최종 `Page.captureScreenshot`은 다시 5초 시간 초과여서 이미지 증거가 없으며 TH-M2-01/07은 계속 BLOCKED다. 앞선 `chrome://downloads/` 접근은 자동 보안 검토가 HTTP/HTTPS만 허용한다는 이유로 거부했다. 내부 페이지를 다른 수단으로 열지 않았고, 제품의 native HTTP 다운로드에서 반환된 파일 경로로 수신을 검증했다. 잘못된 탭을 측정한 초기 모바일 표기는 desktop으로 정정·보존했고, 실제 390px 검증에서 발견한 넘침을 수정한 후 새 환경부터 재시험했다.
- [검증한 Manager JAR](../output/hunt-acceptance/TH-R045/artifacts/castrelyx-manager-0.1.0.jar)은 89,109,848bytes·SHA-256 `9DBBF1F606FE606AF002EED40EBB2F6C9E27AF544FDD3FF375262B719588588E`다. 현재 HTML/JS/CSS와 export/retention/time/협업 클래스·RBAC·V9 SQL이 빌드 산출물과 같은 bytes로 들어 있음을 [패키지 검증](../output/hunt-acceptance/TH-R045/package-artifacts.json), [RBAC 대조](../output/hunt-acceptance/TH-R045/package-rbac-check.json)로 확인했다. 산출물 보존 뒤 최초 깨끗했던 추적 정적 파일 3개와 이번 빌드의 미추적 asset 2개만 정리했다. 전용 저장소의 메모리 한도 오류 카운터는 [0건](../output/hunt-acceptance/TH-R045/storage-health.json)이다. 설치·복원·rollback·용량 합격을 의미하지 않는다.

## 환경과 시험 한계

- 기준 구현 계획: [위협 헌팅 구현과 제품 출시 계획](threat-hunting-implementation.md).
- 전체 시험 대상: TH-M0-01부터 TH-M6-03까지 전부. 현재 부분 증거의 범위와 전체 제품 판정을 구분한다.
- TH-R039는 2026-10-23 05:47:19~05:57:26 KST, 소스 SHA-256 `45782E0A09884285BC8BAB055B43EB76C29F1F68D2A0E456641FE5AF66E23DAC`, 입력 579개·변경 0건이다. 7개 자동 단계와 별도 Manager JAR 패키징을 완료했다. JAR 89,084,903bytes에 현재 HTML/JS/CSS, 협업 클래스 4개와 V9 SQL이 빌드 산출물과 같은 해시로 포함된다. 패키징은 설치·복원·rollback 적합성을 대신하지 않는다.
- 협업의 새 QA 환경은 MariaDB `hunt_case_d345c9c155d1465ea4da0f06dc295f4c`·Manager localhost:18787·Vite localhost:18782와 전용 ClickHouse fixture다. V8의 기존 REVIEW/CLOSED 조사 2개를 만든 뒤 V9로 올려 소유자·본문·버전 7을 보존하고 자동 승인이 없음을 확인했다. 실제 API 102개는 역할·CSRF·동시 저장·근거 버전·고정 검토·승인/보완/재개·할당 회수·만료 근거 승인 거부를 포함한다. 만료 시각을 과거로 옮긴 검토 fixture는 만료 scheduler 자체의 시험이 아니다.
- TH-R039 Chrome은 소유자→담당자→검토자→소유자→VIEWER→ADMIN의 독립 로그인으로 새 조사 생성부터 근거 고정, 제출 버전 5/8의 보완/승인, 종료 버전 9, 재개 버전 10, 동시 저장 충돌, 최신 버전 11 복구까지 다시 실행했다. 표시된 검토 snapshot의 독립 SHA-256 `5baa54a44323ac3ea128af721136a2b82d3a95d0c1422aedb4baa30d7f98be02`가 일치한다. 관리자의 비공개 저장·자기 담당 해제 후 목록과 편집창을 비웠고 후속 API 12경로가 403이다. 자료는 `output/hunt-case-workflow-20261023-r3/`에 보존한다.
- 같은 Chrome에서 중첩 검색 복원 3건→미실행 편집 저장/복원 8건, 밀리초 절대 시각 보존, 관계 분석 16이벤트·19노드·9관계, 첫 페이지 밖 원천 상세와 조사 근거 고정을 확인했다. 기존 관계/조건 edge case 증거는 TH-R034 심사표에서 경로를 유지하고, TH-R039 전체 시험과 현재 API·Chrome 재실행을 추가했다.
- 현재 Chrome 페이지의 URL/제목·유의미한 내용·프레임워크 오류 overlay 부재·조회/검토 상호작용을 확인했고 수집한 콘솔 오류/경고는 0건이다. 1440×900에서는 문서 1423=1423px, 390×844에서는 373=373px·협업 패널 343=343px이며 이유 입력에서 Tab으로 승인 버튼에 초점 이동 후 Enter로 승인했다. `Page.captureScreenshot`은 다시 5초 시간 초과여서 PNG가 없고 전체 시각 품질은 BLOCKED다. QA의 Operations 요약 upstream 404/502는 남아 있다.
- 이전 TH-R034: 2026-10-23 04:28:45~04:38:47 KST, 소스 SHA-256 `6962F6A76F6C703C8D42890AC630777A4D5FF3BFD865DD68A4AE77AE7E301EA3`, 입력 572개·변경 0건. 전체 7개 자동 단계와 별도 Manager 패키징이 성공했다. 시험 후 ClickHouse 메모리 한도 오류 카운터는 0이다. [구성요소 수치](../output/hunt-acceptance/TH-R034/component-summary.json), [요구사항 심사](../output/hunt-acceptance/TH-R034/requirement-review-summary.json), [최종 소스 대조](../output/hunt-acceptance/TH-R034/final-source-audit.json)를 보존한다.
- Manager JAR은 `TH-R034/artifacts/castrelyx-manager-0.1.0.jar`에 보존했다. 새 관계 분석 클래스·HTML·참조 JS/CSS가 패키지에 있고 최종 프런트엔드 빌드와 일치함을 검사했다. JAR/asset 해시는 `package-artifacts.json`에 있다. 생성된 정적 파일은 별도 `frontend-dist/`로 보존한 뒤 원래 깨끗했던 추적 파일 3개만 복원하고 이 빌드가 만든 미추적 asset 2개만 제거했다. 출시·설치·rollback 적합성을 이 패키징 시험으로 대신하지 않는다.
- 관계 분석·복합 집계의 전체 자동 회귀 TH-R028은 2026-10-23 03:22:39~03:32:00 KST, 소스 SHA-256 `C811C9317235C3493B0587A5A5745796D9A9847125541817E0D8CB68268AEA74`, 입력 572개·변경 0건이다. 이후 추가 숫자 제외 검사 실패를 보존했고 수정한 TH-R030은 시험 DB 간섭으로 실패했다. 그 회차는 04:01:59~04:13:27 KST, 소스 SHA-256 `C36F087DAB07CB7D30687E9279D6902314ECDCE90765336ACD6F2AB9DABE501C`다. 선택 재시험을 전체 합격으로 사용하지 않는다.
- TH-R032 Chrome/API는 localhost:18782 Vite, localhost:18784 Manager, H2 전용 DB와 ClickHouse `hunt_ui_20261023_relations`를 사용한다. 18개 원천 행에서 재전송·늦은 저장을 제외한 16건을 독립 계산했고, 페이지 크기 1에서도 세 필드의 9개 조합과 네 수치를 대조했다. 1~3개 차원×4개 정렬 기준의 12개 조회도 각각 계산·정렬과 일치했다. 443 포트 단일 제외 13건·복합 제외 15건은 다른 포트 누락 그룹을 유지한다. 해당 JSON 결과와 실행 코드는 회차 폴더에 있다.
- 관계 정의는 `relations-1.0.1`이다. 실제 API의 부족 연결 필드·일부 연결 필드·GUID 충돌·시작 전 관측·대표 근거 50건 사례를 재실행했다. 원천 미관측 부모는 참조 전용으로 표시하고, 조회 범위 밖 이벤트는 거부했다. 별도 QA 행 정리 후 근거 열람 실패도 확인했다. 이 정리는 실제 30일 TTL이나 고정 증거의 365일 만료를 검증한 것이 아니므로 TH-M1-05·TH-M2-05는 계속 별도 대상이다.
- TH-R032 Chrome에서 1440×900의 문서 clientWidth=scrollWidth=1423px, 390×844에서는 373px다. 모바일 집계 표는 내부 343/737px이며 ArrowRight로 44.44px 스크롤했다. 비동기 완료 시 초기 프로세스 선택과 페이지 밖 근거 상세의 초점·내용을 확인했다. 수집한 콘솔 경고/오류는 0건이지만, 시험 환경의 기존 Operations 요약 upstream 404/502 상태는 별도 한계다. 스크린샷은 기존 CDP 시간 초과로 BLOCKED이며 DOM/치수만으로 전체 시각 품질을 합격 처리하지 않는다.
- 새 관계 필드 9개의 물리 열은 JSON/물리 열 통합 시험의 독립 DB에서 검증한다. 이전 물리 열만 설치된 배포는 호환성 검사에 따라 JSON 조회를 유지하며, 관리자 열 설치·필요 파티션 백필 후 새 물리 모델로 전환한다. 자동 규칙의 새 집계/관계 옵션 유지와 규칙 실행 부하는 TH-M4의 남은 범위다.
- TH-R032의 별도 고정 증거 API 시험은 페이지 밖 이벤트를 새 조사에 고정하고 재고정 중복 0건, 관리자 snapshot의 독립 SHA-256, 세 집계 필드·관계 옵션·페이지 크기 보존, 기본 만료 간격 365일, 내보내기 첨부 헤더·파일 해시·감사를 확인했다. 원본/결과는 `evidence-export-results.json`과 `evidence-export.json`에 있다. 비관리자 사본·원천 만료 후 보존·실제 만료 경계는 이 추가 시험에 포함되지 않아 TH-M2-05를 합격 처리하지 않는다.
- TH-R034에서는 별도 UUID의 처분 가능한 QA 원천 행 한 개를 새 조사에 고정한 뒤, 해당 source ID와 dedup UID가 동시에 일치하는 행만 명시적으로 정리했다. 원천 상세는 400으로 거부됐고 고정 사본·내보내기는 같은 독립 SHA-256으로 유지됐다. `source-cleanup-evidence-results.json`에 범위와 결과를 보존한다. 실제 TTL 작동·365일 만료 경계·비관리자 사본까지 입증한 것은 아니므로 TH-M2-05 상태는 유지한다.
- TH-R034의 Chrome/첫 내보내기 증거는 TH-R032에서 캡처한 동작을 재사용한다. 두 회차의 572개 입력 해시를 대조해 변경은 SNMP transport 시험 한 파일뿐임을 확인했다. production·프런트엔드 소스는 동일하며, 실제 집계·품질·조건 API는 TH-R034에서 다시 실행했다. 재사용 경로와 해시는 `supplemental-evidence-provenance.json`에 명시한다.
- TH-R034 종료 시 Chrome 연결이 끊겼으나 TH-R039에서 Chrome 연결을 복구해 새 QA 환경의 UI를 재시험했다. 스크린샷 시간 초과는 계속 남아 있으며 내장 브라우저로 대체하지 않는다.
- 이전 조건 편집 회차 TH-R021: 2026-10-23 01:52:02~02:00:35 KST, 소스 SHA-256 `1A0102768C3E80AF2E2F3AAF464495B4DDD0A61C1FF98B2B833ADCAD17189720`. 566개 입력 파일의 변경은 0건이다. 615건은 306개 의미 변형을 JSON/물리 열 각각 실행한 612건과 동일 이벤트 재사용·밀리초 경계 3건이다. 승인 예외나 실장비 사례를 대신하지 않는다.
- TH-R021 시험 저장소는 기존과 같은 ClickHouse 이미지 ID `b6545b24f95926daeb83997756a350c764564f72d1e892b13a7d5537a4a49b86`의 24.8.14.39, 3GB/2CPU다. 헌팅/기존 telemetry 통합 시험 모두 새 localhost:18126 서버의 독립 UUID DB를 사용했다. 진단 metric_log는 작은 파트를 Compact로 유지하도록 구성했다. metric/query/error 로그와 오류 카운터를 유지했으며 실제 Compact part와 메모리 초과 0건을 확인했다. 구성·이미지·원본 카운터는 `TH-R021/environment/`에 보존한다. engine 구성 형식은 [해당 버전 공식 설정](https://github.com/ClickHouse/ClickHouse/blob/v24.8.14.39-lts/programs/server/config.xml)을 확인했다. 이 시험 설정으로 운영 환경의 보존·용량 요구사항을 합격 처리하지 않는다.
- TH-R021 Chrome 조건 흐름은 localhost:18782 Vite와 localhost:18783의 H2 메모리 DB·ClickHouse 전용 DB `hunt_ui_20261023_conditions`를 사용했다. 운영 데이터는 사용하지 않았다. 실제 중첩 검색 5건·100노드 검색 3건, 이전 한도 경고 해제/재선택을 확인했다. 1440×900과 390×844에서 레이아웃 반영 후 문서 clientWidth와 scrollWidth가 같았고, 모바일 표는 내부 스크롤을 사용했다. 조건 값에서 Tab을 눌러 다음 조건의 부정 버튼으로 이동했고 새 콘솔 경고/오류는 0건이다. 이 증거는 조건 편집 흐름에 한정된다. 스크린샷은 반복 시간 초과 또는 사용할 수 없는 검은 프레임으로 시각 검증에 사용할 수 없어 BLOCKED를 유지한다.
- Chrome 제약 변경: 연결이 복구되어 실제 UI로 관리자 생성·로그인·물리 조회 12건·정규화 열 설치·백필 접수/완료·조사 생성·증거 고정을 시험했다. 390 CSS px에서도 탐색/운영 화면의 문서 폭은 clientWidth 373 = scrollWidth 373이며 표는 내부 가로 스크롤을 사용했다. 스크린샷은 `Page.captureScreenshot`이 반복 시간 초과되어 시각 검증은 BLOCKED다. DOM·수치·상호작용 증거는 `TH-R009/chrome/`에 저장하며 내장 브라우저를 사용하지 않았다.
- 물리 조회 비교 TH-R009: 100대 식별자·28.9일에 분산한 합성 100,000건의 요약 결과가 두 방식에서 같았다. 각 2회 준비+5회 측정의 중앙값은 JSON 2,727.37ms, 물리 열 119.84ms였다. 같은 저장소에서 다른 회귀 시험도 실행 중이었고 순서를 무작위화하지 않았으므로 출시 성능이나 100EPS·분석가 동시성 SLO를 입증하는 시험은 아니다. 원본 결과와 실행 소스를 회차 폴더에 보존한다.
- Chrome 조사 흐름 TH-R011: 기존 조사에 두 번째 이벤트를 고정하고 조사 탭으로 돌아왔을 때 재선택 없이 2건을 표시했다. 미저장 메모도 유지됐으며 JSON 내보내기를 실제 다운로드했다. 별도 Node.js 코드로 관리자 사본 2건의 snapshot SHA-256을 재계산해 저장된 원본 해시와 일치했다. A01은 `READY`, 후보 1개·일치 12건과 실제 11초 근거 구간을 표시했다. DOM·다운로드·해시 검증 코드/결과는 `TH-R011/chrome/`에 있다.
- 중단 복구 시험 제약: 자동 승인 검토가 시험용 백필·Manager 프로세스 중단 복구 스크립트 실행을 거부했다. 반환 사유는 `blocked by policy`뿐이며 구체적인 판단 근거는 제공되지 않았다. 해당 시험은 실행하지 못했고 TH-M1-04의 중단 복구 증거로 계산하지 않는다.
- 별도 동시 쓰기 시험 TH-R012: 서비스 중단·merge 일시 중지 없이 새 UUID DB에서 기존 50,000건의 백필 진행을 확인한 뒤 1,000건을 삽입했다. 완료 후 기존 50,000건의 ID checksum이 같았고 두 조회 방식 모두 51,000건·100개 자산으로 일치했다. 해당 DB는 시험 후 제거했으며 원본 코드와 결과는 회차 폴더에 보존한다. Manager 중단 복구 시험을 대신하지 않는다.
- 실제 의미 시험 저장소: ClickHouse 24.8.14.39, 전용 UUID DB, 격리 fixture 계정. 모든 사례마다 초기화한다. 이 규모로 100EPS·30일 성능을 입증하지 않는다.
- TH-R005: 2026-10-22 23:35:59~23:45:42 KST, 소스 SHA-256 `4B7162C72882D1810C0C101C09F6EE1CC12999927DC19C190990A4B254933A06`. Manager/Logparser는 모든 ClickHouse 통합을 활성화했고 건너뜀 0이다.
- Agent 전체 재시험 TH-R005: Windows 네이티브 Go 1.27.3에서 239개 통과·symlink 권한 부재로 1개 건너뜀. Linux Go 1.24에서 업데이터의 Windows 전용 상태 기대값 오류를 OS 계약에 맞게 정정한 뒤 240개 통과했다. Windows 분기를 삭제하거나 Linux 실패를 건너뛰지 않았다.
- Windows symlink 시험은 현재 사용자에게 생성 권한이 없어 BLOCKED다. 전역 OS 보안 설정을 변경하지 않았으며 해당 권한이 있는 전용 시험 환경에서 보강해야 한다.

## 전체 요구사항의 현재 상태

아래에는 부분 증거가 있어도 범위 전체를 입증하지 못한 항목을 PASS로 올리지 않았다. 최신 `TH-R059/requirements.json`은 원래 32개 요구사항을 유지한다. TH-M0-02와 TH-M2-02/03/04/06은 현재 심사 PASS이며, 이전 PASS였던 TH-M2-05는 이번 native 파일 수신 미확인으로 BLOCKED다. TH-R059 절이 최신 결과이고 이전 회차의 기록은 당시 증거와 한계다.

| 요구사항 | 상태 | 남은 증거 또는 구현 |
| --- | --- | --- |
| TH-M0-01/03 | NOT_RUN | 현재 source 계약 시험 결과와 원천→저장 전체 경로 대조 |
| TH-M0-02 | PASS | 48개 정의 2.2.0의 일반 612·승인 96·분리 구간 96·새 경계 8·기존 경계 3, 총 815건 통과. 합성 데이터셋 인수이며 실센서 pipeline은 별도 요구사항 |
| TH-M1-01/02/03 | NOT_RUN | 전체 AST·전수 집계·실제 취소/재시작/자원 한도와 30일 실측까지 요구 범위 대조 |
| TH-M1-04 | NOT_RUN | 물리 열·정의 검사·일별 백필·상태/권한·전환/복귀 및 50,000+1,000건 동시 쓰기의 부분 회귀 통과. Manager 재시작은 승인 검토 거부로 BLOCKED, 30일 100EPS 실측 보강 필요 |
| TH-M1-05 | NOT_IMPLEMENTED | 설정 가능한 보존·180일 집계·용량 경보 |
| TH-M2-01/07 | BLOCKED | Chrome의 실제 화면·상호작용·접근성·모바일 증거 |
| TH-M2-02 | PASS | TH-R059 전체 회귀·새 API/데이터와 선택 Chrome 재검증. 이전 상세 UI 근거의 재사용 범위와 이번 캡처/native 수신 한계를 심사표에 명시 |
| TH-M2-03 | PASS | TH-R059 전체 회귀·새 API/데이터와 선택 Chrome 재검증. 이전 상세 UI 근거의 재사용 범위와 이번 캡처/native 수신 한계를 심사표에 명시 |
| TH-M2-04 | PASS | TH-R059 전체 회귀·새 API/데이터와 선택 Chrome 재검증. 이전 상세 UI 근거의 재사용 범위와 이번 캡처/native 수신 한계를 심사표에 명시 |
| TH-M2-05 | BLOCKED | 서버 증거/내보내기·보존 API는 통과. 현재 Chrome download 이벤트 시간 초과로 실제 파일 수신을 확인하지 못함. 이전 R055 PASS와 실제 파일은 보존 |
| TH-M2-06 | PASS | TH-R059 CSRF 288건·현재 역할/세션·64KB 마스킹·새 episode 읽기 3경로의 비공개 권한 및 원문/사본 해시 재검증. 문서 필드·패턴과 현재 v2 범위 |
| TH-M3-01/02/03/05 | NOT_IMPLEMENTED | 중앙 profile·native bookmark·FIM/프로세스 연결·센서 품질/지연 |
| TH-M3-04 | NOT_RUN | DNS/Windows 분류 수정의 부분 회귀. Router/Zeek/EVE 실제 원천 pipeline 대조 필요 |
| TH-M4-01 | NOT_RUN | 관찰·승격·중지·실행·재시작·새 정의 버전 차단 전체 대조 |
| TH-M4-02/04/05 | NOT_IMPLEMENTED | 임계치 편집/배포·외부 피드·ATT&CK/50개 규칙 SLO |
| TH-M4-03 | NOT_IMPLEMENTED | 승인 예외와 분리/연결 episode·알림 통합·실행/병합 증거는 구현·시험. 오탐 피드백·개별 알림의 기간 지정 억제/해제와 전체 운영 인수는 남아 있음 |
| TH-M5-01/02/03/04 | NOT_IMPLEMENTED | 다른 관리자 승인·capability·TTL 임대·Router/Linux/Windows 독립 복구와 실장비 시험 |
| TH-M6-01/02/03 | NOT_RUN | 24시간 부하·용량·백업/복원·오프라인 설치·배포/rollback·운영 인수 |

## 재실행

자동 회귀는 `manager/scripts/Invoke-HuntVerification.ps1`에 고정했다. 새 RunId로 Manager/Logparser 전체와 선택 없이 48개 의미 시험, 프런트엔드 전체/빌드, 양 OS Agent 시험을 재실행하고 원본 로그·JUnit·소스/fixture 해시를 보존한다. 자동 회귀의 녹색 결과가 전체 제품 판정을 대신하지 않도록 미검증 요구사항 추적표를 별도로 만든다. 실패 시 구현을 수정하고 같은 RunId를 덮어쓰지 않는다.

제품 출시와 goal 완료는 모든 요구사항의 구체적 증거가 확보된 뒤에만 판단한다. 현재 goal은 계속 진행 중이다.

