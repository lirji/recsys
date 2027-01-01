import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Button, Space, Typography } from 'antd';
import { array, object, requireData, text, validCommandId } from '../api/contract';
import { scopedGet } from '../api/scoped';
import type { ExposureIdentity } from '../api/exposure';

// 清单只供选择原号，不自动提交，也不把清单状态当成业务回执。
export default function RecentCommands({
  identity,
  path,
  select,
}: {
  identity: ExposureIdentity;
  path: string;
  select: (id: string) => void;
}) {
  const [cursor, setCursor] = useState<string>();
  const [pending, setPending] = useState(false);
  const [open, setOpen] = useState(false);
  const query = useQuery({
    queryKey: ['recent-commands', identity, path, cursor, pending],
    enabled: open,
    retry: false,
    gcTime: 0,
    queryFn: async ({ signal }) => {
      const page = object(
        await scopedGet(path, identity, signal, {
          limit: 20,
          ...(cursor ? { cursor } : {}),
          ...(pending ? { state: 'PENDING' } : {}),
        }),
      );
      const items = array(page.items, 20).map((value) => {
        const row = object(value);
        requireData(validCommandId(row.commandId));
        const time = Date.parse(text(row.createdAt));
        requireData(Number.isFinite(time));
        return {
          id: row.commandId,
          action: text(row.action),
          state: text(row.state),
          time: new Date(time).toISOString(),
        };
      });
      return { items, next: page.nextCursor == null ? null : text(page.nextCursor, 400) };
    },
  });
  return (
    <Space direction="vertical">
      <Button onClick={() => setOpen(!open)}>{open ? '收起记录' : '查询本人近期命令'}</Button>
      {open && (
        <>
          <Space wrap>
            <Button
              onClick={() => {
                setCursor(undefined);
                setPending(!pending);
              }}
            >
              {pending ? '全部记录' : '仅未决'}
            </Button>
            <Button
              loading={query.isFetching}
              onClick={() => (cursor ? setCursor(undefined) : void query.refetch())}
            >
              重读首批
            </Button>
          </Space>
          {query.isError ? (
            <Typography.Text type="warning">
              无法核对命令，请检查权限或稍后重试。请勿重复提交。
            </Typography.Text>
          ) : (
            query.isSuccess &&
            !query.isFetching && (
              <>
                {!query.data.items.length && (
                  <span>未查到记录，无法确认提交是否生效。请勿重复提交。</span>
                )}
                {query.data.items.map((row) => (
                  <div className="action-note" key={row.id}>
                    <span>
                      {row.action} · {row.state} · {row.time}
                    </span>
                    <Typography.Text copyable className="mono">
                      {row.id}
                    </Typography.Text>
                    <Button onClick={() => select(row.id)}>选择原号</Button>
                  </div>
                ))}
                {query.data.next && (
                  <Button onClick={() => setCursor(query.data.next!)}>下一批</Button>
                )}
              </>
            )
          )}
        </>
      )}
    </Space>
  );
}
