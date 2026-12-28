import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Card, Spin } from 'antd';
import { getExperimentContext } from '../../api/experimentVersions';
import type { ExposureIdentity } from '../../api/exposure';
import { toApiError } from '../../api/errors';
import { useAuth } from '../../hooks/useAuth';
import ScopedPanel from '../ScopedPanel';
import SnapshotSummary from './SnapshotSummary';

export default function ExperimentContext({ file }: { file: string }) {
  const { user, ready, switching } = useAuth();
  const [open, setOpen] = useState(false);
  if (!ready || switching || !user?.roles.includes('ADMIN')) return null;
  return (
    <div className="command-detail">
      <div>
        <Button aria-expanded={open} onClick={() => setOpen(!open)}>
          {open ? '收起生效配置' : '查看报表生效配置'}
        </Button>
      </div>
      {open && (
        <ScopedPanel>{(identity) => <History file={file} identity={identity} />}</ScopedPanel>
      )}
    </div>
  );
}

const format = (time: number) =>
  new Date(time).toISOString().replace('T', ' ').replace('.000Z', 'Z');
function History({ file, identity }: { file: string; identity: ExposureIdentity }) {
  const query = useQuery({
    queryKey: ['experiment-context', identity, file],
    queryFn: ({ signal }) => getExperimentContext(identity, file, signal),
    gcTime: 0,
    retry: false,
  });
  if (query.isError)
    return (
      <Alert
        type="warning"
        showIcon
        message={toApiError(query.error).message}
        action={<Button onClick={() => void query.refetch()}>重新查询配置</Button>}
      />
    );
  if (!query.data) return <Spin size="small" />;
  const { runId, fromMs, toMs, segments, gaps } = query.data;
  return (
    <Card title="报表生效配置" size="small">
      <div className="command-detail">
        <div className="action-note">
          <span>
            {file} · 运行 {runId}
          </span>
          <span>
            {format(fromMs)} 至 {format(toMs)} · UTC，结束时刻不含在内
          </span>
        </div>
        {!segments.length ? (
          <Alert type="info" message="此运行没有可关联的配置版本" />
        ) : (
          <>
            {new Set(segments.map((s) => s.version)).size > 1 && (
              <Alert
                showIcon
                type="warning"
                message="报表跨多个配置版本，整体结果不能直接归因到单次变更。"
              />
            )}
            {gaps > 0 && <span role="status">存在 {gaps} 段未覆盖时间。</span>}
            {segments.map((segment) => (
              <section className="command-detail" key={segment.fromMs}>
                <div>
                  <strong>版本 {segment.version}</strong> · {format(segment.fromMs)} 至{' '}
                  {format(segment.toMs)}
                </div>
                <SnapshotSummary snapshot={segment.snapshot} />
              </section>
            ))}
          </>
        )}
      </div>
    </Card>
  );
}
