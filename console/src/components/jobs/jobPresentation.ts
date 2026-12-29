import { useQuery } from '@tanstack/react-query';
import type { ExposureIdentity } from '../../api/exposure';
import { permissions } from '../../api/jobs';
import { formatError } from '../../api/errors';
import { errorCodes, type KnownErrorCode } from '../../api/generated/errorCodes';
import { features } from '../../config/features';

export function failureMessage(code: string) {
  return code.startsWith('JOB_') && Object.prototype.hasOwnProperty.call(errorCodes, code)
    ? formatError(code as KnownErrorCode)
    : '作业状态待核实';
}
const steps = new Map(
  Object.entries({
    DATASET: '数据集',
    FEATURES: '特征',
    VECTORS: '向量',
    RECALL: '召回索引',
    RUNTIME: '执行窗口',
  }),
);
export const stepLabel = (code: string) => steps.get(code) ?? code;
export const privateQuery = {
  gcTime: 0,
  staleTime: 0,
  retry: false,
  refetchOnReconnect: false,
  refetchOnWindowFocus: false,
} as const;
export const time = (v: string | number) => new Date(v).toLocaleString('zh-CN', { hour12: false });
export const short = (v: string) => v.slice(0, 10) + '…' + v.slice(-5);

export const states: Record<string, [string, string]> = {
  SUCCEEDED: ['完成', 'success'],
  CANCELLED: ['已取消', 'default'],
  RUNNING: ['执行中', 'processing'],
  FAILED: ['失败', 'error'],
  SKIPPED: ['跳过', 'default'],
  PENDING: ['待处理', 'default'],
  ACCEPTED: ['已受理', 'processing'],
  REJECTED: ['已拒绝', 'error'],
  PAUSED: ['待核对', 'warning'],
  EXPIRED: ['租约到期', 'warning'],
  PASSED: ['达标', 'success'],
  BREACHED: ['未达标', 'error'],
  STALE: ['已过期', 'warning'],
  UNKNOWN: ['待核实', 'default'],
  NO_DATA: ['缺样本', 'default'],
};
export const stateName = (s: string) => states[s]?.[0] ?? s;
export const actionNames = {
  VALIDATE: '预检',
  RUN: '开始运行',
  RESUME: '从检查点续办',
  CANCEL: '取消运行',
};
export function useJobAccess(identity: ExposureIdentity, active: boolean) {
  return useQuery({
    ...privateQuery,
    queryKey: ['job-access', identity],
    enabled: features.jobCommands && active,
    queryFn: ({ signal }) => permissions(identity, signal),
  });
}
