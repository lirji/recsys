import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Empty, Skeleton, Switch } from 'antd';
import { ReloadOutlined, SettingOutlined } from '@ant-design/icons';
import { Link, useLocation, useNavigationType } from 'react-router-dom';
import { onExposureRevoked } from '../../exposure/identity';
import PageHeader from '../../components/PageHeader';
import {
  delivery,
  uncertain,
  type CardItem,
  type Delivery,
  type DeliveryInput,
} from '../../api/personal';
import { toApiError } from '../../api/errors';
import { usePersonalIdentity } from '../../hooks/usePersonalIdentity';
import { useSessionSignals } from '../../hooks/useSessionSignals';
import { PersonalReceipts } from '../../exposure/personalReceipts';
import { original, remember } from '../../exposure/personalCommands';
import ContentCard from './ContentCard';
import { PersonalStatus } from './PersonalStatus';

import SearchSuggest from './SearchSuggest';

// 来自浏览器返回动作的短时定位信息仅存在当前标签页内存，重新拉取时仍经过本人授权。
let back:
  | { key: string; storage: string; epoch: number; id: string; y: number; expires: number }
  | undefined;
onExposureRevoked(() => {
  back = undefined;
});

export default function PersonalFeed({ search = false }: { search?: boolean } = {}) {
  const searchId = useRef<string>();
  const { key } = useLocation();
  const navigation = useNavigationType();
  const scrollTo = useRef<number>();
  const [caption, setCaption] = useState('');
  const noun = search ? '搜索' : '推荐';

  const state = usePersonalIdentity();
  const { pilot, rules, revoke, change } = state;
  const signals = useSessionSignals(
    search ? undefined : pilot,
    !!rules?.sessions && !search,
    revoke,
  );
  const [view, setView] = useState<Delivery>();
  const [expanded, setExpanded] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [expired, setExpired] = useState(false);
  const [paused, setPaused] = useState(false);
  const [problem, setProblem] = useState('');
  const [stats, setStats] = useState({ waiting: 0, failed: 0 });
  const [retry, setRetry] = useState<{ id: string; input?: DeliveryInput }>();
  const [activeSession, setActiveSession] = useState<string>();
  const task = useRef<AbortController>();
  const queue = useRef<PersonalReceipts>();
  const nextPosition = useRef<number>();
  const resultPanel = useRef<HTMLElement>(null);

  useEffect(() => {
    if (!pilot) return;
    const q = new PersonalReceipts(
      pilot,
      (waiting, failed) => setStats({ waiting, failed }),
      revoke,
    );
    queue.current = q;
    setStats({ waiting: 0, failed: 0 });
    return () => {
      q.close();
      queue.current = undefined;
    };
  }, [pilot, revoke]);

  const load = useCallback(
    async (id: string, input?: DeliveryInput) => {
      if (!pilot) return;
      task.current?.abort();
      const c = (task.current = new AbortController());
      setBusy(true);
      setProblem('');
      setExpanded(undefined);
      setView(undefined);
      setRetry(undefined);
      setPaused(false);
      if (input) {
        if (search) {
          back = undefined;
          searchId.current = id;
        } else remember(pilot, 'delivery', id);
        setActiveSession(input.sessionRef);
      }
      try {
        const page = await delivery(pilot, id, input, c.signal);
        if (c.signal.aborted) return;
        if (page.state !== 'COMPLETE') {
          setRetry({ id, input });
          setProblem(
            page.state === 'PENDING'
              ? noun + '仍在计算中，请稍后核对当前批次。'
              : '本批' + noun + '尚未完成，可继续原请求。',
          );
          return;
        }
        setView(page);
        setExpired(!page.expiresAt || page.expiresAt <= Date.now());
        if (!search) remember(pilot, 'delivery', id, page.expiresAt!);
      } catch (e) {
        if (c.signal.aborted) return;
        const info = toApiError(e);
        if (info.status === 403 || info.status === 401) {
          revoke();
          return;
        }
        if (uncertain(e) || (info.status === 404 && !input)) {
          setRetry({ id, input });
          setProblem('尚未查到完整结果。可按原操作号核对本批' + noun + '。');
        } else {
          if (search) searchId.current = undefined;
          else remember(pilot, 'delivery', null);
          setProblem(
            info.status === 409
              ? '登录会话或策略已变化，请重新' + noun + '。'
              : search && info.status === 404
                ? '样图引用已失效，请移除图片后重试。'
                : info.message,
          );
        }
      } finally {
        if (!c.signal.aborted) setBusy(false);
      }
    },
    [pilot, revoke, search, noun],
  );
  useEffect(() => {
    if (!pilot || !change) {
      setView(undefined);
      return;
    }
    if (
      search &&
      !searchId.current &&
      navigation === 'POP' &&
      back &&
      back.key === key &&
      back.epoch === pilot.epoch &&
      back.storage === pilot.storage &&
      back.expires > Date.now()
    ) {
      searchId.current = back.id;
      scrollTo.current = back.y;
      setCaption('上次搜索');
    }
    const id = search ? searchId.current : original(pilot, 'delivery');
    if (id) void load(id);
    return () => task.current?.abort();
  }, [pilot, load, change, search, navigation, key]);
  useEffect(() => {
    if (!search || !pilot || !view?.expiresAt || view.expiresAt <= Date.now()) return;
    const state = {
      key,
      storage: pilot.storage,
      epoch: pilot.epoch,
      id: view.operationId,
      y: window.scrollY,
      expires: view.expiresAt,
    };
    back = state;
    const restore = scrollTo.current;
    scrollTo.current = undefined;
    const frame =
      restore === undefined ? undefined : requestAnimationFrame(() => window.scrollTo(0, restore));
    const scroll = () => {
      state.y = window.scrollY;
    };
    window.addEventListener('scroll', scroll, { passive: true });
    return () => {
      if (frame !== undefined) cancelAnimationFrame(frame);
      window.removeEventListener('scroll', scroll);
    };
  }, [search, pilot, view, key]);
  useEffect(() => {
    if (!view || !view.expiresAt) return;
    const t = setTimeout(() => setExpired(true), Math.max(0, view.expiresAt - Date.now()));
    const pos = nextPosition.current;
    if (pos !== undefined) {
      nextPosition.current = undefined;
      const panel = resultPanel.current;
      const target = Array.from(
        panel?.querySelectorAll<HTMLElement>('article[data-position]') ?? [],
      ).find((el) => Number(el.dataset.position) >= pos);
      (target ?? panel)?.focus();
    }
    return () => clearTimeout(t);
  }, [view]);

  const issue = () =>
    void load(crypto.randomUUID(), {
      scene: 'FEED',
      size: 10,
      sessionRef: signals.session?.sessionRef,
    });
  const live = !!view && !!pilot && !expired && !state.unknown;
  const bound = !!activeSession && signals.session?.sessionRef === activeSession;
  const expand = (item: CardItem) => {
    if (!view) return;
    if (expanded === item.exposureId) {
      setExpanded(undefined);
      return;
    }
    setExpanded(item.exposureId);
    const at = Date.now();
    if (live && document.hasFocus() && !document.hidden)
      queue.current?.enqueue(
        view,
        item,
        'CLICK',
        bound ? () => void signals.send(view, item, 'CLICK', at, 0) : undefined,
      );
  };
  return (
    <main className="obs-page me-page">
      <PageHeader
        title={search ? '搜索内容' : '为我推荐'}
        description={
          search
            ? '输入片名或拼音。选中建议可修改关键词，确认搜索后才会显示结果。'
            : '根据你的偏好挑选内容。可以逐条调整，也可以在偏好中撤销。'
        }
        extra={
          <Link to="/me/preferences">
            <SettingOutlined /> 管理偏好
          </Link>
        }
      />
      <PersonalStatus state={state} />
      {pilot && rules && (
        <>
          {search ? (
            <SearchSuggest
              key={pilot.storage}
              pilot={pilot}
              revoke={revoke}
              busy={busy}
              disabled={state.busy || !!state.unknown}
              noResults={!!view && !view.items.length}
              onSubmit={(values, label) => {
                setCaption(label);
                void load(crypto.randomUUID(), values);
              }}
              onEdit={() => {
                task.current?.abort();
                searchId.current = undefined;
                back = undefined;
                setBusy(false);
                setView(undefined);
                setExpanded(undefined);
                setRetry(undefined);
                setProblem('');
                setCaption('');
              }}
            />
          ) : (
            <section className="obs-panel me-tools">
              <div className="me-bar">
                {signals.enabled ? (
                  <div className="me-session">
                    <div className="obs-line">
                      <h2>会话推荐</h2>
                      <Switch
                        aria-label="会话推荐"
                        checked={!!signals.session}
                        loading={signals.busy}
                        disabled={!signals.ready || busy || signals.unknown}
                        onChange={() => void signals.toggle()}
                      />
                    </div>
                    <span className="me-caption">
                      {signals.session
                        ? '已开启，下一批将参考本次会话中的浏览。关闭后清除短期兴趣。'
                        : '开启后，下一批会参考本次点击和前台停留。闲置 5 分钟或最多 30 分钟后结束。'}
                    </span>
                    {signals.info && (
                      <span role="status" className="me-caption">
                        {signals.info}
                      </span>
                    )}
                    {signals.unknown && (
                      <Button onClick={() => void signals.toggle()}>核对会话</Button>
                    )}
                  </div>
                ) : (
                  <div className="me-session">
                    <h2>个人推荐</h2>
                    <span className="me-caption">仅使用当前已授权的偏好。</span>
                  </div>
                )}
                <Button
                  type="primary"
                  icon={view ? <ReloadOutlined /> : undefined}
                  loading={busy}
                  disabled={state.busy || !signals.ready || signals.busy || !!state.unknown}
                  onClick={issue}
                >
                  {view ? '换一批' : '获取推荐'}
                </Button>
              </div>
            </section>
          )}
          {problem && (
            <Alert
              type="warning"
              showIcon
              message={problem}
              description={
                retry && (
                  <div className="me-notice">
                    <code>{retry.id}</code>
                    <div className="obs-line">
                      <Button onClick={() => void load(retry.id)}>核对原批次</Button>
                      {retry.input && (
                        <Button onClick={() => void load(retry.id, retry.input)}>按原号继续</Button>
                      )}
                    </div>
                  </div>
                )
              }
            />
          )}
          {busy && (
            <section className="obs-panel">
              <Skeleton active />
            </section>
          )}
          {view && !busy && (
            <section className="obs-panel me-results" ref={resultPanel} tabIndex={-1}>
              <div className="me-bar">
                <div className="me-summary">
                  <h2>{search ? '搜索结果' : '本批推荐'}</h2>
                  {search && caption && <span className="me-caption">{caption}</span>}
                </div>
                <span className="me-caption" role="status">
                  {view.items.length} 条内容{view.degraded ? ' · 已使用备用排序' : ''}
                </span>
              </div>
              {expired && (
                <Alert
                  message={
                    search
                      ? '本批反馈时间已结束，可重新搜索。'
                      : '本批反馈时间已结束，换一批即可继续调整。'
                  }
                  type="info"
                  showIcon
                />
              )}
              {!view.items.length ? (
                <Empty
                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                  description={search ? '没有找到匹配内容' : '暂无合适的内容'}
                >
                  <Link to="/me/preferences">查看已屏蔽内容</Link>
                </Empty>
              ) : (
                <div className="me-list">
                  {view.items.map((item) => (
                    <ContentCard
                      key={item.exposureId}
                      state={state}
                      pilot={pilot}
                      view={view}
                      item={item}
                      active={live}
                      paused={paused}
                      onBlock={setPaused}
                      onSaved={() => {
                        nextPosition.current = item.position;
                        queue.current?.forget(item);
                      }}
                      expanded={expanded === item.exposureId}
                      onExpand={() => expand(item)}
                      onVisible={() => queue.current?.enqueue(view, item, 'VISIBLE')}
                      onDwell={
                        bound
                          ? () => void signals.send(view, item, 'DWELL', Date.now(), 5000)
                          : undefined
                      }
                    />
                  ))}
                </div>
              )}
              {view.measurable && !expired && !!view.items.length && (
                <div className="me-caption" role="status">
                  仅在页面位于前台且内容连续可见达标时记录展示。
                  {stats.waiting > 0 && '有 ' + stats.waiting + ' 条回执待确认。'}
                  {stats.failed > 0 && '有 ' + stats.failed + ' 条回执未能确认。'}
                </div>
              )}
            </section>
          )}
        </>
      )}
    </main>
  );
}
