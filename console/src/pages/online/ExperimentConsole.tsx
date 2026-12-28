import { showApiError } from '../../api/errors';
import { features } from '../../config/features';
import { lazyPage } from '../../utils/lazyPage';
import { Suspense, useRef, useState } from 'react';
import { exposureEpoch } from '../../exposure/identity';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  App,
  Alert,
  Button,
  Card,
  Divider,
  InputNumber,
  Popconfirm,
  Space,
  Switch,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import {
  clearOverride,
  getExperiment,
  setGlobalEnabled,
  setLayerEnabled,
  setVariantWeight,
} from '../../api/experiment';
import { queryKeys } from '../../api/queryKeys';
import { toApiError } from '../../api/client';
import type { ExperimentLayer, ExperimentWriteResult } from '../../api/types';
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

function layerSignature(layer?: ExperimentLayer) {
  if (!layer) return;
  return JSON.stringify([
    layer.enabled !== false,
    layer.salt,
    Object.entries(layer.variants).sort(([a], [b]) => a.localeCompare(b)),
  ]);
}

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
  const { message } = App.useApp();
  const queryClient = useQueryClient();
  const query = useQuery({ queryKey: queryKeys.experiment(), queryFn: getExperiment });
  const snap = query.data;
  const abQuery = useAbReport();
  const abRows = abQuery.data?.rows ?? [];

  // 草稿仅保存用户实际编辑的字段，快照刷新不覆盖未提交的层。
  const [weights, setWeights] = useState<Record<string, number | null>>({});
  const origins = useRef(new Map<string, string | undefined>());
  const saving = useRef(false);
  const [conflict, setConflict] = useState<string>();
  const [receipt, setReceipt] = useState<{
    layer: string;
    confirmed: string[];
    unknown?: string;
    unsent: string[];
    mismatches: string[];
  }>();
  const currentWeight = (layer: string, variant: string) => {
    const key = `${layer}/${variant}`;
    return key in weights ? weights[key] : snap!.staticLayers[layer].variants[variant];
  };
  const discard = (layer: string, variants: string[]) =>
    setWeights((old) => {
      const next = { ...old };
      for (const variant of variants) delete next[`${layer}/${variant}`];
      return next;
    });

  const applyWrite = async (fn: () => Promise<ExperimentWriteResult>, ok: string) => {
    const r = await fn();
    message.success(ok);
    await queryClient.invalidateQueries({ queryKey: queryKeys.experiment() });
    return r;
  };

  const onWriteError = async (error: unknown) => {
    showApiError(error, message.error);
    // 写入可能已生效或仅部分成功，失败后也读取实际配置；取消时不显示错误通知。
    await queryClient.invalidateQueries({ queryKey: queryKeys.experiment() });
  };

  const globalMut = useMutation({
    mutationFn: (v: boolean) =>
      applyWrite(() => setGlobalEnabled(v), `全局实验 ${v ? '开启' : '关闭'}`),
    onError: onWriteError,
  });
  const layerMut = useMutation({
    mutationFn: ({ layer, value }: { layer: string; value: boolean }) =>
      applyWrite(() => setLayerEnabled(layer, value), `层 ${layer} ${value ? '开启' : '关闭'}`),
    onError: onWriteError,
  });
  const saveLayerMut = useMutation({
    retry: false,
    onSettled: () => {
      saving.current = false;
    },
    mutationFn: async ({
      layer,
      changes,
      epoch,
    }: {
      layer: string;
      changes: { variant: string; value: number }[];
      epoch: number;
    }) => {
      if (epoch !== exposureEpoch()) return;
      setReceipt(undefined);
      const latest = await query.refetch();
      if (epoch !== exposureEpoch() || !latest.isSuccess) return;
      const actual = latest.data.staticLayers[layer];
      if (
        !actual ||
        !origins.current.has(layer) ||
        origins.current.get(layer) !== layerSignature(actual)
      ) {
        setConflict(layer);
        return;
      }
      const confirmed: string[] = [];
      let unknown: string | undefined;
      for (const { variant, value } of changes) {
        if (epoch !== exposureEpoch()) return;
        try {
          await setVariantWeight(layer, variant, value);
          confirmed.push(variant);
        } catch (error) {
          if (epoch !== exposureEpoch()) return;
          unknown = variant;
          showApiError(error, message.error);
          break;
        }
      }
      if (epoch !== exposureEpoch()) return;
      // 非原子接口。回读只核对实际值，不能由 HTTP 成功推断整层已经一致。
      await queryClient.invalidateQueries({
        queryKey: queryKeys.experiment(),
        refetchType: 'none',
      });
      const result = await query.refetch();
      if (epoch !== exposureEpoch()) return;
      const matches = changes
        .filter(
          (c) =>
            result.isSuccess &&
            confirmed.includes(c.variant) &&
            result.data.staticLayers[layer]?.variants[c.variant] === c.value,
        )
        .map((c) => c.variant);
      discard(layer, matches);
      if (matches.length === changes.length) origins.current.delete(layer);
      else if (
        result.isSuccess &&
        layerSignature(result.data.staticLayers[layer]) !== origins.current.get(layer)
      )
        setConflict(layer);
      const mismatches = confirmed.filter((v) => !matches.includes(v));
      const unsent = changes.slice(confirmed.length + (unknown ? 1 : 0)).map((c) => c.variant);
      setReceipt({ layer, confirmed, unknown, unsent, mismatches });
      if (!unknown && !mismatches.length) message.success(`已保存 ${layer} 层权重`);
    },
  });
  const clearMut = useMutation({
    mutationFn: () => applyWrite(clearOverride, '已清空 override'),
    onError: onWriteError,
  });

  const busy =
    globalMut.isPending ||
    layerMut.isPending ||
    clearMut.isPending ||
    saveLayerMut.isPending ||
    query.isFetching;
  const locked = busy || query.isError;
  const readError = query.isError ? (
    <Alert
      type="error"
      showIcon
      message={toApiError(query.error).message}
      description={snap ? '回读失败，保留草稿。请核对实际权重后再操作。' : undefined}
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
        description="开关立即生效。权重按层保存，只提交有变化的整数项。离开本页会丢失未保存的草稿。"
      />
      {readError}
      {conflict && (
        <Alert
          type="warning"
          showIcon
          message={`${conflict} 层配置已变化，草稿已保留`}
          description="已停止提交。请核对当前值和剩余草稿。逐项接口无法保证多个变体同时生效。"
          action={
            <Space wrap>
              <Button
                disabled={
                  locked ||
                  !snap.staticLayers[conflict] ||
                  Object.keys(weights).some(
                    (key) =>
                      key.startsWith(conflict + '/') &&
                      !Object.prototype.hasOwnProperty.call(
                        snap.staticLayers[conflict].variants,
                        key.slice(conflict.length + 1),
                      ),
                  )
                }
                onClick={() => {
                  origins.current.set(conflict, layerSignature(snap.staticLayers[conflict]));
                  setConflict(undefined);
                }}
              >
                以当前配置继续编辑
              </Button>
              <Button
                disabled={busy}
                onClick={() => {
                  discard(
                    conflict,
                    Object.keys(weights)
                      .filter((key) => key.startsWith(conflict + '/'))
                      .map((k) => k.slice(conflict.length + 1)),
                  );
                  origins.current.delete(conflict);
                  setConflict(undefined);
                }}
              >
                放弃冲突草稿
              </Button>
            </Space>
          }
        />
      )}
      {receipt && (
        <Alert
          type={receipt.unknown || receipt.mismatches.length ? 'warning' : 'success'}
          showIcon
          message={`${receipt.layer} 层上次保存 · 已确认 ${receipt.confirmed.join('、') || '无'}`}
          description={`需核对 ${[...receipt.mismatches, receipt.unknown].filter(Boolean).join('、') || '无'} · 未发送 ${receipt.unsent.join('、') || '无'} · ${!receipt.confirmed.length ? '未收到成功确认，请核对实际值。' : receipt.mismatches.length ? '部分已确认项未能通过回读核对，请检查当前值。' : '已确认项与回读一致。'}`}
        />
      )}
      <Card>
        <Space align="center" size={16} wrap>
          <Typography.Text strong>全局实验开关</Typography.Text>
          <Switch
            aria-label="全局实验开关"
            disabled={locked}
            checked={globalOn}
            loading={globalMut.isPending}
            onChange={(v) => globalMut.mutate(v)}
          />
          <Typography.Text type="secondary">立即写入 Redis，影响后续请求。</Typography.Text>
          <Popconfirm
            title="清空所有 Redis 覆盖,回落到 yml 静态配置?"
            description="会重置全部层的开关和权重覆盖，本页未提交的输入仍保留。"
            onConfirm={() => !locked && clearMut.mutate()}
          >
            <Button danger disabled={locked} loading={clearMut.isPending}>
              清除 override
            </Button>
          </Popconfirm>
        </Space>
      </Card>

      <Card size="small" title="分层放量">
        <Space direction="vertical" size={10} style={{ width: '100%' }}>
          {Object.entries(snap.staticLayers).map(([layer, cfg]) => {
            const meta = LAYER_META[layer];
            const variants = Object.keys(cfg.variants);
            const changed = variants.filter((v) => currentWeight(layer, v) !== cfg.variants[v]);
            const invalid = changed.some((v) => {
              const w = currentWeight(layer, v);
              return w === null || !Number.isInteger(w) || w < 0 || w > 100;
            });

            return (
              <div key={layer} className={`exp-layer${layer === 'ad' ? ' exp-layer-ad' : ''}`}>
                <Space align="center" wrap size={8} style={{ minWidth: 220 }}>
                  <Switch
                    aria-label={layer + ' 实验开关'}
                    disabled={locked}
                    checked={cfg.enabled !== false}
                    loading={layerMut.isPending && layerMut.variables?.layer === layer}
                    onChange={(v) => layerMut.mutate({ layer, value: v })}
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
                          disabled={busy}
                          status={changed.includes(variant) ? 'warning' : undefined}
                          min={0}
                          max={100}
                          size="small"
                          value={currentWeight(layer, variant)}
                          onChange={(v) => {
                            if (!origins.current.has(layer))
                              origins.current.set(layer, layerSignature(cfg));
                            setWeights((w) => ({ ...w, [key]: v }));
                          }}
                        />
                        {changed.includes(variant) && (
                          <Typography.Text type="secondary">
                            当前 {cfg.variants[variant]}
                          </Typography.Text>
                        )}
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
                  <Button
                    size="small"
                    type="primary"
                    aria-label="保存"
                    disabled={locked || !!conflict || invalid || !changed.length}
                    loading={saveLayerMut.isPending && saveLayerMut.variables?.layer === layer}
                    onClick={() => {
                      if (saving.current) return;
                      saving.current = true;
                      saveLayerMut.mutate({
                        layer,
                        epoch: exposureEpoch(),
                        changes: changed.map((variant) => ({
                          variant,
                          value: currentWeight(layer, variant)!,
                        })),
                      });
                    }}
                  >
                    保存
                  </Button>
                  {changed.length > 0 && (
                    <Button
                      size="small"
                      disabled={busy}
                      onClick={() => {
                        origins.current.delete(layer);
                        if (layer === conflict) setConflict(undefined);
                        discard(layer, variants);
                      }}
                    >
                      放弃本层草稿
                    </Button>
                  )}
                  {invalid && (
                    <Typography.Text type="danger">权重须为 0 到 100 的整数</Typography.Text>
                  )}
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
