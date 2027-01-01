import { useLayoutEffect } from 'react';
import { loginOrigin } from './auth/portalLaunch';
import { features, isolatedRank, isolatedRecall } from './config/features';
import { lazyPage } from './utils/lazyPage';
import { Suspense, useEffect, type ReactNode } from 'react';
import { Spin } from 'antd';
import { Navigate, Route, Routes, useLocation } from 'react-router-dom';
import { routeReady } from './api/experience';
import { useAuth } from './hooks/useAuth';
import { ChartSkeleton } from './components/Skeletons';
import ErrorBoundary from './components/ErrorBoundary';
import RouteStatus from './components/RouteStatus';
import { home, NAV_DESTINATIONS } from './api/nav';
import { hasAnyRole, canAccess } from './api/access';
import { personalEnabled, personalSearch } from './config/personal';
import type { Role } from './api/auth';

const StrategyOperations = lazyPage(() => import('./pages/operations/Operations'));
const AdReviews = lazyPage(() => import('./pages/adv/AdReviews'));
const Business = lazyPage(() => import('./pages/business/Business'));
const DecisionPanel = lazyPage(() => import('./components/debug/DecisionPanel'));

function diagnostic(path: string, ordinary: ReactNode, restricted = false) {
  if (features.decisionExtensions)
    return (
      <RequireRole roles={['ADMIN']}>
        <DecisionPanel path={path} />
      </RequireRole>
    );
  return restricted ? <RequireRole roles={['ADMIN']}>{ordinary}</RequireRole> : ordinary;
}

const PersonalSearch = lazyPage(() => import('./pages/me/PersonalSearch'));
const PersonalFeed = lazyPage(() => import('./pages/me/PersonalFeed'));
const Preferences = lazyPage(() => import('./pages/me/Preferences'));
const ProjectOverview = lazyPage(() => import('./pages/project/ProjectOverview'));
const User360 = lazyPage(() => import('./pages/project/User360'));
const Observability = lazyPage(() => import('./pages/project/Observability'));
const Diagnosis = lazyPage(() => import('./pages/project/Diagnosis'));
const AlertsPanel = lazyPage(() => import('./pages/project/Alerts'));
const JobDetail = lazyPage(() => import('./pages/project/JobDetail'));
const OpsConsole = lazyPage(() => import('./pages/project/OpsConsole'));
const RecommendConsole = lazyPage(() => import('./pages/online/RecommendConsole'));
const SearchConsole = lazyPage(() => import('./pages/online/SearchConsole'));
const SearchAdsConsole = lazyPage(() => import('./pages/online/SearchAdsConsole'));
const FeedConsole = lazyPage(() => import('./pages/online/FeedConsole'));
const QueryParseConsole = lazyPage(() => import('./pages/online/QueryParseConsole'));
const RecallLab = lazyPage(() => import('./pages/online/RecallLab'));
const StrategyLab = lazyPage(() => import('./pages/online/StrategyLab'));
const ExperimentConsole = lazyPage(() => import('./pages/online/ExperimentConsole'));
const BucketBoard = lazyPage(() => import('./pages/experiment/BucketBoard'));
const ColdStartInterests = lazyPage(() => import('./pages/online/ColdStartInterests'));
const AdvertiserList = lazyPage(() => import('./pages/adv/AdvertiserList'));
const Registry = lazyPage(() => import('./pages/ml/Registry'));
const Operations = lazyPage(() => import('./pages/adv/pilot/Operations'));
const AdvertiserDetail = lazyPage(() => import('./pages/adv/AdvertiserDetail'));
const AdList = lazyPage(() => import('./pages/adv/AdList'));
const AdDetail = lazyPage(() => import('./pages/adv/AdDetail'));
const AdvertiserReport = lazyPage(() => import('./pages/adv/AdvertiserReport'));
const Quality = lazyPage(() => import('./pages/project/Quality'));
const ReportsIndex = lazyPage(() => import('./pages/reports/ReportsIndex'));
const ReportViewer = lazyPage(() => import('./pages/reports/ReportViewer'));

export function RequireAuth({ children }: { children: ReactNode }) {
  const { user, ready, switching } = useAuth();
  const location = useLocation();
  if (!ready || switching) {
    return (
      <div
        style={{
          minHeight: '60vh',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'center',
        }}
      >
        <Spin size="large" />
      </div>
    );
  }
  if (!user) return <Navigate to="/login" state={{ from: loginOrigin(location) }} replace />;
  return <>{children}</>;
}

function RequireRole({ roles, children }: { roles: Role[]; children: ReactNode }) {
  const { user } = useAuth();
  if (!hasAnyRole(user?.roles, roles)) {
    return <RouteStatus kind="denied" />;
  }
  return <>{children}</>;
}

// 与懒加载页面放在同一 Suspense 边界，回退骨架不算路由就绪。
function RouteReady() {
  const { pathname } = useLocation();
  useEffect(() => routeReady(pathname), [pathname]);
  return null;
}

export default function AppRoutes() {
  const location = useLocation();
  const { user } = useAuth();
  const dest = NAV_DESTINATIONS.find(
    (d) => location.pathname === d.path || location.pathname.startsWith(d.path + '/'),
  );
  const target = home(user?.roles ?? []);
  const denied = dest && !canAccess(dest, user?.roles ?? []);
  const title = dest && !denied ? dest.label : undefined;
  useLayoutEffect(() => {
    if (title) document.title = title + ' · Recsys';
  }, [title, location.pathname]);
  // Router 会解码并忽略路径大小写，避免别名绕开菜单目的地的授权检查。
  if (!/^[/][a-z0-9-]*(?:[/]|$)/.test(location.pathname)) return <RouteStatus kind="missing" />;
  if (
    location.pathname.startsWith('/advertiser/') &&
    !/^\/advertiser\/(?:ad\/)?[1-9]\d*(?:\/|$)/.test(location.pathname) &&
    !denied
  )
    return <RouteStatus kind="object" />;
  if (dest && !canAccess(dest, user?.roles ?? []))
    return <RequireRole roles={dest.roles ?? []}>{null}</RequireRole>;
  return (
    <ErrorBoundary resetKey={location.pathname}>
      {/* 按路径切换加载边界。路由切换时旧页不能继续接收输入，同页筛选仍保留焦点。 */}
      <Suspense
        key={location.pathname}
        fallback={
          <div role="status" aria-label="正在加载页面" style={{ margin: 20 }}>
            <ChartSkeleton height={360} />
          </div>
        }
      >
        <Routes>
          <Route
            path="/"
            element={
              target === '/' ? <RouteStatus kind="empty" /> : <Navigate to={target} replace />
            }
          />

          {personalEnabled && <Route path="/me/feed" element={<PersonalFeed />} />}
          {personalSearch && <Route path="/me/search" element={<PersonalSearch />} />}
          {personalEnabled && <Route path="/me/preferences" element={<Preferences />} />}
          {['/search-ops', '/strategies', '/recommendation-quality'].map((path) => (
            <Route
              key={path}
              path={path}
              element={
                <RequireRole roles={['ADMIN']}>
                  {features.operations ? <StrategyOperations /> : <RouteStatus kind="closed" />}
                </RequireRole>
              }
            />
          ))}
          {['/dashboard', '/items', '/items/:id', '/users', '/events', '/audit'].map((path) => (
            <Route
              key={path}
              path={path}
              element={
                <RequireRole roles={['ADMIN']}>
                  {features.business ? (
                    <Business key={location.key} />
                  ) : (
                    <RouteStatus kind="closed" />
                  )}
                </RequireRole>
              }
            />
          ))}
          <Route path="/overview" element={<ProjectOverview />} />
          <Route path="/user360" element={<User360 key={location.key} />} />
          <Route
            path="/observability"
            element={
              <RequireRole roles={['ADMIN']}>
                <Observability />
              </RequireRole>
            }
          />
          <Route
            path="/diagnosis"
            element={
              <RequireRole roles={['ADMIN']}>
                <Diagnosis />
              </RequireRole>
            }
          />
          <Route
            path="/alerts"
            element={
              <RequireRole roles={['ADMIN']}>
                <AlertsPanel />
              </RequireRole>
            }
          />
          <Route
            path="/ops/runs/:runId"
            element={
              <RequireRole roles={['ADMIN']}>
                <JobDetail />
              </RequireRole>
            }
          />
          {features.registry &&
            (['features', 'models'] as const).flatMap((kind) =>
              ['/' + kind, '/' + kind + '/:id/versions/:version'].map((path) => (
                <Route
                  key={path}
                  path={path}
                  element={
                    <RequireRole roles={['ADMIN']}>
                      <Registry kind={kind} />
                    </RequireRole>
                  }
                />
              )),
            )}
          <Route
            path="/ops"
            element={
              <RequireRole roles={['ADMIN']}>
                <OpsConsole />
              </RequireRole>
            }
          />

          <Route path="/recommend" element={diagnostic('/recommend', <RecommendConsole />)} />
          <Route path="/search" element={diagnostic('/search', <SearchConsole />)} />
          <Route path="/search-ads" element={diagnostic('/search-ads', <SearchAdsConsole />)} />
          <Route path="/feed" element={diagnostic('/feed', <FeedConsole />)} />
          <Route path="/query" element={<QueryParseConsole />} />
          <Route
            path="/recall-lab"
            element={diagnostic('/recall-lab', <RecallLab />, isolatedRecall)}
          />
          <Route
            path="/strategy-lab"
            element={diagnostic('/strategy-lab', <StrategyLab />, isolatedRank)}
          />
          <Route
            path="/experiment"
            element={
              <RequireRole roles={['ADMIN']}>
                <ExperimentConsole />
              </RequireRole>
            }
          />
          <Route
            path="/bucket-board"
            element={
              <RequireRole roles={['ADMIN']}>
                <BucketBoard />
              </RequireRole>
            }
          />
          <Route
            path="/user-interests"
            element={
              <RequireRole roles={['ADMIN']}>
                <ColdStartInterests />
              </RequireRole>
            }
          />

          {features.adReviews && (
            <Route
              path="/ad-reviews"
              element={
                <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                  <AdReviews />
                </RequireRole>
              }
            />
          )}
          <Route
            path="/advertiser"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <AdvertiserList />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/ad/:adId"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <AdDetail />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/:id"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <AdvertiserDetail />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/:id/campaigns"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <Operations area="campaigns" />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/:id/campaigns/:campaignId"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <Operations area="campaigns" />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/:id/campaigns/:campaignId/groups/:groupId"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <Operations area="campaigns" />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/:id/simulation"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <Operations area="simulation" />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/:id/conversions"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <Operations area="conversions" />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/:id/finance"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <Operations area="finance" />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/:id/report"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <AdvertiserReport />
              </RequireRole>
            }
          />
          <Route
            path="/advertiser/:advId/ads"
            element={
              <RequireRole roles={['ADMIN', 'ADVERTISER']}>
                <AdList />
              </RequireRole>
            }
          />

          <Route
            path="/data-quality"
            element={
              <RequireRole roles={['ADMIN']}>
                {features.quality ? <Quality /> : <RouteStatus kind="closed" />}
              </RequireRole>
            }
          />
          <Route
            path="/reports"
            element={
              <RequireRole roles={['ADMIN']}>
                <ReportsIndex />
              </RequireRole>
            }
          />
          <Route
            path="/reports/:category"
            element={
              <RequireRole roles={['ADMIN']}>
                <ReportViewer />
              </RequireRole>
            }
          />

          <Route path="/403" element={<RouteStatus kind="denied" />} />
          <Route
            path="*"
            element={
              <RouteStatus
                kind={
                  /^\/(?:me\/(?:feed|search|preferences)|features|models|dashboard|items|users|events|audit|preview|quality|strategies|search-ops|recommendation-quality|review-queue)$/.test(
                    location.pathname,
                  )
                    ? 'closed'
                    : 'missing'
                }
              />
            }
          />
        </Routes>
        <RouteReady />
      </Suspense>
    </ErrorBoundary>
  );
}
