import { Link, useLocation } from 'react-router-dom';
import { features } from '../../config/features';
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Button, Card, Descriptions, Input, Space, Table, Tag, Typography } from 'antd';
import { parseQuery } from '../../api/query';
import { queryKeys } from '../../api/queryKeys';
import { DebugError, DebugSnapshot } from '../../components/debug/DebugSnapshot';
import { useDebugParams, executionOptions } from '../../hooks/useDebugParams';
import FunnelBand from '../../components/funnel/FunnelBand';
import PageHeader from '../../components/PageHeader';
import DebugField from '../../components/debug/DebugField';
import { deriveQueryStages } from '../../components/funnel/derive';
import { ACCENTS, STATUS } from '../../theme/tokens';
import TracePanel from '../../components/explain/TracePanel';

type QueryParams = { userId: number; q: string };

export default function QueryParseConsole() {
  const draft = useLocation().state?.parseDraft;
  const { applied, setApplied, key, userId } = useDebugParams<QueryParams>({
    userId: 1,
    q: features.operations && typeof draft === 'string' ? draft : 'action comedy',
  });
  const [q, setQ] = useState(applied.q);

  const dirty = userId !== applied.userId || q !== applied.q;
  const query = useQuery({
    ...executionOptions,
    queryKey: key(queryKeys.queryParse(applied)),
    queryFn: () => parseQuery(applied),
    enabled: !!applied.q.trim(),
  });
  const sq = query.data;
  const embDim = sq?.embedding?.length ?? 0;
  const stages = useMemo(() => deriveQueryStages(sq), [sq]);
  const flowing = !!sq && !query.isFetching;

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title="Query 理解"
        accent={ACCENTS.gsp}
        description="分词、意图、改写、向量化。"
      />
      <Card size="small" variant="borderless">
        <Space wrap>
          <DebugField label="查询词">
            <Input
              value={q}
              onChange={(e) => setQ(e.target.value)}
              style={{ width: 'min(320px, 58vw)' }}
              onPressEnter={(e) =>
                !e.nativeEvent.isComposing && q.trim() && setApplied({ userId, q })
              }
            />
          </DebugField>
          <Button
            type="primary"
            loading={query.isFetching}
            onClick={() => q.trim() && setApplied({ userId, q })}
          >
            解析
          </Button>
          {features.operations && (
            <Link to="/search" state={{ searchDraft: q }}>
              带入搜索草稿
            </Link>
          )}
        </Space>
      </Card>
      <DebugSnapshot applied={applied} dirty={dirty} />

      {query.isError ? <DebugError error={query.error} /> : null}

      {sq ? (
        <Card title="Query 理解结果" extra={<TracePanel raw={sq} />}>
          <Descriptions bordered size="small" column={1} style={{ marginBottom: 16 }}>
            <Descriptions.Item label="raw">{sq.raw}</Descriptions.Item>
            <Descriptions.Item label="normalized">{sq.normalized}</Descriptions.Item>
            <Descriptions.Item label="rewrites">
              {sq.rewrites?.length ? (
                sq.rewrites.map((r) => (
                  <Tag key={r}>
                    {r}
                    {sq.evidence && ' · ' + sq.evidence.sources[sq.rewrites.indexOf(r)]}
                  </Tag>
                ))
              ) : (
                <Typography.Text type="secondary">无</Typography.Text>
              )}
            </Descriptions.Item>
            {features.operations && (
              <Descriptions.Item label="向量耗时与状态">
                {sq.evidence?.vectorMicros == null ? '未知' : sq.evidence.vectorMicros + ' μs'} ·{' '}
                {sq.evidence?.vectorState ?? '未知'}
              </Descriptions.Item>
            )}
            <Descriptions.Item label="embedding">
              {embDim > 0 ? (
                <span className="mono">
                  {embDim} 维 · 前几维 [
                  {sq
                    .embedding!.slice(0, 5)
                    .map((x) => x.toFixed(3))
                    .join(', ')}{' '}
                  …]
                </span>
              ) : (
                <Typography.Text type="secondary">未返回向量</Typography.Text>
              )}
            </Descriptions.Item>
          </Descriptions>

          <Space align="start" size={24} wrap style={{ width: '100%' }}>
            <div style={{ width: 'min(280px, 100%)' }}>
              <Typography.Title level={5}>词项权重 terms</Typography.Title>
              <Table
                size="small"
                rowKey="term"
                pagination={false}
                dataSource={sq.terms ?? []}
                columns={[
                  { title: 'term', dataIndex: 'term' },
                  {
                    title: 'weight',
                    dataIndex: 'weight',
                    render: (w: number) => <span className="mono">{w.toFixed(4)}</span>,
                  },
                ]}
              />
            </div>
            <div style={{ width: 'min(280px, 100%)' }}>
              <Typography.Title level={5}>意图类目 intents</Typography.Title>
              <Table
                size="small"
                rowKey="category"
                pagination={false}
                dataSource={sq.intents ?? []}
                columns={[
                  { title: 'category', dataIndex: 'category' },
                  {
                    title: 'score',
                    dataIndex: 'score',
                    render: (s: number) => <span className="mono">{s.toFixed(4)}</span>,
                  },
                ]}
              />
            </div>
          </Space>
        </Card>
      ) : null}

      <FunnelBand
        dense
        collapsible
        defaultOpen={false}
        stages={stages}
        flowing={flowing}
        status={flowing ? { color: STATUS.online, label: '在线', pulse: true } : undefined}
      />
    </Space>
  );
}
