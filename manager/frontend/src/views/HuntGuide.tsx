import { BookOpen, ChevronDown, ChevronRight } from "lucide-react";
import { useId, useState } from "react";

const tabHints = {
  priority: "근거와 타임라인을 열어 관측 기록을 확인하세요. 사례가 비어 있으면 탐색에서 최근 1시간을 조회해 보세요.",
  explore: "기간과 관측 자산을 정해 조회하세요. 결과에서 이벤트를 열면 시각, 수집원, 기록된 값을 확인할 수 있습니다.",
  entities: "근거에서 찾은 IP, 계정 또는 연결 ID를 입력해 같은 값이 기록된 활동을 찾아보세요.",
  scenarios: "확인할 가설을 고르고 필요한 수집 필드와 실행 준비 상태를 확인하세요.",
  investigations: "저장된 조사에서 가설, 판정, 고정 증거를 확인하세요.",
  operations: "탐지 규칙의 운영 상태와 최근 실행 결과를 보고, 수집 가시성에서 데이터가 들어오는지 확인하세요.",
};

export type HuntTab = keyof typeof tabHints;

export function HuntGuide({
  tab,
  canEdit,
  onOpenTab,
}: {
  tab: HuntTab;
  canEdit: boolean;
  onOpenTab: (tab: HuntTab) => void;
}) {
  const [expanded, setExpanded] = useState(false);
  const guideId = useId();
  const steps = [
    {
      tab: "priority",
      title: "우선 조사 후보 확인",
      description: canEdit
        ? "근거와 타임라인에서 관측 자산과 시각을 확인하세요. 더 살펴볼 사례는 조사 시작을 눌러 기록으로 남길 수 있습니다."
        : "우선순위가 높은 사례에서 근거와 타임라인을 열고 관측 자산과 시각을 확인하세요.",
      action: "우선 조사 열기",
    },
    {
      tab: "explore",
      title: "관련 이벤트 찾기",
      description: "탐색에서 최근 1시간과 관측 자산을 선택하고 조회를 실행하세요. 관련 이벤트를 열어 앞뒤 맥락을 확인하세요.",
      action: "탐색 열기",
    },
    {
      tab: "investigations",
      title: canEdit ? "조사와 증거 저장" : "저장된 조사 확인",
      description: canEdit
        ? "조사 제목과 가설을 저장하세요. 탐색의 이벤트 상세에서 대상 조사를 선택한 뒤 증거 고정을 누르세요."
        : "조사를 열어 가설과 판정의 근거를 확인하세요. 고정 증거에는 당시 이벤트의 사본이 보관됩니다.",
      action: "조사 열기",
    },
  ] as const;

  return (
    <section className="hw-guide" aria-label="헌팅 사용 가이드">
      <div className="hw-guide-header">
        <BookOpen size={18} className="hw-guide-icon" aria-hidden="true" />
        <div className="hw-guide-intro">
          <h3>헌팅 시작 가이드</h3>
          <p>{tabHints[tab]}</p>
        </div>
        <button
          type="button"
          className="hw-guide-toggle"
          aria-controls={guideId}
          aria-expanded={expanded}
          onClick={() => setExpanded((value) => !value)}
        >
          단계별 가이드
          <ChevronDown size={14} aria-hidden="true" />
        </button>
      </div>
      <ol className="hw-guide-steps" id={guideId} hidden={!expanded}>
        {steps.map((step, index) => (
          <li key={step.tab}>
            <h4><span>{index + 1}.</span> {step.title}</h4>
            <p>{step.description}</p>
            <button
              type="button"
              onClick={() => {
                setExpanded(false);
                onOpenTab(step.tab);
              }}
            >
              {step.action}
              <ChevronRight size={14} aria-hidden="true" />
            </button>
          </li>
        ))}
      </ol>
    </section>
  );
}
