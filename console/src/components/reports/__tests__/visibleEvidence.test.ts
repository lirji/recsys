import { expect, it } from 'vitest';
import { parseAbTable } from '../../experiment/abReport';

function batch(overrides: Record<string, string> = {}) {
  const shared = {
    source: 'VERIFIED_VISIBLE',
    basis: 'VERIFIED_VISIBLE',
    policy_version: 'm1',
    input_sha256: 'a'.repeat(64),
    start: '100',
    end: '200',
    horizon: '20',
    watermark: '220',
    sourceAccepted: '4',
    holesClosed: 'true',
    window_state: 'MATURE',
    unique_visible: '4',
    unique_clicked: '0',
    visible_ctr: '0.0',
    ...overrides,
  };
  const columns = ['bucket', 'impressions', 'clicks', 'ctr', 'users', ...Object.keys(shared)];
  const rows = ['v1', 'onnx'].map((bucket) => [
    bucket,
    shared.unique_visible === '0' ? '0' : '2',
    '0',
    shared.visible_ctr,
    '1',
    ...Object.values(shared),
  ]);
  return { fileName: 'ab-report-test.csv', category: 'ab-report' as const, columns, rows };
}
it('区分已核准可见的零点击和无分母', () => {
  const zero = parseAbTable(batch());
  expect(zero.evidence?.text).toContain('已核准可见 · 全批可见 CTR 0.00%');
  const empty = parseAbTable(
    batch({ unique_visible: '0', sourceAccepted: '0', visible_ctr: '', window_state: 'NO_DATA' }),
  );
  expect(empty.evidence?.text).toContain('暂无合格曝光');
  expect(empty.rows.every((r) => Number.isNaN(r.ctr))).toBe(true);
});
it('水位少一毫秒或来源数量不一致时不展示比率', () => {
  for (const overrides of [
    { watermark: '219' },
    { sourceAccepted: '5' },
    { holesClosed: 'false' },
  ] as Record<string, string>[]) {
    const report = parseAbTable(
      batch({ ...overrides, visible_ctr: '', window_state: 'INCOMPLETE' }),
    );
    expect(report.evidence?.text).toContain('暂不展示');
    expect(report.rows.every((r) => Number.isNaN(r.ctr))).toBe(true);
  }
});
it('拒绝部分字段、重复列、伪造总数和跨批数据', () => {
  for (const change of ['missing', 'duplicate', 'sum', 'mixed']) {
    const table = batch();
    if (change === 'missing') table.columns.pop();
    if (change === 'duplicate') table.columns.push('basis');
    if (change === 'sum') table.rows[1][1] = '4';
    if (change === 'mixed') table.rows[1][table.columns.indexOf('policy_version')] = 'm2';
    const report = parseAbTable(table);
    expect(report.evidence?.text).toContain('证据不完整');
    expect(report.rows.every((r) => Number.isNaN(r.ctr))).toBe(true);
    expect(report.hasSignificance).toBe(false);
  }
});
