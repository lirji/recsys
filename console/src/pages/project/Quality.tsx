import { useQuery } from '@tanstack/react-query';
import { Button, Empty, Input, Select, Spin, Tag } from 'antd';
import { Link, useSearchParams } from 'react-router-dom';
import { getReportFile, getReportIndex, vizCategoryOf } from '../../api/report';
import { features } from '../../config/features';
import { profile, eventWindow } from '../../api/quality';
import type { ReportTable } from '../../api/types';
import PageHeader from '../../components/PageHeader';
import { JobError } from '../../components/jobs/JobParts';
import { privateQuery, time } from '../../components/jobs/jobPresentation';
import { ACCENTS } from '../../theme/tokens';
import '../../components/jobs/jobs.css';

function Profile({ table }: { table: ReportTable }) {
  const p = profile(table);
  const age = p.cutoff ? Date.now() - p.cutoff : null;
  return (
    <section className="obs-panel job-panel">
      <div className="job-toolbar">
        <h2>行为数据</h2>
        <Tag color={p.failed ? 'error' : 'default'}>
          {p.failed ? '统计失败' : (p.rule ?? '未记录规则版本')}
        </Tag>
      </div>
      <div className="obs-grid">
        <div>
          最新事件
          <br />
          <strong className="quality-date">{p.cutoff ? time(p.cutoff) : '水位未知'}</strong>
          <br />
          {age === null
            ? '无法判断新鲜度'
            : age < 0
              ? '时间超前，待核对'
              : '读取时距今 ' + Math.floor(age / 60000) + ' 分钟'}
          {age !== null && age >= 0 && (
            <div>
              {p.maxAgeMinutes ? (
                age > p.maxAgeMinutes * 60000 ? (
                  <Tag color="warning">已过期 · 时限 {p.maxAgeMinutes} 分钟</Tag>
                ) : (
                  '时限内 · ' + p.maxAgeMinutes + ' 分钟'
                )
              ) : (
                '未提供时限，无法判断是否过期'
              )}
            </div>
          )}
        </div>
        <div>
          样本行数
          <br />
          <strong>{p.n ?? '未知'}</strong>
        </div>
        <div>
          缺失率
          <br />
          <strong>{p.missing}</strong>
        </div>
        <div>
          重复率
          <br />
          <strong>{p.duplicates}</strong>
        </div>
      </div>
      <div className="action-note">
        两项均按全部行为行计算。用户、物料、动作或时间缺失计入缺失行，四项相同的完整记录只计多出的行。
      </div>
      <h2>检查结果</h2>
      <div className="obs-line">
        {p.checks.map((c, i) => (
          <div key={c.id}>
            {c.label}{' '}
            {p.limits[i] === '未知' ? '（阈值未知）' : (i === 0 ? '≥ ' : '≤ ') + p.limits[i]}{' '}
            <Tag color={c.color}>{c.stateLabel}</Tag>
          </div>
        ))}
      </div>
      <div>
        越阈值 {p.breachCount ?? '未知'} 项 · 失败{' '}
        {p.checks.filter((c) => c.status === 'FAILED').length} 项 · 无样本{' '}
        {p.checks.filter((c) => c.status === 'NO_DATA').length} 项
      </div>
    </section>
  );
}
function Inspection({ name, at }: { name: string; at: number }) {
  const q = useQuery({
    ...privateQuery,
    queryKey: ['quality-file', name, at],
    queryFn: () => getReportFile(name),
  });
  if (q.error) return <JobError error={q.error} retry={() => void q.refetch()} />;
  if (!q.data) return <Spin />;
  return (
    <>
      <Profile table={q.data} />
      <section className="obs-panel job-panel">
        <strong>{name}</strong>
        <span>文件更新时间 {at ? time(at) : '未知'} · 未提供生成运行号，无法确认对应实例</span>
        <div className="job-toolbar">
          <Link to={'/reports/data-quality?file=' + encodeURIComponent(name)}>查看原表</Link>
          <Link to="/alerts?source=data-quality">当前质量告警</Link>
          {features.incidents && at > 0 && (
            <Link to={eventWindow(at, 'data-quality')}>文件更新前 15 分钟的同源事件</Link>
          )}
          <Link to="/diagnosis?source=data-quality">重新诊断</Link>
        </div>
      </section>
    </>
  );
}
export default function Quality() {
  const [params, set] = useSearchParams();
  const needle = params.get('q') ?? '';
  const query = useQuery({ ...privateQuery, queryKey: ['quality-index'], queryFn: getReportIndex });
  const files = (query.isSuccess ? query.data : [])
    .filter(
      (f) => vizCategoryOf(f.fileName) === 'data-quality' && f.fileName.includes(needle.trim()),
    )
    .sort((a, b) => b.modifiedAt - a.modifiedAt);
  const selected = params.get('file') ?? files[0]?.fileName;
  const file = files.find((f) => f.fileName === selected);
  return (
    <div className="obs-page">
      <PageHeader
        title="数据质量中心"
        accent={ACCENTS.recall}
        description="按文件核对规则和检查历史。发布巡检使用独立运行账，同一时间窗只能用于排查。"
        extra={
          <Button loading={query.isFetching} onClick={() => void query.refetch()}>
            刷新目录
          </Button>
        }
      />
      <section className="obs-panel job-panel">
        <div className="job-toolbar">
          <h2>离线巡检</h2>
          {features.jobRuns && <Link to="/reports/release-audit">发布巡检与失败作业</Link>}
        </div>
        <Input.Search
          allowClear
          aria-label="筛选文件名"
          placeholder="筛选文件名"
          value={needle}
          onChange={(e) => set({ q: e.target.value }, { replace: true })}
        />
        {query.error ? (
          <JobError error={query.error} retry={() => void query.refetch()} />
        ) : query.isPending ? (
          <Spin />
        ) : files.length ? (
          <Select
            aria-label="检查历史"
            value={file?.fileName}
            placeholder="原文件不可用，请重新选择"
            options={files.map((f) => ({ label: f.fileName, value: f.fileName }))}
            onChange={(file) => set({ q: needle, file })}
          />
        ) : (
          <Empty
            description={needle ? '没有匹配的检查记录' : '未发现可读的检查记录，无法判断质量'}
          />
        )}
      </section>
      {file && <Inspection name={file.fileName} at={file.modifiedAt} />}
    </div>
  );
}
