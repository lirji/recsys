import { ClientError, showApiError } from '../../api/errors';
import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { App, Alert, Button, Card, Select, Space } from 'antd';
import { Link } from 'react-router-dom';
import { getInterests, saveInterests } from '../../api/user';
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
  return <UserEditor key={userId} userId={userId} />;
}

function UserEditor({ userId }: { userId: number }) {
  const { message } = App.useApp();
  const queryClient = useQueryClient();
  const [draft, setDraft] = useState<string[]>();

  const query = useQuery({
    queryKey: queryKeys.interests(userId),
    queryFn: () => getInterests(userId),
  });

  const saveMut = useMutation({
    mutationFn: (categories: string[]) =>
      saveInterests(userId, categories).then((result) => {
        if (result.ok !== true || result.userId !== userId)
          throw new ClientError('USER_INTEREST_WRITE_RESULT_UNKNOWN');
        return result;
      }),
    onSuccess: async (result) => {
      message.success(`已保存用户 ${result.userId} 的兴趣类目`);
      queryClient.setQueryData(queryKeys.interests(result.userId), result);
      setDraft(undefined);
      await queryClient.invalidateQueries({ queryKey: queryKeys.interests(result.userId) });
    },
    onError: (e) => showApiError(e, message.error),
  });

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title={`冷启动兴趣 · userId=${userId}`}
        accent={ACCENTS.recall}
        description="写入兴趣类目到画像,冷启动 / TAG 召回会据此引导。"
      />
      <Card style={{ maxWidth: 720 }}>
        {query.isLoading ? (
          <ResultRowsSkeleton rows={3} />
        ) : query.isError ? (
          <Alert
            action={<Button onClick={() => query.refetch()}>重试</Button>}
            type="error"
            showIcon
            message={toApiError(query.error).message}
          />
        ) : (
          <Space direction="vertical" size={16} style={{ width: '100%' }}>
            <span>
              保存后到
              <Link to={`/recommend?userId=${userId}`}> 推荐调试台 </Link> 或{' '}
              <Link to={`/user360?userId=${userId}`}>用户 360</Link>
              看结果变化。
            </span>
            <Select
              mode="tags"
              aria-label="兴趣类目"
              disabled={saveMut.isPending}
              value={draft ?? query.data?.categories ?? []}
              onChange={setDraft}
              style={{ width: '100%' }}
              placeholder="选择或输入兴趣类目"
              options={COMMON.map((c) => ({ value: c, label: c }))}
            />
            <Space>
              <Button
                type="primary"
                loading={saveMut.isPending}
                disabled={query.isFetching}
                onClick={() => saveMut.mutate([...(draft ?? query.data?.categories ?? [])])}
              >
                保存
              </Button>
              <Button
                disabled={saveMut.isPending}
                loading={query.isFetching}
                onClick={() => query.refetch()}
              >
                重新加载
              </Button>
              {draft && (
                <Button disabled={saveMut.isPending} onClick={() => setDraft(undefined)}>
                  放弃修改
                </Button>
              )}
            </Space>
          </Space>
        )}
      </Card>
    </Space>
  );
}
