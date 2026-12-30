// 全批字段会在每个实验臂重复。先验证一致性，只对分臂计数求和。
const visible = [
  'basis',
  'policy_version',
  'window_state',
  'unique_visible',
  'unique_clicked',
  'visible_ctr',
];
const shared = [
  ...visible,
  'input_sha256',
  'source',
  'start',
  'end',
  'horizon',
  'watermark',
  'sourceAccepted',
  'holesClosed',
];
const incomplete = {
  warning: true,
  text: '证据不完整，无法核对可见 CTR。请检查报表字段和各组的批次。',
};
const count = (s: string) =>
  /^(0|[1-9]\d*)$/.test(s) && Number.isSafeInteger(Number(s)) ? Number(s) : NaN;

export function visibleEvidence(columns: string[], rows: Record<string, string>[]) {
  if (!visible.some((k) => columns.includes(k))) {
    if (rows.length && rows.every((r) => r.source === 'LEGACY_DELIVERY'))
      return { warning: false, text: '旧交付口径，按交付次数计算 CTR。' };
    return;
  }
  const first = rows[0];
  if (
    rows.length !== 2 ||
    new Set(columns).size !== columns.length ||
    !shared.every((k) => columns.includes(k) && rows.every((r) => r[k] === first[k])) ||
    !/^[a-f0-9]{64}$/.test(first.input_sha256) ||
    !first.policy_version ||
    ['scope', 'dataset', 'scene', 'version', 'status', 'blockers', 'build', 'modelSha'].some(
      (key) => columns.includes(key) && rows.some((r) => r[key] !== first[key]),
    ) ||
    !rows.some((r) => r.bucket === 'v1') ||
    !rows.some((r) => r.bucket === 'onnx')
  )
    return incomplete;
  const sandbox = first.basis === 'SANDBOX_VISIBLE' && first.source === 'SANDBOX';
  if (!sandbox && !(first.basis === 'VERIFIED_VISIBLE' && first.source === 'VERIFIED_VISIBLE'))
    return incomplete;

  const n = count(first.unique_visible),
    hits = count(first.unique_clicked);
  const start = count(first.start),
    end = count(first.end),
    horizon = count(first.horizon);
  const watermark = count(first.watermark),
    accepted = count(first.sourceAccepted);
  if (
    !(
      start < end &&
      horizon > 0 &&
      Number.isSafeInteger(end + horizon) &&
      watermark >= 0 &&
      accepted >= 0
    ) ||
    !['true', 'false'].includes(first.holesClosed) ||
    rows.some((r) => !(count(r.clicks) <= count(r.impressions))) ||
    rows.reduce((sum, r) => sum + count(r.impressions), 0) !== n ||
    rows.reduce((sum, r) => sum + count(r.clicks), 0) !== hits
  )
    return incomplete;
  const mature = first.holesClosed === 'true' && watermark >= end + horizon && n === accepted;
  const state = !mature ? 'INCOMPLETE' : n ? 'MATURE' : 'NO_DATA';
  if (state !== first.window_state) return incomplete;
  const label = sandbox ? '沙箱可见' : '已核准可见';
  if (state !== 'MATURE') {
    if (first.visible_ctr !== '' || rows.some((r) => r.ctr !== '')) return incomplete;
    return {
      warning: !mature,
      text:
        label +
        (mature ? ' · 暂无合格曝光，CTR 未定义。' : ' · 观测窗口未完整核验，暂不展示 CTR。'),
    };
  }
  const matches = (raw: string, clicks: number, total: number) =>
    total === 0
      ? raw === ''
      : /^(?:0|[1-9])(?:\.\d+)?(?:[eE]-?\d+)?$/.test(raw) && Number(raw) === clicks / total;
  if (
    !matches(first.visible_ctr, hits, n) ||
    rows.some((r) => !matches(r.ctr, count(r.clicks), count(r.impressions)))
  )
    return incomplete;
  return {
    warning: false,
    text:
      label +
      ' · 全批可见 CTR ' +
      ((100 * hits) / n).toFixed(2) +
      '%（' +
      hits +
      ' 次点击 / ' +
      n +
      ' 次可见曝光），仅供诊断。',
  };
}
