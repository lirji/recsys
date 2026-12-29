import { validCommandId } from '../api/contract';
import type { Pilot } from '../api/personal';
import { exposureEpoch, onExposureRevoked } from './identity';

const key = 'recsys.me.commands.v1';
type Kind = 'delivery' | 'preference' | 'session';
type Saved = Partial<Record<Kind, { id: string; expires: number }>>;
let memory: { storage: string; commands: Saved } | undefined;

/** 标签页只保存绑定登录会话的操作号，绝不存原搜索文本、兴趣、回执凭据或内容。 */
function journal(p: Pilot): Saved {
  if (p.epoch !== exposureEpoch()) return {};
  if (memory?.storage === p.storage) return memory.commands;
  try {
    const candidate = JSON.parse(sessionStorage.getItem(key) ?? 'null');
    if (
      candidate?.storage === p.storage &&
      candidate?.commands &&
      typeof candidate.commands === 'object' &&
      !Array.isArray(candidate.commands)
    ) {
      memory = { storage: p.storage, commands: candidate.commands };
      return memory.commands;
    }
  } catch {
    /* 存储被浏览器关闭时只保留当前页面内存。 */
  }
  memory = { storage: p.storage, commands: {} };
  return memory.commands;
}
export function original(p: Pilot, kind: Kind) {
  const entry = journal(p)[kind];
  return entry &&
    validCommandId(entry.id) &&
    typeof entry.expires === 'number' &&
    entry.expires > Date.now() &&
    entry.expires <= Date.now() + 3600000
    ? entry.id
    : null;
}
export function remember(p: Pilot, kind: Kind, id: string | null, expires = Date.now() + 3600000) {
  if (p.epoch !== exposureEpoch()) return;
  const saved = journal(p);
  if (id && validCommandId(id))
    saved[kind] = { id, expires: Math.min(expires, Date.now() + 3600000) };
  else delete saved[kind];
  try {
    sessionStorage.setItem(key, JSON.stringify({ storage: p.storage, commands: saved }));
  } catch {
    /* 内存回查仍可用。 */
  }
}
export function clearJournal() {
  memory = undefined;
  try {
    sessionStorage.removeItem(key);
  } catch {
    /* 内存已清理。 */
  }
}

onExposureRevoked(clearJournal);
