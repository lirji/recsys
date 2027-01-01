import { Alert, Button, Card, Tag } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { http } from '../../api/client';
import {
  array,
  integer,
  object,
  oneOf,
  requireData,
  text,
  validCommandId,
} from '../../api/contract';
import { exposureRequestOptions, type ExposureIdentity } from '../../api/exposure';
import { assertIdentity } from '../../api/scoped';
import { toApiError } from '../../api/errors';
import ScopedPanel from '../ScopedPanel';
import PageHeader from '../PageHeader';

const labels = { OK: '已返回', EMPTY: '无候选', TIMEOUT: '超时', FAILED: '不可用', BUSY: '繁忙' };
function side(raw: unknown) {
  const row = object(raw);
  const status = oneOf(row.status, ['OK', 'EMPTY', 'TIMEOUT', 'FAILED', 'BUSY']);
  const items = array(row.items, 100).map((x) => text(x, 19));
  requireData(
    items.every((x) => /^[1-9][0-9]*$/.test(x) && BigInt(x) <= 9223372036854775807n) &&
      new Set(items).size === items.length &&
      (status === 'OK') === items.length > 0,
  );
  return {
    status,
    items,
    raw: row.raw == null ? undefined : integer(row.raw, items.length, 100000),
    micros: row.micros == null ? undefined : integer(row.micros, 0, Number.MAX_SAFE_INTEGER),
  };
}
async function compare(identity: ExposureIdentity, signal: AbortSignal) {
  const response = await http.post<unknown>(
    '/api/debug/decisions?mode=recall',
    null,
    exposureRequestOptions(identity, signal),
  );
  await assertIdentity(identity, signal);
  const data = object(response.data);
  requireData(
    response.status === 200 && validCommandId(data.batch) && validCommandId(data.generation),
  );
  return {
    batch: data.batch,
    generation: data.generation,
    seeds: integer(data.seeds, 0, 100),
    left: side(data.i2i),
    right: side(data.swing),
  };
}
function Batch({ identity }: { identity: ExposureIdentity }) {
  const query = useQuery({
    queryKey: ['recall-decision', identity],
    queryFn: ({ signal }) => compare(identity, signal),
    enabled: false,
    gcTime: 0,
    retry: false,
  });
  const d = query.isFetching || query.isError ? undefined : query.data;

  const ok = d && d.left.status === 'OK' && d.right.status === 'OK';
  const common = ok ? d.left.items.filter((id) => d.right.items.includes(id)) : [];
  return (
    <>
      <div>
        <Button type="primary" loading={query.isFetching} onClick={() => query.refetch()}>
          对照两路召回
        </Button>
      </div>
      {query.isError && (
        <Alert
          message={toApiError(query.error).message}
          type="warning"
          description="对照未完成，未调用旧推荐接口。"
        />
      )}
      {d && (
        <>
          <Card title={'同批种子 ' + d.seeds + ' 个'}>
            <div className="action-note">
              <span>批次 {d.batch}</span>
              <span>特征代 {d.generation}</span>
            </div>
            {ok ? (
              <p>
                共同命中 {common.length} · ItemCF 独有 {d.left.items.length - common.length} · Swing
                独有 {d.right.items.length - common.length}
              </p>
            ) : (
              <Alert type="warning" message="候选不完整，不比较交集与独有数" />
            )}
          </Card>
          {[d.left, d.right].map((part, i) => (
            <Card key={i} title={i ? 'Swing' : 'ItemCF'} extra={<Tag>{labels[part.status]}</Tag>}>
              <p>
                原始 {part.raw ?? '未知'} · 去重贡献{' '}
                {['OK', 'EMPTY'].includes(part.status) ? part.items.length : '未知'} · 耗时{' '}
                {part.micros == null ? '未知' : part.micros + ' μs'}
              </p>
              {part.items.length ? (
                <div className="command-detail">
                  {part.items.map((id, k) => (
                    <div className="obs-line" key={id}>
                      <span>
                        第 {k + 1} 位 · #{id}
                      </span>
                      {ok && <Tag>{common.includes(id) ? '共同命中' : '本路独有'}</Tag>}
                    </div>
                  ))}
                </div>
              ) : (
                '没有可展示的候选'
              )}
            </Card>
          ))}
        </>
      )}
    </>
  );
}
export default function RecallEvidence() {
  return (
    <div className="pilot-stack">
      <PageHeader
        title="召回通道沙盘"
        description="隔离测试用户 · 每路最多 100 个候选。同一批种子可能召回不同物品，不能据此判断排序优劣。"
      />
      <ScopedPanel>
        {(identity) => <Batch key={JSON.stringify(identity)} identity={identity} />}
      </ScopedPanel>
    </div>
  );
}
