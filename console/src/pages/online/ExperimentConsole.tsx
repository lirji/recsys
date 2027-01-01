import { features } from '../../config/features';
import { lazyPage } from '../../utils/lazyPage';
import { Suspense } from 'react';

import { useQuery } from '@tanstack/react-query';
import {
  Alert,
  Button,
  Card,
  Divider,
  InputNumber,
  Space,
  Switch,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import { getExperiment } from '../../api/experiment';
import { queryKeys } from '../../api/queryKeys';
import { toApiError } from '../../api/client';
import AbSignificancePanel from '../../components/experiment/AbSignificancePanel';
import { useAbReport, variantOnlineStat } from '../../components/experiment/abReport';
import PageHeader from '../../components/PageHeader';
import { ResultRowsSkeleton } from '../../components/Skeletons';
import { ACCENTS } from '../../theme/tokens';

const LAYER_META: Record<string, { label: string; hint: string }> = {
  recall: { label: '召回', hint: '通道组合,进推荐 bucketTag' },
  rank: { label: '排序', hint: '打分策略' },
  rerank: { label: '重排', hint: '多样性 / MMR / DPP' },
  ad: { label: '广告', hint: 'reserve-price 等;单独分桶,不混入推荐 bucketTag' },
};

const VersionEditor = lazyPage(() => import('../../components/experiment/VersionEditor'));

export default function ExperimentConsole() {
  if (features.experimentVersions)
    return (
      <Suspense fallback={<ResultRowsSkeleton rows={4} />}>
        <VersionEditor />
      </Suspense>
    );
  return <LegacyExperiment />;
}

function LegacyExperiment() {
  const query = useQuery({ queryKey: queryKeys.experiment(), queryFn: getExperiment });
  const snap = query.data;
  const abQuery = useAbReport();
  const abRows = abQuery.data?.rows ?? [];

  const readError = query.isError ? (
    <Alert
      type="error"
      showIcon
      message={toApiError(query.error).message}
      description={snap ? '当前快照已过期，重试后核对。' : undefined}
      action={
        <Button loading={query.isFetching} onClick={() => void query.refetch()}>
          重新读取
        </Button>
      }
    />
  ) : null;
  if (query.isLoading) return <ResultRowsSkeleton rows={4} />;
  if (!snap) return readError;

  const globalOn = snap.enabled ?? snap.staticEnabled;

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title="实验管理"
        accent={ACCENTS.rank}
        description="当前配置只读。变更须使用已授权的实验版本命令。"
      />
      {readError}
      <Card>
        <Space align="center" size={16} wrap>
          <Typography.Text strong>全局实验开关</Typography.Text>
          <Switch aria-label="全局实验开关" disabled checked={globalOn} />
          <Typography.Text type="secondary">旧版即时开关已停用</Typography.Text>
        </Space>
      </Card>

      <Card size="small" title="分层放量">
        <Space direction="vertical" size={10} style={{ width: '100%' }}>
          {Object.entries(snap.staticLayers).map(([layer, cfg]) => {
            const meta = LAYER_META[layer];
            const variants = Object.keys(cfg.variants);
            return (
              <div key={layer} className={`exp-layer${layer === 'ad' ? ' exp-layer-ad' : ''}`}>
                <Space align="center" wrap size={8} style={{ minWidth: 220 }}>
                  <Switch
                    aria-label={layer + ' 实验开关'}
                    disabled
                    checked={cfg.enabled !== false}
                  />
                  <Tooltip title={meta?.hint}>
                    <Typography.Text strong>{meta?.label ?? layer}</Typography.Text>
                  </Tooltip>
                  <Tag>{layer}</Tag>
                  {layer === 'ad' ? <Tag color="gold">广告专用分桶</Tag> : null}
                </Space>
                <Space align="center" wrap size={10} className="exp-weights">
                  {variants.map((variant) => {
                    const key = `${layer}/${variant}`;
                    const st = abRows.length ? variantOnlineStat(abRows, layer, variant) : null;
                    return (
                      <Space wrap className="exp-variant" key={variant} size={6}>
                        <Typography.Text className="mono" style={{ fontSize: 12 }}>
                          {variant}
                        </Typography.Text>
                        <InputNumber
                          aria-label={key + ' 权重'}
                          disabled
                          value={cfg.variants[variant]}
                        />
                        {st && Number.isFinite(st.ctr) ? (
                          <Typography.Text
                            type="secondary"
                            className="mono"
                            style={{ fontSize: 12 }}
                          >
                            {(st.ctr * 100).toFixed(2)}%
                            {st.anySignificant ? (
                              <Tag color="green" style={{ marginInlineStart: 4 }}>
                                含显著桶
                              </Tag>
                            ) : null}
                          </Typography.Text>
                        ) : null}
                      </Space>
                    );
                  })}
                </Space>
              </div>
            );
          })}
        </Space>
      </Card>

      <AbSignificancePanel
        data={abQuery.data}
        isLoading={abQuery.isLoading}
        isError={abQuery.isError}
        error={abQuery.error}
      />

      <Card size="small" title="当前 Redis 覆盖 (overrides)">
        <Divider style={{ margin: '4px 0 12px' }} />
        <pre className="json-block">{JSON.stringify(snap.overrides ?? {}, null, 2)}</pre>
      </Card>
    </Space>
  );
}
