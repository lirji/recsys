import { features } from '../config/features';
import { personalEnabled, personalSearch } from '../config/personal';

// 轻量导航 holder(类比 notify.ts):让「非 React」模块(client.ts 的 401 拦截器)能触发跳转到登录页。
// 顶层组件(App.tsx)在 Router 内用 useNavigate() 注册;未注册时兜底 window.location。
type RedirectFn = (scope?: string) => void;

let redirectFn: RedirectFn | null = null;

/** 顶层组件挂载时注入 react-router 的跳转能力。 */
export function setRedirectToLogin(fn: RedirectFn): void {
  redirectFn = fn;
}

/** 会话过期(401)时跳登录页。holder 未就绪则硬跳转兜底。 */
export function redirectToLogin(scope?: string): void {
  if (redirectFn) redirectFn(scope);
  else if (window.location.pathname !== '/login') window.location.assign('/login');
}

// —— 全站可导航目的地:单一事实源 ——
// 侧边菜单(AppLayout 的 Menu)与命令面板(⌘K CommandPalette)都从这里派生,保证「同源、不漂移」。
// 顺序 = 侧边菜单分组内的展示顺序;group = 分区显示名(命令面板据此分组/搜索);path = router.tsx 的 <Route path>。
// 只放「顶层可跳转目的地」(不含 /advertiser/ad/:adId 这类详情子路由),与侧边菜单一致。
export interface NavDestination {
  /** 路由 path,= router.tsx 的 <Route path> 且 = 菜单项 key */
  path: string;
  /** 中文标签(菜单与命令面板共用显示) */
  label: string;
  /** 所属分区(与侧边菜单分组名一致) */
  group: string;
  /** 额外搜索词(英文 / 拼音别名),命令面板模糊匹配用 */
  keywords?: string;
  /** 可见角色;缺省=全员。菜单与命令面板按登录身份过滤。 */
  roles?: Array<'ADMIN' | 'ADVERTISER' | 'USER'>;
}

// 按角色/领域重划的 八个顶层域(group)。改 group 值即重划侧边菜单与命令面板分组,路由 path 不变。
// 域顺序在 AppLayout 的 GROUP_ORDER 里定义,两处 group 名必须逐字一致。
export const NAV_DESTINATIONS: NavDestination[] = [
  ...(features.operations
    ? [
        ['/strategies', '推荐策略管理', '推荐与搜索'],
        ['/search-ops', '搜索运营', '推荐与搜索'],
        ['/recommendation-quality', '推荐效果分析', '实验与增长'],
      ].map(([path, label, group]): NavDestination => ({ path, label, group, roles: ['ADMIN'] }))
    : []),
  ...(features.business
    ? [
        ['/dashboard', '业务驾驶舱', '首页'],
        ['/items', '物料管理', '用户与内容'],
        ['/users', '用户画像', '用户与内容'],
        ['/events', '行为事件', '用户与内容'],
        ['/audit', '操作审计', '平台运维'],
      ].map(([path, label, group]): NavDestination => ({ path, label, group, roles: ['ADMIN'] }))
    : []),
  ...(personalEnabled
    ? [
        {
          path: '/me/feed',
          label: '为我推荐',
          group: '个人空间',
          keywords: '我的 个人 推荐 feed personal',
        },
        ...(personalSearch
          ? [
              {
                path: '/me/search',
                label: '搜索内容',
                group: '个人空间',
                keywords: '片名 联想 图片 search',
              },
            ]
          : []),
        {
          path: '/me/preferences',
          label: '我的偏好',
          group: '个人空间',
          keywords: '不感兴趣 屏蔽 偏好 preferences',
        },
      ]
    : []),
  // —— 推荐与搜索:推荐/搜索/广告/Feed 全链路在线调试 ——
  {
    path: '/recommend',
    roles: ['ADMIN'],
    label: '推荐',
    group: '推荐与搜索',
    keywords: 'recommend rec tuijian',
  },
  {
    path: '/search',
    roles: ['ADMIN'],
    label: '搜索',
    group: '推荐与搜索',
    keywords: 'search sousuo',
  },
  {
    path: '/search-ads',
    roles: ['ADMIN'],
    label: '搜索广告',
    group: '广告平台',
    keywords: 'search ads sem bidding guanggao',
  },
  {
    path: '/feed',
    roles: ['ADMIN'],
    label: '混排 Feed',
    group: '推荐与搜索',
    keywords: 'feed mixed hunpai xinxiliu',
  },
  {
    path: '/query',
    roles: ['ADMIN'],
    label: 'Query 理解',
    group: '推荐与搜索',
    keywords: 'query understanding nlp lijie',
  },
  {
    path: '/recall-lab',
    roles: ['ADMIN'],
    label: '召回沙盘',
    group: '推荐与搜索',
    keywords: 'recall lab channel zhaohui shapan tongdao',
  },
  {
    path: '/strategy-lab',
    roles: ['ADMIN'],
    label: '策略对比台',
    group: '推荐与搜索',
    keywords: 'strategy compare rank rerank celue duibi',
  },
  {
    path: '/user-interests',
    label: '冷启动兴趣',
    group: '用户与内容',
    keywords: 'cold start interests lengqidong xingqu',
    roles: ['ADMIN'],
  },
  // —— 实验与增长 ——
  {
    path: '/experiment',
    label: '实验管理',
    group: '实验与增长',
    keywords: 'experiment ab test shiyan zengzhang',
    roles: ['ADMIN'],
  },
  {
    path: '/bucket-board',
    label: '桶对比大盘',
    group: '实验与增长',
    keywords: 'bucket board compare verdict tong duibi dapan jielun',
    roles: ['ADMIN'],
  },
  // —— 广告平台 ——
  ...(features.adReviews
    ? [
        {
          path: '/ad-reviews',
          label: '广告审核',
          group: '广告平台',
          roles: ['ADMIN', 'ADVERTISER'],
        } satisfies NavDestination,
      ]
    : []),
  {
    path: '/advertiser',
    label: '广告主 / 广告',
    group: '广告平台',
    keywords: 'advertiser ad guanggaozhu pingtai',
    roles: ['ADMIN', 'ADVERTISER'],
  },
  // —— 数据与模型(MLOps):离线评测/报表/模型/质量 ——
  ...(features.quality
    ? [
        {
          path: '/data-quality',
          label: '数据质量中心',
          group: '数据与模型',
          roles: ['ADMIN'],
        } satisfies NavDestination,
      ]
    : []),
  {
    path: '/reports',
    label: '评测 / 报表',
    group: '数据与模型',
    keywords: 'reports eval metrics pingce baobiao mlops',
    roles: ['ADMIN'],
  },
  // —— 平台运维:总览/画像/诊断/告警 ——
  {
    path: '/overview',
    roles: ['ADMIN'],
    label: '系统总览',
    group: '首页',
    keywords: 'overview system dashboard zonglan yunwei',
  },
  {
    path: '/user360',
    roles: ['ADMIN'],
    label: '用户 360',
    group: '用户与内容',
    keywords: 'user360 user profile yonghu huaxiang',
  },
  {
    path: '/observability',
    label: '链路观测',
    group: '平台运维',
    keywords: 'trace tempo grafana 链路追踪 可观测性 metrics',
    roles: ['ADMIN'],
  },
  {
    path: '/diagnosis',
    label: '一键诊断',
    group: '平台运维',
    keywords: 'diagnosis health check zhenduan tijian',
    roles: ['ADMIN'],
  },
  {
    path: '/alerts',
    label: '告警面板',
    group: '平台运维',
    keywords: 'alerts alarm gaojing',
    roles: ['ADMIN'],
  },
  ...(features.registry
    ? ([
        { path: '/features', label: '特征管理', group: '数据与模型', roles: ['ADMIN'] },
        { path: '/models', label: '模型管理', group: '数据与模型', roles: ['ADMIN'] },
      ] satisfies NavDestination[])
    : []),
  ...(features.tuning
    ? [
        {
          path: '/ops?tab=tuning',
          label: '热配置',
          group: '平台运维',
          roles: ['ADMIN'],
        } satisfies NavDestination,
      ]
    : []),
  {
    path: '/ops',
    label: features.tuning ? '作业中心' : '热配置 / 作业',
    group: '数据与模型',
    keywords: 'ops tuning jobs nacos redis zuoye',
    roles: ['ADMIN'],
  },
];

/** 当前路径所属导航分区;详情子路由(/advertiser/1/ads)归到最长前缀的顶层目的地。 */
export function navGroupForPath(pathname: string): string | undefined {
  const match = NAV_DESTINATIONS.filter(
    (d) => pathname === d.path || pathname.startsWith(`${d.path}/`),
  ).sort((a, b) => b.path.length - a.path.length)[0];
  return match?.group;
}

/** 顶栏 userId/scene 只在「推荐与搜索」调试台出现,广告主/实验/运维页不消费这两个值。 */
export function showsDebugContext(pathname: string): boolean {
  return [
    '/recommend',
    '/search',
    '/search-ads',
    '/feed',
    '/query',
    '/recall-lab',
    '/strategy-lab',
    '/user-interests',
  ].includes(pathname);
}
// 只对已登记的精确页面和详情模板做体验聚合，不能把任意路径前缀或实参作为维度。
const details: Array<[RegExp, string]> = [
  [/^\/advertiser\/ad\/[1-9]\d*$/, '/advertiser/ad/:adId'],
  [/^\/advertiser\/[1-9]\d*$/, '/advertiser/:id'],
  [/^\/advertiser\/[1-9]\d*\/report$/, '/advertiser/:id/report'],
  [/^\/advertiser\/[1-9]\d*\/ads$/, '/advertiser/:advId/ads'],
  [/^\/reports\/[a-z0-9][a-z0-9-]{0,63}$/, '/reports/:category'],
];
export function experienceTemplate(pathname: string) {
  if (pathname === '/observability' || pathname.startsWith('/me/')) return;
  const allowed = [
    '/recommend',
    '/search',
    '/search-ads',
    '/feed',
    '/query',
    '/recall-lab',
    '/strategy-lab',
    '/user-interests',
    '/experiment',
    '/bucket-board',
    '/advertiser',
    '/reports',
    '/overview',
    '/user360',
    '/diagnosis',
    '/alerts',
    '/ops',
  ];
  return (
    allowed.find((path) => path === pathname) ??
    details.find(([pattern]) => pattern.test(pathname))?.[1]
  );
}
export function knownExperienceTemplate(template: string) {
  return experienceTemplate(template) === template || details.some(([, name]) => name === template);
}

export function home(roles: string[]) {
  if (roles.includes('ADMIN')) return features.business ? '/dashboard' : '/overview';
  if (roles.includes('ADVERTISER')) return '/advertiser';
  return personalEnabled && roles.includes('USER') ? '/me/feed' : '/';
}
