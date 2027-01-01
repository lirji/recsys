import { useQuery } from '@tanstack/react-query';
import { Alert, Table, Card } from 'antd';
import { base } from '../../api/operations';
import { scopedGet } from '../../api/scoped';
import type { ExposureIdentity } from '../../api/exposure';
type Point = Record<string, string>;
export default function Series({ identity, file }: { identity: ExposureIdentity; file: string }) {
  const query = useQuery({
    queryKey: ['experiment-series', identity, file],
    queryFn: async ({ signal }) =>
      (await scopedGet(base + 'experiment-series', identity, signal, { file })) as Point[],
    retry: false,
    gcTime: 0,
  });
  const fields = {
    date: 'UTC 日期',
    version: '实验版本',
    bucket: '分桶',
    assigned: '分配',
    served: '实际采用',
    strategy: '实际策略',
    visible: '有效可见',
    mature: '成熟样本',
    clicked: '成熟点击',
    guard: '护栏',
  };
  return (
    <Card size="small" title="周期趋势 · 原始分母">
      {query.isError ? (
        <Alert type="warning" message="无法读取分桶证据" />
      ) : (
        <Table
          loading={query.isPending}
          rowKey={(r) => JSON.stringify([r.date, r.version, r.bucket])}
          scroll={{ x: 1070 }}
          dataSource={query.data}
          columns={Object.entries(fields).map(([key, title]) => ({
            title,
            dataIndex: key,
            render: (v) => v ?? '未知',
          }))}
          locale={{ emptyText: '该文件尚无版本证据' }}
        />
      )}
      <p>逐日按版本核对。采用与分配不一致时检查回退，缺测不补零。CUPED 调整不改变原始分母。</p>
    </Card>
  );
}
