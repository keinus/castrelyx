import { useCallback, useEffect, useRef, useState } from "react";
import { huntApi, type HuntResource } from "../lib/huntApi";
import type { Role } from "../lib/types";
import { HuntStoragePanel } from "./HuntStoragePanel";
import { HuntExceptionsPanel } from "./HuntExceptions";
import { HuntEpisodeEvidence } from "./HuntEpisodeEvidence";
import { HuntField, HuntHelp } from "./HuntHelp";

const lookupHelp: Record<string, string> = {
  trusted_scanners: "조직에서 승인한 점검 시스템의 IP 주소를 한 줄에 하나씩 입력하세요.",
  internal_networks: "조직 내부 네트워크의 CIDR 대역을 한 줄에 하나씩 입력하세요.",
  approved_dns: "조직에서 승인한 DNS 서버 주소를 한 줄에 하나씩 입력하세요.",
  approved_services: "조직에서 승인한 서비스의 목적지 포트 번호를 한 줄에 하나씩 입력하세요.",
  business_hours: "업무 시작·종료 시간을 9-18 형식으로 입력하세요. Asia/Seoul 시간대를 사용합니다.",
  trusted_processes: "조직에서 신뢰하는 실행 파일 이름이나 경로를 한 줄에 하나씩 입력하세요.",
  protected_paths: "변경 여부를 확인할 보호 경로를 한 줄에 하나씩 입력하세요.",
};
const lookupNames = Object.keys(lookupHelp);
const indicatorHelp: Record<string, string> = {
  domain: "로그와 대조할 도메인 이름을 입력하세요. 예로 example.com이 있습니다.",
  ip: "로그와 대조할 IP 주소 하나를 입력하세요. 예로 192.0.2.10이 있습니다.",
  sha256: "파일의 SHA-256 해시를 16진수 64자로 입력하세요.",
  tls_fingerprint: "수집 로그에서 대조할 TLS 지문 값을 입력하세요.",
};
const time = (value: unknown) =>
  value
    ? new Date(String(value)).toLocaleString("ko-KR", { hour12: false })
    : "—";
const labels: Record<string, string> = {
  DRAFT: "초안",
  OBSERVE: "관찰 운영",
  ACTIVE: "활성",
  PAUSED: "일시 중지",
  READY: "실행 가능",
  COMPLETED: "정상 완료",
  RUNNING: "실행 중",
  IDLE: "대기",
  PARTIAL: "필드 부족",
  UNAVAILABLE: "미수집",
  NEEDS_CONFIGURATION: "설정 필요",
  WARMING_UP: "기준선 준비 중",
  VERSION_MISMATCH: "정의 변경 · 재관찰 필요",
};

const loadLookups = () => huntApi.resources("lookup");
const loadIndicators = () => huntApi.resources("indicator");

type OperationalRead<T> =
  | { status: "loading"; data: T | null }
  | { status: "ready"; data: T }
  | { status: "failed"; data: T | null; error: string };

function useOperationalRead<T>(request: () => Promise<T>) {
  const [result, setResult] = useState<OperationalRead<T>>({
    status: "loading",
    data: null,
  });
  const latestRequest = useRef(0);
  const refresh = useCallback(async () => {
    const current = ++latestRequest.current;
    setResult(({ data }) => ({ status: "loading", data }));
    try {
      const data = await request();
      if (current === latestRequest.current) {
        setResult({ status: "ready", data });
      }
    } catch (cause) {
      if (current === latestRequest.current) {
        const error = cause instanceof Error ? cause.message : "";
        setResult(({ data }) => ({ status: "failed", data, error }));
      }
    }
  }, [request]);
  useEffect(() => {
    void refresh();
    return () => {
      latestRequest.current++;
    };
  }, [refresh]);
  return { result, refresh };
}

function OperationalReadStatus({
  result,
  refresh,
  name,
  subject,
}: {
  result: OperationalRead<unknown>;
  refresh: () => Promise<void>;
  name: string;
  subject: string;
}) {
  if (result.status === "ready") return null;
  const snapshot =
    result.data === null ? "" : " 마지막으로 확인한 자료를 표시합니다.";
  if (result.status === "loading") {
    return (
      <p className="hw-help" role="status">
        {subject} 불러오는 중입니다.{snapshot}
      </p>
    );
  }
  return (
    <div className="hw-feedback hw-error">
      <span role="alert">
        {subject} 불러오지 못했습니다.{result.error && ` ${result.error}`}
        {snapshot}
      </span>
      <button
        type="button"
        aria-label={`${name} 다시 시도`}
        onClick={() => void refresh()}
      >
        다시 시도
      </button>
    </div>
  );
}

export function HuntOperations({
  role,
  rules,
  reload,
}: {
  role: Role;
  rules: HuntResource[];
  reload: () => Promise<void>;
}) {
  const runtimeRead = useOperationalRead(huntApi.runtime);
  const findingsRead = useOperationalRead(huntApi.findings);
  const coverageRead = useOperationalRead(huntApi.coverage);
  const lookupsRead = useOperationalRead(loadLookups);
  const indicatorsRead = useOperationalRead(loadIndicators);
  const runtime = runtimeRead.result.data;
  const findings = findingsRead.result.data;
  const coverage = coverageRead.result.data;
  const lookups = lookupsRead.result.data;
  const indicators = indicatorsRead.result.data;
  const [selectedFinding, setSelectedFinding] = useState<string | null>(null);
  const [lookupName, setLookupName] = useState(lookupNames[0]);
  const [lookupDraft, setLookupDraft] = useState<{
    name: string;
    values: string;
  } | null>(null);
  const lookupValues =
    lookupDraft?.name === lookupName
      ? lookupDraft.values
      : ((
          lookups?.find((item) => item.title === lookupName)?.body.values as
            | string[]
            | undefined
        )?.join("\n") ?? "");
  const [indicator, setIndicator] = useState<HuntResource | undefined>();
  const [iocType, setIocType] = useState("domain");
  const [iocValue, setIocValue] = useState("");
  const [iocSource, setIocSource] = useState("");
  const [iocConfidence, setIocConfidence] = useState(50);
  const [iocDays, setIocDays] = useState(30);
  const [iocEnabled, setIocEnabled] = useState(true);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const admin = role === "ADMIN";
  async function refresh() {
    await Promise.all([
      runtimeRead.refresh(),
      findingsRead.refresh(),
      coverageRead.refresh(),
      lookupsRead.refresh(),
      indicatorsRead.refresh(),
      reload(),
    ]);
  }
  async function action(operation: () => Promise<unknown>, message: string) {
    setBusy(true);
    setError("");
    setNotice("");
    try {
      await operation();
      await refresh();
      setNotice(message);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      setBusy(false);
    }
  }
  function editIoc(item?: HuntResource) {
    setIndicator(item);
    setIocType(String(item?.body.type ?? "domain"));
    setIocValue(String(item?.body.value ?? ""));
    setIocSource(String(item?.body.source ?? ""));
    setIocConfidence(Number(item?.body.confidence ?? 50));
    setIocDays(30);
    setIocEnabled(item?.body.enabled !== false);
  }
  return (
    <>
      {admin && <HuntStoragePanel />}
      <HuntExceptionsPanel role={role} />
      {error && (
        <p className="hw-feedback hw-error" role="alert">
          {error}
        </p>
      )}
      {notice && (
        <p className="hw-feedback" role="status">
          {notice}
        </p>
      )}
      <section className="data-panel">
        <div className="panel-heading">
          <h3>탐지 규칙 · {rules.length}</h3>
          <button
            type="button"
            disabled={busy}
            onClick={() => {
              setError("");
              setNotice("");
              void refresh().catch((cause: unknown) => {
                setError(
                  cause instanceof Error
                    ? cause.message
                    : "탐지 규칙을 새로고침하지 못했습니다.",
                );
              });
            }}
          >
            상태 새로고침
          </button>
        </div>
        <p className="hw-help">
          관찰 운영은 조사 후보를 기록합니다. 관리자 활성화 후 알림을
          발행합니다. 활성화 조건: 7일 관찰과 필수 데이터가 갖춰진 정상 완료
          10회.
        </p>
        <OperationalReadStatus
          {...runtimeRead}
          name="규칙 실행 상태"
          subject="규칙 실행 상태를"
        />
        <div className="hw-table-wrap">
          <table>
            <thead>
              <tr>
                <th>규칙 / 시나리오</th>
                <th>운영 상태</th>
                <th>관찰 시작 / 정상 완료</th>
                <th>최근 실행</th>
                <th>운영</th>
              </tr>
            </thead>
            <tbody>
              {rules.map((rule) => {
                const run = runtime?.find((item) => item.rule_id === rule.id);
                const state = String(rule.body.state);
                const eligible =
                  runtimeRead.result.status === "ready" &&
                  !!run?.observed_since &&
                  Date.parse(run.observed_since) <=
                    Date.now() - 7 * 86_400_000 &&
                  run.ready_runs >= 10;
                return (
                  <tr key={rule.id}>
                    <td>
                      {rule.title}
                      <small>
                        {String(rule.body.scenarioId)} · v{rule.version}
                      </small>
                    </td>
                    <td>{labels[state] ?? state}</td>
                    <td>
                      {time(run?.observed_since)}
                      {runtime && (
                        <small>정상 완료 {run?.ready_runs ?? 0}회</small>
                      )}
                    </td>
                    <td>
                      {runtime
                        ? (labels[run?.last_state ?? "IDLE"] ?? run?.last_state)
                        : "—"}
                      <small>{time(run?.last_finished_at)}</small>
                      {run?.last_error && <small>{run.last_error}</small>}
                    </td>
                    <td>
                      {admin && (
                        <div className="hw-card-actions">
                          {["DRAFT", "PAUSED"].includes(state) && (
                            <button
                              type="button"
                              disabled={busy}
                              onClick={() => {
                                void action(
                                  () => huntApi.transition(rule, "OBSERVE"),
                                  "관찰 운영을 시작했습니다.",
                                );
                              }}
                            >
                              관찰 시작
                            </button>
                          )}
                          {state === "OBSERVE" && (
                            <button
                              type="button"
                              disabled={busy || !eligible}
                              title="7일 관찰·정상 완료 10회 이후 활성화할 수 있습니다."
                              onClick={() => {
                                void action(
                                  () => huntApi.transition(rule, "ACTIVE"),
                                  "규칙을 활성화했습니다.",
                                );
                              }}
                            >
                              활성화
                            </button>
                          )}
                          {["OBSERVE", "ACTIVE"].includes(state) && (
                            <button
                              type="button"
                              disabled={busy}
                              onClick={() => {
                                void action(
                                  () => huntApi.transition(rule, "PAUSED"),
                                  "규칙을 일시 중지했습니다.",
                                );
                              }}
                            >
                              일시 중지
                            </button>
                          )}
                        </div>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          {!rules.length && (
            <p className="hw-help">시나리오에서 규칙 초안을 저장하세요.</p>
          )}
        </div>
      </section>
      <section className="data-panel">
        <div className="panel-heading">
          <h3>
            반복 실행의 조사 후보
            {findingsRead.result.status === "ready" &&
              ` · 최근 ${findingsRead.result.data.length}개`}
          </h3>
          <span>일치 결과의 침해 여부는 조사에서 판정하세요.</span>
        </div>
        <OperationalReadStatus
          {...findingsRead}
          name="조사 후보"
          subject="조사 후보를"
        />
        <div className="hw-table-wrap">
          <table>
            <thead>
              <tr>
                <th>시나리오 / 규칙</th>
                <th>최초 / 최근 관측</th>
                <th>근거</th>
              </tr>
            </thead>
            <tbody>
              {findings?.map((item) => (
                <tr key={item.id}>
                  <td>
                    {item.scenarioId}
                    <small>
                      {rules.find((rule) => rule.id === item.ruleId)?.title}
                    </small>
                    <small>
                      규칙 버전 {item.ruleVersion} · 후보 버전 {item.version}
                    </small>
                  </td>
                  <td>
                    {time(item.firstSeen)}
                    <small>{time(item.lastSeen)}</small>
                  </td>
                  <td>
                    <details>
                      <summary>연관 키와 일치 수 확인</summary>
                      <pre>{JSON.stringify(item.details, null, 2)}</pre>
                    </details>
                    <button
                      type="button"
                      onClick={() => setSelectedFinding(item.id)}
                    >
                      실행·병합 근거
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          {findingsRead.result.status === "ready" && !findings?.length && (
            <p className="hw-help">
              기록된 조사 후보가 없습니다. 규칙의 최근 실행 상태도 함께
              확인하세요.
            </p>
          )}
        </div>
      </section>
      {selectedFinding && (
        <HuntEpisodeEvidence
          id={selectedFinding}
          role={role}
          onSelect={setSelectedFinding}
          onClose={() => setSelectedFinding(null)}
        />
      )}
      <div className="hw-config-grid">
        <section className="data-panel hw-config">
          <h3 className="hw-label-with-help">
            조직 룩업
            <HuntHelp label="조직 룩업">가설 검증에 쓰는 조직의 주소, 포트, 업무시간 등 운영 기준 목록입니다.</HuntHelp>
          </h3>
          <OperationalReadStatus
            {...lookupsRead}
            name="조직 룩업"
            subject="조직 룩업을"
          />
          <p>
            주소·경로·포트는 한 줄에 하나씩 입력하세요. 업무시간은 Asia/Seoul
            기준 9-18 형식입니다.
          </p>
          <form
            onSubmit={(event) => {
              event.preventDefault();
              if (!admin || busy || lookupsRead.result.status !== "ready") return;
              void action(async () => {
                await huntApi.save(
                  "lookup",
                  lookupName,
                  {
                    values: [
                      ...new Set(
                        lookupValues
                          .split("\n")
                          .map((value) => value.trim())
                          .filter(Boolean),
                      ),
                    ],
                  },
                  true,
                  lookups?.find((item) => item.title === lookupName),
                );
                setLookupDraft(null);
              }, "룩업을 저장했습니다.");
            }}
          >
            <HuntField label="룩업 종류" help="조회하거나 편집할 조직 기준 목록을 선택하세요. 종류를 바꾸면 선택한 목록의 저장된 값이 표시됩니다.">
              <select
                value={lookupName}
                onChange={(event) => {
                  setLookupDraft(null);
                  setLookupName(event.target.value);
                }}
              >
                {lookupNames.map((name) => (
                  <option key={name}>{name}</option>
                ))}
              </select>
            </HuntField>
            <HuntField label="룩업 값" help={lookupHelp[lookupName]}>
              <textarea
                rows={6}
                value={lookupValues}
                disabled={!admin || lookupsRead.result.status !== "ready"}
                onChange={(event) => {
                  setLookupDraft({
                    name: lookupName,
                    values: event.target.value,
                  });
                }}
                required
              />
            </HuntField>
            {admin && (
              <button
                type="submit"
                disabled={busy || lookupsRead.result.status !== "ready"}
              >
                룩업 저장
              </button>
            )}
          </form>
        </section>
        <section className="data-panel hw-config">
          <h3 className="hw-label-with-help">
            IOC 관리
            <HuntHelp label="IOC 관리">IOC는 조사 단서가 되는 IP, 도메인, 파일 해시, TLS 지문입니다. 등록한 값을 수집 로그와 대조합니다.</HuntHelp>
          </h3>
          <p>
            출처·신뢰도·만료 시각을 보관합니다. 만료되거나 사용 해제한 IOC는
            다음 실행부터 제외합니다.
          </p>
          <form
            onSubmit={(event) => {
              event.preventDefault();
              void action(
                () =>
                  huntApi.save(
                    "indicator",
                    `${iocType}: ${iocValue}`.slice(0, 240),
                    {
                      type: iocType,
                      value: iocValue.trim().toLowerCase(),
                      source: iocSource,
                      confidence: iocConfidence,
                      expiresAt: new Date(
                        Date.now() + iocDays * 86_400_000,
                      ).toISOString(),
                      enabled: iocEnabled,
                    },
                    true,
                    indicator,
                  ),
                "IOC를 저장했습니다.",
              );
            }}
          >
            <HuntField label="유형" help="비교할 위협 지표의 종류를 선택하세요. 유형에 따라 IOC 값의 입력 형식이 바뀝니다.">
              <select
                aria-label="IOC 유형"
                disabled={!admin}
                value={iocType}
                onChange={(event) => setIocType(event.target.value)}
              >
                <option value="domain">도메인</option>
                <option value="ip">IP 주소</option>
                <option value="sha256">SHA-256</option>
                <option value="tls_fingerprint">TLS 지문</option>
              </select>
            </HuntField>
            <HuntField label="IOC 값" help={indicatorHelp[iocType] ?? "선택한 유형에 해당하는 지표 값 하나를 입력하세요."}>
              <input
                disabled={!admin}
                value={iocValue}
                onChange={(event) => setIocValue(event.target.value)}
                required
              />
            </HuntField>
            <HuntField label="출처" help="지표의 근거를 추적할 수 있도록 제공 기관, 피드 또는 내부 조사 이름을 적으세요.">
              <input
                aria-label="IOC 출처"
                disabled={!admin}
                value={iocSource}
                onChange={(event) => setIocSource(event.target.value)}
                required
                maxLength={240}
              />
            </HuntField>
            <div className="hw-case-selects">
              <HuntField label="신뢰도" help="지표 출처와 검증 근거를 바탕으로 0~100 범위의 점수를 입력하세요.">
                <input
                  aria-label="IOC 신뢰도"
                  type="number"
                  min={0}
                  max={100}
                  disabled={!admin}
                  value={iocConfidence}
                  onChange={(event) =>
                    setIocConfidence(Number(event.target.value))
                  }
                />
              </HuntField>
              <HuntField label="저장 후 유효 기간(일)" help="저장 시점부터 지표를 유효하게 유지할 일수입니다. 1~365일을 입력하세요.">
                <input
                  aria-label="IOC 유효 기간"
                  type="number"
                  min={1}
                  max={365}
                  disabled={!admin}
                  value={iocDays}
                  onChange={(event) => setIocDays(Number(event.target.value))}
                />
              </HuntField>
            </div>
            <HuntField label="헌팅에 사용" checkbox help="체크한 지표는 유효 기간 동안 IOC를 대조하는 헌팅에 포함됩니다.">
              <input
                type="checkbox"
                disabled={!admin}
                checked={iocEnabled}
                onChange={(event) => setIocEnabled(event.target.checked)}
              />
            </HuntField>
            {admin && (
              <div className="hw-card-actions">
                <button type="submit" disabled={busy}>
                  {indicator ? "IOC 수정" : "IOC 추가"}
                </button>
                {indicator && (
                  <button type="button" onClick={() => editIoc()}>
                    새 IOC
                  </button>
                )}
              </div>
            )}
          </form>
        </section>
      </div>
      <section className="data-panel">
        <div className="panel-heading">
          <h3>
            등록 IOC
            {indicatorsRead.result.status === "ready" &&
              ` · 최근 ${indicatorsRead.result.data.length}개`}
          </h3>
        </div>
        <OperationalReadStatus
          {...indicatorsRead}
          name="등록 IOC"
          subject="등록 IOC를"
        />
        <div className="hw-table-wrap">
          <table>
            <thead>
              <tr>
                <th>유형 / 값</th>
                <th>출처 / 신뢰도</th>
                <th>상태 / 만료</th>
                <th>편집</th>
              </tr>
            </thead>
            <tbody>
              {indicators?.map((item) => (
                <tr key={item.id}>
                  <td>
                    {String(item.body.type)}
                    <small>{String(item.body.value)}</small>
                  </td>
                  <td>
                    {String(item.body.source)}
                    <small>{String(item.body.confidence)} / 100</small>
                  </td>
                  <td>
                    {item.body.enabled === false
                      ? "사용 해제"
                      : Date.parse(String(item.body.expiresAt)) <= Date.now()
                        ? "만료"
                        : "사용 중"}
                    <small>{time(item.body.expiresAt)}</small>
                  </td>
                  <td>
                    {admin && (
                      <button type="button" onClick={() => editIoc(item)}>
                        편집
                      </button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
      <section className="data-panel">
        <div className="panel-heading">
          <h3>수집 가시성 · 최근 24시간</h3>
          <span>0건과 미수집을 구분해 확인하세요.</span>
        </div>
        <OperationalReadStatus
          {...coverageRead}
          name="수집 가시성"
          subject="수집 가시성을"
        />
        <div className="hw-table-wrap">
          <table>
            <thead>
              <tr>
                <th>수집원</th>
                <th>유형</th>
                <th>건수</th>
                <th>최근 관측</th>
                <th>주소·계정·프로세스 필드</th>
              </tr>
            </thead>
            <tbody>
              {coverage?.map((item, index) => (
                <tr key={index}>
                  <td>{item.source_id}</td>
                  <td>
                    <code>{item.event_type}</code>
                  </td>
                  <td>{Number(item.count).toLocaleString("ko-KR")}</td>
                  <td>{time(item.newest)}</td>
                  <td>
                    {item.addressFields} / {item.accountFields} /{" "}
                    {item.processFields}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          {coverageRead.result.status === "ready" && !coverage?.length && (
            <p className="hw-help">
              수집 상태를 확인할 데이터가 없습니다. 저장소 연결과 원천 수집을
              확인하세요.
            </p>
          )}
        </div>
      </section>
    </>
  );
}
