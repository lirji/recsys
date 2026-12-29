import { useCallback, useEffect, useRef, useState } from 'react';
import {
  sessionCommand,
  sessionState,
  uncertain,
  type CardItem,
  type Delivery,
  type Pilot,
  type SessionReply,
  type SessionInput,
  type Signal,
} from '../api/personal';
import { toApiError } from '../api/errors';
import { original, remember } from '../exposure/personalCommands';
import { trackSession } from '../exposure/sessionExit';
import { personalSessions } from '../config/personal';

let sequence = Date.now() % 2_000_000_000;
export function useSessionSignals(p: Pilot | undefined, allowed: boolean, revoked: () => void) {
  const [session, setSession] = useState<SessionReply>();
  const [busy, setBusy] = useState(false);
  const [info, setInfo] = useState('');
  const [unknown, setUnknown] = useState(false);
  const [ready, setReady] = useState(false);
  const control = useRef<AbortController>();
  const current = useRef<SessionReply>();
  const enabled = personalSessions && allowed;
  const clear = useCallback(() => {
    current.current = undefined;
    setSession(undefined);
    setUnknown(false);
    if (p) {
      remember(p, 'session', null);
      trackSession(p.binding, undefined);
    }
  }, [p]);
  const apply = useCallback(
    (value: SessionReply, id?: string) => {
      if (!p) return;
      if (value.state !== 'OPEN' || value.expiresAt <= Date.now()) {
        clear();
        return;
      }
      if (id) remember(p, 'session', id, Date.now() + 1800000);
      trackSession(p.binding, value.sessionRef);
      current.current = value;
      setSession(value);
      setUnknown(false);
    },
    [p, clear],
  );
  const refresh = useCallback(
    async (c: AbortController) => {
      if (!p) return;
      const id = original(p, 'session');
      if (!enabled || !id) {
        clear();
        setReady(true);
        return;
      }
      try {
        const value = await sessionState(p, id, c.signal);
        if (!c.signal.aborted) {
          apply(value);
          setInfo('');
        }
      } catch (e) {
        if (c.signal.aborted) return;
        if (toApiError(e).status === 403) {
          clear();
          revoked();
        } else {
          setUnknown(true);
          setInfo('会话结果待核对，暂不收集新的会话信号。');
        }
      } finally {
        if (!c.signal.aborted) setReady(true);
      }
    },
    [p, enabled, apply, clear, revoked],
  );
  useEffect(() => {
    const c = (control.current = new AbortController());
    setReady(false);
    void refresh(c);
    return () => c.abort();
  }, [refresh]);
  useEffect(() => {
    if (!session) return;
    const timeout = setTimeout(
      () => {
        clear();
        setInfo('会话已到期，后续推荐使用长期偏好。');
      },
      Math.max(0, session.expiresAt - Date.now()),
    );
    return () => clearTimeout(timeout);
  }, [session, clear]);
  const toggle = async () => {
    const signal = control.current?.signal;
    if (!p || busy || !enabled || signal?.aborted) return;
    if (unknown && control.current) {
      await refresh(control.current);
      return;
    }
    setBusy(true);
    setInfo('');
    const input: SessionInput = session
      ? { action: 'CLOSE', sessionRef: session.sessionRef }
      : { action: 'OPEN' };
    const id = crypto.randomUUID();
    remember(p, 'session', id);
    try {
      const result = await sessionCommand(p, id, input, signal);
      if (!signal?.aborted) {
        apply(result, id);
      }
    } catch (e) {
      if (signal?.aborted) return;
      const code = toApiError(e).status;
      if (code === 403) {
        clear();
        revoked();
        return;
      }
      if (uncertain(e)) {
        setUnknown(true);
        setInfo('会话结果待核对，暂不收集新的会话信号。');
      } else {
        clear();
        setInfo('会话当前不可用，后续推荐使用长期偏好。');
      }
    } finally {
      if (!signal?.aborted) setBusy(false);
    }
  };
  const send = useCallback(
    async (
      view: Delivery,
      item: CardItem,
      kind: Signal['kind'],
      occurredAt: number,
      durationMs: number,
    ) => {
      const signal = control.current?.signal;
      const active = current.current;
      if (
        !p ||
        !enabled ||
        !active ||
        unknown ||
        busy ||
        signal?.aborted ||
        active.expiresAt <= Date.now() ||
        view.expiresAt === null ||
        view.expiresAt <= Date.now()
      )
        return;
      try {
        const result = await sessionCommand(
          p,
          crypto.randomUUID(),
          {
            sessionRef: active.sessionRef,
            seq: ++sequence,
            deliveryId: view.deliveryId,
            itemId: item.itemId,
            kind,
            occurredAt,
            durationMs,
            visible: true,
            focused: true,
          },
          signal,
        );
        if (
          !signal?.aborted &&
          current.current?.sessionRef === result.sessionRef &&
          BigInt(result.generation) >= BigInt(current.current.generation)
        )
          apply(result);
      } catch (e) {
        if (signal?.aborted || current.current?.sessionRef !== active.sessionRef) return;
        const status = toApiError(e).status;
        if (status === 403) {
          clear();
          revoked();
        } else if (status === 404 || status === 409) {
          if (control.current) void refresh(control.current);
        } else setInfo('这次会话信号尚未确认，不影响浏览。');
      }
    },
    [p, enabled, unknown, busy, apply, clear, revoked, refresh],
  );
  return {
    enabled,
    session: enabled && !unknown ? session : undefined,
    busy,
    info,
    toggle,
    ready,
    unknown,
    send,
  };
}
