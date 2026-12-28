import { useEffect, useRef, useState } from 'react';
import { Button, Result } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import { refreshFailedModules } from '../utils/lazyPage';

export default function PageLoadFailure({ login = false }: { login?: boolean }) {
  const active = useRef<AbortController>();
  const [loading, setLoading] = useState(false);
  useEffect(
    () => () => {
      active.current?.abort();
      active.current = undefined;
    },
    [],
  );

  async function retry() {
    if (active.current) return;
    const controller = new AbortController();
    active.current = controller;
    setLoading(true);
    const timeout = window.setTimeout(() => controller.abort(), 2000);
    try {
      await refreshFailedModules(controller.signal);
    } finally {
      window.clearTimeout(timeout);
      // 等待时已切页或切换身份，不能把新页面一起刷新。
      if (active.current === controller) window.location.reload();
    }
  }

  return (
    <div role="alert">
      <Result
        status="error"
        title={login ? '登录页面暂时无法加载' : '页面暂时无法加载'}
        subTitle={
          login
            ? undefined
            : '请检查网络后重新加载。刷新会清除当前标签页的临时记录，请先留存待核对的命令编号。'
        }
        extra={
          <Button type="primary" loading={loading} icon={<ReloadOutlined />} onClick={retry}>
            {login ? '重新加载' : '重新加载页面'}
          </Button>
        }
      />
    </div>
  );
}
