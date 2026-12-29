import { expect, it, vi } from 'vitest';
import { ClientError } from '../errors';
import { decimal, parseDelivery, parsePreferences, parseReceipt, parseSession } from '../personal';
vi.mock('../client', () => ({ http: { request: vi.fn() } }));

const op = 'aaaaaaaa-1111-1111-1111-111111111111';
const ref = 'bbbbbbbb-2222-2222-2222-222222222222';
const id = 'cccccccc-3333-3333-3333-333333333333';
const item = {
  itemId: '9223372036854775807',
  position: 1,
  exposureId: ref,
  receiptRef: id,
  title: '走进大自然',
  category: '纪录片',
  description: '林间小道',
  reasonRef: null,
};
const view = {
  operationId: op,
  deliveryId: ref,
  policyVersion: 'natural-text-v1',
  minRatioBps: 5000,
  minDurationMs: 1000,
  state: 'COMPLETE',
  measurable: true,
  degraded: false,
  issuedAt: 1000,
  expiresAt: 301000,
  items: [item],
};

it('大整数必须是规范十进制字符串，零仅用于初始修订号', () => {
  expect(parseDelivery(view, op).items[0].itemId).toBe('9223372036854775807');
  for (const n of ['0', 1, '-1', '01', '1.0', '9223372036854775808'])
    expect(() => decimal(n)).toThrow(ClientError);
  expect(decimal('0', true)).toBe('0');
});
it('拒绝换号、未签发提前返回、超期与不可采集交付夹带回执', () => {
  for (const patch of [
    { operationId: ref },
    { state: 'PENDING' },
    { issuedAt: null },
    { expiresAt: 1000 },
    { expiresAt: 90000000 },
    { minRatioBps: 10001 },
    { minDurationMs: -1 },
    { measurable: false },
    { items: [{ ...item, receiptRef: null }] },
  ])
    expect(() => parseDelivery({ ...view, ...patch }, op)).toThrow(ClientError);
  const hidden = { ...item, receiptRef: null };
  expect(
    parseDelivery({ ...view, items: [hidden], measurable: false }, op).items[0].receiptRef,
  ).toBeNull();
});
it('内容、曝光、回执和位置在交付内唯一，过滤后位置允许不连续', () => {
  const next = { ...item, itemId: '1', position: 3, exposureId: op, receiptRef: ref };
  expect(parseDelivery({ ...view, items: [item, next] }, op).items).toHaveLength(2);
  for (const key of ['itemId', 'position', 'exposureId', 'receiptRef'] as const)
    expect(() =>
      parseDelivery({ ...view, items: [item, { ...next, [key]: item[key] }] }, op),
    ).toThrow(ClientError);
});
it('偏好按规则类型和版本解释，拒绝错位或未来规则', () => {
  const rule = {
    kind: 'LESS_CATEGORY',
    targetType: 'CATEGORY',
    target: '旅行',
    version: '2',
    ruleId: id,
    expiresAt: null,
  };
  const page = { revision: '2', writable: true, sessions: false, nextCursor: null, items: [rule] };
  expect(parsePreferences(page).items[0]).toEqual(rule);
  for (const patch of [
    { version: '3' },
    { targetType: 'ITEM' },
    { kind: 'BLOCK_ITEM' },
    { kind: 'UNKNOWN' },
  ])
    expect(() => parsePreferences({ ...page, items: [{ ...rule, ...patch }] })).toThrow(
      ClientError,
    );
});
it('回执只接受原命令、原政策、原曝光，待定点击不会被记为完成', () => {
  const input = {
    kind: 'CLICK' as const,
    receiptRef: ref,
    exposureId: id,
    policyVersion: view.policyVersion,
  };
  const reply = { ...input, commandId: op, receiptId: ref, qualified: false, state: 'PENDING' };
  expect(parseReceipt(reply, op, input).qualified).toBe(false);
  for (const patch of [
    { commandId: ref },
    { exposureId: op },
    { qualified: true },
    { kind: 'VISIBLE' },
    { state: 'COMPLETED' },
    { policyVersion: 'v2' },
  ])
    expect(() => parseReceipt({ ...reply, ...patch }, op, input)).toThrow(ClientError);
});
it('关闭确认必须返回同一会话且已关闭，事件序号不能充当控制回执', () => {
  const close = { action: 'CLOSE' as const, sessionRef: ref };
  const reply = {
    ...close,
    policyVersion: 'session-v1',
    state: 'CLOSED',
    commandId: op,
    generation: '4',
    expiresAt: 30000,
  };
  expect(parseSession(reply, op, close).sessionRef).toBe(ref);
  for (const patch of [
    { seq: 1 },
    { state: 'OPEN' },
    { sessionRef: id },
    { policyVersion: 'session-v2' },
  ])
    expect(() => parseSession({ ...reply, ...patch }, op, close)).toThrow(ClientError);
});
