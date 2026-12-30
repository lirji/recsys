import { useState, type ReactNode } from 'react';

import { useQuery } from '@tanstack/react-query';
import { read, type Scope, type Row } from '../../../api/pilot';

import { onExposureRevoked } from '../../../exposure/identity';
import { useLocation } from 'react-router-dom';

const names: Record<string, string> = {
  WAITING_TOUCH: '等待归因',
  WAITING: '等待结算',
  MATCHED: '已归因',
  NO_TOUCH: '无有效触点',
  NONE: '无结算',
  LATE: '已超期',
  ADJUSTED: '已调整',
  CHARGED: '已扣费',
  ALREADY_CHARGED: '此前已扣费',
  QUALIFIED: '资格已核验',
  QUALIFICATION: '等待资格',
  ORIGINAL: '等待原事件',
  ORIGINAL_PENDING: '原事件待处理',
  RECEIVED: '已接收',
  VISIBLE: '等待可见',
  WINDOW: '时窗限制',
  NON_CPA: '非 CPA',
  RELEASED: '资格已释放',
  ONE_QUALIFICATION: '同一资格只结算一次',
  NO_PROOF: '缺少凭证',
  LINKED: '已关联',
  INVALID: '无效',
  REPRICE: '调价',
  RETURN: '退货',
  CANCEL: '取消',
  PENDING: '传播中',
  EFFECTIVE: '版本已生效',
  DRAFT: '草稿',
  ACTIVE: '启用',
  PAUSED: '暂停',
  ARCHIVED: '归档',
  EDIT: '编辑',
  ACTIVATE: '启用',
  PAUSE: '暂停',
  ARCHIVE: '归档',
  BIND: '绑定广告',
  CREATE: '新建',
  TRAFFIC: '引流',
  AWARENESS: '品牌曝光',
  PURCHASE: '购买',
  TOP_UP: '充值',
  REFUND: '退款',
  REVERSE: '冲正',
  APPROVE: '通过',
  REJECT: '拒绝',
  REVIEW: '待复核',
  UNKNOWN: '结果待核对',
  POSTED: '已入账',
  DECLINED: '渠道拒绝',
  REJECTED: '复核拒绝',
  APPLIED: '复核已记录',
  RUNNING: '运行中',
  QUEUED: '已排队',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
  EXPIRED: '已过期',
  REVOKED: '已撤销',
  ACCEPTED: '已接收',
  ATTRIBUTED: '已归因',
  SETTLED: '已结算',
  OPEN: '未结账',
  CLOSED: '已结账',
  PROPAGATING: '版本传播中',
  ADVERTISER: '广告主停投',
  SCHEDULE: '不在投放时段',
  CHARGE: '广告扣费',
  CENSUS: '全量',
  SAMPLED: '抽样',
  WINNERS_ONLY: '仅胜出记录',
  MISSING_INCLUSION: '缺少纳入概率',
  INCOMPLETE_MODEL: '模型不完整',
  FALLBACK_MODEL: '模型回退',
  SINGLETON_STRATA: '存在单用户分层',
  NO_COMPARABLE_HOLDOUT: '无可比留出期',
  INHERITED_BUDGET: '受上级预算限制',
  CPC_ONLY: '仅 CPC',
  FEED_SLOT_2: '信息流第二位',
  LINEAR_PACING: '按时间释放预算',
  NO_LIVE_COMPETITOR_RESPONSE: '不模拟对手响应',
};
export const label = (s: string): string =>
  names[s] ??
  (s.startsWith('GROUP_')
    ? '组' + label(s.slice(6))
    : s.startsWith('CAMPAIGN_')
      ? '计划' + label(s.slice(9))
      : s);
export function useData<T>(
  s: Scope,
  path: string,
  parse: (raw: unknown) => T,
  params?: Record<string, string | number | undefined>,
  enabled = true,
) {
  return useQuery({
    queryKey: ['pilot', s.identity.epoch, s.owner, path, params],
    queryFn: ({ signal }) => read(s, path, parse, signal, params),
    retry: false,
    gcTime: 0,
    staleTime: 0,
    enabled,
    refetchOnWindowFocus: false,
  });
}
const memory = new Map<string, string[]>();
onExposureRevoked(() => memory.clear());
export function usePager(s: Scope, path: string) {
  const loc = useLocation(),
    key = JSON.stringify([s.identity.epoch, loc.key, s.owner, path]);
  const [pos, set] = useState({ key, stack: memory.get(key) ?? [] });
  const stack = pos.key === key ? pos.stack : (memory.get(key) ?? []);
  return {
    cursor: stack[stack.length - 1],
    buttons: {
      stack,
      onChange: (next: string[]) => {
        memory.set(key, next);
        if (memory.size > 48) memory.delete(memory.keys().next().value!);
        set({ key, stack: next });
      },
    },
  };
}
export type ActionForm = {
  title: string;
  summary: Record<string, ReactNode>;
  fields?: Field[];
  body: (v: Record<string, string>) => Row;
};
export type Field = {
  name: string;
  title: string;
  value?: string;
  choices?: string[];
  optional?: boolean;
  check?: (v: string) => boolean;
  hint?: string;
};
export type Open = (a: ActionForm) => void;
export type Props = { s: Scope; open: Open };
