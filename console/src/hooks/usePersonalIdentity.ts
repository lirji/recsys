import { useCallback, useEffect, useRef, useState } from 'react';
import {
  preferences,
  resolvePilot,
  feedback,
  uncertain,
  preferenceCommand,
  type PreferenceInput,
  type Pilot,
  type Preferences,
} from '../api/personal';
import { toApiError } from '../api/errors';
import { original, remember, clearJournal } from '../exposure/personalCommands';
import { onExposureRevoked } from '../exposure/identity';

/** 本人数据完全按身份代隔离。版本变化时重读第一页，未知结果保留可核对的原命令。 */
export function usePersonalIdentity() {
  const [pilot, setPilot] = useState<Pilot>();
  const [rules, setRules] = useState<Preferences>();
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState('');
  const [note, setNote] = useState('');
  const [unknown, setUnknown] = useState<string | null>(null);
  const [change, setChange] = useState(0);
  const [refresh, setRefresh] = useState(0);
  const cycle = useRef<AbortController>();
  const lock = useRef(false);
  const previous = useRef<{ id: string; input: PreferenceInput }>();
  const revoke = useCallback(() => {
    cycle.current?.abort();
    clearJournal();
    previous.current = undefined;
    setPilot(undefined);
    setRules(undefined);
    setUnknown(null);
    setNote('');
    setBusy(false);
    setError('当前登录已无权访问个人内容。请重新核对试点授权。');
  }, []);
  const fail = useCallback(
    (error: unknown) => {
      const info = toApiError(error);
      if (info.status === 401 || info.status === 403) {
        revoke();
        return;
      }
      if (!info.cancelled)
        setError(info.status === 409 ? '偏好已在其他页面更新，请刷新后再操作。' : info.message);
    },
    [revoke],
  );
  useEffect(() => {
    const c = new AbortController();
    cycle.current = c;
    setBusy(true);
    setError('');
    const cleanup = onExposureRevoked(revoke);
    void (async () => {
      try {
        const p = await resolvePilot();
        const page = await preferences(p, c.signal);
        if (c.signal.aborted) return;
        setRules(page);
        setPilot(p);
        setUnknown(original(p, 'preference'));
        setChange((x) => x + 1);
      } catch (e) {
        if (!c.signal.aborted) fail(e);
      } finally {
        if (!c.signal.aborted) setBusy(false);
      }
    })();
    return () => {
      cleanup();
      c.abort();
    };
  }, [refresh, revoke, fail]);
  const commit = async (input?: PreferenceInput, retry = false) => {
    const signal = cycle.current?.signal;
    if (!pilot || lock.current || signal?.aborted || (input && unknown && !retry)) return false;
    const id = input && !retry ? crypto.randomUUID() : unknown;
    if (!id) return false;
    setBusy(true);
    lock.current = true;
    setNote('');
    setError('');
    if (input) {
      remember(pilot, 'preference', id);
      previous.current = { id, input };
    }
    let saved = false;
    try {
      if (input) await feedback(pilot, id, input, signal);
      else await preferenceCommand(pilot, id, signal);
      if (signal?.aborted) return false;
      saved = true;
      remember(pilot, 'preference', null);
      setUnknown(null);
      previous.current = undefined;
      setNote(
        input?.kind === 'REVOKE'
          ? '已撤销，下一批推荐将使用最新偏好。'
          : '已保存，后续推荐将使用最新偏好。',
      );
      setChange((x) => x + 1);
      const page = await preferences(pilot, signal);
      if (!signal?.aborted) setRules(page);
      return true;
    } catch (e) {
      if (signal?.aborted) return false;
      const status = toApiError(e).status;
      if (!saved && (uncertain(e) || (!input && status === 404))) {
        setUnknown(id);
        setError('还未查到最终结果。请按原操作号核对，避免重复反馈。');
      } else {
        remember(pilot, 'preference', null);
        previous.current = undefined;
        setUnknown(null);
        fail(e);
        if (saved || status === 409) {
          setRules(undefined);
          setChange((x) => x + 1);
        }
      }
      return saved;
    } finally {
      lock.current = false;
      if (!signal?.aborted) setBusy(false);
    }
  };
  const more = async () => {
    const signal = cycle.current?.signal;
    if (!pilot || !rules?.nextCursor || lock.current || signal?.aborted) return;
    lock.current = true;
    setBusy(true);
    try {
      const page = await preferences(pilot, signal, rules.nextCursor);
      const items = [...rules.items, ...page.items];
      if (
        page.revision !== rules.revision ||
        new Set(items.map((x) => x.ruleId)).size !== items.length ||
        items.length > 500
      ) {
        setError('偏好列表已更新，请从第一批重新载入。');
        return;
      }
      if (!signal?.aborted) setRules({ ...page, items });
    } catch (e) {
      if (!signal?.aborted) fail(e);
    } finally {
      lock.current = false;
      if (!signal?.aborted) setBusy(false);
    }
  };
  return {
    pilot,
    rules,
    busy,
    error,
    fail,
    note,
    change,
    unknown,
    revoke,
    commit,
    more,
    retry:
      previous.current && previous.current.id === unknown
        ? () => commit(previous.current?.input, true)
        : undefined,
    refresh: () => {
      if (!lock.current) {
        setPilot(undefined);
        setRules(undefined);
        setRefresh((x) => x + 1);
      }
    },
  };
}
export type PersonalIdentityState = ReturnType<typeof usePersonalIdentity>;
