import { formatError } from '../api/errors';
import { useEffect, useState } from 'react';
import { useLocation } from 'react-router-dom';
import { useQueryClient } from '@tanstack/react-query';
import { App } from 'antd';
import { useGlobalUser } from './useGlobalUser';
import { useUrlParams } from './useUrlParams';

/**
 * 调试台共用:URL 深链 + applied 快照 + 顶栏 userId/scene 一次性同步 + 分享链接。
 * 页面仍自管草稿字段(size/q),点「运行」时 setApplied。
 */
export function useDebugParams<T extends Record<string, string | number>>(defaults: T) {
  const { userId, scene, setUserId, setScene } = useGlobalUser();
  const { message } = App.useApp();
  const seeded = {
    ...defaults,
    ...('userId' in defaults ? { userId } : {}),
    ...('scene' in defaults ? { scene } : {}),
  } as T;
  const { initial, write } = useUrlParams<T>(seeded);
  const location = useLocation();
  const client = useQueryClient();
  const [{ applied, batch }, setRun] = useState(() => ({
    applied: initial,
    batch:
      typeof location.state?.debugBatch === 'string'
        ? (location.state.debugBatch as string)
        : newBatch(),
  }));
  // 历史条目保留本轮键，返回复用快照。按下运行时即使参数不变也开新批次，A/B 共用。
  const setApplied = (params: T) => {
    if (client.isFetching({ queryKey: ['debug', batch] })) return;
    setRun({ applied: params, batch: newBatch() });
  };
  const key = (parts: readonly unknown[]) => ['debug', batch, ...parts];

  useEffect(() => {
    const init = initial as T & { userId?: number; scene?: string };
    if (typeof init.userId === 'number' && init.userId !== userId) setUserId(init.userId);
    if (typeof init.scene === 'string' && init.scene !== scene) setScene(init.scene);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    write(applied, batch);
  }, [applied, batch, write]);

  const shareLink = async () => {
    try {
      await navigator.clipboard.writeText(window.location.href);
      message.success('已复制分享链接(含当前参数)');
    } catch {
      message.error(formatError('CLIPBOARD_UNAVAILABLE'));
    }
  };

  return {
    key,
    batch,
    initial,
    applied,
    setApplied,
    shareLink,
    userId,
    scene,
    setUserId,
    setScene,
    message,
  };
}

function newBatch() {
  return Array.from(crypto.getRandomValues(new Uint32Array(3))).join('-');
}

export const executionOptions = {
  structuralSharing: false,
  staleTime: Infinity,
  refetchOnReconnect: false,
  refetchOnWindowFocus: false,
  retry: false,
  retryOnMount: false,
} as const;
