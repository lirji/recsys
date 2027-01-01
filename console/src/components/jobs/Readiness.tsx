import { useQuery } from '@tanstack/react-query';
import { Button, Empty, Spin, Tag } from 'antd';
import { Link } from 'react-router-dom';
import type { ExposureIdentity } from '../../api/exposure';
import { getReadiness } from '../../api/readiness';
import { features } from '../../config/features';
import ScopedPanel from '../ScopedPanel';
import { JobError } from './JobParts';
import { privateQuery, short, time } from './jobPresentation';
import './jobs.css';

const reasonNames = {
  READY: '就绪',
  ABSENT: '缺少模型',
  INVALID: '核验失败',
  WARMING: '预热中',
  AMBIGUOUS: '批次不唯一',
  UNLISTED: '清单外实例',
  DUPLICATE_BOOT: '实例重复启动',
  MISSING: '缺少探针',
  STALE: '证据已过期',
  VERSION_MISMATCH: '版本不符',
  MISMATCH: '模型或基准不符',
  MIXED: '实例间版本不一致',
};

function Evidence({ identity }: { identity: ExposureIdentity }) {
  const query = useQuery({
    ...privateQuery,
    queryKey: ['readiness', identity],
    queryFn: ({ signal }) => getReadiness(identity, signal),
  });
  if (query.error) return <JobError error={query.error} retry={() => void query.refetch()} />;
  if (!query.data) return <Spin aria-label="正在检查模型" />;
  const { asOf, expected, ready, complete, members, window: w } = query.data;
  return (
    <>
      <div className="job-toolbar">
        <div className="obs-line">
          <Tag color={!expected ? 'default' : complete ? 'success' : 'warning'}>
            {!expected ? '缺少部署清单' : complete ? '全部就绪' : '尚未全部就绪'}
          </Tag>
          <span>
            目标版本 {members[0]?.target ?? '未知'} · {time(asOf)}
          </span>
        </div>
        <Button onClick={() => void query.refetch()} loading={query.isFetching}>
          刷新模型状态
        </Button>
      </div>
      <div className="obs-grid">
        <div>
          就绪 / 预期实例
          <br />
          <strong>{expected ? ready + ' / ' + expected : '未知'}</strong>
        </div>
        <div>
          本实例 ONNX 请求
          <br />
          <strong>{w?.requested ?? '—'}</strong>
        </div>
        <div>
          实际采用
          <br />
          <strong>{w?.adopted ?? '—'}</strong>
        </div>
        <div>
          回退
          <br />
          <strong>{w?.fallback ?? '—'}</strong>
        </div>
      </div>
      {features.quality && (
        <div className="action-note">
          加载、采用与回退分别核对。成员缺失或证据过期时不能据此放量。
          {features.registry && w && (
            <Link to={'/models?digest=' + w.rank}>核对执行窗口模型摘要</Link>
          )}
        </div>
      )}
      {members.length ? (
        <table className="job-table" aria-label="实例就绪证据">
          <thead>
            <tr>
              <th>实例</th>
              <th>实际版本</th>
              <th>检查结果</th>
              <th>上次成功</th>
              <th>证据</th>
            </tr>
          </thead>
          <tbody>
            {members.map((m) => (
              <tr key={m.instance}>
                <td data-label="实例">
                  {m.instance}
                  {!m.expected && '（清单外）'}
                </td>
                <td data-label="实际版本">{m.loaded ? (m.version ?? '未知') : '未确认加载'}</td>
                <td data-label="检查结果">
                  <div>
                    <Tag color={m.reason === 'READY' ? 'success' : 'warning'}>
                      {reasonNames[m.reason]}
                    </Tag>
                  </div>
                </td>
                <td data-label="上次成功">{m.last ? time(m.last) : '暂无记录'}</td>
                <td data-label="证据">
                  <details>
                    <summary>核对摘要</summary>
                    <div className="action-note">
                      探针时间 {m.observed ? time(m.observed) : '未知'}
                      <span>模型 {m.artifact ?? '未知'}</span>
                      <span>基准 {m.probe ?? '未知'}</span>
                    </div>
                  </details>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : (
        <Empty description="暂无成员证据，无法确认就绪" />
      )}
      {w ? (
        <div className="command-detail">
          <div className="obs-line">
            <b>实例 {w.instance}</b> · {time(w.from * 1000)} 至 {time(w.observedAt * 1000)} ·
            仅统计实际请求
          </div>
          <div className="action-note">
            范围 {w.scope} · 特征 {w.features} · 模型 {short(w.rank)} · 匹配同一基准 {w.matching}{' '}
            个实例
          </div>
          {!w.requested && <span>该窗口没有 ONNX 请求，无法判断实际采用。</span>}
          {!!w.lanes.length && (
            <table className="job-table" aria-label="召回贡献">
              <thead>
                <tr>
                  <th>召回路</th>
                  <th>按时 / 请求</th>
                  <th>返回候选</th>
                  <th>独有候选</th>
                </tr>
              </thead>
              <tbody>
                {w.lanes.map((lane) => (
                  <tr key={lane.name}>
                    <td data-label="召回路">{lane.name}</td>
                    <td data-label="按时 / 请求">
                      {lane.onTime} / {lane.requested}
                    </td>
                    <td data-label="返回候选">{lane.returned}</td>
                    <td data-label="独有候选">{lane.unique}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      ) : (
        <div className="action-note">缺少当前实例的执行窗口，实际采用与回退均待核实。</div>
      )}
    </>
  );
}

export default function Readiness() {
  return (
    <section className="obs-panel job-panel">
      <div className="job-toolbar">
        <div className="obs-line">
          <h2>模型就绪与实际采用</h2>推荐引擎 · ONNX
        </div>
        {features.jobRuns && <Link to="/ops">查看作业与质量</Link>}
      </div>
      <ScopedPanel>
        {(identity) => <Evidence key={identity.epoch} identity={identity} />}
      </ScopedPanel>
    </section>
  );
}
