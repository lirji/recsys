import VersionedInterests from '../business/VersionedInterests';
import { features } from '../../config/features';
import { useUserActions } from '../../hooks/useUserActions';
import { exposureEpoch } from '../../exposure/identity';
import { useSessionValue } from '../../hooks/useSessionValue';
import { useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { App, Alert, Button, Card, Popconfirm, Select, Space } from 'antd';
import { Link } from 'react-router-dom';
import { getInterests, saveInterests, sameInterests } from '../../api/user';
import { queryKeys } from '../../api/queryKeys';
import { toApiError } from '../../api/client';
import { useGlobalUser } from '../../hooks/useGlobalUser';
import PageHeader from '../../components/PageHeader';
import { ResultRowsSkeleton } from '../../components/Skeletons';
import { ACCENTS } from '../../theme/tokens';

const COMMON = [
  'Action',
  'Comedy',
  'Drama',
  'Thriller',
  'Romance',
  'Sci-Fi',
  'Horror',
  'Animation',
  'Documentary',
  'Adventure',
  'Crime',
  'Fantasy',
  'Mystery',
  'Children',
  'War',
  'Musical',
  'Western',
  'Film-Noir',
];

export default function ColdStartInterests() {
  const { userId } = useGlobalUser();
  if (features.business) return <VersionedInterests />;
  return <UserEditor key={userId} userId={userId} />;
}

function UserEditor({ userId }: { userId: number }) {
  const { message } = App.useApp();
  const queryClient = useQueryClient();
  const [draft, setDraft] = useSessionValue<string[] | undefined>('interests:' + userId, undefined);

  const query = useQuery({
    queryKey: queryKeys.interests(userId),
    queryFn: () => getInterests(userId),
  });

  const locked = useRef(false);
  const [saving, setSaving] = useState(false);
  const [receipt, setReceipt] = useState<{
    confirmed: boolean;
    categories: string[];
    note: string;
    verified?: boolean;
  }>();
  const changed = !!draft && !sameInterests(draft, query.data?.categories ?? []);
  const pendingReview = !!receipt && !receipt.verified;
  const busy = saving || query.isFetching;
  const clearing = changed && draft?.length === 0;
  const actions = useUserActions(userId);
  const noSubmit = !actions?.editInterests || busy || pendingReview || query.isError;

  const verify = async (submitted: NonNullable<typeof receipt>, epoch: number) => {
    const result = await query.refetch();
    if (epoch !== exposureEpoch()) return;
    const matches = result.isSuccess && sameInterests(result.data.categories, submitted.categories);
    const prefix = submitted.confirmed ? '保存已确认' : '未取得有效保存回执';
    const note = result.isError
      ? '当前值读取失败，请重新核对'
      : matches
        ? '当前兴趣与本次提交一致'
        : '当前兴趣与本次提交不同，请核对草稿';
    setReceipt({ ...submitted, note: prefix + '。' + note, verified: matches });
    if (matches) setDraft(undefined);
  };

  const submit = async () => {
    if (noSubmit || locked.current) return;
    if (!changed || !draft) {
      message.info('兴趣类目没有变化');
      return;
    }
    const categories = [...draft];
    const epoch = exposureEpoch();
    locked.current = true;
    setSaving(true);
    try {
      let confirmed = false;
      try {
        await saveInterests(userId, categories);
        confirmed = true;
      } catch (error) {
        const info = toApiError(error);
        if (epoch !== exposureEpoch() || info.cancelled) return;
        if (info.status && [400, 401, 403, 404, 422].includes(info.status)) {
          setReceipt({ categories, confirmed: false, note: info.message, verified: true });
          return;
        }
      }
      if (epoch !== exposureEpoch()) return;
      // 写入与回读是不同的证据。回读失败不丢输入，未知时只允许核对或明确开始新编辑。
      const submitted = { confirmed, categories, note: '正在核对当前兴趣…' };
      setReceipt(submitted);
      void queryClient.invalidateQueries({ queryKey: queryKeys.user360(userId) });
      await verify(submitted, epoch);
    } finally {
      locked.current = false;
      setSaving(false);
    }
  };

  const saveButton = (
    <Button
      type="primary"
      aria-label="保存"
      aria-busy={saving}
      loading={saving}
      disabled={noSubmit}
      onClick={clearing ? undefined : submit}
    >
      保存
    </Button>
  );

  return (
    <Space direction="vertical" size="middle" className="interest-editor">
      <PageHeader
        title={`冷启动兴趣 · userId=${userId}`}
        accent={ACCENTS.recall}
        description="兴趣类目用于冷启动与标签召回。保存后可在推荐调试台或用户 360 查看变化。"
      />
      <Card>
        {query.isLoading ? (
          <ResultRowsSkeleton rows={3} />
        ) : query.isError &&
          (!receipt || [401, 403].includes(toApiError(query.error).status ?? 0)) ? (
          <Alert
            action={<Button onClick={() => query.refetch()}>重试</Button>}
            type="error"
            showIcon
            message={toApiError(query.error).message}
          />
        ) : (
          <Space direction="vertical" size="middle" className="interest-fields">
            <div>
              当前兴趣 ·{' '}
              {query.isError ? '未核实' : query.data?.categories.join('、') || '暂无类目'}
            </div>
            <Select
              mode="tags"
              aria-label="兴趣类目"
              disabled={busy || pendingReview}
              value={draft ?? query.data?.categories ?? []}
              onChange={(v) => {
                setDraft(v);
                setReceipt(undefined);
              }}
              placeholder="选择或输入兴趣类目"
              options={COMMON.map((c) => ({ value: c, label: c }))}
            />
            {receipt && (
              <Alert
                showIcon
                type={receipt.confirmed && receipt.verified ? 'success' : 'warning'}
                message={receipt.note}
                description={
                  pendingReview
                    ? '本次提交 · ' + (receipt.categories.join('、') || '清空全部兴趣')
                    : undefined
                }
              />
            )}
            <Space wrap>
              {clearing ? (
                <Popconfirm
                  title={`清空用户 ${userId} 的全部兴趣？`}
                  description="将用空列表覆盖现有类目。"
                  disabled={noSubmit}
                  okText="确认清空"
                  onConfirm={submit}
                >
                  {saveButton}
                </Popconfirm>
              ) : (
                saveButton
              )}
              <Button
                disabled={saving}
                loading={query.isFetching && !saving}
                onClick={() =>
                  receipt && pendingReview ? verify(receipt, exposureEpoch()) : query.refetch()
                }
              >
                {pendingReview ? '重新核对' : '重新加载'}
              </Button>
              {draft && (
                <Button
                  disabled={busy}
                  onClick={() => {
                    setDraft(undefined);
                    setReceipt(undefined);
                  }}
                >
                  放弃修改
                </Button>
              )}
              {pendingReview && query.isSuccess && (
                <Button disabled={busy} onClick={() => setReceipt(undefined)}>
                  保留草稿继续编辑
                </Button>
              )}
            </Space>
            <Space wrap>
              <Link to={`/recommend?userId=${userId}`}>推荐调试台</Link>
              <Link to={`/user360?userId=${userId}`}>用户 360</Link>
            </Space>
          </Space>
        )}
      </Card>
    </Space>
  );
}
