import { useCallback, useEffect, useRef, useState } from 'react';
import { Button, Modal, Spin } from 'antd';
import { PictureOutlined } from '@ant-design/icons';
import type { Pilot } from '../../api/personal';
import {
  imageStatus,
  samplePosters,
  type ImageStatus,
  type Sample,
} from '../../api/personalSearch';
import { toApiError } from '../../api/errors';

function Preview({ sample }: { sample: Sample }) {
  const [url, setUrl] = useState('');
  useEffect(() => {
    const link = URL.createObjectURL(sample.blob);
    setUrl(link);
    return () => URL.revokeObjectURL(link);
  }, [sample]);
  return url ? <img src={url} alt="" className="me-sample" /> : null;
}

type Props = {
  pilot: Pilot;
  disabled: boolean;
  onBusy: (busy: boolean) => void;
  onChange: (ref?: string) => void;
  revoke: () => void;
};

/** 只提供服务器白名单内的合成样图。浏览器无法选择个人文件，也没有外部地址输入。 */
export default function ImageSearch({ pilot, disabled, onBusy, onChange, revoke }: Props) {
  const [show, setShow] = useState(false);
  const [samples, setSamples] = useState<Sample[]>([]);
  const [selected, setSelected] = useState<Sample>();
  const [ready, setReady] = useState<ImageStatus>();
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState('');
  const [pending, setPending] = useState<'upload' | 'delete'>();
  const active = useRef<AbortController>();
  const operation = useRef<string>();
  const changed = useRef(onChange);
  useEffect(() => {
    changed.current = onChange;
  }, [onChange]);

  const begin = () => {
    active.current?.abort();
    setNote('');
    setBusy(true);
    onBusy(true);
    return (active.current = new AbortController());
  };
  const finish = (request: AbortController) => {
    if (request.signal.aborted) return;
    setBusy(false);
    onBusy(false);
  };
  const failure = (e: unknown) => {
    const info = toApiError(e);
    if (info.status === 401) {
      revoke();
      return;
    }
    return info;
  };

  const pick = async () => {
    const request = begin();
    setShow(true);
    setSelected(undefined);
    try {
      const values = await samplePosters(pilot, request.signal);
      if (!request.signal.aborted) setSamples(values);
    } catch (e) {
      if (request.signal.aborted) return;
      failure(e);
      setShow(false);
      setNote('暂时无法使用图片，仍可通过片名搜索。');
    } finally {
      finish(request);
    }
  };
  const cancel = () => {
    if (operation.current) return;
    active.current?.abort();
    setShow(false);
    setSamples([]);
    setSelected(undefined);
    setBusy(false);
    onBusy(false);
  };
  const forget = useCallback(() => {
    operation.current = undefined;
    setSelected(undefined);
    setReady(undefined);
    setPending(undefined);
    changed.current(undefined);
  }, []);

  const upload = async (check = false) => {
    if (!selected || busy) return;
    const id = operation.current ?? crypto.randomUUID();
    operation.current = id;
    const request = begin();
    setShow(false);
    setSamples([]);
    try {
      const state = await imageStatus(pilot, id, request.signal, check ? 'read' : selected);
      if (request.signal.aborted) return;
      if (state.state === 'READY' && state.expiresAt > Date.now() && state.imageRef) {
        setPending(undefined);
        setReady(state);
        changed.current(state.imageRef);
      } else if (state.state === 'PENDING') {
        setPending('upload');
        setNote('图片仍在处理，可按原操作核对。');
      } else {
        forget();
        setNote('此图片已失效，可重新选择。');
      }
    } catch (e) {
      if (request.signal.aborted) return;
      const status = failure(e)?.status;
      if (status === 403 || status === 400 || status === 413 || status === 415) {
        forget();
        setNote('暂时无法使用这张图片，仍可直接搜索片名。');
      } else {
        setPending('upload');
        setNote('尚未确认图片状态，可核对或移除。文字搜索仍可使用。');
      }
    } finally {
      finish(request);
    }
  };

  const remove = async (check = false) => {
    const id = operation.current;
    if (!id) {
      cancel();
      return;
    }
    changed.current(undefined);
    setSelected(undefined);
    setReady(undefined);
    setPending('delete');
    const request = begin();
    try {
      let state = await imageStatus(pilot, id, request.signal, check ? 'read' : 'remove');
      if (
        check &&
        !request.signal.aborted &&
        (state.state === 'READY' || state.state === 'PENDING')
      )
        state = await imageStatus(pilot, id, request.signal, 'remove');
      if (!request.signal.aborted && (state.state === 'DELETED' || state.state === 'EXPIRED')) {
        forget();
        setNote('临时图片已移除。');
      }
    } catch (e) {
      if (request.signal.aborted) return;
      failure(e);
      setNote('预览已移除，服务端清理仍需核对。');
    } finally {
      finish(request);
    }
  };

  useEffect(() => {
    if (!ready) return;
    const t = setTimeout(
      () => {
        forget();
        setNote('图片使用时间已结束，可重新选择。');
      },
      Math.max(0, ready.expiresAt - Date.now()),
    );
    return () => clearTimeout(t);
  }, [ready, forget]);
  useEffect(
    () => () => {
      active.current?.abort();
      const id = operation.current;
      if (id)
        void imageStatus(pilot, id, new AbortController().signal, 'remove').catch(() => undefined);
    },
    [pilot],
  );

  return (
    <>
      <div className="obs-line me-image-tools">
        {!show && selected && (
          <>
            <Preview sample={selected} />
            <span>{selected.label}</span>
          </>
        )}
        {!operation.current && (
          <Button icon={<PictureOutlined />} disabled={disabled} onClick={() => void pick()}>
            选择样图
          </Button>
        )}
        {!!ready && <span>图片已就绪，点击搜索使用</span>}
        {!operation.current && !note && <span>仅提供合成样图，可与片名一起搜索。</span>}
        {pending === 'upload' && (
          <Button disabled={busy} onClick={() => void upload(true)}>
            核对图片
          </Button>
        )}
        {pending === 'delete' && (
          <Button loading={busy} onClick={() => void remove(true)}>
            核对清理
          </Button>
        )}
        {operation.current && pending !== 'delete' && (
          <Button onClick={() => void remove()}>移除图片</Button>
        )}
        {busy && !show && (
          <span role="status">{pending === 'delete' ? '正在移除图片' : '正在确认图片'}</span>
        )}
        {note && <span role="status">{note}</span>}
      </div>
      <Modal
        title="选择搜索样图"
        open={show}
        onCancel={cancel}
        cancelText="取消"
        okText="确认上传"
        okButtonProps={{ disabled: !selected || busy || disabled }}
        onOk={() => void upload()}
      >
        <div className="me-notice">
          <span>以下为合成样图。确认后才上传，图片特征最多保留两分钟。</span>
          {busy ? (
            <Spin />
          ) : (
            <div className="me-sample-grid">
              {samples.map((sample) => (
                <button
                  type="button"
                  key={sample.label}
                  aria-pressed={selected === sample}
                  onClick={() => setSelected(sample)}
                >
                  <Preview sample={sample} />
                  <span>{sample.label}</span>
                </button>
              ))}
            </div>
          )}
        </div>
      </Modal>
    </>
  );
}
