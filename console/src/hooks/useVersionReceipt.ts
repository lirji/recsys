import { useQuery } from '@tanstack/react-query';
import { features } from '../config/features';
import type { ExposureIdentity } from '../api/exposure';
import { restoreCommand } from '../api/versionCommands';
import { useSyncExternalStore } from 'react';
import { lastCommand, onCommandUpdate, type CommandResource } from '../api/versionCommands';

export function useVersionReceipt(resource: CommandResource) {
  return useSyncExternalStore(onCommandUpdate, () => lastCommand(resource));
}

/** 恢复原号只读取本地索引，核对命令必须重新请求授权。 */
export function useCommandRecovery(identity: ExposureIdentity, resource: CommandResource) {
  const recovery = useQuery({
    queryKey: ['ops-recovery', identity, resource],
    enabled: features.quality,
    queryFn: () => restoreCommand(identity, resource),
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });
  return {
    ready: !features.quality || recovery.isSuccess,
    failed: features.quality && recovery.isError,
  };
}
