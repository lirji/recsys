import { Alert, Typography } from 'antd';
import { inspectTrace, type Trace } from './inspectTrace';

export default function AssistantPanel({ trace }: { trace: Trace }) {
  const result = inspectTrace(trace);
  if (!result)
    return (
      <Alert
        type="warning"
        showIcon
        message="证据不足，无法分析本次请求"
        description="请核对调用树完整性、根调用和各段的时间范围。"
      />
    );
  const { root, earliest, errorCount, unknown, children, uncoveredUs } = result;
  return (
    <Alert
      showIcon
      type={errorCount ? 'warning' : 'info'}
      message="单次请求分析"
      description={
        <div className="command-detail">
          {earliest ? (
            <div>
              按开始时刻排序，最早标错的调用段来自 <strong>{earliest.service}</strong>
              。请先核对该段及其父调用。仅凭先后顺序无法确定根因。
            </div>
          ) : (
            <div>
              当前调用树未记录明确错误。
              {unknown > 0
                ? '有 ' + unknown + ' 段没有状态，无法确认执行成功。'
                : '单次请求无法说明整体服务质量。'}
            </div>
          )}
          <div>
            {children
              ? '合并重叠区间后，根调用中有 ' +
                Number((uncoveredUs / 1000).toFixed(3)) +
                ' ms 未被直接子调用覆盖。该时段可能包含本地计算、等待或未采样调用。'
              : '没有直接子调用，无法拆分耗时。'}
          </div>
          <Typography.Text type="secondary">
            证据 · {new Date(trace.rootStartMs).toISOString()} · 根段 {root.spanId}
            {earliest && ' · 错误段 ' + earliest.spanId}
          </Typography.Text>
        </div>
      }
    />
  );
}
