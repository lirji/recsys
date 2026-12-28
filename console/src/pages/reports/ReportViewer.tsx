import { lazy, Suspense, useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Breadcrumb, Card, Select, Space } from 'antd';
import { FileSearchOutlined, LineChartOutlined } from '@ant-design/icons';
import { ChartSkeleton } from '../../components/Skeletons';
import EmptyState from '../../components/EmptyState';
import CollapsibleCard from '../../components/CollapsibleCard';
import { ACCENTS } from '../../theme/tokens';
import { Link, useParams, useSearchParams } from 'react-router-dom';
import { getReportFile, getReportIndex, vizCategoryOf, type VizCategory } from '../../api/report';
import { toApiError } from '../../api/client';
import type { ReportTable } from '../../api/types';
import ErrorBoundary from '../../components/ErrorBoundary';
import CsvTable from '../../components/reports/CsvTable';
import PageHeader from '../../components/PageHeader';
import { useAuth } from '../../hooks/useAuth';
import { queryKeys } from '../../api/queryKeys';

const EvalViz = lazy(() => import('../../components/reports/viz/EvalViz'));
const AbViz = lazy(() => import('../../components/reports/viz/AbViz'));
const AdReportViz = lazy(() => import('../../components/reports/viz/AdReportViz'));
const DataQualityViz = lazy(() => import('../../components/reports/viz/DataQualityViz'));
const AdQualityViz = lazy(() => import('../../components/reports/viz/AdQualityViz'));
const AttributionViz = lazy(() => import('../../components/reports/viz/AttributionViz'));
const DelayViz = lazy(() => import('../../components/reports/viz/DelayViz'));
const BanditViz = lazy(() => import('../../components/reports/viz/BanditViz'));
const ReportCompare = lazy(() => import('../../components/reports/ReportCompare'));

function renderViz(category: string, table: ReportTable) {
  switch (category) {
    case 'eval':
      return <EvalViz table={table} />;
    case 'ab-report':
      return <AbViz table={table} />;
    case 'ad-report':
      return <AdReportViz table={table} />;
    case 'data-quality':
      return <DataQualityViz table={table} />;
    case 'ad-quality':
      return <AdQualityViz table={table} />;
    case 'ad-attribution':
      return <AttributionViz table={table} />;
    case 'ad-delay':
      return <DelayViz table={table} />;
    case 'bandit':
      return <BanditViz table={table} />;
    default:
      return (
        <Card size="small" title="明细">
          <CsvTable table={table} />
        </Card>
      );
  }
}

export default function ReportViewer() {
  const { category = 'other' } = useParams();
  return <CategoryReports category={category} key={category} />;
}

function CategoryReports({ category }: { category: string }) {
  const { user } = useAuth();
  const [search, setSearch] = useSearchParams();
  const adjusted = category === 'ab-report' && search.get('mode') === 'cuped';
  const fileParam = search.get('file') ?? '';
  const [compareFiles, setCompareFiles] = useState<string[]>([]);

  const index = useQuery({ queryKey: queryKeys.reportIndex(), queryFn: getReportIndex });
  // 按「文件名前缀派生的分类」过滤,而非后端 category —— 这样 ad-attribution 等隐藏类型也能各自成组、dispatch 到专属 viz。
  const filesOfCat = useMemo(
    () => (index.data ?? []).filter((f) => vizCategoryOf(f.fileName) === category),
    [index.data, category],
  );
  const fileAllowed = !fileParam || filesOfCat.some((f) => f.fileName === fileParam);
  const selected = fileAllowed ? fileParam || filesOfCat[0]?.fileName || '' : '';

  const fileQuery = useQuery({
    queryKey: queryKeys.reportFile(selected),
    queryFn: () => getReportFile(selected),
    enabled: index.isSuccess && !!selected,
  });

  const compareInfos = useMemo(
    () => filesOfCat.filter((f) => compareFiles.includes(f.fileName)),
    [filesOfCat, compareFiles],
  );

  const heading = (
    <>
      <PageHeader title={`报表 · ${category}`} accent={ACCENTS.rank} />
      <Breadcrumb items={[{ title: <Link to="/reports">报表总览</Link> }, { title: category }]} />
    </>
  );
  if (!index.isSuccess)
    return (
      <Space direction="vertical" size={16} style={{ width: '100%' }}>
        {heading}
        {index.isError ? (
          <Alert
            type="error"
            showIcon
            message={toApiError(index.error).message}
            action={<Button onClick={() => void index.refetch()}>重试索引</Button>}
          />
        ) : (
          <ChartSkeleton height={260} />
        )}
      </Space>
    );
  const comparable = [
    'eval',
    'ab-report',
    'ad-report',
    'ad-attribution',
    'ad-quality',
    'data-quality',
  ].includes(category);
  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      {heading}
      {!fileAllowed ? (
        <Alert type="warning" showIcon message="文件不在当前分类索引中，请重新选择。" />
      ) : null}
      <Space wrap>
        <span>选择文件</span>
        <Select
          aria-label="报表文件"
          style={{ width: 'min(320px, calc(100vw - 64px))' }}
          value={selected || undefined}
          placeholder={filesOfCat.length ? '请选择报表文件' : '该分类暂无文件'}
          onChange={(v) => setSearch(adjusted ? { file: v, mode: 'cuped' } : { file: v })}
          options={filesOfCat.map((f) => ({
            value: f.fileName,
            label: `${f.timestamp} (${f.fileName})`,
          }))}
        />
        {category === 'ab-report' && selected && user?.roles.includes('ADMIN') && (
          <Link
            to={
              '/bucket-board?file=' + encodeURIComponent(selected) + (adjusted ? '&mode=cuped' : '')
            }
          >
            在桶对比大盘查看
          </Link>
        )}
      </Space>

      {!adjusted && comparable && filesOfCat.length >= 2 ? (
        <CollapsibleCard
          title="趋势对比(跨时间戳,选 2+ 份叠加)"
          icon={<LineChartOutlined />}
          accent={ACCENTS.recall}
          defaultOpen={false}
          deferMount
        >
          <Space direction="vertical" size={12} style={{ width: '100%' }}>
            <Select
              aria-label="趋势对比文件"
              mode="multiple"
              allowClear
              style={{ width: '100%' }}
              placeholder="选择 2 份及以上同类型报表进行趋势对比"
              value={compareInfos.map((f) => f.fileName)}
              onChange={setCompareFiles}
              maxTagCount="responsive"
              options={filesOfCat.map((f) => ({ value: f.fileName, label: f.timestamp }))}
            />
            {compareInfos.length >= 2 ? (
              <ErrorBoundary
                resetKey={category}
                fallback={
                  <Alert
                    type="warning"
                    showIcon
                    message="对比视图未能加载，请在下方分别查看单份报表。"
                  />
                }
              >
                <Suspense fallback={<ChartSkeleton height={280} />}>
                  <ReportCompare category={category as VizCategory} files={compareInfos} />
                </Suspense>
              </ErrorBoundary>
            ) : (
              <Alert type="info" showIcon message="至少选择 2 份报表以查看趋势折线" />
            )}
          </Space>
        </CollapsibleCard>
      ) : null}

      {!fileAllowed ? null : !selected ? (
        <EmptyState
          icon={<FileSearchOutlined />}
          accent={ACCENTS.rank}
          title="该分类暂无报表文件"
          description="先运行对应的离线评测 / 报表作业生成 CSV,再回来查看。"
        />
      ) : fileQuery.isLoading ? (
        <ChartSkeleton height={360} />
      ) : fileQuery.isError ? (
        <Alert
          type="error"
          showIcon
          message={toApiError(fileQuery.error).message}
          action={<Button onClick={() => void fileQuery.refetch()}>重试文件</Button>}
        />
      ) : fileQuery.data ? (
        <ErrorBoundary
          key={selected}
          fallback={
            <Card title="报表原表" size="small">
              <div className="obs-page">
                <Alert showIcon type="warning" message="可视化未能加载，仍可查阅或导出原表。" />
                <CsvTable table={fileQuery.data} />
              </div>
            </Card>
          }
        >
          <Suspense fallback={<ChartSkeleton height={360} />}>
            {renderViz(category, fileQuery.data)}
          </Suspense>
        </ErrorBoundary>
      ) : null}
    </Space>
  );
}
