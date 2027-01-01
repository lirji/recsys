import { useQuery } from '@tanstack/react-query';
import { Button, Empty, Spin } from 'antd';
import { array, bool, object, oneOf, text, timestamp } from '../../api/contract';
import { scopedGet } from '../../api/scoped';
import type { ExposureIdentity } from '../../api/exposure';
import { JobError } from './JobParts';
import { time, privateQuery } from './jobPresentation';
import ScopedPanel from '../ScopedPanel';
import './jobs.css';

const sources = {
  REDIS: 'Redis 覆盖',
  DEFAULT: '静态配置',
  FALLBACK: '非法值回退',
  INVALID: '覆盖值格式异常',
};
function History({ identity }: { identity: ExposureIdentity }) {
  const q = useQuery({
    ...privateQuery,
    queryKey: ['tuning-history', identity],
    queryFn: async ({ signal }) => {
      const data = object(
        await scopedGet('/api/console/operations/tuning-history', identity, signal),
      );
      return {
        instance: text(data.instance),
        available: bool(data.available),
        checkedAt: timestamp(data.checkedAt),
        snapshots: array(data.snapshots, 16).map((raw) => {
          const s = object(raw);
          return {
            at: timestamp(s.at),
            fields: array(s.fields, 8).map((v) => {
              const f = object(v);
              return {
                key: text(f.field),
                baseline: text(f.baseline),
                effective: text(f.effective),
                source: oneOf(f.source, Object.keys(sources) as (keyof typeof sources)[]),
              };
            }),
          };
        }),
      };
    },
  });
  if (q.error) return <JobError error={q.error} retry={() => void q.refetch()} />;
  if (!q.data) return <Spin />;
  const { snapshots, available, instance, checkedAt } = q.data;
  return (
    <section className="obs-panel job-panel">
      <div className="job-toolbar">
        <h2>热配置 · 单实例回读</h2>
        <Button loading={q.isFetching} onClick={() => void q.refetch()}>
          刷新实例
        </Button>
      </div>
      <span>
        引擎启动号 {instance} · {time(checkedAt)}
      </span>
      <div className="action-note">
        保留本进程最近 16 组缓存值。仅反映参数读取结果，不能证明全部实例或具体请求采用。
      </div>
      {!snapshots.length ? (
        <Empty description="实例尚未加载，无法确认生效" />
      ) : (
        snapshots.map((s, i) => (
          <details key={s.at} open={i === 0}>
            <summary>
              {i
                ? '历史记录'
                : available && checkedAt - s.at <= 30000
                  ? '最近加载'
                  : '缓存过期或读取失败，当前值待核实'}{' '}
              · {time(s.at)}
            </summary>
            <table className="job-table">
              <thead>
                <tr>
                  {['字段', '默认值', '来源', '实例值'].map((h) => (
                    <th key={h}>{h}</th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {s.fields.map((f) => (
                  <tr key={f.key}>
                    <td data-label="字段">{f.key}</td>
                    <td data-label="默认值">{f.baseline}</td>
                    <td data-label="来源">{sources[f.source]}</td>
                    <td data-label="实例值">{f.effective}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </details>
        ))
      )}
    </section>
  );
}
export default function Tuning() {
  return <ScopedPanel>{(identity) => <History identity={identity} />}</ScopedPanel>;
}
