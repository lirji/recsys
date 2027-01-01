import { useEffect, useRef, useState } from 'react';
import RecentCommands from './RecentCommands';
import { Link } from 'react-router-dom';
import { Alert, Button, Input, Typography } from 'antd';
import { validCommandId } from '../api/contract';
import type { ExposureIdentity } from '../api/exposure';
import { toApiError } from '../api/errors';
import { exposureEpoch } from '../exposure/identity';
import {
  isOutstanding,
  queryVersionCommand,
  type CommandResource,
  type VersionReceipt,
} from '../api/versionCommands';
import { useVersionReceipt } from '../hooks/useVersionReceipt';

const labels = {
  PAUSED: '执行暂停，请核对运行记录与检查点',
  SENDING: '正在提交',
  PENDING: '命令已接收，等待完成',
  UNCERTAIN: '未收到可核验的回执，请按原号查询',
  COMPLETED: '命令已完成',
  REJECTED: '命令已拒绝',
  CONFLICT: '版本冲突，请核对最新状态',
};

export default function CommandReceipt({
  identity,
  resource,
  onChecked,
  onRestricted,
}: {
  identity: ExposureIdentity;
  resource: CommandResource;
  onChecked: (result: VersionReceipt, own: boolean) => void;
  onRestricted?: () => void;
}) {
  const recent = useVersionReceipt(resource);
  const [typed, setTyped] = useState('');
  const [error, setError] = useState('');
  const [result, setResult] = useState<VersionReceipt>();
  const [loading, setLoading] = useState(false);
  const request = useRef<AbortController>();
  useEffect(() => () => request.current?.abort(), []);
  const pending = isOutstanding(recent);
  const id = pending ? recent!.id : typed.trim().toLowerCase() || recent?.id;
  const view = result && result.id === id ? result : recent;
  const lookup = async () => {
    if (!validCommandId(id) || request.current) return;
    const controller = new AbortController();
    request.current = controller;
    setLoading(true);
    setError('');
    setResult(undefined);
    try {
      const next = await queryVersionCommand(identity, resource, id, controller.signal);
      if (controller.signal.aborted || identity.epoch !== exposureEpoch()) return;
      setResult(next);
      onChecked(next, recent?.id === next.id);
    } catch (e) {
      if (controller.signal.aborted || identity.epoch !== exposureEpoch()) return;
      const info = toApiError(e);
      if (info.status === 401 || info.status === 403) onRestricted?.();
      setError(info.status === 404 ? '未查到原命令，仍需核实执行结果。' : info.message);
    } finally {
      request.current = undefined;
      if (!controller.signal.aborted) setLoading(false);
    }
  };
  return (
    <div className="command-detail">
      {resource.kind === 'experiment' && !pending && (
        <RecentCommands
          identity={identity}
          path="/api/experiment/commands"
          select={(id) => {
            setTyped(id);
            setResult(undefined);
            setError('');
          }}
        />
      )}
      {view && (
        <div role="status" className="action-note">
          <strong>
            {labels[view.state]}
            {view.version ? ' · 版本 ' + view.version : ''}
          </strong>
          <Typography.Text className="mono" copyable>
            {view.id}
          </Typography.Text>
          {resource.kind === 'job' && view.resultRef && (
            <Link to={'/ops/runs/' + view.resultRef}>查看关联运行</Link>
          )}
          {pending && '请先复制编号。关闭页面或切换身份会清除本地记录。'}
        </div>
      )}
      <div className="catalog-links">
        {!pending && (
          <Input
            aria-label="历史命令号"
            className="command-input"
            placeholder={recent ? '留空核对刚才的命令' : '原命令号（UUID）'}
            autoComplete="off"
            value={typed}
            disabled={loading}
            maxLength={64}
            allowClear
            onPressEnter={lookup}
            onChange={(e) => {
              setTyped(e.target.value);
              setError('');
              setResult(undefined);
            }}
          />
        )}
        <Button
          onClick={lookup}
          loading={loading}
          disabled={recent?.state === 'SENDING' || !validCommandId(id)}
        >
          按原号核对
        </Button>
      </div>
      {error && <Alert type="warning" showIcon message={error} />}
    </div>
  );
}
