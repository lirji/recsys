import { Link } from 'react-router-dom';
import { useEffect } from 'react';
import EmptyState from './EmptyState';
import { home } from '../api/nav';
import { useAuth } from '../hooks/useAuth';

const titles = {
  denied: '没有访问权限',
  missing: '页面不存在',
  closed: '功能未开放',
  empty: '暂无可用功能',
  object: '对象不可用',
};

export default function RouteStatus({ kind }: { kind: keyof typeof titles }) {
  const { user } = useAuth();
  const target = home(user?.roles ?? []);
  const title = titles[kind];
  useEffect(() => {
    document.title = title + ' · Recsys';
  }, [title]);
  return (
    <EmptyState
      title={title}
      description={
        kind === 'denied'
          ? '403 · 请联系管理员核对权限'
          : kind === 'missing'
            ? '404 · 请检查访问地址'
            : '当前账号或环境暂无可用内容'
      }
      action={kind !== 'empty' && <Link to={target}>返回首页</Link>}
    />
  );
}
