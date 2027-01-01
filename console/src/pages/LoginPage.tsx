import './LoginPage.css';
import { useEffect, useMemo, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import { App, Avatar, Button, Divider, Form, Grid, Input, Space, Tag, Typography } from 'antd';
import {
  DollarOutlined,
  ExperimentOutlined,
  ApartmentOutlined,
  LoadingOutlined,
  LockOutlined,
  LoginOutlined,
  RightOutlined,
  ThunderboltOutlined,
  UserOutlined,
} from '@ant-design/icons';
import { useLocation, useNavigate } from 'react-router-dom';
import { useAuth } from '../hooks/useAuth';
import { DEMO_USERS } from '../api/auth';
import { HttpStatusCode } from 'axios';
import { toApiError, showApiError, formatError } from '../api/errors';
import { DEMO_USER_META, ROLE_META } from '../auth/roleMeta';
import { AUTH_MODE, CASDOOR } from '../config/auth';
import { resolvePortalLaunch, sanitizeInternalPath } from '../auth/portalLaunch';
import { validateTenantSelection } from '../auth/tenantSelection';

const { useBreakpoint } = Grid;

interface LoginForm {
  username: string;
  password: string;
}

// 品牌区能力小点(与线上功能一致)。
const FEATURES: { icon: ReactNode; title: string; desc: string }[] = [
  { icon: <ThunderboltOutlined />, title: '召回 → 排序 → 重排', desc: '可视化推荐漏斗全链路' },
  { icon: <DollarOutlined />, title: '搜索广告竞价', desc: 'eCPM 竞价 · GSP 计费 · oCPC 出价' },
  { icon: <ExperimentOutlined />, title: '分层 A/B 实验', desc: 'recall × rank × rerank 实时放量' },
];

export default function LoginPage() {
  const { signIn, signInOidc } = useAuth();
  const { message } = App.useApp();
  const navigate = useNavigate();
  const location = useLocation();
  const screens = useBreakpoint();
  const portalLaunch = useMemo(() => resolvePortalLaunch(location.search), [location.search]);
  const requestedReturnTo = useMemo(() => {
    const query = new URLSearchParams(location.search);
    if (query.getAll('returnTo').length > 1) return null;
    return sanitizeInternalPath(query.get('returnTo'));
  }, [location.search]);
  const portalAutoStarted = useRef(false);

  const [loading, setLoading] = useState(false); // 表单登录中
  const [pending, setPending] = useState<string | null>(null); // 正在一键登录的 demo 用户
  const [redirecting, setRedirecting] = useState(false); // oidc:正在跳 Casdoor
  const [tenant, setTenant] = useState(CASDOOR.organization);
  const [tenantError, setTenantError] = useState('');

  // 登录成功回来源页(被守卫拦截时记下的 from,完整 location),否则默认 /overview。
  // 读取侧拼全 pathname+search+hash(深链带参精确恢复;oidc 下经 Casdoor state 往返)。
  const state = location.state as {
    owner?: string;
    scope?: string;
    from?: { pathname?: string; search?: string; hash?: string };
  } | null;
  const rawFrom = state?.from?.pathname
    ? `${state.from.pathname}${state.from.search ?? ''}${state.from.hash ?? ''}`
    : null;
  const from = portalLaunch?.returnTo ?? requestedReturnTo ?? sanitizeInternalPath(rawFrom) ?? '/';
  const busy = loading || pending !== null || redirecting;
  const compact = !screens.md; // 窄屏:收起品牌区,卡片自带紧凑品牌头

  // oidc:整页跳 Casdoor 授权页;跳转前置 loading 态(随即离开本页,失败才复位)。
  const onOidcLogin = async () => {
    if (busy) return;
    const selection = validateTenantSelection(tenant, CASDOOR.organization, CASDOOR.clientId);
    if (!selection.ok) {
      setTenantError(selection.message);
      return;
    }
    setTenantError('');
    setRedirecting(true);
    try {
      if (state?.scope) await signInOidc(from, state.scope);
      else await signInOidc(from);
    } catch (e) {
      setRedirecting(false);
      showApiError(e, (text) => message.error(`无法跳转统一登录:${text}(请确认 Casdoor 可达)`));
    }
  };

  // 只有显式 portal auto + OIDC 模式才由目标站建立 PKCE 后跳 Casdoor。
  // ref 防 React StrictMode effect 重放造成两次 signinRedirect；legacy/普通 /login 完全不触发。
  useEffect(() => {
    if (AUTH_MODE !== 'oidc' || !portalLaunch || portalAutoStarted.current) return;
    portalAutoStarted.current = true;
    setRedirecting(true);
    void signInOidc(portalLaunch.returnTo).catch((e: unknown) => {
      setRedirecting(false);
      showApiError(e, (text) => message.error(`无法跳转统一登录:${text}(请确认 Casdoor 可达)`));
    });
  }, [message, portalLaunch, signInOidc]);

  const doLogin = async (username: string, password: string) => {
    try {
      await signIn(username, password);
      message.success(`欢迎回来,${username}`);
      navigate(state?.owner && state.owner !== username ? '/' : from, { replace: true });
    } catch (e) {
      const info = toApiError(e);
      if (!info.cancelled)
        message.error(
          info.status === HttpStatusCode.Unauthorized || info.status === HttpStatusCode.Forbidden
            ? formatError('AUTH_INVALID_CREDENTIALS')
            : info.message,
        );
      throw e; // 让调用方 finally 复位 loading
    }
  };

  const onFinish = async (v: LoginForm) => {
    setLoading(true);
    try {
      await doLogin(v.username, v.password);
    } catch {
      /* 已提示 */
    } finally {
      setLoading(false);
    }
  };

  const onDemo = async (username: string) => {
    if (busy) return;
    setPending(username);
    try {
      await doLogin(username, username); // 密码 = 用户名
    } catch {
      /* 已提示 */
    } finally {
      setPending(null);
    }
  };

  const onDemoKey = (e: KeyboardEvent<HTMLDivElement>, username: string) => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      onDemo(username);
    }
  };

  const brand = (
    <aside className="lpa-brand">
      <div className="lpa-brand-logo">🎯 recsys 控制台</div>
      <div className="lpa-brand-tag">搜索 · 推荐 · 广告 一体化在线调试台</div>
      <div className="lpa-feat-list">
        {FEATURES.map((f) => (
          <div className="lpa-feat" key={f.title}>
            <span className="lpa-feat-ico">{f.icon}</span>
            <div>
              <div className="lpa-feat-title">{f.title}</div>
              <div className="lpa-feat-desc">{f.desc}</div>
            </div>
          </div>
        ))}
      </div>
      <div className="lpa-brand-foot">在线 · 离线一体 · 毫秒级链路可视化</div>
    </aside>
  );

  // oidc 单按钮态:演示表单/demo 账号全部不渲染,单一主行动按钮跳统一登录。
  const oidcPanel = (
    <section className="lpa-form-panel">
      {compact && (
        <div className="lpa-compact-head">
          <div className="lpa-logo">🎯 recsys 控制台</div>
          <Typography.Text type="secondary">搜索 · 推荐 · 广告 一体化在线调试台</Typography.Text>
        </div>
      )}

      <Typography.Title
        level={1}
        style={{ marginTop: 0, marginBottom: 2, fontSize: 'var(--font-title)' }}
      >
        统一身份登录
      </Typography.Title>
      <Typography.Text type="secondary">先确认 Casdoor 租户，再通过企业账号登录</Typography.Text>

      <div style={{ marginTop: 24 }}>
        <label htmlFor="oidc-tenant">
          <Typography.Text strong>租户（Casdoor Organization）</Typography.Text>
        </label>
        <Input
          id="oidc-tenant"
          aria-describedby="oidc-tenant-help"
          aria-invalid={!!tenantError}
          size="large"
          prefix={<ApartmentOutlined style={{ color: '#9aa4b8' }} />}
          value={tenant}
          status={tenantError ? 'error' : undefined}
          disabled={busy}
          autoComplete="organization"
          spellCheck={false}
          placeholder="如 recsys"
          onChange={(event) => {
            setTenant(event.target.value);
            if (tenantError) setTenantError('');
          }}
          style={{ marginTop: 8 }}
        />
        <Typography.Text
          id="oidc-tenant-help"
          type={tenantError ? 'danger' : 'secondary'}
          role={tenantError ? 'alert' : undefined}
          style={{ fontSize: 12, marginTop: 8, display: 'block' }}
        >
          {tenantError ||
            `当前推荐系统仅开放租户 ${CASDOOR.organization}；其他租户尚未完成数据隔离。`}
        </Typography.Text>
      </div>

      <Button
        className="lpa-btn"
        type="primary"
        size="large"
        block
        loading={redirecting}
        icon={<LoginOutlined />}
        onClick={onOidcLogin}
        style={{ marginTop: 16 }}
      >
        {redirecting ? '正在跳转 Casdoor…' : '使用统一身份登录'}
      </Button>

      <Typography.Text type="secondary" style={{ fontSize: 12, marginTop: 14, display: 'block' }}>
        将跳转到统一登录平台完成认证;登录状态仅保存在当前标签页。
      </Typography.Text>
    </section>
  );

  const formPanel = (
    <section className="lpa-form-panel">
      {compact && (
        <div className="lpa-compact-head">
          <div className="lpa-logo">🎯 recsys 控制台</div>
          <Typography.Text type="secondary">搜索 · 推荐 · 广告 一体化在线调试台</Typography.Text>
        </div>
      )}

      <Typography.Title
        level={1}
        style={{ marginTop: 0, marginBottom: 2, fontSize: 'var(--font-title)' }}
      >
        登录
      </Typography.Title>
      <Typography.Text type="secondary">内部调试台 · 使用演示账号登录</Typography.Text>

      <Form<LoginForm>
        layout="vertical"
        requiredMark={false}
        initialValues={{ username: 'admin', password: 'admin' }}
        onFinish={onFinish}
        disabled={busy}
        style={{ marginTop: 20 }}
      >
        <Form.Item name="username" rules={[{ required: true, message: '请输入用户名' }]}>
          <Input
            size="large"
            prefix={<UserOutlined style={{ color: '#9aa4b8' }} />}
            aria-label="用户名"
            placeholder="用户名"
            autoComplete="username"
          />
        </Form.Item>
        <Form.Item
          name="password"
          rules={[{ required: true, message: '请输入密码' }]}
          style={{ marginBottom: 16 }}
        >
          <Input.Password
            size="large"
            prefix={<LockOutlined style={{ color: '#9aa4b8' }} />}
            aria-label="密码"
            placeholder="密码"
            autoComplete="current-password"
          />
        </Form.Item>
        <Form.Item style={{ marginBottom: 0 }}>
          <Button
            className="lpa-btn"
            type="primary"
            htmlType="submit"
            size="large"
            block
            loading={loading}
            icon={<LoginOutlined />}
          >
            登 录
          </Button>
        </Form.Item>
      </Form>

      <Divider plain style={{ color: '#9aa4b8', fontSize: 12, marginBlock: 20 }}>
        或用演示账号快速登录
      </Divider>

      <div className="lpa-demo-list">
        {DEMO_USERS.map((uname) => {
          const um = DEMO_USER_META[uname];
          const rm = ROLE_META[um.role];
          const isPending = pending === uname;
          return (
            <div
              key={uname}
              role="button"
              tabIndex={busy ? -1 : 0}
              aria-disabled={busy}
              aria-label={`使用演示账号 ${uname}（${rm.label}）登录`}
              className={`lpa-demo-row${busy ? ' lpa-demo-row--busy' : ''}`}
              onClick={() => onDemo(uname)}
              onKeyDown={(e) => onDemoKey(e, uname)}
              style={{ opacity: pending && !isPending ? 0.45 : 1 }}
            >
              <Avatar
                size="small"
                style={{ background: rm.avatarBg, flex: '0 0 auto' }}
                icon={isPending ? <LoadingOutlined /> : rm.icon}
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
              <RightOutlined
                className="lpa-arrow"
                style={{ color: '#9aa4b8', fontSize: 12, flex: '0 0 auto' }}
              />
            </div>
          );
        })}
      </div>

      <Typography.Text type="secondary" style={{ fontSize: 12, marginTop: 14, display: 'block' }}>
        点击任意演示账号即可一键登录(密码 = 用户名)。
      </Typography.Text>
    </section>
  );

  return (
    <div className="lpa-root">
      <div className="lpa-aurora" aria-hidden="true">
        <span className="lpa-blob lpa-blob-1" />
        <span className="lpa-blob lpa-blob-2" />
        <span className="lpa-blob lpa-blob-3" />
        <span className="lpa-blob lpa-blob-4" />
        <span className="lpa-blob lpa-blob-5" />
      </div>

      <div className="lpa-stage">
        <div className="lpa-card" style={{ maxWidth: compact ? 420 : 900 }}>
          {!compact && brand}
          {AUTH_MODE === 'oidc' ? oidcPanel : formPanel}
        </div>
        <div className="lpa-foot">内部调试台 · 数据仅供演示</div>
      </div>
    </div>
  );
}
