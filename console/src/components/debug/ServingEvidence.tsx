import { useSessionValue } from '../../hooks/useSessionValue';
import { useState } from 'react';
import { Alert, Button, Card, Grid, Input, Space, Table, Tag, Typography } from 'antd';
import { DiffOutlined } from '@ant-design/icons';
import { http } from '../../api/client';
import { ClientError, toApiError } from '../../api/errors';
import { useAuth } from '../../hooks/useAuth';
import { ACCENTS } from '../../theme/tokens';
import PageHeader from '../PageHeader';

type Row = {
  itemId: number;
  ruleScore: number;
  rulePosition: number;
  modelScore: number | null;
  modelPosition: number | null;
  gained: number | null;
};

type Result = {
  batch: string;
  requested: string;
  served: string;
  reason: string;
  artifact: string | null;
  comparable: boolean;
  ruleMicros: number;
  modelMicros: number;
  rows: Row[];
};

function valid(result: Result, ids: number[]) {
  if (
    !result ||
    !/^[a-f0-9-]{36}$/.test(result.batch) ||
    result.requested !== 'onnx' ||
    !Array.isArray(result.rows) ||
    ![result.modelMicros, result.ruleMicros].every((v) => Number.isSafeInteger(v) && v >= 0)
  )
    return false;
  const rows = result.rows;
  if (result.reason === 'missing_inputs') return result.comparable === false && !rows.length;
  if (
    rows.length !== ids.length ||
    new Set(rows.map((r) => r.itemId)).size !== ids.length ||
    rows.some(
      (r, i) =>
        !ids.includes(r.itemId) || r.rulePosition !== i + 1 || !Number.isFinite(r.ruleScore),
    )
  )
    return false;
  if (result.comparable === false)
    return (
      result.served === 'none' && ['model_unavailable', 'inference_failed'].includes(result.reason)
    );
  return (
    result.comparable === true &&
    result.served === 'onnx' &&
    result.reason === 'ok' &&
    /^[a-f0-9]{64}$/.test(result.artifact ?? '') &&
    new Set(rows.map((r) => r.modelPosition)).size === ids.length &&
    rows.every(
      (r) =>
        r.modelPosition !== null &&
        Number.isInteger(r.modelPosition) &&
        r.modelPosition > 0 &&
        r.modelPosition <= ids.length &&
        r.gained === r.rulePosition - r.modelPosition &&
        r.modelScore !== null &&
        Number.isFinite(r.modelScore) &&
        r.modelScore >= 0 &&
        r.modelScore <= 1,
    )
  );
}

export default function ServingEvidence() {
  const { user } = useAuth();
  const compact = !Grid.useBreakpoint().md;
  const [history, remember] = useSessionValue<Result[]>('serving-history', []);
  const [input, setInput] = useState('');
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<Result>();
  const [failure, setFailure] = useState('');
  const parts = input.trim().split(/[,，\s]+/);
  const ids = parts.map(Number);
  const ready =
    ids.length >= 2 &&
    ids.length <= 100 &&
    new Set(ids).size === ids.length &&
    parts.every((p, i) => /^[1-9]\d*$/.test(p) && Number.isSafeInteger(ids[i]));
  const allowed = user?.roles.includes('ADMIN');

  async function compare() {
    if (!allowed || !ready || busy) return;
    setBusy(true);
    setResult(undefined);
    setFailure('');
    try {
      const { data } = await http.post<Result>('/api/debug/decisions', ids);
      if (!valid(data, ids)) throw new ClientError('CONSOLE_USER_DATA_UNAVAILABLE');
      setResult(data);
      remember((old) => [data, ...old].slice(0, 20));
    } catch (e) {
      setFailure(toApiError(e).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Space direction="vertical" size="large" style={{ width: '100%' }}>
      <PageHeader
        title="策略对比台"
        accent={ACCENTS.rank}
        description="固定测试用户和候选顺序，用同一份特征比较规则与 ONNX 排序。仅供诊断，不记录曝光。"
        extra={<Tag color="blue">隔离模式</Tag>}
      />
      {!allowed ? (
        <Alert type="warning" showIcon message="仅管理员可运行隔离对比" />
      ) : (
        <>
          <Card title="候选物品" size="small">
            <Space direction="vertical" style={{ width: '100%' }}>
              <Input.TextArea
                aria-label="候选物品编号"
                value={input}
                disabled={busy}
                maxLength={2000}
                autoSize={{ minRows: 2, maxRows: 5 }}
                placeholder="输入物品编号，例如 1, 2, 3, 4, 5"
                onChange={(e) => {
                  setInput(e.target.value);
                  setResult(undefined);
                  setFailure('');
                }}
              />
              <Space wrap>
                <Button
                  type="primary"
                  icon={<DiffOutlined />}
                  loading={busy}
                  disabled={!ready}
                  onClick={compare}
                >
                  运行对比
                </Button>
                <Typography.Text type={input && !ready ? 'danger' : 'secondary'}>
                  {ready
                    ? '已选 ' + ids.length + ' 件物品'
                    : '输入 2 至 100 个不重复的正整数，用逗号或空格分隔'}
                </Typography.Text>
              </Space>
            </Space>
          </Card>
          {history.length > 0 && (
            <Space wrap>
              {history.map((r, i) => (
                <Button
                  key={r.batch}
                  disabled={busy}
                  onClick={() => {
                    setInput(r.rows.map((row) => row.itemId).join(', '));
                    setResult(r);
                    setFailure('');
                  }}
                >
                  记录 {history.length - i} · {r.batch.slice(0, 8)}
                </Button>
              ))}
            </Space>
          )}
          {failure && <Alert type="error" showIcon message="对比失败" description={failure} />}
          {result && (
            <Card size="small" title={result.comparable ? '规则与 ONNX 排序' : '本次不可比较'}>
              <Space direction="vertical" size="middle" style={{ width: '100%' }}>
                {!result.comparable && (
                  <Alert
                    showIcon
                    type="warning"
                    message={
                      result.reason === 'missing_inputs'
                        ? '缺少物品或特征，请核对版本和候选编号。'
                        : result.reason === 'model_unavailable'
                          ? '模型未就绪，仅展示规则排序。'
                          : '模型推理失败，仅展示规则排序。'
                    }
                  />
                )}
                <Typography.Text type="secondary">
                  请求 {result.requested} · 实际 {result.served} · {result.reason} · 批次{' '}
                  {result.batch} · 规则 {result.ruleMicros} μs · 模型 {result.modelMicros} μs
                </Typography.Text>
                {result.comparable && (
                  <Typography.Text copyable={{ text: result.artifact ?? '' }}>
                    模型摘要 {result.artifact?.slice(0, 12)}…
                  </Typography.Text>
                )}
                {result.rows.length > 0 && (
                  <Table<Row>
                    title={compact ? () => '每列依次显示名次和得分，正数表示名次上升。' : undefined}
                    rowKey="itemId"
                    size="small"
                    pagination={{ pageSize: 10, hideOnSinglePage: true }}
                    dataSource={result.rows}
                    columns={[
                      { title: '物品', dataIndex: 'itemId' },
                      {
                        title: compact ? '规则' : '规则名次 / 得分',
                        render: (_, row) => row.rulePosition + ' / ' + row.ruleScore.toFixed(4),
                      },
                      ...(result.comparable
                        ? [
                            {
                              title: compact ? 'ONNX' : 'ONNX 名次 / 得分',
                              render: (_: unknown, row: Row) =>
                                row.modelPosition + ' / ' + row.modelScore?.toFixed(4),
                            },
                            {
                              title: compact ? '变化' : '名次变化',
                              render: (_: unknown, row: Row) =>
                                row.gained && row.gained > 0 ? '+' + row.gained : row.gained,
                            },
                          ]
                        : []),
                    ]}
                  />
                )}
              </Space>
            </Card>
          )}
        </>
      )}
    </Space>
  );
}
