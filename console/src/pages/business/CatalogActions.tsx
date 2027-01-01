import { Alert, Button, Card, Input, Popconfirm, Space } from 'antd';
import { useQueryClient } from '@tanstack/react-query';
import Receipts from './Receipts';
import { stateName } from '../../components/jobs/jobPresentation';
import { useState, useRef } from 'react';
import { http, toApiError } from '../../api/client';
import { root, type Row, type Access } from './api';
import { useSessionValue } from '../../hooks/useSessionValue';
interface Plan {
  ref: string;
  digest: string;
  position: number;
  total: number;
  errors: string[];
  state: string;
}
const path = root + 'catalog/';
export default function CatalogActions({
  row,
  access,
  refresh,
}: {
  row?: Row;
  access: Access;
  refresh: () => unknown;
}) {
  const client = useQueryClient();
  const [ref, setRef] = useState('');
  const [plan, setPlan] = useState<Plan>();
  const [note, setNote] = useState('');
  const [pending, setPending] = useSessionValue<string>(
    'catalog-command:' + (row?.id ?? 'import'),
    '',
  );
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const inspect = async () => {
    const response = await http.post<Plan>(path + 'import-checks', { ref });
    if (response.data.ref !== ref) throw Error();
    setPlan(response.data);
  };
  async function run(action: string) {
    if (lock.current) return;
    lock.current = true;
    setBusy(true);
    setNote('');
    try {
      if (action === 'CHECK') {
        setPlan(undefined);
        await inspect();
        return;
      }
      const id = pending || crypto.randomUUID();
      const url = path + 'commands/' + id;
      if (!pending) {
        setPending(id);
        await http.put(url, {
          action,
          resourceId: row?.id ?? plan?.ref,
          expectedVersion: row?.version ?? String(plan?.position),
          digest: plan?.digest,
        });
      }
      const { data } = await http.get<Row>(url);
      if (data.commandId !== id || (row && data.resourceId !== row.id)) throw Error();
      setNote([data.resourceId, data.state, '版本 ' + data.version, id].join(' · '));
      setPending('');
      await client.invalidateQueries({ queryKey: ['receipts'] });
      await refresh();
      if (plan) await inspect();
    } catch (e) {
      const info = toApiError(e);
      if (info.status && [400, 403, 409].includes(info.status) && !pending) {
        setPending('');
        setPlan(undefined);
        await refresh();
      }
      setNote(info.status === 409 ? '版本或输入已变化，请重新核对' : info.message);
    } finally {
      lock.current = false;
      setBusy(false);
    }
  }
  const action = row
    ? row.status === '上架'
      ? 'WITHDRAW'
      : 'PUBLISH'
    : plan?.state === 'PAUSED'
      ? 'RESUME'
      : 'RUN';
  const label = row
    ? action === 'WITHDRAW'
      ? '下架'
      : '上架'
    : action === 'RUN'
      ? '确认导入首行'
      : '继续下一行';
  return (
    <Card size="small" title={row ? '上下架 · 索引同步需另行核验' : '受控导入 · 新物料默认下架'}>
      <div className="pilot-stack">
        {!row && (
          <Space wrap>
            <Input
              aria-label="批准批次"
              placeholder="批准批次引用"
              value={ref}
              disabled={busy || !!pending}
              onChange={(e) => {
                setRef(e.target.value);
                setPlan(undefined);
              }}
            />
            <Button disabled={busy || !!pending || !ref} onClick={() => run('CHECK')}>
              预检 / 查询进度
            </Button>
          </Space>
        )}
        {plan && (
          <div>
            {plan.ref} · {plan.state === 'READY' ? '已预检' : stateName(plan.state)} · 已完成{' '}
            {plan.position}/{plan.total} · 新增映射 v1 · 摘要 {plan.digest}
            {plan.errors.map((e) => (
              <Alert key={e} type="error" message={e} />
            ))}
          </div>
        )}
        {pending ? (
          <Button loading={busy} onClick={() => run('GET')}>
            核对原号 {pending}
          </Button>
        ) : (
          <Space wrap>
            {(row ||
              (plan &&
                !plan.errors.length &&
                ['READY', 'PAUSED'].includes(plan.state) &&
                access.jobs.includes(action.toLowerCase()))) && (
              <Popconfirm
                title={label + ' · ' + (row?.title ?? ref)}
                description={
                  row ? '版本 ' + row.version + '，将更改交付许可' : '只提交下一行并保存进度'
                }
                onConfirm={() => run(action)}
              >
                <Button loading={busy} danger={action === 'WITHDRAW'}>
                  {label}
                </Button>
              </Popconfirm>
            )}
            {plan?.state === 'PAUSED' && access.jobs.includes('cancel') && (
              <Popconfirm title="取消剩余行？已导入行保留" onConfirm={() => run('CANCEL')}>
                <Button disabled={busy}>取消作业</Button>
              </Popconfirm>
            )}
          </Space>
        )}
        {note && <Alert message={note} />}
        <Receipts
          path={path + 'commands'}
          resource={row?.id}
          onResume={
            !row && !busy && !pending
              ? (batch) => {
                  setPlan(undefined);
                  setRef(batch);
                }
              : undefined
          }
        />
      </div>
    </Card>
  );
}
