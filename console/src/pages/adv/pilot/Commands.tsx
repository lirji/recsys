import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Form, Input, Modal, Select, Typography } from 'antd';
import { useQueryClient } from '@tanstack/react-query';
import {
  type Writable,
  type Scope,
  type Row,
  receipt,
  read,
  submit,
  commandPath,
  revokeOnError,
} from '../../../api/pilot';
import { validCommandId } from '../../../api/contract';
import { toApiError } from '../../../api/errors';
import { Facts, Status } from './common';
import { label, type ActionForm, type Open } from './state';
import { onExposureRevoked } from '../../../exposure/identity';
import { assertIdentity } from '../../../api/scoped';
import type { ReactNode } from 'react';

const store = 'recsys.pilot.receipts.v1';
onExposureRevoked(() => {
  try {
    sessionStorage.removeItem(store);
  } catch {
    /* 存储不可用时禁止写入 */
  }
});
function stored() {
  const data = JSON.parse(sessionStorage.getItem(store) ?? '{}');
  if (!data || typeof data !== 'object' || Array.isArray(data)) throw new Error();
  return data;
}
function remember(slot: string, id: string) {
  const entries = stored();
  entries[slot] = id;
  sessionStorage.setItem(store, JSON.stringify(entries));
}
type Result = ReturnType<typeof receipt>;
export default function Commands({
  s,
  area,
  children,
}: {
  s: Scope;
  area: Writable;
  children: (open: Open) => ReactNode;
}) {
  const [expanded, expand] = useState(false);
  const [slot, setSlot] = useState(''),
    [key, setKey] = useState(''),
    [manual, setManual] = useState('');
  const [pending, setPending] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState('');
  const [result, setResult] = useState<Result>(),
    [draft, setDraft] = useState<ActionForm>(),
    [intent, setIntent] = useState<Row>();
  const [form] = Form.useForm<Record<string, string>>();
  const active = useRef<AbortController | null>(null),
    client = useQueryClient();
  const { identity, owner } = s;
  const binding = JSON.stringify([identity.scope, owner, area]);
  useEffect(() => {
    let live = true;
    void (async () => {
      try {
        const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(binding));
        const name = Array.from(new Uint8Array(hash)).join('.');
        const prior = stored()[name];
        if (!live) return;
        if (validCommandId(prior)) {
          setKey(prior);
          setPending(true);
        }
        setSlot(name);
      } catch {
        if (live) setError('当前浏览器不能保存原号，已停用提交');
      }
    })();
    return () => {
      live = false;
      active.current?.abort();
    };
  }, [binding]);
  function close() {
    setDraft(undefined);
    setIntent(undefined);
    form.resetFields();
  }
  function open(next: ActionForm) {
    if (busy || pending || !slot) {
      setError('请先核对原命令或确认浏览器允许保存原号');
      return;
    }
    setDraft(next);
    setError('');
  }
  async function execute(command: string, body?: Row) {
    if (!validCommandId(command) || active.current || (pending && command !== key)) return;
    const controller = new AbortController();
    active.current = controller;
    const signal = controller.signal;
    setBusy(true);
    setError('');
    setResult(undefined);
    let sent = false;
    try {
      await assertIdentity(identity, signal);
      if (body) {
        remember(slot, command);
        sent = true;
        setPending(true);
      }
      setKey(command);
      const r = body
        ? await submit(s, area, command, body, signal)
        : await read(
            s,
            commandPath[area] + '/' + command,
            (raw) => receipt(raw, owner, area, command),
            signal,
          );
      if (signal.aborted) return;
      setResult(r);
      setPending(false);
      close();
      void client.invalidateQueries({ queryKey: ['pilot', identity.epoch, owner] });
    } catch (e) {
      if (signal.aborted) return;
      revokeOnError(e, s);
      const info = toApiError(e);
      if (body && !sent) {
        setError('无法安全保存原号，未提交');
        return;
      }
      if (sent && [400, 409, 422].includes(info.status ?? 0)) {
        setPending(false);
        remember(slot, '');
        setIntent(undefined);
        setKey('');
        setError(info.status === 409 ? '版本或条件冲突，请核对最新状态后重新编辑' : info.message);
        if (info.status === 409) {
          close();
          void client.invalidateQueries({ queryKey: ['pilot', identity.epoch, owner] });
        }
      } else {
        close();
        setError('结果待核对，请保留原号并再次查询。未查到记录也不能证明操作失败。');
      }
    } finally {
      if (!signal.aborted) {
        setBusy(false);
        active.current = null;
      }
    }
  }
  const original = result?.target;
  return (
    <>
      <section className="pilot-stack" aria-label="操作回执">
        <div className="catalog-links">
          {!expanded && !key ? (
            <Button onClick={() => expand(true)}>查询历史命令</Button>
          ) : (
            <>
              <Input
                aria-label="命令号"
                className="pilot-key"
                placeholder="输入命令号"
                value={manual || key}
                disabled={pending || busy}
                onChange={(e) => {
                  setManual(e.target.value);
                  setKey('');
                  setResult(undefined);
                }}
              />
              <Button
                loading={busy}
                disabled={!validCommandId(manual || key)}
                onClick={() => {
                  const k = manual || key;
                  setManual('');
                  void execute(k);
                }}
              >
                按原号查询
              </Button>
            </>
          )}
          {original && (
            <Button
              onClick={() => {
                setManual('');
                void execute(original);
              }}
            >
              核对原申请
            </Button>
          )}
        </div>
        {key && (
          <div aria-live="polite">
            <Typography.Text copyable>{key}</Typography.Text>{' '}
            {result ? (
              <>
                <Status code={result.state} />
                {result.detail}
              </>
            ) : pending ? (
              '结果待核对'
            ) : (
              ''
            )}
          </div>
        )}
        {error && !draft && <Alert type="warning" showIcon message={error} />}
      </section>
      {children(open)}
      <Modal
        open={!!draft}
        title={draft?.title}
        onCancel={close}
        maskClosable={false}
        closable={!busy}
        keyboard={!busy}
        cancelButtonProps={{ disabled: busy }}
        confirmLoading={busy}
        okText={intent ? '确认提交' : '核对信息'}
        onOk={() => {
          if (intent) {
            setManual('');
            void execute(crypto.randomUUID(), intent);
          } else form.submit();
        }}
      >
        {draft && (
          <div className="pilot-stack">
            <Facts rows={{ 广告主: owner, 环境: '隔离演练', ...draft.summary }} />
            <Form
              form={form}
              layout="vertical"
              disabled={!!intent || busy}
              preserve={false}
              scrollToFirstError={{ focus: true }}
              onFinish={(values) => {
                try {
                  setIntent(draft.body(values));
                  setError('');
                } catch {
                  setError('请核对输入的编号、范围、金额和时间顺序');
                }
              }}
            >
              {draft.fields?.map((f) => (
                <Form.Item
                  key={f.name}
                  name={f.name}
                  label={f.title}
                  initialValue={f.value ?? ''}
                  rules={[
                    { required: !f.optional, message: '请填写' + f.title },
                    {
                      validator: (_, v) =>
                        !v || !f.check || f.check(v)
                          ? Promise.resolve()
                          : Promise.reject(new Error(f.hint ?? '请检查输入格式或范围')),
                    },
                  ]}
                >
                  {f.choices ? (
                    <Select options={f.choices.map((value) => ({ value, label: label(value) }))} />
                  ) : (
                    <Input maxLength={128} />
                  )}
                </Form.Item>
              ))}
            </Form>
            {intent && (
              <Button disabled={busy} onClick={() => setIntent(undefined)}>
                返回修改
              </Button>
            )}
            {error && <Alert type="warning" message={error} />}
          </div>
        )}
      </Modal>
    </>
  );
}
