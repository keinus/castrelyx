import { lazy, Suspense, useCallback, useEffect, useMemo, useState } from 'react';
import { api, bootstrap as loadBootstrap } from './lib/api';
import type { AlertRow, Asset, BootstrapState, DashboardSummary, Role } from './lib/types';
import type { HuntResource } from './lib/huntApi';
import { menuItemsForRole, type MenuItem } from './lib/uiModel';
import { AgentDashboardView } from './views/AgentDashboardView';
import { SecurityHuntView } from './views/SecurityHuntView';
import { AlertsView } from './views/AlertsView';
import { IncidentInbox, SharedIncidentDetails, incidentIdFromHash, incidentRoutes, isIncidentHash } from './views/IncidentInbox';
import { PriorityCases } from './views/PriorityCases';
import { ViewFrame } from './components/ViewFrame';
import { useIncidentInbox, type IncidentInboxState } from './lib/useIncidentInbox';
import { AssetsView } from './views/AssetsView';
import { CastrelSignView } from './views/CastrelSignView';
import { LoginView } from './views/LoginView';
import { LogparserView } from './views/LogparserView';
import { OverviewView } from './views/OverviewView';
import { SetupView } from './views/SetupView';
import { SettingsView } from './views/SettingsView';
import { SnmpDashboardView } from './views/SnmpDashboardView';
import { TrafficView } from './views/TrafficView';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from './components/ui/card';
import { Button } from './components/ui/button';
import { CommandShell } from './components/CommandShell';
import { OnCallNotifications } from './components/OnCallNotifications';
import './styles.css';
import './command-center.css';
import './command-details.css';

type AppProps = {
  bootstrap?: BootstrapState;
};

const fallbackSummary: DashboardSummary = {
  activeAssets: 0,
  criticalAlerts: 0,
  agentHealth: { healthy: 0, stale: 0 },
  snmpPollHealth: { success: 0, failure: 0 }
};

const fallbackAlerts: AlertRow[] = [];
const fallbackAssets: Asset[] = [];
const kst = 'ko-KR';
const NetworkTopologyView = lazy(() => import('./views/NetworkTopologyView'));

function hasTopologyUrl() {
  return new URLSearchParams(window.location.search).get('view') === 'topology';
}

function syncWorkspaceUrl(topology: boolean, incidentHash = '') {
  const url = new URL(window.location.href);
  if (incidentHash || isIncidentHash(url.hash)) url.hash = incidentHash;
  if (topology) url.searchParams.set('view', 'topology');
  else if (hasTopologyUrl()) {
    url.searchParams.delete('view');
    url.searchParams.delete('router');
    url.searchParams.delete('topology');
  }
  if (url.href !== window.location.href) window.history.pushState(null, '', url);
}

function getErrorMessage(error: unknown): string {
  if (error instanceof Error) {
    return error.message;
  }
  return '요청 처리 중 오류가 발생했습니다.';
}

function toSyncText(value: Date | null) {
  if (!value) {
    return '미동기화';
  }
  return new Intl.DateTimeFormat(kst, {
    dateStyle: 'short',
    timeStyle: 'short'
  }).format(value);
}

function focusViewHeadingAfterCommit() {
  window.requestAnimationFrame(() => {
    window.requestAnimationFrame(() => {
      document.querySelector<HTMLElement>('.command-view-header h2, .overview-action-rail h2')?.focus();
    });
  });
}

export default function App({ bootstrap }: AppProps) {
  const [boot, setBoot] = useState<BootstrapState | null>(bootstrap ?? null);
  const [incidentHash, setIncidentHash] = useState(() => window.location.hash);
  const [active, setActive] = useState(() => isIncidentHash(window.location.hash) ? 'alerts' : hasTopologyUrl() ? 'topology' : 'overview');
  const inbox = useIncidentInbox(boot?.authenticated ? JSON.stringify([boot.user?.id, boot.user?.username, boot.user?.role]) : null);
  const [assetToOpen, setAssetToOpen] = useState('');
  const [investigationToOpen, setInvestigationToOpen] = useState<{ user: BootstrapState['user']; item: HuntResource } | null>(null);
  const [summary, setSummary] = useState<DashboardSummary>(fallbackSummary);
  const [assets, setAssets] = useState<Asset[]>(fallbackAssets);
  const [alerts, setAlerts] = useState<AlertRow[]>(fallbackAlerts);
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);
  const [refreshing, setRefreshing] = useState(false);
  const [bootLoading, setBootLoading] = useState(!bootstrap);
  const [bootError, setBootError] = useState<string | null>(null);
  const [authBusy, setAuthBusy] = useState(false);
  const [workspaceError, setWorkspaceError] = useState<string | null>(null);
  const [authError, setAuthError] = useState<string | null>(null);
  const [menuSearch, setMenuSearch] = useState('');
  const [lastUpdatedAt, setLastUpdatedAt] = useState<Date | null>(null);

  const loadBootstrapState = useCallback(async () => {
    if (bootstrap) {
      setBoot(bootstrap);
      setBootError(null);
      setBootLoading(false);
      return;
    }
    setBootLoading(true);
    setBootError(null);
    try {
      const next = await loadBootstrap();
      setBoot(next);
    } catch (error) {
      setBoot(null);
      setBootError(getErrorMessage(error));
    } finally {
      setBootLoading(false);
    }
  }, [bootstrap]);

  useEffect(() => {
    void loadBootstrapState();
  }, [loadBootstrapState]);

  useEffect(() => {
    function onLocationChange() {
      const hash = window.location.hash;
      if (hash && !isIncidentHash(hash)) return;
      setIncidentHash(hash);
      setActive(current => isIncidentHash(hash) ? 'alerts' : hasTopologyUrl() ? 'topology' : current === 'topology' || current === 'alerts' ? 'overview' : current);
    }
    window.addEventListener('popstate', onLocationChange);
    window.addEventListener('hashchange', onLocationChange);
    return () => {
      window.removeEventListener('popstate', onLocationChange);
      window.removeEventListener('hashchange', onLocationChange);
    };
  }, []);

  const loadWorkspace = useCallback(async () => {
    if (!boot?.authenticated) {
      return;
    }
    setWorkspaceError(null);
    setRefreshing(true);
    const [summaryResult, assetsResult, alertsResult] = await Promise.allSettled([
      api.overview(),
      api.assets(),
      api.alerts()
    ]);
    const failedMessages: string[] = [];
    if (summaryResult.status === 'fulfilled') {
      setSummary(summaryResult.value);
    } else {
      failedMessages.push(`요약: ${getErrorMessage(summaryResult.reason)}`);
      setSummary(fallbackSummary);
    }
    if (assetsResult.status === 'fulfilled') {
      setAssets(assetsResult.value);
    } else {
      failedMessages.push(`자산: ${getErrorMessage(assetsResult.reason)}`);
      setAssets(fallbackAssets);
    }
    if (alertsResult.status === 'fulfilled') {
      setAlerts(alertsResult.value);
    } else {
      failedMessages.push(`알림: ${getErrorMessage(alertsResult.reason)}`);
      setAlerts(fallbackAlerts);
    }
    setWorkspaceError(failedMessages.length ? failedMessages.join(' / ') : null);
    setLastUpdatedAt(new Date());
    setRefreshing(false);
  }, [boot?.authenticated]);

  useEffect(() => {
    void loadWorkspace();
  }, [loadWorkspace]);

  const surface = boot ? (boot.setupRequired ? 'setup' : boot.authenticated ? 'console' : 'login') : 'login';

  async function createAdmin(payload: { username: string; password: string; displayName?: string }) {
    setAuthBusy(true);
    setAuthError(null);
    try {
      await api.createAdmin(payload);
      setBoot({ setupRequired: false, authenticated: false });
    } catch (error) {
      setAuthError(getErrorMessage(error));
    } finally {
      setAuthBusy(false);
    }
  }

  async function login(payload: { username: string; password: string }) {
    setAuthBusy(true);
    setAuthError(null);
    try {
      const session = await api.login(payload);
      setBoot({ setupRequired: false, authenticated: true, user: session.user });
    } catch (error) {
      setAuthError(getErrorMessage(error));
      setBootError('인증에 실패했습니다.');
    } finally {
      setAuthBusy(false);
    }
  }

  async function logout() {
    try {
      await api.logout();
      setBoot({ setupRequired: false, authenticated: false });
      setWorkspaceError(null);
      setAuthError(null);
      setMenuSearch('');
      setAssetToOpen('');
      setInvestigationToOpen(null);
      syncWorkspaceUrl(false);
      setIncidentHash('');
      setActive('overview');
    } catch (error) {
      setWorkspaceError(getErrorMessage(error));
    }
  }

  async function createAsset(payload: { name: string; assetType: string; managementIp?: string; location?: string; description?: string }) {
    try {
      const created = await api.createAsset(payload);
      setAssets((current) => [created, ...current]);
      return created;
    } catch (error) {
      setWorkspaceError(getErrorMessage(error));
      return Promise.reject(error);
    }
  }

  async function updateAsset(id: number, payload: { name: string; location?: string; description?: string }) {
    try {
      const updated = await api.updateAsset(id, payload);
      setAssets((current) => current.map((asset) => (asset.id === id ? updated : asset)));
      return updated;
    } catch (error) {
      setWorkspaceError(getErrorMessage(error));
      return Promise.reject(error);
    }
  }

  async function deleteAsset(id: number) {
    try {
      await api.deleteAsset(id);
      setAssets((current) => current.filter((asset) => asset.id !== id));
    } catch (error) {
      setWorkspaceError(getErrorMessage(error));
      return Promise.reject(error);
    }
  }

  async function updateAlert(id: number, action: 'acknowledge' | 'resolve') {
    try {
      const updated = action === 'acknowledge'
        ? await api.acknowledgeAlert(id)
        : await api.resolveAlert(id);
      setAlerts((current) => current.map((alert) => (alert.id === id ? updated : alert)));
    } catch (error) {
      setWorkspaceError(getErrorMessage(error));
      return Promise.reject(error);
    }
  }

  async function openLogparserUi() {
    const popup = window.open('about:blank', '_blank');
    if (popup) {
      popup.opener = null;
    }
    try {
      const links = await api.logparserLinks();
      const url = links.find((link) => link.url.trim().length > 0)?.url;
      if (url && popup) {
        popup.location.href = url;
        return;
      }
      if (url) {
        window.open(url, '_blank', 'noopener,noreferrer');
        return;
      }
      popup?.close();
      syncWorkspaceUrl(false);
      setActive('logparser');
      focusViewHeadingAfterCommit();
    } catch {
      popup?.close();
      syncWorkspaceUrl(false);
      setActive('logparser');
      focusViewHeadingAfterCommit();
    }
  }

  function openMenuItem(itemId: string, assetUid = '', investigation?: HuntResource) {
    const operationalAlerts = itemId === 'operational-alerts';
    if (operationalAlerts) itemId = 'alerts';
    const menu = menuItemsForRole(boot?.user?.role ?? 'VIEWER');
    if (!menu.some((item) => item.id === itemId)) {
      return;
    }
    if (itemId === 'logparser') {
      void openLogparserUi();
      setMobileMenuOpen(false);
      return;
    }
    setAssetToOpen(assetUid);
    setInvestigationToOpen(investigation ? { user: boot?.user, item: investigation } : null);
    const hash = itemId === 'alerts' ? (operationalAlerts ? incidentRoutes.operational : incidentRoutes.inbox) : '';
    if (hash === incidentRoutes.inbox) inbox.filter('');
    syncWorkspaceUrl(itemId === 'topology', hash);
    setIncidentHash(hash);
    setActive(itemId);
    setMobileMenuOpen(false);
    focusViewHeadingAfterCommit();
  }

  function navigateIncident(hash: string) {
    syncWorkspaceUrl(false, hash);
    setIncidentHash(hash);
    setActive('alerts');
    setMobileMenuOpen(false);
  }

  // Hooks must run during bootstrap, login, and the authenticated console alike.
  const role = boot?.user?.role ?? 'VIEWER';
  const menu = useMemo(() => menuItemsForRole(role), [role]);
  const activeItem = menu.find((item) => item.id === active) ?? menu.find((item) => item.id === 'overview') ?? menu[0];
  const activeView = activeItem?.id ?? 'overview';
  const normalizedSearch = menuSearch.trim().toLowerCase();
  const availableMenu = useMemo(
    () => menu.filter((item) => (
      item.id === activeView ||
      item.label.toLowerCase().includes(normalizedSearch) ||
      item.id.toLowerCase().includes(normalizedSearch)
    )),
    [activeView, menu, normalizedSearch]
  );
  useEffect(() => {
    if (!menu.some((item) => item.id === active)) {
      setActive(menu[0]?.id ?? 'overview');
    }
  }, [menu, active]);

  if (bootLoading || !boot) {
    return (
      <main className="grid min-h-screen place-items-center bg-muted/30 px-4">
        <Card className="mx-auto w-full max-w-md">
          <CardHeader>
            <CardTitle>Castrelyx Manager</CardTitle>
            <CardDescription>
              {bootLoading ? '콘솔 구성 요소와 인증 상태를 확인 중입니다.' : '서버 연결 확인에 실패했습니다.'}
            </CardDescription>
          </CardHeader>
          <CardContent className="flex flex-col gap-3">
            {bootError ? <p className="text-sm text-destructive">{bootError}</p> : <p className="text-sm text-muted-foreground">잠시만 기다려 주세요.</p>}
            <Button
              className="w-full"
              onClick={() => void loadBootstrapState()}
              variant={bootError ? 'destructive' : 'outline'}
            >
              {bootLoading ? '재시도 중...' : '다시 시도'}
            </Button>
          </CardContent>
        </Card>
      </main>
    );
  }

  if (surface === 'setup') {
    return <SetupView onCreate={createAdmin} errorMessage={authError} disabled={authBusy} />;
  }

  if (surface === 'login') {
    return <LoginView onLogin={login} errorMessage={authError} disabled={authBusy} />;
  }

  return (
    <CommandShell
      active={activeView}
      menu={availableMenu}
      query={menuSearch}
      onSearch={setMenuSearch}
      onNavigate={openMenuItem}
      mobileOpen={mobileMenuOpen}
      onMobileOpen={setMobileMenuOpen}
      username={boot.user?.username ?? 'viewer'}
      role={role}
      summary={summary}
      openIncidents={inbox.page?.openCount}
      onCallControls={<OnCallNotifications key={JSON.stringify([boot.user?.id, boot.user?.username, role])}
        userKey={JSON.stringify([boot.user?.id, boot.user?.username])} page={inbox.notificationPage}
        onOpen={hash => {
          if (hash === incidentRoutes.inbox) inbox.filter('OPEN');
          navigateIncident(hash);
          focusViewHeadingAfterCommit();
        }} />}
      refreshing={refreshing}
      updatedAt={toSyncText(lastUpdatedAt)}
      error={workspaceError}
      onRefresh={() => { inbox.refresh(); void loadWorkspace(); }}
      onLogout={() => void logout()}
    >
      <ViewSwitch
        key={JSON.stringify([boot.user?.id, boot.user?.username, role])}
        active={activeView}
        incidentHash={incidentHash}
        inbox={inbox}
        navigateIncident={navigateIncident}
        assetToOpen={assetToOpen}
        investigationToOpen={investigationToOpen?.user === boot.user ? investigationToOpen?.item : undefined}
        role={role}
        username={boot.user?.username ?? 'viewer'}
        navigationItems={menu}
        summary={summary}
        assets={assets}
        alerts={alerts}
        onAlertsLoaded={setAlerts}
        onNavigate={openMenuItem}
        onCreateAsset={createAsset}
        onUpdateAsset={updateAsset}
        onDeleteAsset={deleteAsset}
        onAcknowledgeAlert={(id) => updateAlert(id, 'acknowledge')}
        onResolveAlert={(id) => updateAlert(id, 'resolve')}
      />
    </CommandShell>
  );
}

function ViewSwitch({
  active,
  incidentHash,
  inbox,
  navigateIncident,
  assetToOpen,
  investigationToOpen,
  role,
  username,
  navigationItems,
  summary,
  assets,
  alerts,
  onAlertsLoaded,
  onNavigate,
  onCreateAsset,
  onUpdateAsset,
  onDeleteAsset,
  onAcknowledgeAlert,
  onResolveAlert
}: {
  active: string;
  incidentHash: string;
  inbox: IncidentInboxState;
  navigateIncident: (hash: string) => void;
  assetToOpen: string;
  investigationToOpen?: HuntResource;
  role: Role;
  username: string;
  navigationItems: MenuItem[];
  summary: DashboardSummary;
  assets: Asset[];
  alerts: AlertRow[];
  onAlertsLoaded: (rows: AlertRow[]) => void;
  onNavigate: (id: string, assetUid?: string, investigation?: HuntResource) => void;
  onCreateAsset: (payload: { name: string; assetType: string; managementIp?: string; location?: string; description?: string }) => Promise<Asset | void>;
  onUpdateAsset: (id: number, payload: { name: string; location?: string; description?: string }) => Promise<Asset | void>;
  onDeleteAsset: (id: number) => Promise<void>;
  onAcknowledgeAlert: (id: number) => Promise<void>;
  onResolveAlert: (id: number) => Promise<void>;
}) {
  const props = useMemo(() => ({ role }), [role]);
  const openInvestigation = (item: HuntResource) => onNavigate('agentLogs', '', item);
  const openAsset = (assetUid: string) => onNavigate('assets', assetUid);
  switch (active) {
    case 'assets':
      return <AssetsView key={assetToOpen} initialAssetUid={assetToOpen} role={props.role} assets={assets} onOpenInvestigation={openInvestigation} onCreate={onCreateAsset} onUpdate={onUpdateAsset} onDelete={onDeleteAsset} />;
    case 'traffic':
      return <TrafficView />;
    case 'topology':
      return <Suspense fallback={<p className="notice" role="status">토폴로지를 불러오는 중입니다.</p>}>
        <NetworkTopologyView username={username} assets={assets} alerts={alerts} onOpenAsset={assetUid => onNavigate('assets', assetUid)} />
      </Suspense>;
    case 'agent':
      return <AgentDashboardView role={role} />;
    case 'agentLogs':
      return <SecurityHuntView assets={assets} role={role} onOpenAsset={openAsset} initialInvestigation={investigationToOpen} />;
    case 'snmp':
      return <SnmpDashboardView role={role} />;
    case 'alerts': {
      const id = incidentIdFromHash(incidentHash);
      const section = incidentHash === incidentRoutes.operational ? 'operational' : incidentHash === incidentRoutes.priority ? 'priority' : 'inbox';
      const activeOperational = alerts.filter(alert => alert.status === 'ACTIVE').length;
      const titles = { inbox: '공용 보안 사건함', operational: '운영 알림', priority: '우선 조사' };
      const subtitles = {
        inbox: '자동 헌팅이 발행한 공용 사건의 현재 판정, 근거와 당직 대응 상태를 확인합니다.',
        operational: '자산과 서비스에서 발생한 알림을 확인하고 처리합니다.',
        priority: '관측된 근거를 검토하고 조사할 사례를 선택합니다.',
      };
      return <ViewFrame title={titles[section]} subtitle={subtitles[section]}>
        <nav className="incident-nav" aria-label="인시던트 메뉴">
          {([['inbox', '보안 사건'], ['operational', '운영 알림'], ['priority', '우선 조사']] as const).map(([key, label]) =>
            <button key={key} type="button" aria-current={section === key ? 'page' : undefined}
              aria-description={key === 'operational' && activeOperational ? `진행 중 ${activeOperational}건` : undefined}
              onClick={() => navigateIncident(incidentRoutes[key])}>
              {label}{key === 'operational' && activeOperational > 0 ? <span className="incident-operational-count" aria-hidden="true">{activeOperational}</span> : null}
            </button>)}
        </nav>
        {section === 'operational' ? <AlertsView role={role} alerts={alerts} onAlertsLoaded={onAlertsLoaded} onAcknowledge={onAcknowledgeAlert} onResolve={onResolveAlert} />
          : section === 'priority' ? <PriorityCases role={role} assets={assets} onOpenAsset={openAsset} onOpenInvestigation={openInvestigation} />
          : id ? <SharedIncidentDetails key={id} id={id} role={role} inbox={inbox} assets={assets} onOpenAsset={openAsset} onBack={() => navigateIncident(incidentRoutes.inbox)} />
          : <IncidentInbox inbox={inbox} navigate={navigateIncident} />}
      </ViewFrame>;
    }
    case 'castrelsign':
      return <CastrelSignView role={props.role} />;
    case 'logparser':
      return <LogparserView />;
    case 'settings':
      return <SettingsView role={role} username={username} />;
    default:
      return (
        <OverviewView
          summary={summary}
          alerts={alerts}
          assets={assets}
          username={username}
          navigationItems={navigationItems}
          onNavigate={onNavigate}
          onAcknowledgeAlert={onAcknowledgeAlert}
        />
      );
  }
}
