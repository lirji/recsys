import { Alert, Button, Collapse, Space, Typography } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { http } from '../../api/client';
import { exposureEpoch } from '../../exposure/identity';
import { Status } from '../../components/jobs/JobParts';
import type { Row } from './api';

/** 刷新后重新询问当前主体的最近命令。只读核对，不重发任何业务意图。 */
export default function Receipts({
  path,
  resource,
  onResume,
}: {
  path: string;
  resource?: string;
  onResume?: (ref: string) => void;
}) {
  const query = useQuery({
    queryKey: ['receipts', exposureEpoch(), path],
    retry: false,
    staleTime: 0,
    queryFn: async ({ signal }) => (await http.get<Row[]>(path, { signal })).data,
  });
  const rows = query.isSuccess
    ? query.data.filter((r) => !resource || r.resourceId === resource)
    : [];
  if (query.isError)
    return (
      <Alert
        message="回执暂不可查，请勿重发"
        action={<Button onClick={() => query.refetch()}>重新核对</Button>}
      />
    );
  if (!rows.length) return null;
  return (
    <Collapse
      size="small"
      items={[
        {
          key: 'recent',
          label: '我的近期回执 · ' + rows.length,
          children: (
            <div className="pilot-stack">
              {rows.map((r) => (
                <div key={r.commandId}>
                  <Space wrap>
                    <Status state={r.state} />
                    {r.action} · {r.resourceId} · v{r.version}
                    {r.itemId && ' · 物料 ' + r.itemId}
                    {r.pipeline && onResume && (
                      <Button onClick={() => onResume(r.resourceId)}>查询批次</Button>
                    )}
                  </Space>
                  <div>{r.updatedAt}</div>
                  <Typography.Text copyable>{r.commandId}</Typography.Text>
                </div>
              ))}
            </div>
          ),
        },
      ]}
    />
  );
}
