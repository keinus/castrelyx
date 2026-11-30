# 무인 위협 헌팅 구현 계획

승인된 [무인 위협 헌팅 설계](../specs/2026-11-30-autonomous-threat-hunting-design.md)를 작업 단위로 구현한다. 실행자는 Superpowers의 병렬 작업 및 테스트 주도 개발 절차를 적용한다.

**목표**는 사용자 세션과 사용자 규칙이 0개인 상태에서 Manager가 관측을 추적하고 P2 후보 또는 P1 공용 사건으로 판정하는 것이다. 기존 Spring Boot 작업 임대, ClickHouse 원본 식별자, MariaDB 사건 트랜잭션을 재사용한다. React 콘솔은 서버가 남긴 조사 결과를 읽는다.

## 공통 조건

- 기본 주기 60초, 신규 행동 소급 24시간, IOC 소급 최대 30일, 사례와 추적 이력 기본 30일을 적용한다.
- P3는 약한 관측, P2는 조사 후보, P1은 자산과 직접 근거가 확인된 공용 사건이다. 최초 통지는 사건당 한 건이다.
- 승인된 수집 자료 안에서만 후속 조회를 실행한다. 원본·파생·정황 구분과 기존 역할별 정보 접근을 유지한다.
- 배포 전 양성 재생은 격리 환경에서 수행한다. 21번에는 검증한 Manager만 교체한 뒤 실제 완료 위치를 두 주기 확인한다. 브라우저는 Chrome을 사용한다.

## 검토할 경계

1. 같은 Windows 로그인에서 권한 할당만 있거나 그룹 변경 전에 열린 세션을 사용한 경우.
2. 인증되지 않은 차단 로그의 중복, 주소 변환이 불명확한 연결, 정상 mDNS와 센서 경고.
3. 소급 자료와 실시간 자료가 겹치거나 조회 실패 후 늦은 근거가 도착하는 경우.
4. 알림 발송과 자산 귀속 정정이 경합하고, 이미 해결된 사건이 재처리되는 경우.
5. 새 배포의 추가 필드가 없는 이전 자료, 전체 결과 0건과 일부 탐지 자료 부족이 동시에 있는 경우.

## 1. 계정 행동 추적

- [x] `PriorityHuntAccountDetectorTest`에서 실패 5건 → 성공의 P2, root sudo 및 새 Windows 로그인 세션의 P1, 4672·기존 세션의 P2, 중복 실패 대조군을 먼저 재현한다.
- [x] `PriorityHuntAccountDetector.correlate(rows, assets, bindings, asOf)`에서 기존 `PriorityHunt.Match`를 반환한다. `ACCOUNT_SEQUENCE`의 안정적인 사례 키, 원본 ID와 시각을 사용해 불완전한 단계도 남긴다.
- [x] 관측 행과 인증 필드의 실제 경로까지 `PriorityHuntTelemetry` 계정 조회 시험으로 확인한다.

## 2. 방화벽과 네트워크 근거

- [x] `PriorityHuntFirewallTest` 및 실제 ClickHouse 시험에서 5분간 10개 TCP 포트, 단일 후속 연결, 인증된 재관측, 서로 다른 센서와 NAT 모호성을 재생한다.
- [x] 신규 `PriorityHuntFirewall.inspect(from, until, asOf, assets, bindings)`가 `Snapshot(matches, limited, lastObservationAt, scanned)`을 반환하게 한다. P3 또는 P2의 `FIREWALL_ACCESS`를 기존 사례 저장기로 전달한다.
- [x] `PriorityHuntNovelTelemetry`, `PriorityHuntNovelDetector`, `HuntScenarios`에서 정상 멀티캐스트·브로드캐스트와 센서 공백을 분류한다. 경고가 없는 기간에도 수집된 연결 이력에서 새 주기성 후보를 평가한다. 등록 IOC가 없는 정상·양성 예제로 검사한다.

## 3. 공용 사건, 최초 통지와 정정

- [x] `SecurityIncidentPublicationTest`와 `IncidentNotificationDispatcherTest`에서 계정 P1의 단일 발생, P2/P3, 전송 전후 귀속 정정, 같은 사건 재확정, 해결 이력 보존을 검증한다.
- [x] `SecurityIncidentPublication`, `SecurityIncidentInbox`, `IncidentNotificationDispatcher`와 V23 마이그레이션에 현재 판정 및 정정 이력을 연결한다. 새 사건은 유형·근거 건수를 제공하고 이전 네트워크 사건과 URL, 기존 수신처를 승계한다.
- [x] 새 설치에서 기본 수신처는 공용 사건함이며 기존 명시 설정을 보존한다.

## 4. 스케줄러, 헌팅 활동과 현황 API

- [x] 기존 `PriorityHuntSchedulerTest` 및 새 현황 시험에서 사용자 규칙 0개, 입력별 독립 실패, 전진하지 않은 구간 재시도, 24시간 초기 소급, P1/P2와 관측 분류 및 실제 합계를 확인한다.
- [x] `PriorityHuntScheduler`에 방화벽 입력을 연결한다. 추적 구간과 마지막 조회 결과를 저장하고 자료가 추가되면 동일 후보를 다시 평가한다. 입력별 상태에는 검사 구간, 관측 수 또는 검사 근거, 최근 시각과 공백을 포함한다.
- [x] `GET /api/security/hunt/v2/priority-cases/overview`에서 기존 Queue의 상태·시각·coverage 및 `windowFrom,windowUntil,openP1,recentCount,cases,activities`를 제공한다. cases는 최근 24시간 P1/P2, activities는 최근 관측과 후속 조회의 `PriorityCase` 목록이다. 전체 열린 P1은 사건함을 통해 접근한다.

## 5. 운영 화면

- [x] `HuntWorkbench.test.tsx` 및 자동 헌팅 첫 화면 테스트에서 세션 진입 시 단일 현황 표시, 빈 결과와 수집 공백의 동시 표시, 후보·활동의 근거 상세, 수동 분석 도구와 기존 딥링크를 검증한다.
- [x] `HuntWorkbench`, `PriorityCases`, `PriorityCaseDetails`, `IncidentInbox`, `huntApi.ts`를 연결한다. 자동 결과, 현재 열린 P1, 자동으로 확인한 내용이 우선 보이며 기존 조회·조사 동선은 분석 도구에 둔다.

## 6. 통합 검증과 배포

- [x] 격리 ClickHouse에 합성된 정상 수집 레코드를 보내 실제 Manager 타이머로 Linux·Windows 양성, 정상 대조군, 늦은 근거를 처리한다. 사용자 세션과 사용자 규칙 0개, 최초 알림 1건을 저장소에서 확인한다.
- [x] Manager 전체 Gradle 시험, 프런트엔드 Vitest·빌드, Chrome 상태 및 화면, 패키지에 포함된 클래스·마이그레이션·콘솔 자산을 검증한다.
- [x] 현재 운영 이미지 및 복구 경로를 확인하고 21번 Manager를 교체한다. 서비스 상태와 2회 연속 헌팅 실행, 실제 수집 상태, 데이터베이스 및 콘솔의 배포본을 확인한다.

## 2026년 12월 1일 검증 기록

- Manager 시험 1,465개와 프런트엔드 시험 179개가 통과했다. 별도의 mTLS 수집 시험에서 Linux와 Windows는 각각 P2를 거쳐 P1로 승격됐다. 원본 23건을 모두 재전송한 뒤에도 사건과 공용 수신함 최초 알림은 운영체제별로 한 건씩이었다.
- 운영 실측을 반영해 반복 통신과 관계없는 Router 경고가 판정을 가리던 문제를 수정했다. 저장 시각이 없는 구형 Agent 자료는 원본 수신 시각으로 재조회 구간을 정한다. 사례의 판정과 근거는 정규화된 수집 기록에서 확인한다.
- 운영 DB 복제본의 조회 전용 계정에서 방화벽 P2 후보 3건과 후속 조사 이력을 확인했다. 운영 Chrome은 로그인 화면까지 확인했다. 사건 목록과 근거 상세, 빈 상태는 격리 Chrome에서 확인했으며, 운영자 로그인 세션을 통한 헌팅 화면 확인은 남아 있다.
- 21번의 최종 Manager는 교체 전 작업의 10분 임대가 만료된 뒤 01:38과 01:39 KST에 자동 실행됐다. 네 탐지 항목 모두 첫 검사 구간에 교체 직전 완료 시각을 포함했고, 두 주기 모두 원본 수신 기록과 검사 건수가 일치했다. 01:39 주기에서 계정 자료 3,251건, 위협 지표 대조 자료 15,096건, 신규 목적지 연결 13,536건, 방화벽 차단 1,955건을 확인했다. 탐지별 구간과 자료는 일부 겹친다.
- 01:39 KST 운영 결과는 미해결 P1 사건 0건, P2 후보 3건, P3 관측 2건이었다. P2 세 건 각각에서 Syslog 원본 11건과 인증된 Router의 Zeek 원본 10건을 다시 찾았고, 직접 근거의 목적지 TCP 포트는 각각 서로 다른 10개였다. 대상 호스트에서 접근에 성공했는지는 후속 자료가 부족했다.
