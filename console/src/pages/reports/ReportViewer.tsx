import { lazy, Suspense, useMemo, useState, type ComponentType } from 'react';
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

import { features } from '../../config/features';
const ReleaseReports = lazy(() => import('./ReleaseReports'));
const ReportCompare = lazy(() => import('../../components/reports/ReportCompare'));

type Visualization = ComponentType<{ table: ReportTable }>;

function reportPanel(load: () => Promise<{ default: Visualization }>) {
  let module: ReturnType<typeof load> | undefined;
  const request = () => (module ??= load());
  // 预取阶段还没有原表。失败交给同一个 lazy Promise，拿到表后才显示可导出的降级视图。
  return { View: lazy(request), preload: () => void request().catch(() => undefined) };
}

const panels: Record<VizCategory, ReturnType<typeof reportPanel> | undefined> = {
  eval: reportPanel(() => import('../../components/reports/viz/EvalViz')),
  'ab-report': reportPanel(() => import('../../components/reports/viz/AbViz')),
  'ad-report': reportPanel(() => import('../../components/reports/viz/AdReportViz')),
  'data-quality': reportPanel(() => import('../../components/reports/viz/DataQualityViz')),
  'ad-quality': reportPanel(() => import('../../components/reports/viz/AdQualityViz')),
  'ad-attribution': reportPanel(() => import('../../components/reports/viz/AttributionViz')),
  'ad-delay': reportPanel(() => import('../../components/reports/viz/DelayViz')),
  bandit: reportPanel(() => import('../../components/reports/viz/BanditViz')),
  other: undefined,
};

export default function ReportViewer() {
  const { category = 'other' } = useParams();
  if (category === 'release-audit' && features.quality && features.jobRuns)
    return (
      <Suspense fallback={<ChartSkeleton height={260} />}>
        <ReleaseReports />
      </Suspense>
    );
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

  const panel = panels[vizCategoryOf(selected)];
  const View = panel?.View;
  const updated = filesOfCat.find((f) => f.fileName === selected)?.modifiedAt;
  const fileQuery = useQuery({
    queryKey: queryKeys.reportFile(selected),
    queryFn: () => {
      // 索引确认当前文件后，并行下载数据和这个分类的图表，不预取其他分类或对比模块。
      panel?.preload();
      return getReportFile(selected);
    },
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
      {features.quality && selected && (
        <div className="quality-filename">
          <strong>{selected}</strong>
          <span>
            文件更新 {updated ? new Date(updated).toLocaleString() : '未知'} ·
            未提供生成作业和执行结果
          </span>
          {category === 'data-quality' && (
            <Link to={'/data-quality?file=' + encodeURIComponent(selected)}>
              核对数据水位与异常
            </Link>
          )}
        </div>
      )}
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
            {View ? (
              <View table={fileQuery.data} />
            ) : (
              <Card size="small" title="明细">
                <CsvTable table={fileQuery.data} />
              </Card>
            )}
          </Suspense>
        </ErrorBoundary>
      ) : null}
    </Space>
  );
}
