import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { api, ApiError, type AcquireOverview, type AcquireSongReq, type AcquireTask, type AcquireBatch } from '../api';
import { sourceDisplayName, sourceTooltip } from '../route';
import { listsChanged } from './Heart';
import { SourceIcon } from './SourceIcon';
import { useToast } from './Toast';
import { More, useGrow } from './More';
import { useSession } from '../session';
import { href } from '../nav';
import { isTaskActive, legacyProgress, progressText, skippedText } from './acquireBatch';
import { Sheet } from './Sheet';
import { size } from './Storage';
import { timeAgo } from '../copy';
import { acquireMeta, acquireResult } from './acquireResult';

export { isTaskActive };
export const ACQUIRE_CHANGED = 'trackferry:acquire-changed';
export const acquireChanged = () => dispatchEvent(new Event(ACQUIRE_CHANGED));

/** 订阅转存概览状态；当存在进行中任务时自动轮询，并在任务完成入库时通知列表刷新。 */
export function useAcquire(enabled = true) {
  const { canSettings, isAdmin } = useSession();
  enabled = enabled && canSettings && isAdmin;
  const [overview, setShown] = useState<AcquireOverview | null>(null);
  const prevActive = useRef(0);
  // 每次拿到新状态都换号：发出去时的号已经旧了的轮询回来就不用，免得盖掉刚改的设置。
  const seq = useRef(0);
  const setOverview = useCallback((v: React.SetStateAction<AcquireOverview | null>) => {
    seq.current++;
    setShown(v);
  }, []);
  const load = useCallback(async () => {
    const mine = ++seq.current;
    try {
      const next = await api.acquire();
      if (mine !== seq.current) return;
      const curActive = next.tasks.filter(isTaskActive).length;
      if (prevActive.current > 0 && curActive < prevActive.current) {
        listsChanged();
      }
      prevActive.current = curActive;
      setShown(next);
    } catch {
      /* 忽略瞬时刷新错误 */
    }
  }, []);

  useEffect(() => {
    if (!enabled) return;
    void load();
    const onEvt = () => { void load(); };
    addEventListener(ACQUIRE_CHANGED, onEvt);
    return () => removeEventListener(ACQUIRE_CHANGED, onEvt);
  }, [enabled, load]);

  const hasActive = enabled && !!overview?.tasks.some(isTaskActive);
  useEffect(() => {
    if (!enabled || !hasActive) return;
    const timer = setInterval(() => {
      if (!document.hidden) void load();
    }, 2400);
    return () => clearInterval(timer);
  }, [enabled, hasActive, load]);

  return { overview: enabled ? overview : null, setOverview, reload: load, hasActive };
}

export const downloadIcon = (
  <svg viewBox="0 0 20 20" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.65" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    <path d="M10 3.2v9.2M6.4 9.2 10 12.8l3.6-3.6M3.8 15.8h12.4" />
  </svg>
);

export const openAcquireSettings = () => { location.hash = href({ page: 'account', id: 'acquire' }); };

/** 各单曲入口共用回执。歌名和任务号以服务端返回为准。 */
export function useSingleAcquire() {
  const [toast, say] = useToast();
  const [shown, setShown] = useState<AcquireTask[]>();
  const [busy, setBusy] = useState(false);
  const submit = async (song: AcquireSongReq) => {
    if (busy) return;
    setBusy(true);
    try {
      const { tasks } = await api.enqueueAcquire([song]);
      acquireChanged();
      const task = tasks[0];
      if (!task?.id) throw new Error('服务器未确认这首歌，请核对转存队列');
      const result = acquireResult(task);
      const active = isTaskActive(task);
      say({ tone: task.status === 'failed' ? 'bad' : 'ok',
        text: active ? '已提交 1 首 ·' : result.message || result.label,
        act: active ? { label: '看进度', run: () => setShown(tasks) } : undefined });
      return task;
    } catch (e) {
      say({ tone: 'bad', text: (e as ApiError).message });
    } finally {
      setBusy(false);
    }
  };
  const feedback = <>{toast}{shown && <BatchSheet target={shown} onClose={() => setShown(undefined)} />}</>;
  return { submit, feedback, busy };
}

export function AcquireMenuItem({ overview, onPick, close }: { overview: AcquireOverview; onPick: () => void; close: () => void }) {
  const { ready } = overview.status;
  return <button type="button" onClick={() => { close(); if (ready) onPick(); else openAcquireSettings(); }}>
    <i>{downloadIcon}</i><span><b>{ready ? '转存到曲库' : '设置转存'}</b></span>
  </button>;
}

/** 舞台播放区与列表快捷“转存到曲库”按钮。 */
export function AcquireButton({ song }: { song: AcquireSongReq }) {
  const { overview } = useAcquire();
  const { submit, feedback, busy } = useSingleAcquire();
  const [sent, setSent] = useState<AcquireTask>();
  const task = sent && (overview?.tasks.find((t) => t.id === sent.id) ?? sent);
  const done = task && task.status !== 'failed' && acquireResult(task).label;
  useEffect(() => setSent(undefined), [song.key, song.title, song.artist]);
  if (!overview?.status.ready) return null;
  return (
    <>
      <button
        type="button"
        className={`heart acq-btn ${done ? 'on' : ''}`}
        disabled={busy}
        onClick={async () => setSent(await submit(song))}
        aria-label={`把${song.title || '这首歌'}转存到曲库`}
        title={done || '转存到曲库'}
      >
        {busy ? <span className="spinner spinner-tiny" /> : done ? (
          <svg viewBox="0 0 20 20" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M4.2 10.5 8.2 14.5 15.8 6.2" />
          </svg>
        ) : downloadIcon}
      </button>
      {feedback}
    </>
  );
}

type Filter = 'all' | 'active' | 'failed' | 'done';
const needsAttention = (t: AcquireTask) => t.status === 'failed' || t.status === 'done' && acquireResult(t).outcome !== 'done';
const filters: { id: Filter; label: string; has: (t: AcquireTask) => boolean }[] = [
  { id: 'all', label: '全部', has: () => true },
  { id: 'active', label: '处理中', has: isTaskActive },
  { id: 'failed', label: '待处理', has: needsAttention },
  { id: 'done', label: '已完成', has: (t) => t.status === 'done' && !needsAttention(t) || t.status === 'existed' },
];

/** 正在处理的排在前面，其余按最近变动。 */
const byRecent = (tasks: AcquireTask[]) => [...tasks].sort((a, b) => Number(isTaskActive(b)) - Number(isTaskActive(a)) || b.updated_ms - a.updated_ms);

/**
 * 转存队列，供设置页与缺歌清单页共用。页面上只放一行概况和最近几首；
 * 点“查看全部”弹出完整列表（可按状态筛选），列表里点一首再弹出这首的详情。
 */
export function AcquireQueue({ tasks, batches, onClear, onRetry }: { tasks: AcquireTask[]; batches?: AcquireBatch[]; onClear?: () => void; onRetry?: (id: string) => void }) {
  const [list, setList] = useState(false);
  const [shown, setShown] = useState<string | null>(null);
  const [batch, setBatch] = useState<string>();
  if (!tasks.length && !batches?.length && !batch) return null;
  const count = (f: Filter) => tasks.filter(filters.find((x) => x.id === f)!.has).length;
  const active = count('active'), failed = count('failed'), done = count('done');
  const recent = byRecent(tasks).slice(0, 3);
  const detail = shown ? tasks.find((t) => t.id === shown) : undefined;

  return (
    <section className="acq-queue" aria-label="转存队列">
      <header className="acq-queue-head">
        <b>转存队列</b>
        <span className="acq-counts num">
          {active > 0 && <em className="is-active"><span className="spinner spinner-tiny" />{active} 处理中</em>}
          {failed > 0 && <em className="is-failed">{failed} 待处理</em>}
          {done > 0 && <em className="is-done">{done} 已完成</em>}
        </span>
      </header>
      {!!batches?.length && <div className="acq-batches">
        {batches.map((b) => <button key={b.batch_id} type="button" onClick={() => setBatch(b.batch_id)}>
          <b>{b.name} · {b.submitted ? `${b.submitted} 首` : skippedText(b)}</b>
          <span>{b.finished ? '看结果' : '看进度'}</span>
        </button>)}
      </div>}
      {batch && <BatchSheet target={batch} onClose={() => setBatch(undefined)} />}
      <ul className="acq-list">
        {recent.map((t) => <TaskRow key={t.id} t={t} onOpen={() => setShown(t.id)} />)}
      </ul>
      {tasks.length > 0 ? <button type="button" className="acq-all" onClick={() => setList(true)}>查看全部 {tasks.length} 首<svg viewBox="0 0 16 16" width="12" height="12" aria-hidden="true"><path d="M6 3.5 10.5 8 6 12.5" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" /></svg></button>
        : onClear && <button type="button" className="acq-all" onClick={onClear}>清理已结束记录</button>}
      {list && <QueueSheet tasks={tasks} onClose={() => setList(false)} onOpen={setShown} onClear={onClear} onRetry={onRetry} />}
      {detail && <TaskSheet t={detail} onClose={() => setShown(null)} onRetry={onRetry} />}
    </section>
  );
}

function TaskRow({ t, onOpen }: { t: AcquireTask; onOpen: () => void }) {
  const st = acquireResult(t);
  const note = st.outcome === 'unsynced' ? st.message.split('。')[0] : st.summary || (t.status === 'failed' || st.outcome === 'saved' ? st.message : '');
  const srcLabel = t.source ? sourceDisplayName(t.source, t.origin, t.key) : '';
  return (
    <li className={`acq-item is-${t.status}`}>
      <button type="button" className="acq-task" onClick={onOpen} aria-label={`${t.title}，${st.label}，看详情`}>
        <span className="acq-lead">{t.source ? <SourceIcon name={t.source} origin={t.origin} keyHint={t.key} /> : downloadIcon}</span>
        <span className="acq-main">
          <b>{t.title}{t.artist && <small> · {t.artist}</small>}</b>
          <small style={st.summary ? { whiteSpace: 'normal' } : undefined}>
            {note || [srcLabel, t.format?.toUpperCase(), t.bytes ? size(t.bytes) : ''].filter(Boolean).join(' · ') || timeAgo(new Date(t.updated_ms).toISOString())}
          </small>
        </span>
        <span className={`tag ${st.tone ? `tag-${st.tone}` : ''}`}>{isTaskActive(t) && <span className="spinner spinner-tiny" />}{st.label}</span>
      </button>
    </li>
  );
}

/** 第一层：所有任务，按状态筛选。 */
function QueueSheet({ tasks, onClose, onOpen, onClear, onRetry, title, children }: { title?: string; children?: ReactNode; tasks: AcquireTask[]; onClose: () => void; onOpen: (id: string) => void; onClear?: () => void; onRetry?: (id: string) => void }) {
  const [f, setF] = useState<Filter>('all');
  const { shown: limit, grow, reset } = useGrow();
  const has = filters.find((x) => x.id === f)!.has;
  const shown = byRecent(tasks.filter(has));
  const failed = tasks.filter((t) => t.status === 'failed');
  const finished = tasks.filter((t) => !isTaskActive(t)).length;
  return (
    <Sheet title={title ?? `转存队列 · ${tasks.length} 首`} className="acq-sheet" onClose={onClose}
      footer={!title && ((finished > 0 && onClear) || (failed.length > 0 && onRetry)) ? (
        <div className="acq-sheet-foot">
          {failed.length > 0 && onRetry && <button type="button" className="btn btn-small" onClick={() => onRetry('')}>重试 {failed.length} 首</button>}
          {finished > 0 && onClear && <button type="button" className="btn btn-small btn-quiet" onClick={onClear}>清理已结束记录</button>}
        </div>
      ) : undefined}>
      {children}
      {!!tasks.length && <div className="acq-filters" role="tablist" aria-label="按状态看">
        {filters.map((x) => {
          const n = tasks.filter(x.has).length;
          return <button key={x.id} type="button" role="tab" aria-selected={f === x.id} disabled={!n && x.id !== 'all'} onClick={() => { reset(); setF(x.id); }}>{x.label}<small className="num">{n}</small></button>;
        })}
      </div>}
      {shown.length ? <ul className="acq-list">{shown.slice(0, limit).map((t) => <TaskRow key={t.id} t={t} onOpen={() => onOpen(t.id)} />)}</ul> : !!tasks.length && <p className="acq-none">这里没有歌</p>}
      {shown.length > limit && <More onMore={grow} />}
    </Sheet>
  );
}

/** 第二层：一首歌从哪来、存到哪、走到哪一步、为什么没成。 */
function TaskSheet({ t, onClose, onRetry }: { t: AcquireTask; onClose: () => void; onRetry?: (id: string) => void }) {
  const st = acquireResult(t, !!onRetry);
  const at = (ms: number) => `${new Date(ms).toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit', hour12: false })} · ${timeAgo(new Date(ms).toISOString())}`;
  const rows: [string, ReactNode][] = [];
  if (t.source) rows.push(['来源', <span className="acq-src"><SourceIcon name={t.source} origin={t.origin} keyHint={t.key} />{sourceTooltip(t.source, t.origin, t.key) || sourceDisplayName(t.source, t.origin, t.key)}</span>]);
  if (t.format || t.bytes) rows.push(['文件', [t.format?.toUpperCase(), t.bytes ? size(t.bytes) : ''].filter(Boolean).join(' · ')]);
  if (t.saved_path) rows.push(['存在', <code>{t.saved_path}</code>]);
  if (st.message) rows.push([t.status === 'failed' ? '原因' : '说明', st.message]);
  if (t.track_id && (st.outcome === 'done' || st.outcome === 'existed' || st.outcome === 'unsynced')) rows.push(['曲库', '已经是曲库里的歌']);
  const after = [t.want_favorites?.length ? `点亮 ${t.want_favorites.length} 处收藏` : '', t.want_playlists?.length ? `写进 ${t.want_playlists.length} 个歌单` : ''].filter(Boolean);
  if (after.length) rows.push(['同步目标', after.join('，')]);
  if (t.created_ms) rows.push(['加入', at(t.created_ms)]);
  if (t.updated_ms !== t.created_ms) rows.push(['最近变动', at(t.updated_ms)]);
  const steps: AcquireTask['status'][] = ['queued', 'downloading', 'tagging', 'scanning', 'done'];
  const now = steps.indexOf(t.status);
  return (
    <Sheet title="转存详情" className="acq-sheet" onClose={onClose}
      footer={t.status === 'failed' && onRetry ? <div className="acq-sheet-foot"><button type="button" className="btn btn-primary" onClick={() => { onRetry(t.id); onClose(); }}>重试这首</button></div> : undefined}>
      <div className="acq-detail-head">
        <b>{t.title}</b>
        <small>{[t.artist, t.album].filter(Boolean).join(' · ')}</small>
        <span className={`tag ${st.tone ? `tag-${st.tone}` : ''}`}>{isTaskActive(t) && <span className="spinner spinner-tiny" />}{st.label}</span>
      </div>
      {(isTaskActive(t) || st.outcome === 'done') && (
        <ol className="acq-steps" aria-label="进度">
          {steps.map((s, i) => <li key={s} className={i < now || t.status === 'done' ? 'ok' : i === now ? 'now' : ''}>{acquireMeta[s].label}</li>)}
        </ol>
      )}
      <dl className="acq-facts">
        {rows.map(([k, v], i) => <div key={i}><dt>{k}</dt><dd>{v}</dd></div>)}
      </dl>
    </Sheet>
  );
}

// 新服查批次，单曲和旧服只按已确认的任务号回读，不能拿整条队列当成本批。
export function BatchSheet({ target, onClose }: { target: string | AcquireTask[]; onClose: () => void }) {
  const [batch, setBatch] = useState<AcquireBatch>();
  const [selected, select] = useState('');
  const [error, setError] = useState('');
  const [revision, refresh] = useState(0);
  const { overview } = useAcquire(typeof target !== 'string');
  useEffect(() => {
    if (typeof target !== 'string') return;
    let live = true, timer: number | undefined;
    const read = async () => {
      try {
        const next = await api.acquireBatch(target);
        if (!live) return;
        setBatch(next);
        setError('');
        if (!next.finished || next.retained_tasks?.some(isTaskActive)) timer = window.setTimeout(read, 2400);
      } catch (e) {
        if (live) {
          setBatch(undefined);
          setError((e as ApiError).status === 404 ? '进度已失效，请重新核对曲库' : (e as Error).message);
        }
      }
    };
    void read();
    return () => { live = false; clearTimeout(timer); };
  }, [target, revision]);
  const retry = async (id: string) => {
    try {
      await api.retryAcquire(id);
      acquireChanged();
      setError('');
      refresh((n) => n + 1);
    } catch (e) { setError((e as Error).message); }
  };
  const legacy = typeof target !== 'string' && overview ? legacyProgress(target, overview.tasks) : undefined;
  const b = batch ?? legacy;
  const retained = batch?.retained_tasks ?? [];
  const detail = b?.tasks?.find((t) => t.id === selected) ?? retained.find((t) => t.id === selected);
  return <>
    <QueueSheet title={batch?.name || '转存进度'} tasks={b?.tasks ?? []} onClose={onClose} onOpen={select} onRetry={retry}>
      {error && <p role="alert" className="field-error">{error}</p>}
      {!b && !error && <p className="center"><span className="spinner" /></p>}
      {b && <div className="acq-summary" role="status">
        <b className="num">{b.submitted ? progressText(b) : '本次没有新增任务'}</b>
        {batch && skippedText(batch) && <small>{skippedText(batch)}</small>}
        {!!legacy?.missing && <small>{legacy.missing} 首进度已失效，请重新核对曲库</small>}
        {b.pending_scan > 0 && <small>已存到服务器，扫描后才会入库</small>}
        {b.unsynced > 0 && <small>其中 {b.unsynced} 首的歌单或收藏未同步</small>}
      </div>}
      {!!retained.length && <>
        <p className="sheet-note">已保留原任务，未重复提交</p>
        <ul className="acq-list">{retained.map((t) => <TaskRow key={t.id} t={t} onOpen={() => select(t.id)} />)}</ul>
      </>}
    </QueueSheet>
    {detail && <TaskSheet t={detail} onClose={() => select('')} onRetry={retry} />}
  </>;
}
