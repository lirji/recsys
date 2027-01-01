import { GlobalUserProvider } from './hooks/GlobalUserProvider';
import { loginOrigin } from './auth/portalLaunch';
import { useAuth } from './hooks/useAuth';
import { visitExperience } from './api/experience';
import { observeAsAdmin } from './api/observations';
import { lazy, Suspense, useEffect, useLayoutEffect, useRef } from 'react';
import PageLoadFailure from './components/PageLoadFailure';
import { App as AntdApp, Spin } from 'antd';
import { useLocation, useNavigate } from 'react-router-dom';
import AppLayout from './components/AppLayout';
import AppRoutes, { RequireAuth } from './router';
import CallbackPage from './pages/CallbackPage';
import ErrorBoundary from './components/ErrorBoundary';
import { setMessageApi } from './api/notify';
import { setRedirectToLogin } from './api/nav';

// 已登录用户无需加载演示表单。回调仍随入口提供，避免拖延兑换和清理临时参数。
const LoginPage = lazy(() => import('./pages/LoginPage'));

export default function App() {
  const { epoch, user, switching, ready } = useAuth();
  const { pathname } = useLocation();
  const previous = useRef<{ pathname: string; epoch: number; allowed: boolean }>();
  const allowed =
    ready &&
    !switching &&
    !!user?.roles.includes('ADMIN') &&
    pathname !== '/login' &&
    pathname !== '/callback' &&
    !pathname.startsWith('/me/');
  useLayoutEffect(() => {
    observeAsAdmin(allowed);
    if (!ready) return;
    const last = previous.current;
    if (last?.pathname === pathname && last.epoch === epoch && last.allowed === allowed) return;
    previous.current = { pathname, epoch, allowed };
    visitExperience(pathname, allowed);
  }, [epoch, allowed, ready, pathname]);
  const { message } = AntdApp.useApp();
  const navigate = useNavigate();

  // 把带 <App> 主题上下文的 message 实例注册给非组件模块(client.ts 的 403 提示等)。
  useEffect(() => {
    setMessageApi(message);
  }, [message]);

  // 注册 react-router 跳转,让 client.ts 的 401 拦截器能跳登录页(带 replace 不堆历史;已在 /login 则不跳)。
  useEffect(() => {
    const denied = () => navigate('/403', { replace: true });
    window.addEventListener('console-access-denied', denied);
    setRedirectToLogin((scope) => {
      if (window.location.pathname !== '/login')
        navigate('/login', {
          replace: true,
          state: {
            scope,
            from: loginOrigin(window.location),
            owner: user?.username,
          },
        });
    });
    return () => window.removeEventListener('console-access-denied', denied);
  }, [navigate, user?.username]);

  // /login 与 /callback 独立全屏(不套 AppLayout、在守卫之前处理——回调时刻还没有 user,
  // 套 RequireAuth 会被弹回 /login 形成死循环);其余路由经守卫,未登录拦回登录页。
  if (pathname === '/login') {
    return (
      <ErrorBoundary resetKey={pathname} fallback={<PageLoadFailure login />}>
        <Suspense fallback={<Spin fullscreen tip="正在加载登录页面" />}>
          <LoginPage />
        </Suspense>
      </ErrorBoundary>
    );
  }
  if (pathname === '/callback') {
    return <CallbackPage />;
  }
  // 顶层兜底边界:连外壳(AppLayout)都崩时也不至于整屏白。resetKey=路径,切页可恢复。
  return (
    <ErrorBoundary resetKey={pathname}>
      <RequireAuth>
        <GlobalUserProvider>
          <AppLayout key={epoch}>
            <AppRoutes />
          </AppLayout>
        </GlobalUserProvider>
      </RequireAuth>
    </ErrorBoundary>
  );
}
