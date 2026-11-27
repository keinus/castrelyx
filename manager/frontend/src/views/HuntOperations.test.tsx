import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { HuntOperations } from "./HuntOperations";
import { huntApi, type HuntResource } from "../lib/huntApi";

vi.mock("../lib/huntApi", () => ({
  huntApi: {
    runtime: vi.fn(),
    findings: vi.fn(),
    coverage: vi.fn(),
    resources: vi.fn(),
    transition: vi.fn(),
    save: vi.fn(),
    storage: vi.fn(),
    exceptions: vi.fn(),
  },
}));
const rule: HuntResource = {
  id: "rule-1",
  title: "인증 조사",
  kind: "rule",
  body: { state: "OBSERVE", scenarioId: "A01" },
  version: 3,
  ownerId: 1,
  shared: true,
  createdAt: "2026-10-01T00:00:00Z",
  updatedAt: "2026-10-01T00:00:00Z",
};
function prepare(days = 8, runs = 10) {
  vi.mocked(huntApi.storage).mockResolvedValue({
    pendingMutations: 0,
    queryMode: "JSON",
    schema: {
      ready: false,
      missing: [],
      incompatible: [],
      checkedAt: new Date().toISOString(),
    },
    partitions: [],
    mutations: [],
  });
  vi.mocked(huntApi.runtime).mockResolvedValue([
    {
      rule_id: rule.id,
      ready_runs: runs,
      observed_since: new Date(Date.now() - days * 86_400_000).toISOString(),
      last_state: "COMPLETED",
    },
  ]);
  vi.mocked(huntApi.findings).mockResolvedValue([]);
  vi.mocked(huntApi.coverage).mockResolvedValue([]);
  vi.mocked(huntApi.resources).mockResolvedValue([]);
  vi.mocked(huntApi.exceptions).mockResolvedValue({
    items: [],
    hasMore: false,
    nextCursor: null,
  });
}
function coverageRow(source: string) {
  return {
    source_id: source,
    event_type: "system",
    count: 1,
    newest: "2026-10-01T00:00:00Z",
    addressFields: 0,
    accountFields: 0,
    processFields: 0,
  };
}
afterEach(() => vi.clearAllMocks());
describe("hunting operations", () => {
  it("requires the observation period and successful runs before offering activation", async () => {
    prepare(2, 100);
    render(<HuntOperations role="ADMIN" rules={[rule]} reload={vi.fn()} />);
    await screen.findByText("정상 완료 100회");
    expect(screen.getByRole("button", { name: "활성화" })).toBeDisabled();
    expect(huntApi.transition).not.toHaveBeenCalled();
  });
  it("submits the reviewed rule version through the guarded transition endpoint", async () => {
    prepare();
    const reload = vi.fn().mockResolvedValue(undefined);
    vi.mocked(huntApi.transition).mockResolvedValue({
      ...rule,
      version: 4,
      body: { ...rule.body, state: "ACTIVE" },
    });
    render(<HuntOperations role="ADMIN" rules={[rule]} reload={reload} />);
    await waitFor(() =>
      expect(screen.getByRole("button", { name: "활성화" })).toBeEnabled(),
    );
    fireEvent.click(screen.getByRole("button", { name: "활성화" }));
    await waitFor(() =>
      expect(huntApi.transition).toHaveBeenCalledWith(rule, "ACTIVE"),
    );
    expect(
      await screen.findByText("규칙을 활성화했습니다."),
    ).toBeInTheDocument();
  });
  it("saves a validated lookup as an organization resource and removes duplicate lines", async () => {
    prepare();
    vi.mocked(huntApi.save).mockResolvedValue({ ...rule, kind: "lookup" });
    render(
      <HuntOperations
        role="ADMIN"
        rules={[]}
        reload={vi.fn().mockResolvedValue(undefined)}
      />,
    );
    await screen.findByText("등록 IOC · 최근 0개");
    fireEvent.change(screen.getByLabelText("룩업 값"), {
      target: { value: "10.0.0.1\n10.0.0.1\n10.0.0.2" },
    });
    expect(screen.getByLabelText("룩업 값")).toHaveValue(
      "10.0.0.1\n10.0.0.1\n10.0.0.2",
    );
    fireEvent.click(screen.getByRole("button", { name: "룩업 저장" }));
    await waitFor(() =>
      expect(huntApi.save).toHaveBeenCalledWith(
        "lookup",
        "trusted_scanners",
        { values: ["10.0.0.1", "10.0.0.2"] },
        true,
        undefined,
      ),
    );
  });
  it("keeps operational configuration read only for viewers", async () => {
    prepare();
    render(<HuntOperations role="VIEWER" rules={[rule]} reload={vi.fn()} />);
    await screen.findByText("정상 완료 10회");
    expect(
      screen.queryByRole("button", { name: "활성화" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "룩업 저장" }),
    ).not.toBeInTheDocument();
    expect(screen.getByLabelText("IOC 값")).toBeDisabled();
  });

  it("shows a scoped candidate error and retries it while other sections load independently", async () => {
    prepare();
    const reload = vi.fn().mockResolvedValue(undefined);
    vi.mocked(huntApi.findings).mockRejectedValueOnce(new Error("HTTP 500"));
    vi.mocked(huntApi.coverage).mockReturnValueOnce(new Promise(() => {}));
    render(<HuntOperations role="VIEWER" rules={[rule]} reload={reload} />);

    expect(
      await screen.findByText(/조사 후보를 불러오지 못했습니다/),
    ).toHaveTextContent("HTTP 500");
    expect(screen.getByText(/수집 가시성을 불러오는 중/)).toBeInTheDocument();
    expect(
      screen.queryByText(/수집 상태를 확인할 데이터가 없습니다/),
    ).toBeNull();
    expect(
      screen.queryByRole("heading", { name: /조사 후보 · 최근 0개/ }),
    ).toBeNull();
    expect(screen.getByText("정상 완료 10회")).toBeInTheDocument();

    fireEvent.click(
      screen.getByRole("button", { name: "조사 후보 다시 시도" }),
    );
    expect(
      await screen.findByRole("heading", { name: /조사 후보 · 최근 0개/ }),
    ).toBeInTheDocument();
    expect(huntApi.coverage).toHaveBeenCalledTimes(1);
    expect(reload).not.toHaveBeenCalled();
  });

  it("keeps the last successful coverage marked when its next request fails", async () => {
    prepare();
    vi.mocked(huntApi.coverage).mockResolvedValueOnce([
      coverageRow("edge-one"),
    ]);
    vi.mocked(huntApi.coverage).mockRejectedValueOnce(
      new Error("coverage unavailable"),
    );
    render(
      <HuntOperations
        role="VIEWER"
        rules={[]}
        reload={vi.fn().mockResolvedValue(undefined)}
      />,
    );

    await screen.findByText("edge-one");
    fireEvent.click(screen.getByRole("button", { name: "상태 새로고침" }));
    expect(
      await screen.findByText(/수집 가시성을 불러오지 못했습니다/),
    ).toHaveTextContent("마지막으로 확인한 자료를 표시합니다.");
    expect(screen.getByText("edge-one")).toBeInTheDocument();
    expect(
      screen.queryByText(/수집 상태를 확인할 데이터가 없습니다/),
    ).toBeNull();
  });

  it("keeps newer coverage when an older refresh resolves late", async () => {
    prepare();
    let completeOlder!: (rows: ReturnType<typeof coverageRow>[]) => void;
    vi.mocked(huntApi.coverage).mockResolvedValueOnce([
      coverageRow("initial-source"),
    ]);
    vi.mocked(huntApi.coverage).mockReturnValueOnce(
      new Promise((resolve) => {
        completeOlder = resolve;
      }),
    );
    vi.mocked(huntApi.coverage).mockResolvedValueOnce([
      coverageRow("newer-source"),
    ]);
    render(
      <HuntOperations
        role="VIEWER"
        rules={[]}
        reload={vi.fn().mockResolvedValue(undefined)}
      />,
    );

    await screen.findByText("initial-source");
    fireEvent.click(screen.getByRole("button", { name: "상태 새로고침" }));
    expect(screen.getByText(/수집 가시성을 불러오는 중/)).toHaveTextContent(
      "마지막으로 확인한 자료를 표시합니다.",
    );
    fireEvent.click(screen.getByRole("button", { name: "상태 새로고침" }));
    await screen.findByText("newer-source");
    await act(async () => completeOlder([coverageRow("older-source")]));
    expect(screen.getByText("newer-source")).toBeInTheDocument();
    expect(screen.queryByText("older-source")).toBeNull();
  });

  it("does not show runtime or IOC counts when their first requests fail", async () => {
    prepare();
    vi.mocked(huntApi.runtime).mockRejectedValue(new Error("runtime unavailable"));
    vi.mocked(huntApi.resources).mockRejectedValue(new Error("resources unavailable"));
    render(<HuntOperations role="ADMIN" rules={[rule]} reload={vi.fn()} />);

    expect(
      await screen.findByText(/규칙 실행 상태를 불러오지 못했습니다/),
    ).toBeInTheDocument();
    expect(screen.queryByText("정상 완료 0회")).toBeNull();
    expect(screen.getByRole("button", { name: "활성화" })).toBeDisabled();
    expect(
      screen.getByText(/조직 룩업을 불러오지 못했습니다/),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "룩업 저장" })).toBeDisabled();
    expect(screen.getByText(/등록 IOC를 불러오지 못했습니다/)).toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: /등록 IOC · 최근 0개/ }),
    ).toBeNull();
  });
});
