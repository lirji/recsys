import { Alert, Button, Card, Popconfirm, Select, Space } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState, useRef } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { http, toApiError } from '../../api/client';
import { sameInterests } from '../../api/user';
import { features } from '../../config/features';
import { useUserActions } from '../../hooks/useUserActions';
import { useSessionValue } from '../../hooks/useSessionValue';
import { useGlobalUser } from '../../hooks/useGlobalUser';
import { exposureEpoch } from '../../exposure/identity';
import Receipts from './Receipts';
import { queryKeys } from '../../api/queryKeys';
import PageHeader from '../../components/PageHeader';
type Snapshot = { userId: string; categories: string[]; version: string };
type Comparison = {
  userId: string;
  batch: string;
  version: string;
  before: string[];
  after: string[];
};
type Pending = { id: string; version: string; categories: string[] };
export default function VersionedInterests() {
  const { userId, setUserId } = useGlobalUser();
  const [params, setParams] = useSearchParams();
  const linked = params.get('userId');
  if (linked !== null && linked !== String(userId))
    return (
      <Alert
        type="warning"
        message="链接对象与顶栏用户不同，已暂停读取"
        action={
          <Space wrap>
            {Number.isSafeInteger(Number(linked)) && /^[1-9]\d*$/.test(linked) && (
              <Button onClick={() => setUserId(Number(linked))}>切换至用户 {linked}</Button>
            )}
            <Button onClick={() => setParams({}, { replace: true })}>使用顶栏对象</Button>
          </Space>
        }
      />
    );
  return <Editor key={userId} id={String(userId)} />;
}
function Editor({ id }: { id: string }) {
  const path = '/api/user/' + id + '/interest-commands';
  const client = useQueryClient();
  const actions = useUserActions(Number(id));
  const current = useQuery({
    queryKey: ['business', exposureEpoch(), path],
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const { data } = await http.get<Snapshot>(path, { signal });
      if (data.userId !== id || !Array.isArray(data.categories) || !/^\d+$/.test(data.version))
        throw Error();
      return data;
    },
  });
  const [draft, setDraft] = useSessionValue<Snapshot | undefined>('edit:' + id, undefined);
  const [pending, setPending] = useSessionValue<Pending | undefined>(
    'interest-command:' + id,
    undefined,
  );
  const [comparison, setComparison] = useState<Comparison>();
  const [blocked, setBlocked] = useState(false);
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState('');
  const lock = useRef(false);
  useEffect(() => {
    if (!draft) return;
    function warn(e: BeforeUnloadEvent) {
      e.preventDefault();
      e.returnValue = true;
    }
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [draft]);
  const saved = current.data;
  if (current.isError)
    return (
      <Alert
        type="error"
        message="兴趣读取失败"
        action={<Button onClick={() => current.refetch()}>重试</Button>}
      />
    );
  if (!saved) return <span>正在读取兴趣</span>;
  const conflict = draft && draft.version !== saved.version;
  const changed = draft && !sameInterests(draft.categories, saved.categories);
  async function submit(mode: 'preview' | 'save' | 'verify') {
    if (lock.current) return;
    lock.current = true;
    setBusy(true);
    setNote('');
    try {
      if (mode === 'preview' && draft) {
        setComparison(undefined);
        const { data } = await http.post<Comparison>('/api/debug/preview', {
          userId: id,
          categories: draft.categories,
          expectedVersion: draft.version,
        });
        if (
          data.userId !== id ||
          data.version !== draft.version ||
          !Array.isArray(data.before) ||
          !Array.isArray(data.after)
        )
          throw Error();
        setComparison(data);
        return;
      }
      const intent =
        pending ??
        (draft && {
          id: crypto.randomUUID(),
          version: draft.version,
          categories: draft.categories,
        });
      if (!intent) return;
      const url = path + '/' + intent.id;
      if (mode === 'save' && !pending) {
        setPending(intent);
        await http.put(url, {
          resourceId: id,
          expectedVersion: intent.version,
          action: 'INTERESTS',
          categories: intent.categories,
        });
      }
      const { data } = await http.get(url);
      if (data.commandId !== intent.id || data.resourceId !== id || data.state !== 'SUCCEEDED')
        throw Error();
      const read = await current.refetch();
      if (!read.isSuccess) throw Error();
      setPending(undefined);
      setComparison(undefined);
      if (
        data.version === read.data.version &&
        sameInterests(intent.categories, read.data.categories)
      ) {
        setDraft(undefined);
        setNote('已保存并回读 · ' + intent.id);
        for (const queryKey of [
          ['receipts'],
          ['business'],
          queryKeys.user360(Number(id)),
          queryKeys.interests(Number(id)),
        ])
          void client.invalidateQueries({ queryKey });
      } else setNote('已受理，当前版本或内容不同，草稿已保留');
    } catch (e) {
      const info = toApiError(e);
      if (mode === 'preview' && info.status !== 409) setBlocked(true);
      if (mode === 'save' && [400, 403, 409].includes(info.status ?? 0)) setPending(undefined);
      if (info.status === 409) {
        await current.refetch();
        setComparison(undefined);
      }
      setNote(
        mode === 'preview'
          ? '隔离预览不可用，未调用真实推荐'
          : info.status === 409
            ? '版本冲突，已保留草稿'
            : info.message,
      );
    } finally {
      lock.current = false;
      setBusy(false);
    }
  }
  return (
    <div className="interest-editor pilot-stack">
      <PageHeader
        title={'兴趣管理 · 用户 ' + id}
        description="使用同一批冻结物料按类目匹配排序，不产生交付。"
        extra={<Link to={'/user360?userId=' + id}>用户 360</Link>}
      />
      <Card>
        <div className="interest-fields pilot-stack">
          <span>
            当前 v{saved.version} · {saved.categories.join('、') || '未设置'}
          </span>
          <Select
            aria-label="兴趣类目"
            mode="tags"
            disabled={busy || !!pending}
            value={draft?.categories ?? saved.categories}
            onChange={(categories) => {
              setDraft({ ...saved, version: draft?.version ?? saved.version, categories });
              setComparison(undefined);
              setNote('');
            }}
          />
          {draft && (
            <Alert
              type={conflict ? 'warning' : 'info'}
              message={
                conflict
                  ? '版本已变化，核对当前值和草稿后再继续'
                  : '切换用户或离开时，草稿仅保留在当前会话。刷新将丢失草稿。'
              }
              action={
                <Space wrap>
                  {conflict && (
                    <Button
                      disabled={busy || !!pending}
                      onClick={() => {
                        setDraft({ ...draft, version: saved.version });
                        setComparison(undefined);
                      }}
                    >
                      按当前版本重新预览
                    </Button>
                  )}
                  <Button
                    disabled={busy || !!pending}
                    onClick={() => {
                      setDraft(undefined);
                      setComparison(undefined);
                    }}
                  >
                    放弃草稿
                  </Button>
                </Space>
              }
            />
          )}
          {comparison && (
            <div>
              批次 {comparison.batch}
              <p>修改前 · {comparison.before.join(' → ')}</p>修改后 · {comparison.after.join(' → ')}
            </div>
          )}
          {note && <Alert message={note} />}
          <Space wrap>
            <Button
              disabled={
                blocked || !features.businessPreview || !changed || !!conflict || busy || !!pending
              }
              onClick={() => submit('preview')}
            >
              {blocked || !features.businessPreview ? '隔离预览不可用' : '预览差异'}
            </Button>
            {pending ? (
              <Button loading={busy} onClick={() => submit('verify')}>
                核对原号 {pending.id}
              </Button>
            ) : (
              <Popconfirm
                title={'确认更新用户 ' + id + ' 的兴趣？'}
                description={draft?.categories.join('、') || '清空全部兴趣'}
                onConfirm={() => submit('save')}
              >
                <Button
                  type="primary"
                  disabled={
                    !features.businessWrites ||
                    !actions?.editInterests ||
                    !comparison ||
                    !changed ||
                    !!conflict ||
                    busy
                  }
                >
                  保存
                </Button>
              </Popconfirm>
            )}
          </Space>
          <Receipts path={path + '/recent'} resource={id} />
        </div>
      </Card>
    </div>
  );
}
