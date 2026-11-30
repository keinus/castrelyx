import { lazy, Suspense, useState } from 'react';
import { Activity, Radar, Wrench } from 'lucide-react';
import { ViewFrame } from '../components/ViewFrame';
import type { HuntResource } from '../lib/huntApi';
import type { Asset, Role } from '../lib/types';
import { AutonomousHunt } from './AutonomousHunt';
import './hunt-workbench.css';
import './autonomous-hunt.css';

const HuntAnalysisTools = lazy(async () => ({ default: (await import('./HuntAnalysisTools')).HuntAnalysisTools }));
const sections = [
  { key: 'results', label: '자동 헌팅 결과', icon: Radar },
  { key: 'activity', label: '헌팅 활동', icon: Activity },
  { key: 'tools', label: '분석 도구', icon: Wrench },
] as const;
type Section = typeof sections[number]['key'];
type WorkbenchProps = {
  assets: Asset[]; role: Role; onLegacy: () => void; onOpenAsset?: (uid: string) => void; initialInvestigation?: HuntResource;
};

export function HuntWorkbench(props: WorkbenchProps) {
  return <Workspace key={props.role} {...props} />;
}

function Workspace({ assets, role, onLegacy, onOpenAsset, initialInvestigation }: WorkbenchProps) {
  const [section, setSection] = useState<Section>(initialInvestigation ? 'tools' : 'results');
  const [toolsVisited, setToolsVisited] = useState(Boolean(initialInvestigation));
  const [investigation, setInvestigation] = useState(initialInvestigation);
  function show(next: Section) {
    if (next === 'tools') setToolsVisited(true);
    setSection(next);
  }
  function showInvestigation(item: HuntResource) {
    setInvestigation(item);
    show('tools');
  }
  return <ViewFrame title="위협 헌팅" className="hunt-workspace-v2"
    subtitle="Castrelyx가 서버에서 수행한 조사 결과입니다. 자동 헌팅은 화면을 닫은 뒤에도 근거를 추적하고 P1 사건을 설정된 당직 수신처에 알립니다.">
    <nav className="hunt-main-tabs" aria-label="헌팅 작업 공간">
      {sections.map(({ key, label, icon: Icon }) => <button key={key} type="button" aria-current={section === key ? 'page' : undefined}
        onClick={() => show(key)}><Icon size={16} aria-hidden="true" />{label}</button>)}
    </nav>
    {section !== 'tools' && <AutonomousHunt section={section} onSectionChange={show} assets={assets} onOpenAsset={onOpenAsset}
      onOpenInvestigation={role === 'VIEWER' ? undefined : showInvestigation} />}
    {toolsVisited && <div hidden={section !== 'tools'} className="hunt-analysis-tools">
      <Suspense fallback={<p role="status">분석 도구를 불러오는 중입니다.</p>}>
        <HuntAnalysisTools assets={assets} role={role} onLegacy={onLegacy} initialInvestigation={investigation} />
      </Suspense>
    </div>}
  </ViewFrame>;
}
