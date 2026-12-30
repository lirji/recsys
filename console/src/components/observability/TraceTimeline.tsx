import { useRef, useState } from 'react';
import { Alert, Button, Grid, Spin, Tag } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { getTrace, type TimelineRow } from '../../api/traces';
import { toApiError } from '../../api/errors';
import type { ExposureIdentity } from '../../api/exposure';
import ScopedPanel from '../ScopedPanel';
import { features } from '../../config/features';
import TraceEvidence from './TraceEvidence';
import AssistantPanel from './AssistantPanel';
import { ACCENTS, BRAND } from '../../theme/tokens';

export default function TraceTimeline({ id }: { id: string }) {
  const toggle = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  return (
    <div className="command-detail">
      <div>
        <Button ref={toggle} aria-expanded={open} onClick={() => setOpen(!open)}>
          {open ? '收起调用树' : '查询调用树'}
        </Button>
      </div>
      {open && (
        <ScopedPanel>
          {(identity) => (
            <Timeline
              revoke={() => {
                setOpen(false);
                toggle.current?.focus();
              }}
              id={id}
              identity={identity}
              onRetry={() => toggle.current?.focus()}
            />
          )}
        </ScopedPanel>
      )}
    </div>
  );
}

const ms = (n: number) => Number((n / 1000).toFixed(3)) + ' ms';

function Timeline({
  id,
  identity,
  onRetry,
  revoke,
}: {
  id: string;
  identity: ExposureIdentity;
  onRetry: () => void;
  revoke: () => void;
}) {
  const { md } = Grid.useBreakpoint();
  const [analyzed, setAnalyzed] = useState<Awaited<ReturnType<typeof getTrace>>>();

  const query = useQuery({
    queryKey: ['trace', identity, id],
    queryFn: ({ signal }) => getTrace(id, identity, signal),
    gcTime: 0,
    retry: false,
    refetchOnReconnect: false,
  });
  if (query.isError) {
    const info = toApiError(query.error);
    return (
      <Alert
        type="warning"
        showIcon
        message={info.status === 404 ? '未查到调用树' : info.message}
        description={info.status === 404 ? '未采样与留存到期无法区分。' : undefined}
        action={
          <Button
            onClick={() => {
              onRetry();
              void query.refetch();
            }}
          >
            重试读取
          </Button>
        }
      />
    );
  }
  if (!query.data) return <Spin />;
  const { durationUs, rootStartMs, spans, warnings } = query.data;
  const first = Math.min(0, ...spans.map((s) => s.startOffsetUs));
  const last = Math.max(durationUs, ...spans.map((s) => s.startOffsetUs + (s.durationUs ?? 0)));
  const extent = Math.max(1, last - first);
  const groups = new Map<string, TimelineRow[]>();
  let longest: TimelineRow | undefined;
  for (const span of spans) {
    if (span.durationUs !== null && span.durationUs > (longest?.durationUs ?? -1)) longest = span;
    const group = groups.get(span.service) ?? [];
    group.push(span);
    groups.set(span.service, group);
  }
  const line = (span: TimelineRow) => (
    <div className="span-row" role="row" key={span.spanId}>
      <div
        className="action-note"
        role="cell"
        style={
          md
            ? { paddingInlineStart: `calc(${Math.min(span.depth, 6)} * var(--gap-group))` }
            : undefined
        }
      >
        <div>
          <Tag color={span.status === 'ERROR' ? 'error' : undefined}>{span.status}</Tag>
          <strong>
            {md && span.service + ' · '}
            {span.operation}
          </strong>
        </div>
        <span className="mono">
          {span.spanId} · {span.note ?? (span.parentId ? '父 ' + span.parentId : '根调用')}
        </span>
      </div>
      <div className="action-note" role="cell">
        <span className="mono">
          偏移 {ms(span.startOffsetUs)} · 时长{' '}
          {span.durationUs === null ? '未知' : ms(span.durationUs)}
        </span>
        <div className="span-scale" aria-hidden>
          {span.durationUs !== null && (
            <span
              style={{
                background: span.status === 'ERROR' ? ACCENTS.warn : BRAND,
                insetInlineStart: `${(100 * (span.startOffsetUs - first)) / extent}%`,
                width: `${(100 * span.durationUs) / extent}%`,
              }}
            />
          )}
        </div>
      </div>
    </div>
  );
  return (
    <section className="command-detail" aria-label="调用时间线">
      <div>
        <strong>
          {spans.length} 个调用段 · 总时长 {ms(durationUs)}
        </strong>
      </div>
      <div className="obs-line">
        <span>错误段 {spans.filter((span) => span.status === 'ERROR').length}</span>
        {longest && (
          <span>
            最长单段 {longest.service} · {ms(longest.durationUs!)}
          </span>
        )}
      </div>
      <div className="action-note">
        <span>
          起点 {new Date(rootStartMs).toISOString()} · 标尺 {ms(first)} 至 {ms(last)}
        </span>
        <span>各段使用同一时钟起点。并行时长不可相加。</span>
      </div>
      {features.traceAssistant && (
        <>
          <div>
            <Button
              loading={query.isFetching}
              onClick={async () => {
                setAnalyzed(undefined);
                const current = await query.refetch();
                if (current.isSuccess) setAnalyzed(current.data);
                else onRetry();
              }}
            >
              重新核验并分析
            </Button>
          </div>
          {analyzed && analyzed === query.data && !query.isFetching && (
            <>
              <AssistantPanel trace={analyzed} />
              {features.traceEvidence && !warnings.length && (
                <TraceEvidence id={id} start={rootStartMs} identity={identity} revoke={revoke} />
              )}
            </>
          )}
        </>
      )}
      {!!warnings.length && (
        <Alert type="warning" message="调用树不完整" description={warnings.join('。')} />
      )}
      {!spans.length && <span>没有可查看的调用段</span>}
      {md ? (
        <div role="table" aria-label="服务、操作与调用耗时" className="command-detail">
          {spans.map(line)}
        </div>
      ) : (
        [...groups].map(([service, items]) => (
          <details className="span-group" key={service} open>
            <summary>
              {service} · {items.length} 段
            </summary>
            <div role="table" aria-label={service + ' 调用耗时'}>
              {items.map(line)}
            </div>
          </details>
        ))
      )}
    </section>
  );
}
