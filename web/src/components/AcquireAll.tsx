import { useEffect, useId, useState } from 'react';
import { api, type AcquireOverview, type AcquireTask, type ListEntry } from '../api';
import { experienceVersion } from '../experience';
import { BatchSheet, acquireChanged, openAcquireSettings, useAcquire } from './Acquire';
import { planAcquire, progressText, skippedText, submitLegacy, type Candidate } from './acquireBatch';
import { Sheet } from './Sheet';
import { Segments } from './Segments';
import { useToast } from './Toast';

interface ListProps {
  id: string;
  name: string;
  entries: ListEntry[];
  filtered?: ListEntry[];
}

export function AcquireAll(props: ListProps) {
  const { overview } = useAcquire();
  return overview && <AcquireAction {...props} overview={overview} />;
}

function OwnedMore() {
  const [open, setOpen] = useState(false);
  const id = useId();
  return <span className="acq-owned">
    <button type="button" className="btn btn-quiet btn-small" aria-haspopup="menu" aria-expanded={open} aria-controls={id}
      onClick={() => setOpen(!open)} onBlur={() => setOpen(false)} onKeyDown={(e) => { if (e.key === 'Escape') setOpen(false); }}>
      更多
    </button>
    <span id={id} role="menu" aria-label="更多" hidden={!open}>
      <button type="button" role="menuitem" disabled>
        <svg viewBox="0 0 16 16" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="m3 8 3.4 3.5L13 4.5" /></svg>
        已全部在曲库
      </button>
    </span>
  </span>;
}

type Props = { overview: AcquireOverview } & (ListProps | { name: string; entries: Candidate[]; missing?: boolean });

export function AcquireAction(props: Props) {
  const { overview, entries, name } = props;
  const id = 'id' in props ? props.id : '';
  const filtered = 'filtered' in props ? props.filtered : undefined;
  const missing = 'missing' in props && props.missing;
  const [open, setOpen] = useState(false);
  const [all, setAll] = useState(false);
  const [busy, setBusy] = useState('');
  const [watch, setWatch] = useState('');
  const [target, setTarget] = useState<string | AcquireTask[]>();
  const [toast, say] = useToast();
  const owned = !!id && entries.length > 0 && entries.every((e) => e.state === 'library');
  const source = filtered && !all ? filtered : entries;
  const plan = planAcquire(source, overview.tasks);
  const count = plan.songs.length;
  const label = `转存到曲库（${count} 首）`;
  const ready = overview.status.ready;
  const current = overview.batches?.find((b) => b.batch_id === watch);
  useEffect(() => {
    if (!current?.finished) return;
    setWatch('');
    if (target !== current.batch_id) say({ tone: current.failed || current.unsynced ? 'bad' : 'ok',
      text: progressText(current), act: { label: '看进度', run: () => setTarget(current.batch_id) } });
  }, [current, say, target]);

  const start = async () => {
    if (busy || !count) return;
    setOpen(false);
    setBusy('提交中…');
    const owner = experienceVersion();
    try {
      if (overview.batch_supported) {
        const b = await api.submitAcquireBatch(missing ? { missing: true } : id && (!filtered || all)
          ? { playlist_id: id } : { songs: plan.songs });
        if (owner !== experienceVersion()) return;
        setWatch(b.submitted ? b.batch_id : '');
        say({ tone: 'ok', text: b.submitted ? `已提交 ${b.submitted} 首 ·` : skippedText(b) || '本次没有新增任务',
          act: { label: '看进度', run: () => setTarget(b.batch_id) } });
      } else {
        let sent = 0;
        const { tasks, error } = await submitLegacy(plan.songs, async (chunk) => {
          if (owner !== experienceVersion()) throw new Error('登录状态已变化');
          setBusy(`请勿离开 · ${sent} / ${count}`);
          const r = await api.enqueueAcquire(chunk);
          sent += r.tasks.length;
          return r.tasks;
        });
        if (owner !== experienceVersion()) return;
        say({ tone: error ? 'bad' : 'ok', text: error || `已确认 ${tasks.length} 首 ·`,
          act: tasks.length ? { label: '看进度', run: () => setTarget(tasks) } : undefined });
      }
    } catch (e) {
      if (owner === experienceVersion()) say({ tone: 'bad', text: (e as Error).message });
    } finally {
      setBusy('');
      acquireChanged();
    }
  };
  const scope = id.startsWith('chart:') ? '全榜' : id.startsWith('artist:') ? '全部歌曲' : id.startsWith('album:') ? '整张专辑' : '整张歌单';
  const upgrade = !overview.batch_supported && overview.settings?.duplicate_policy === 'upgrade' && overview.settings.prefer_quality === 'lossless';
  const summary = !count ? (source.length && source.length === plan.existing ? '已全部在曲库' : skippedText(plan) || '没有可提交的歌曲')
    : !ready ? overview.status.error || '请先设置转存位置和音乐服务器'
    : upgrade ? `${count} 首存进家庭曲库，可能升级无损` : `${count} 首将存进家庭曲库，全家都能听`;
  const show = () => { setAll(false); setOpen(true); };
  return <>
    {owned ? <OwnedMore /> : id ? <button type="button" className="btn btn-quiet btn-small" aria-haspopup="dialog" onClick={show} disabled={!!busy}>{busy || '更多'}</button>
      : (count > 0 || busy) ? <button type="button" className="btn btn-primary btn-small" aria-haspopup="dialog" disabled={!!busy} onClick={show}>{busy || (ready ? label : '设置转存')}</button>
      : entries.length > 0 && <small className="muted">{skippedText(plan)}</small>}
    {open && !owned && <Sheet title={name} className="acq-sheet" onClose={() => setOpen(false)}
      footer={count > 0 && <div className="acq-sheet-foot">
        <button type="button" className="btn btn-primary" onClick={ready ? start : () => { setOpen(false); openAcquireSettings(); }}>{ready ? label : '设置转存'}</button>
      </div>}>
      {filtered && <Segments label="转存范围" value={all ? 'all' : 'filtered'} items={[
        { label: `筛选结果 · ${filtered.length}`, value: 'filtered' }, { label: `${scope} · ${entries.length}`, value: 'all' },
      ]} onChange={(value) => setAll(value === 'all')} />}
      <p className="acq-confirm">{summary}</p>
      {plan.retained > 0 && <button type="button" className="link" onClick={openAcquireSettings}>查看原任务</button>}
    </Sheet>}
    {target && <BatchSheet target={target} onClose={() => setTarget(undefined)} />}
    {toast}
  </>;
}
