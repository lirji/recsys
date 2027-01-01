import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Card, Col, List, Row, Tag, Typography } from 'antd';
import { InboxOutlined } from '@ant-design/icons';
import { features } from '../../config/features';
import { Input, Select, Space } from 'antd';
import { Link, useSearchParams } from 'react-router-dom';
import { getReportIndex, vizCategoryOf } from '../../api/report';
import { toApiError } from '../../api/client';
import { ChartSkeleton } from '../../components/Skeletons';
import EmptyState from '../../components/EmptyState';
import PageHeader from '../../components/PageHeader';
import { queryKeys } from '../../api/queryKeys';
import { ACCENTS } from '../../theme/tokens';
import type { ReportFileInfo } from '../../api/types';

const CATS: { key: string; label: string; job: string }[] = [
  { key: 'eval', label: '离线推荐质量', job: 'eval' },
  { key: 'ab-report', label: 'A/B 分桶报表', job: 'ab-report' },
  { key: 'ad-report', label: '广告变现报表', job: 'ad-report' },
  { key: 'data-quality', label: '数据质量巡检', job: 'data-quality' },
  { key: 'ad-quality', label: '广告质量度', job: 'ad-quality' },
  { key: 'ad-attribution', label: '多触点归因 MTA', job: 'ad-attribution' },
  { key: 'ad-delay', label: '延迟转化建模', job: 'ad-delay' },
  { key: 'bandit', label: 'Bandit 探索统计', job: 'bandit-stats' },
  { key: 'other', label: '其它', job: '' },
];

const kb = (n: number) => (n < 1024 ? `${n}B` : `${(n / 1024).toFixed(1)}KB`);

export default function ReportsIndex() {
  const query = useQuery({ queryKey: queryKeys.reportIndex(), queryFn: getReportIndex });
  const [params, set] = useSearchParams();
  const filter = (key: string) => params.get(key) ?? '';
  const change = (key: string, value: string) => {
    const next = new URLSearchParams(params);
    if (value) next.set(key, value);
    else next.delete(key);
    set(next, { replace: true });
  };
  const files = (query.data ?? []).filter(
    (f) =>
      !features.quality ||
      ((!filter('category') || filter('category') === vizCategoryOf(f.fileName)) &&
        f.fileName.includes(filter('q').trim()) &&
        (!filter('date') ||
          (f.modifiedAt > 0 &&
            new Date(f.modifiedAt).toISOString().slice(0, 10) === filter('date')))),
  );
  // 用前端派生分类分组,与 ReportViewer 的 dispatch 口径一致(隐藏类型也各自成组)。
  const byCat = (c: string) => files.filter((f) => vizCategoryOf(f.fileName) === c);

  if (query.isLoading) return <ChartSkeleton height={200} />;
  if (query.isError)
    return (
      <Alert
        type="error"
        showIcon
        message={toApiError(query.error).message}
        action={<Button onClick={() => void query.refetch()}>重试索引</Button>}
      />
    );

  return (
    <>
      <PageHeader
        title="评测 / 报表"
        accent={ACCENTS.rank}
        description="列出当前可读取的离线评测和报表文件。"
      />
      <Typography.Paragraph type="secondary">
        按文件类型查看明细，可比较的类型支持按时间查看趋势。
      </Typography.Paragraph>
      {features.quality && (
        <Space wrap>
          <Select
            aria-label="文件类型"
            value={filter('category')}
            options={[
              { value: '', label: '全部类型' },
              ...CATS.map((c) => ({ label: c.label, value: c.key })),
            ]}
            onChange={(v) => change('category', v)}
          />
          <Input
            allowClear
            placeholder="筛选文件名"
            value={filter('q')}
            onChange={(e) => change('q', e.target.value)}
          />
          <label>
            更新日（UTC）
            <Input
              type="date"
              value={filter('date')}
              onChange={(e) => change('date', e.target.value)}
            />
          </label>
          <Button onClick={() => set({})}>清除筛选</Button>
          <Link to="/data-quality">质量检查历史</Link>
          {features.jobRuns && <Link to="/reports/release-audit">按生成状态查发布巡检</Link>}
        </Space>
      )}
      {files.length === 0 ? (
        <EmptyState
          icon={<InboxOutlined />}
          accent={ACCENTS.rank}
          title={params.size ? '没有匹配的文件' : '暂无可读取的报表'}
          description={
            params.size
              ? '调整文件类型、文件名或更新日期。'
              : '先跑 eval / ab-report / ad-report / data-quality 等离线作业生成 CSV。'
          }
        />
      ) : (
        <Row gutter={[16, 16]}>
          {CATS.filter((c) => byCat(c.key).length > 0).map((c) => (
            <Col key={c.key} xs={24} md={12} xl={8}>
              <Card
                size="small"
                title={
                  <span>
                    {c.label} <Tag>{c.key}</Tag>
                  </span>
                }
              >
                <List<ReportFileInfo>
                  size="small"
                  dataSource={byCat(c.key)}
                  renderItem={(f) => (
                    <List.Item>
                      <Link
                        className="quality-filename"
                        to={`/reports/${c.key}?file=${encodeURIComponent(f.fileName)}`}
                      >
                        {features.quality ? f.fileName : f.timestamp}
                      </Link>
                      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                        {kb(f.sizeBytes)}
                      </Typography.Text>
                    </List.Item>
                  )}
                />
              </Card>
            </Col>
          ))}
        </Row>
      )}
    </>
  );
}
