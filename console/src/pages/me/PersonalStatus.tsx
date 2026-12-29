import { Alert, Button, Spin } from 'antd';
import type { PersonalIdentityState } from '../../hooks/usePersonalIdentity';

export function PersonalStatus({ state }: { state: PersonalIdentityState }) {
  if (state.unknown)
    return (
      <Alert
        showIcon
        type="warning"
        message="反馈结果待核对"
        description={
          <div className="me-notice">
            <span>
              操作号 <code>{state.unknown}</code>
            </span>
            <div className="obs-line">
              <Button loading={state.busy} onClick={() => void state.commit()}>
                核对原操作
              </Button>
              {state.retry && (
                <Button disabled={state.busy} onClick={() => void state.retry?.()}>
                  按原号重试
                </Button>
              )}
            </div>
          </div>
        }
      />
    );
  if (state.error)
    return (
      <Alert
        type="warning"
        showIcon
        message={state.error}
        action={
          <Button onClick={state.refresh} loading={state.busy}>
            重新核对
          </Button>
        }
      />
    );
  if (state.busy && !state.rules)
    return (
      <div role="status" aria-label="正在核验个人授权">
        <Spin />
      </div>
    );
  if (state.note) return <Alert type="success" showIcon message={state.note} />;
  return null;
}
