import { useEffect, useState } from 'react';
import { Button, Result, Spin, Typography } from 'antd';
import { useNavigate } from 'react-router-dom';
import { useAuth } from '../hooks/useAuth';
import { ClientError, formatError, toApiError } from '../api/errors';

// Casdoor OIDC 回调页(仅 oidc 模式经 /callback 到达;App.tsx 在守卫之前特判渲染,防 RequireAuth 弹回死循环)。
//
// StrictMode 单飞:dev 下 React.StrictMode 双挂载会让 effect 跑两次,而 code/state 只能兑换一次
// (第二次必抛 "No matching state")。用模块级 in-flight 缓存按 URL(code+state)去重——同一回调只处理一次,
// 两次 effect 共享同一个 promise。
let inflight: { key: string; promise: Promise<string> } | null = null;

function runCallbackOnce(key: string, exchange: () => Promise<string>): Promise<string> {
  if (!inflight || inflight.key !== key) {
    const promise = exchange();
    inflight = { key, promise };
    // 同一时刻只共享兑换中的任务。完成后释放查询串及异常，迟到回调不覆盖后续任务。
    const release = () => {
      if (inflight?.promise === promise) inflight = null;
    };
    void promise.then(release, release);
  }
  return inflight.promise;
}

/** 回调错误人话化:state/code 类错误多为"链接过期或被重放",给统一可行动文案。 */
function humanize(e: unknown): string {
  if (e instanceof ClientError) return toApiError(e).message;
  const msg = e instanceof Error ? e.message : ''; // 仅作为固定目录选择器，不作为展示内容。
  if (/state/i.test(msg)) return formatError('OIDC_STATE_INVALID');
  if (/code|grant/i.test(msg)) return formatError('OIDC_CODE_INVALID');
  return formatError('OIDC_LOGIN_FAILED');
}

export default function CallbackPage() {
  const { completeSignIn } = useAuth();
  const navigate = useNavigate();
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let active = true;
    const key = window.location.search;
    const current = () =>
      active && window.location.pathname === '/callback' && window.location.search === key;
    const clearParams = () =>
      window.history.replaceState(window.history.state, document.title, window.location.pathname);
    runCallbackOnce(key, completeSignIn).then(
      (returnTo) => {
        if (!current()) return;
        clearParams();
        navigate(returnTo, { replace: true });
      },
      (e: unknown) => {
        if (!current()) return;
        // 兑换失败也不让 code、state 或第三方错误说明留在当前历史记录中。
        clearParams();
        setError(humanize(e));
      },
    );
    return () => {
      active = false;
    };
    // completeSignIn 引用稳定(useCallback);仅在挂载时执行一次。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  return (
    <div
      style={{
        minHeight: '100vh',
        padding: 'var(--gap-group)',
        boxSizing: 'border-box',
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'center',
        background: 'linear-gradient(160deg, #0d1420 0%, #17233a 100%)',
      }}
    >
      {error ? (
        <Result
          status="error"
          title={<h1 style={{ margin: 0, fontSize: 'var(--font-title)' }}>登录失败</h1>}
          subTitle={error}
          extra={
            <Button type="primary" size="large" onClick={() => navigate('/login', { replace: true })}>
              重新登录
            </Button>
          }
          style={{
            background: 'var(--surface)',
            borderRadius: 'var(--panel-radius)',
            padding: 'var(--gap-wide)',
            overflowWrap: 'anywhere',
            minWidth: 0,
            maxWidth: '100%',
          }}
        />
      ) : (
        <div style={{ textAlign: 'center' }}>
          <Spin size="large" />
          <Typography.Paragraph style={{ color: '#c8d2e4', marginTop: 16 }}>
            正在完成登录…
          </Typography.Paragraph>
        </div>
      )}
    </div>
  );
}
