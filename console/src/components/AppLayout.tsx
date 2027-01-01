import { features, isolatedRecall, isolatedRank } from '../config/features';
import { showApiError } from '../api/errors';
import { useEffect, useMemo, useState, type ReactNode } from 'react';
import {
  App,
  Avatar,
  Button,
  Divider,
  Dropdown,
  Drawer,
  Grid,
  Layout,
  Menu,
  Select,
  Space,
  Spin,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import {
  AlertOutlined,
  ApiOutlined,
  AppstoreOutlined,
  BarChartOutlined,
  BulbOutlined,
  CloudServerOutlined,
  ControlOutlined,
  DashboardOutlined,
  MedicineBoxOutlined,
  CheckOutlined,
  DiffOutlined,
  DollarOutlined,
  DownOutlined,
  ExperimentOutlined,
  HeartOutlined,
  PartitionOutlined,
  LogoutOutlined,
  MenuFoldOutlined,
  MenuUnfoldOutlined,
  SearchOutlined,
  ShopOutlined,
  ThunderboltOutlined,
  UserOutlined,
} from '@ant-design/icons';
import { useLocation, useNavigate } from 'react-router-dom';
import { useGlobalUser } from '../hooks/useGlobalUser';
import { useAuth } from '../hooks/useAuth';
import { DEMO_USERS, getCurrentUser, type Role } from '../api/auth';
import { NAV_DESTINATIONS, showsDebugContext } from '../api/nav';
import { canAccess } from '../api/access';
import { DEMO_USER_META, ROLE_META } from '../auth/roleMeta';
import { lazy, Suspense } from 'react';
import { openCommandPalette, useCommandPalette } from '../hooks/useCommandPalette';
import { BRAND, SURFACE, LAYOUT, rgba } from '../theme/tokens';

// 仅调试栏和开户弹窗需要数字控件，避免登录及只读列表加载其依赖。
const InputNumber = lazy(() => import('antd/es/input-number'));

const { Header, Sider, Content } = Layout;
const { useBreakpoint } = Grid;

// 外壳作用域样式(.shell-*):侧边栏渐变字 brand + 顶栏吸顶阴影。AppLayout 单实例,故内联 <style> 只注入一次。
const SHELL_CSS = `
.shell-brand{padding:16px 20px 14px;display:flex;align-items:center;gap:10px;border-bottom:1px solid #f0f0f0;}
.shell-logo-badge{
  width:28px;height:28px;border-radius:9px;flex:0 0 auto;
  display:inline-flex;align-items:center;justify-content:center;font-size:15px;
  background:linear-gradient(135deg, ${rgba(BRAND, 0.16)}, rgba(6,182,212,0.16));
  border:1px solid ${rgba(BRAND, 0.28)};
}
.shell-logo{
  font-size:17px;font-weight:800;letter-spacing:.3px;
  background:linear-gradient(120deg, ${BRAND}, #6366f1, #06b6d4);
  -webkit-background-clip:text;background-clip:text;
  -webkit-text-fill-color:transparent;color:transparent;
}
.shell-brand--collapsed{justify-content:center;padding-inline:0;}
.shell-header{
  position:sticky;top:0;z-index:10;
  box-shadow:0 1px 8px -3px rgba(20,40,90,0.14);
}
.shell-fold{
  font-size:17px;color:#5b6b86;
}
.shell-fold:hover{color:${BRAND};}
/* 选中项左侧强调条,给菜单更多色彩识别度 */
.shell-sider .ant-menu-item{position:relative;}
.shell-sider .ant-menu-item-selected::before{
  content:'';position:absolute;left:0;top:6px;bottom:6px;width:3px;
  border-radius:0 3px 3px 0;background:${BRAND};
}
/* 收起成图标栏时:隐藏分组标题,让它是干净的图标轨 */
.shell-sider .ant-menu-inline-collapsed .ant-menu-item-group-title{display:none;}
`;

// 按角色重划的 5 大域导航:在线链路 / 实验与增长 / 广告平台 / 数据与模型 / 平台运维。
// 目的地清单从 api/nav.ts 的 NAV_DESTINATIONS 派生 —— 与命令面板(⌘K)「同源」,只在此处补图标(视觉)。
// label 用纯文本(非 <Link>):导航走 Menu onClick→navigate(key),这样收起成图标栏时点图标也能跳转,
// 且收起态的悬浮 tooltip 直接用 label 文本,干净。
const NAV_ICON: Record<string, ReactNode> = {
  '/me/feed': <HeartOutlined />,
  '/me/search': <SearchOutlined />,
  '/me/preferences': <ControlOutlined />,
  '/dashboard': <DashboardOutlined />,
  '/items': <ControlOutlined />,
  '/users': <UserOutlined />,
  '/events': <ApiOutlined />,
  '/audit': <SearchOutlined />,
  '/overview': <DashboardOutlined />,
  '/user360': <UserOutlined />,
  '/observability': <ApiOutlined />,
  '/diagnosis': <MedicineBoxOutlined />,
  '/alerts': <AlertOutlined />,
  '/ops': <ControlOutlined />,
  '/recommend': <ThunderboltOutlined />,
  '/search': <SearchOutlined />,
  '/search-ads': <DollarOutlined />,
  '/feed': <AppstoreOutlined />,
  '/query': <BulbOutlined />,
  '/recall-lab': <PartitionOutlined />,
  '/strategy-lab': <DiffOutlined />,
  '/experiment': <ExperimentOutlined />,
  '/bucket-board': <BarChartOutlined />,
  '/user-interests': <HeartOutlined />,
  '/ad-reviews': <ShopOutlined />,
  '/advertiser': <ShopOutlined />,
  '/reports': <BarChartOutlined />,
};

// 分组展示顺序(= 侧边菜单分区顺序)。必须与 nav.ts 的 group 值逐字一致。
const GROUP_ORDER = [
  '首页',
  '用户与内容',
  '推荐与搜索',
  '实验与增长',
  '广告平台',
  '数据与模型',
  '平台运维',
  '个人空间',
] as const;

const GROUP_ICON: Record<(typeof GROUP_ORDER)[number], ReactNode> = {
  个人空间: <UserOutlined />,
  首页: NAV_ICON['/overview'],
  用户与内容: <UserOutlined />,
  推荐与搜索: <ApiOutlined />,
  实验与增长: <ExperimentOutlined />,
  广告平台: <ShopOutlined />,
  数据与模型: <BarChartOutlined />,
  平台运维: <CloudServerOutlined />,
};

function buildMenuItems(roles: Role[], review: boolean) {
  return GROUP_ORDER.map((g) => ({
    key: `grp-${g}`,
    label: g,
    icon: GROUP_ICON[g],
    children: NAV_DESTINATIONS.filter(
      (d) => d.group === g && canAccess(d, roles) && (d.path !== '/ad-reviews' || review),
    ).map((d) => ({
      key: d.path,
      icon: NAV_ICON[d.path],
      label: d.label,
    })),
  })).filter((g) => g.children.length > 0);
}

const SCENES = ['feed', 'search', 'detail', 'related'];

/**
 * 身份切换器:头像 chip 触发 + Dropdown 自定义面板。切 admin/advertiser/user 演示 RBAC。
 * 放在 Header 右侧现有 userId/scene 之后,不干扰调试用户(userId 是「被推荐的用户」,这里是「登录身份」)。
 */
function IdentitySwitcher() {
  const { user, mode, switching, switchUser, logout } = useAuth();
  const { message } = App.useApp();
  const screens = useBreakpoint();
  const navigate = useNavigate();
  const [open, setOpen] = useState(false);

  const currentRole: Role = user?.roles?.[0] ?? 'USER';
  const meta = ROLE_META[currentRole];
  const compact = !screens.md; // 窄屏:只保留头像 + 角色 Tag
  // oidc 统一登录下不能随意切身份(真实账号),隐藏 demo 切换区,面板只留当前身份 + 登出。
  const showDemoSwitch = mode === 'legacy';

  const handleSwitch = async (username: string) => {
    if (switching) return; // 切换中禁止重复触发
    setOpen(false);
    try {
      await switchUser(username);
      const u = getCurrentUser();
      message.success(`已切换为 ${u?.username ?? username} · ${(u?.roles ?? []).join(' / ')}`);
    } catch (e) {
      showApiError(e, (text) => message.error(`切换失败:${text}`));
    }
  };

  const handleLogout = () => {
    setOpen(false);
    logout(); // legacy:清身份态;oidc:整页跳 Casdoor 登出(导航由 useAuth.logout 全权负责)
    if (mode === 'legacy') navigate('/login', { replace: true });
  };

  // 行 hover 反馈(避免额外 CSS):按是否当前身份给不同的静息/悬停背景。
  const rowBg = (active: boolean, hover: boolean) =>
    active
      ? hover
        ? 'rgba(45,108,223,0.14)'
        : 'rgba(45,108,223,0.08)'
      : hover
        ? '#f5f5f5'
        : 'transparent';

  const panel = (
    <div
      style={{
        width: 300,
        background: '#fff',
        borderRadius: 10,
        boxShadow: '0 6px 24px rgba(0,0,0,0.12)',
        border: '1px solid #f0f0f0',
        padding: 8,
      }}
    >
      <div style={{ padding: '6px 10px 8px' }}>
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {showDemoSwitch ? '切换调试身份 · 演示 RBAC' : `统一身份 · ${user?.username ?? ''}`}
        </Typography.Text>
      </div>
      {showDemoSwitch &&
        DEMO_USERS.map((uname) => {
          const um = DEMO_USER_META[uname];
          const rm = ROLE_META[um.role];
          const active = user?.username === uname;
          return (
            <div
              key={uname}
              role="button"
              tabIndex={0}
              aria-label={`切换为 ${uname}(${rm.label})`}
              onClick={() => handleSwitch(uname)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  handleSwitch(uname);
                }
              }}
              onMouseEnter={(e) => {
                e.currentTarget.style.background = rowBg(active, true);
              }}
              onMouseLeave={(e) => {
                e.currentTarget.style.background = rowBg(active, false);
              }}
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: 10,
                padding: '8px 10px',
                borderRadius: 8,
                cursor: switching ? 'not-allowed' : 'pointer',
                background: rowBg(active, false),
                transition: 'background 0.15s',
              }}
            >
              <Avatar
                size="small"
                style={{ background: rm.avatarBg, flex: '0 0 auto' }}
                icon={rm.icon}
              />
              <div style={{ flex: 1, minWidth: 0 }}>
                <Space size={6} align="center">
                  <Typography.Text strong>{uname}</Typography.Text>
                  <Tag color={rm.tagColor} style={{ marginInlineEnd: 0 }}>
                    {rm.label}
                  </Tag>
                </Space>
                <div>
                  <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                    {um.desc}
                  </Typography.Text>
                </div>
              </div>
              {active && <CheckOutlined style={{ color: BRAND, flex: '0 0 auto' }} />}
            </div>
          );
        })}
      {showDemoSwitch && <Divider style={{ margin: '6px 4px' }} />}
      <div
        role="button"
        tabIndex={0}
        aria-label="退出登录"
        onClick={handleLogout}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            handleLogout();
          }
        }}
        onMouseEnter={(e) => {
          e.currentTarget.style.background = '#fff1f0';
        }}
        onMouseLeave={(e) => {
          e.currentTarget.style.background = 'transparent';
        }}
        style={{
          display: 'flex',
          alignItems: 'center',
          gap: 10,
          padding: '8px 10px',
          borderRadius: 8,
          cursor: 'pointer',
          color: '#cf1322',
          background: 'transparent',
          transition: 'background 0.15s',
        }}
      >
        <LogoutOutlined style={{ fontSize: 15 }} />
        <Typography.Text style={{ color: '#cf1322' }}>退出登录</Typography.Text>
      </div>
    </div>
  );

  return (
    <Dropdown
      open={open}
      onOpenChange={setOpen}
      trigger={['click']}
      placement="bottomRight"
      dropdownRender={() => panel}
    >
      <div
        role="button"
        tabIndex={0}
        aria-haspopup="menu"
        aria-expanded={open}
        aria-label={`当前身份 ${user?.username ?? '未登录'},激活可切换身份或退出登录`}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            setOpen((o) => !o);
          }
        }}
        onMouseEnter={(e) => {
          e.currentTarget.style.background = '#fafafa';
          e.currentTarget.style.borderColor = '#e6e6e6';
        }}
        onMouseLeave={(e) => {
          e.currentTarget.style.background = 'transparent';
          e.currentTarget.style.borderColor = 'transparent';
        }}
        style={{
          display: 'flex',
          alignItems: 'center',
          gap: 8,
          height: 36,
          paddingInline: 10,
          borderRadius: 8,
          border: '1px solid transparent',
          cursor: 'pointer',
          transition: 'background 0.2s, border-color 0.2s',
          userSelect: 'none',
        }}
      >
        {switching ? (
          <Spin size="small" />
        ) : (
          <Avatar
            size="small"
            style={{ background: meta.avatarBg, flex: '0 0 auto' }}
            icon={meta.icon}
          />
        )}
        {!compact && (
          <Typography.Text strong style={{ maxWidth: 100 }} ellipsis>
            {user?.username ?? '连接中'}
          </Typography.Text>
        )}
        {user && (
          <Tag color={meta.tagColor} style={{ marginInlineEnd: 0 }}>
            {meta.label}
          </Tag>
        )}
        <DownOutlined style={{ fontSize: 10, color: '#8c8c8c' }} />
      </div>
    </Dropdown>
  );
}

// 保留全局快捷键监听，只有打开时加载命令面板和授权目的地。
const CommandPalette = lazy(() => import('./CommandPalette'));
export default function AppLayout({ children }: { children: React.ReactNode }) {
  const location = useLocation();
  const navigate = useNavigate();
  const { user } = useAuth();
  const { userId, scene, setUserId, setScene } = useGlobalUser();
  const screens = useBreakpoint();
  const palette = useCommandPalette();
  const reviewer =
    features.adReviews && user?.roles.some((r) => r === 'ADMIN' || r === 'ADVERTISER')
      ? user.username
      : undefined;
  const [authorized, setAuthorized] = useState<string>();
  useEffect(() => {
    setAuthorized(undefined);
    if (!reviewer) return;
    const controller = new AbortController();
    const { signal } = controller;
    let timer: number;
    async function refresh() {
      try {
        const { getAdvertiserPermissions } = await import('../api/advertiser');
        const permissions = await getAdvertiserPermissions(undefined, signal);
        if (!signal.aborted) setAuthorized(permissions.reviewAds ? reviewer : undefined);
      } catch {
        if (!signal.aborted) setAuthorized(undefined);
      }
      if (!signal.aborted) timer = window.setTimeout(refresh, 30000);
    }
    void refresh();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [reviewer]);
  const review = !!reviewer && authorized === reviewer;
  const menuItems = useMemo(() => buildMenuItems(user?.roles ?? [], review), [user?.roles, review]);
  // 侧边栏收起状态,持久化到 localStorage,刷新后保持。
  const [collapsed, setCollapsed] = useState(() => localStorage.getItem('sider-collapsed') === '1');
  const mobile = !screens.lg;
  const [drawer, setDrawer] = useState(false);
  useEffect(() => setDrawer(false), [mobile, location.pathname]);
  const toggleCollapsed = () => {
    if (mobile) {
      setDrawer(true);
      return;
    }
    setCollapsed((c) => {
      const next = !c;
      localStorage.setItem('sider-collapsed', next ? '1' : '0');
      return next;
    });
  };

  // 高亮当前路由:取一级路径(/advertiser/123/ads 也高亮 /advertiser)。
  const selectedKey = useMemo(() => {
    const p = location.pathname;
    const match = menuItems
      .flatMap((g) => g.children)
      .map((c) => c.key)
      .filter((k) => p === k || p.startsWith(k + '/'))
      .sort((a, b) => b.length - a.length)[0];
    return match ?? '';
  }, [location.pathname, menuItems]);

  const [openKeys, setOpenKeys] = useState<string[]>([]);
  useEffect(() => {
    const g = menuItems.find((item) => item.children.some((c) => c.key === selectedKey));
    if (g) setOpenKeys([g.key]);
  }, [selectedKey, menuItems]);

  const path = location.pathname;
  const hasOwnControls =
    (isolatedRecall && path === '/recall-lab') ||
    (isolatedRank && path === '/strategy-lab') ||
    (features.decisionExtensions &&
      ['/feed', '/recommend', '/search', '/search-ads'].includes(path)) ||
    (import.meta.env.VITE_FEED_EXPOSURE_SANDBOX_ENABLED === 'true' && path === '/feed') ||
    (import.meta.env.VITE_NATURAL_EXPOSURE_SANDBOX_ENABLED === 'true' &&
      ['/recommend', '/search'].includes(path)) ||
    (import.meta.env.VITE_SANDBOX_EXPOSURE_ENABLED === 'true' && path === '/search-ads');
  const debugContext = user?.roles.includes('ADMIN') && showsDebugContext(path) && !hasOwnControls;
  const showScene = !['/query', '/search', '/user-interests'].includes(path);
  const rail = !mobile && collapsed;
  const navigation = (
    <nav aria-label="主导航">
      <Menu
        mode="inline"
        selectedKeys={selectedKey ? [selectedKey] : []}
        items={menuItems}
        onClick={({ key }) => {
          if (String(key).startsWith('/')) {
            setDrawer(false);
            navigate(key);
          }
        }}
        {...(rail
          ? {}
          : {
              openKeys,
              onOpenChange: (keys: string[]) => setOpenKeys(keys.slice(-1)),
            })}
        style={{ borderInlineEnd: 0, background: 'transparent' }}
      />
    </nav>
  );
  const context = debugContext && (
    <div className="shell-context">
      <label>
        调试用户
        <Suspense fallback={null}>
          <InputNumber
            aria-label="调试用户"
            min={1}
            max={Number.MAX_SAFE_INTEGER}
            precision={0}
            value={userId}
            onChange={(v) => typeof v === 'number' && v && setUserId(v)}
          />
        </Suspense>
      </label>
      {showScene && (
        <label>
          场景
          <Select
            aria-label="场景"
            value={scene}
            onChange={setScene}
            options={SCENES.map((s) => ({ value: s, label: s }))}
          />
        </label>
      )}
    </div>
  );

  return (
    <Layout style={{ minHeight: '100vh' }}>
      {/* a11y:跳到主内容 —— 默认离屏,键盘聚焦时浮现;激活后焦点落到 #main-content。 */}
      <a href="#main-content" className="skip-link">
        跳到主内容
      </a>
      <style>{SHELL_CSS}</style>
      {mobile ? (
        <Drawer
          placement="left"
          open={drawer}
          onClose={() => setDrawer(false)}
          title="recsys 控制台"
          width={LAYOUT.drawer}
          styles={{ body: { padding: 0 } }}
        >
          {navigation}
        </Drawer>
      ) : (
        <Sider
          className="shell-sider"
          theme="light"
          width={LAYOUT.nav}
          collapsible
          collapsed={rail}
          trigger={null}
          collapsedWidth={LAYOUT.rail}
          style={{
            background: SURFACE.sider,
            borderRight: `1px solid ${SURFACE.cardBorder}`,
            position: 'sticky',
            top: 0,
            height: '100vh',
            alignSelf: 'flex-start',
            overflow: 'auto',
          }}
        >
          <div className={`shell-brand${rail ? ' shell-brand--collapsed' : ''}`}>
            <span className="shell-logo-badge" aria-hidden>
              <PartitionOutlined />
            </span>
            {!rail && <span className="shell-logo">recsys 控制台</span>}
          </div>
          {navigation}
        </Sider>
      )}
      <Layout style={{ background: SURFACE.page }}>
        <Header className="shell-header">
          <Button
            type="text"
            className="shell-fold"
            aria-label={mobile || rail ? '展开菜单' : '收起菜单'}
            icon={mobile || rail ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
            onClick={toggleCollapsed}
          />
          <Space size="middle" align="center">
            <Tooltip title="命令面板 · ⌘K / Ctrl+K">
              <Button
                type="text"
                aria-label="打开命令面板,快捷键 Command 或 Ctrl 加 K"
                onClick={() => openCommandPalette()}
                style={{ display: 'inline-flex', alignItems: 'center', gap: 6, color: '#5b6b86' }}
              >
                <SearchOutlined />
                {screens.md ? <span style={{ fontSize: 12, fontWeight: 600 }}>⌘K</span> : null}
              </Button>
            </Tooltip>
            {screens.md && context}
            <IdentitySwitcher />
          </Space>
        </Header>
        {!screens.md && context}
        <Content id="main-content" role="main" tabIndex={-1} className="shell-main">
          {children}
        </Content>
      </Layout>
      {/* 命令面板全局挂载一次(⌘K / 顶栏按钮触发),Modal 走 portal,置于外壳内即可。 */}
      {palette.open && (
        <Suspense fallback={null}>
          <CommandPalette review={review} {...palette} />
        </Suspense>
      )}
    </Layout>
  );
}
