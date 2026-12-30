import { Alert, Button } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { getEvidence } from '../../api/traces';
import type { ExposureIdentity } from '../../api/exposure';
import { toApiError } from '../../api/errors';

export default function TraceEvidence({
  id,
  identity,
  start,
  revoke,
}: {
  id: string;
  identity: ExposureIdentity;
  start: number;
  revoke: () => void;
}) {
  const query = useQuery({
    queryKey: ['trace-evidence', identity, id, start],
    enabled: false,
    gcTime: 0,
    retry: false,
    queryFn: ({ signal }) => getEvidence(id, start, identity, signal),
  });
  const row = query.data;
  return (
    <>
      <div>
        <Button
          loading={query.isFetching}
          onClick={async () => {
            const result = await query.refetch();
            if (result.error && [401, 403, 404].includes(toApiError(result.error).status ?? 0))
              revoke();
          }}
        >
          核对同期指标与发布记录
        </Button>
      </div>
      {!query.isFetching &&
        (query.isError ? (
          <Alert
            type="warning"
            message="同期证据不足，无法判断"
            description="请检查指标覆盖、流量和窗口内版本变化。"
          />
        ) : (
          row && (
            <Alert
              type="info"
              message={row.service + ' · 请求前 15 分钟'}
              description={
                <div className="action-note">
                  <span>
                    {new Date(row.fromMs).toISOString()} 至 {new Date(start).toISOString()}
                  </span>
                  <span>
                    M1 · QPS 峰值 {row.qps} · M2 · 错误率峰值 {Number((row.rate * 100).toFixed(4))}%
                  </span>
                  <span>
                    R1 · 窗口前最后发布 {row.version} · {new Date(row.atMs).toISOString()}
                  </span>
                  <span>
                    两项峰值可能出现在不同时间。发布记录无法证明实例已加载该版本，也无法判断故障原因。
                  </span>
                </div>
              }
            />
          )
        ))}
    </>
  );
}
