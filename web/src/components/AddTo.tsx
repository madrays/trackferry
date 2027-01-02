
import { useContext, useEffect, useRef, useState, type FormEvent } from 'react';
import { createPortal } from 'react-dom';
import { api, ApiError, type ListInfo, type PlaylistSource, type SongRef, type WriteTarget } from '../api';
import { playlistReplies, playlistResults, type PlaylistReply } from '../batchSelection';
import { LOCAL_LIST_LIMIT, playlistBatch } from '../playlistBatch';
import { acquireChanged } from './Acquire';
import { href } from '../nav';
import { useSession } from '../session';
import { ListCover } from './ListCover';
import { listsChanged } from './Heart';
import { Sheet } from './Sheet';
import { PlaylistToast, type ToastRow } from './Toast';
import { useServersSaid } from '../servers-said';
import { experienceVersion, localPlayer } from '../experience';

const listIcon = <svg viewBox="0 0 20 20" width="20" height="20" aria-hidden="true"><path d="M2 5h11M2 10h11M2 15h7M15.5 11v7M12 14.5h7" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" /></svg>;
const plusIcon = <svg viewBox="0 0 20 20" width="20" height="20" aria-hidden="true"><path d="M10 3.5v13M3.5 10h13" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" /></svg>;

/** Asks for a name and makes a playlist kept here; the name field opens focused. */
const local = { id: 'local', name: 'TrackFerry 本地', can_create: true };

export function NewList({ onMade, onCancel, sources = [local], initial = 'local', busyText = '正在新建' }: { onMade: (l: ListInfo) => Promise<void> | void; onCancel: () => void; sources?: PlaylistSource[]; initial?: string; busyText?: string }) {
  const [name, setName] = useState('');
  const [source, setSource] = useState(initial);
  const destinations = sources.filter((entry) => entry.can_create);
  const destination = destinations.find((entry) => entry.id === source) ?? local;
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const field = useRef<HTMLInputElement>(null);
  useEffect(() => { field.current?.focus(); }, []);
  const make = async (e: FormEvent) => {
    e.preventDefault();
    if (!name.trim() || busy) return;
    setBusy(true);
    setError(null);
    try {
      const l = await api.createList(name, destination.id);
      listsChanged();
      await onMade(l);
    } catch (x) {
      setError((x as ApiError).message);
      setBusy(false);
    }
  };
  return (
    <form className="new-list" onSubmit={make}>
      <label>歌单名称
        <input ref={field} value={name} maxLength={destination.id === 'feiniu' ? 32 : 40} onChange={(e) => { setName(e.target.value); setError(null); }} placeholder="输入歌单名称" aria-label="新歌单的名字" enterKeyHint="done" autoComplete="off" disabled={busy} />
      </label>
      {destinations.length > 1 ? <div>
        <span className="muted">保存到</span>
        <ListSourcePicker sources={destinations} value={destination.id} onChange={setSource} label="保存到" disabled={busy} />
      </div> : <p className="muted">保存在 {destination.name}。</p>}
      {error && <p className="field-error" role="alert">{error}</p>}
      <div className="new-list-actions">
        <button type="button" className="btn btn-small btn-quiet" disabled={busy} onClick={onCancel}>取消</button>
        <button type="submit" className="btn btn-small btn-primary" disabled={busy || !name.trim() || destination.id === 'feiniu' && [...name.trim()].length > 32}>{busy ? <><span className="spinner spinner-tiny" />{busyText}</> : '创建歌单'}</button>
      </div>
    </form>
  );
}

export function ListSourcePicker({ sources, value, onChange, label = '歌单来源', disabled = false }: { sources: PlaylistSource[]; value: string; onChange: (source: string) => void; label?: string; disabled?: boolean }) {
  if (sources.length < 2) return null;
  return <div className="kind-chips" role="group" aria-label={label}>
    {sources.map((source) => <button key={source.id} type="button" aria-pressed={value === source.id} disabled={disabled} onClick={() => onChange(source.id)}>{source.name}</button>)}
  </div>;
}

/** The playlists, to put one or more songs in: library or online. A new one can be made here. */
export function AddToSheet({ song, songs, title, onClose, onDone, cover }: { song?: SongRef; songs?: SongRef[]; title: string; onClose: () => void; onDone?: () => void; cover?: string }) {
  const say = useContext(PlaylistToast);
  const { canSettings } = useSession();
  const [owner] = useState(experienceVersion);
  const said = useServersSaid();
  const [data, setData] = useState<Awaited<ReturnType<typeof api.playlists>> | null>(null);
  const [source, setSource] = useState('all');
  const [error, setError] = useState('');
  const [making, setMaking] = useState(false);
  const [busy, setBusy] = useState(false);
  const [canRemoteAcquire, setCanRemoteAcquire] = useState(false);
  const [autoScan, setAutoScan] = useState<boolean>();
  const [minimized, setMinimized] = useState(false);
  const batch = songs && songs.length > 0 ? songs : null;
  const online = batch ? batch.some((item) => !item.track_id) : !song?.track_id;
  useEffect(() => {
    let live = true;
    if (!online) {
      api.playlists('all').then((r) => { if (live) setData(r); }, (e: Error) => { if (live) setError(e.message); });
      return () => { live = false; };
    }
    Promise.all([
      localPlayer() ? Promise.resolve(null) : api.acquire().catch(() => null),
      api.playlists('all').catch(() => api.playlists('local')),
    ]).then(([acq, pl]) => {
      if (!live) return;
      const remoteOK = !!(acq?.status?.ready && acq.settings?.auto_playlist);
      setCanRemoteAcquire(remoteOK);
      setAutoScan(typeof acq?.settings?.auto_scan === 'boolean' ? acq.settings.auto_scan : undefined);
      if (remoteOK) {
        setData(pl);
      } else {
        setData({
          ...pl,
          playlists: pl.playlists.filter((p) => p.local),
          sources: (pl.sources ?? [local]).filter((s) => s.id === 'local'),
        });
      }
    }, (e: Error) => { if (live) setError(e.message); });
    return () => { live = false; };
  }, [online]);
  const tooLong = (batch?.length ?? 0) > LOCAL_LIST_LIMIT;
  const run = useRef<ReturnType<typeof playlistBatch> | null>(null);
  const put = async (lists: ListInfo[], previous?: PlaylistReply[], retry?: string) => {
    if (busy || (!batch && !song) || owner !== experienceVersion()) return;
    const ids = retry ? [retry] : lists.map((l) => l.guid);
    if (previous) say({ tone: 'busy', text: '正在重试…' });
    else setBusy(true);
    let targets: PlaylistReply[];
    try {
      if (batch && !online) {
        run.current ??= playlistBatch(ids, batch, api, () => owner === experienceVersion());
        targets = await run.current(retry);
      } else {
        const r = batch ? await api.addTracksToPlaylists(ids, batch) : localPlayer() ? { targets: await Promise.all(ids.map(async (id): Promise<WriteTarget> => {
            const name = lists.find((l) => l.guid === id)?.from ?? '';
            try {
              const response = await api.addToPlaylist(id, song!.track_id ? { track_id: song!.track_id } : { key: song!.key! });
              if (!response.queued && typeof response.changed !== 'boolean') throw new Error('未收到有效的写入结果');
              return { id, name, status: response.queued ? 'queued' : response.changed ? 'changed' : 'unchanged' };
            } catch (err) { return { id, name, status: 'failed', message: (err as Error).message }; }
          })) } : await api.addToPlaylists(ids, song!);
        targets = playlistReplies(ids, r.targets ?? [], previous);
      }
    } catch (e) {
      targets = playlistReplies(ids, [], previous, (e as Error).message);
    }
    if (owner !== experienceVersion()) return;
    if (targets.some((t) => t.status === 'queued' || t.queued)) acquireChanged();
    if (targets.some((t) => t.status === 'changed' || t.added || retry && t.unchanged)) listsChanged();
    const rows = targets.flatMap((t) => {
      const list = lists.find((l) => l.guid === t.id)!;
      const source = list.from || t.name || (list.local ? local.name : '');
      return playlistResults(t, !batch, autoScan).map(({ action, title, detail }): ToastRow => {
        const progress = action === 'progress' && canSettings;
        return {
          title, detail: [list.name, source !== list.name && source, detail].filter(Boolean).join(' · '),
          cover: <ListCover id={list.guid} title={list.name} cover={list.coverId || cover} />,
          tone: action === 'retry' ? 'bad' : action === 'progress' ? 'waiting' : 'ok',
          act: action === 'retry' ? { label: '重试', run: () => void put(lists, targets, list.guid) }
            : { label: progress ? '看进度' : '看歌单', run: () => {
              if (owner === experienceVersion()) location.hash = href(progress ? { page: 'account', id: 'acquire' } : { page: 'library', kind: 'playlist', id: t.id });
            } },
        };
      });
    });
    if (!previous) {
      if (!rows.some((row) => row.tone === 'bad')) onDone?.();
      onClose();
    }
    say({ rows });
  };
  const locations = (data?.sources ?? [local]).filter((s) => !tooLong || s.id !== 'local');
  const selected = data?.playlists.filter((item) => !item.read_only && !(tooLong && item.local) && (source === 'all' || source === (item.local ? 'local' : item.guid.split('~')[0]))) ?? [];
  const groups = new Map<string, ListInfo[]>();
  for (const item of selected) {
    const key = item.name.trim().replace(/\s+/g, ' ').toLowerCase();
    const group = groups.get(key);
    if (group) group.push(item);
    else groups.set(key, [item]);
  }
  const close = () => {
    if (busy && batch) setMinimized(true);
    else if (!busy) onClose();
  };
  if (minimized && batch) return createPortal(
    <button type="button" className="play-state batch-progress" onClick={() => setMinimized(false)}>
      <span role="status">正在加入 {batch.length} 首 · 查看进度</span>
    </button>, document.body,
  );
  const sheetTitle = batch ? `把${title}加入` : `把《${title}》加入`;
  return (
    <Sheet title={sheetTitle} onClose={close} footer={busy && batch && (
      <footer className="batch-busy" role="status">
        <span className="spinner spinner-tiny" aria-hidden="true" />
        <span>正在加入 {batch.length.toLocaleString('zh-CN')} 首…</span>
        <button className="btn btn-small btn-quiet" type="button" onClick={close}>收起</button>
      </footer>
    )}>
      {error && <p className="field-error" role="alert">{error}</p>}
      {tooLong && <p className="sheet-note">本地歌单最多 {LOCAL_LIST_LIMIT} 首，整批可加到曲库服务器。</p>}
      {online && <p className="sheet-note">{!canRemoteAcquire ? '在线歌曲可加入 TrackFerry 本地歌单。' : autoScan === false
        ? '自动扫描已关闭。需要转存的歌只保存文件，曲库扫到后请手动加入歌单。'
        : `选曲库服务器的歌单时，先经${said}转存，等目标曲库扫到后再加入。`}</p>}
      {(!online || canRemoteAcquire) && locations.length > 1 && !making && <ListSourcePicker sources={[{ id: 'all', name: '全部歌单' }, ...locations]} value={source} onChange={setSource} disabled={busy} />}
      {(data?.unavailable?.length ?? 0) > 0 && <p className="sheet-note">{data!.unavailable!.map((entry) => entry.name).join('、')}的歌单暂时读不到。</p>}
      {!data && !error && <p className="center"><span className="spinner" /></p>}
      {making ? <NewList busyText="正在新建并加入" sources={online && !canRemoteAcquire ? [local] : locations} initial={source === 'all' ? tooLong ? locations.find((s) => s.can_create)?.id : 'local' : source} onCancel={() => setMaking(false)} onMade={(l) => put([l])} /> : data && <div className="picks">
        {(!tooLong || locations.some((s) => s.can_create)) && <button type="button" className="pick-new" disabled={busy} onClick={() => setMaking(true)}><i>{plusIcon}</i><span><b>{(online && !canRemoteAcquire) || !tooLong && locations.length < 2 ? '新建本地歌单' : '新建歌单'}</b><small>{batch ? `建好就把这 ${batch.length} 首放进去` : '建好就把这首放进去'}</small></span></button>}
        {[...groups.values()].flatMap((items) => {
          // 每张歌单单独一行，点哪张进哪张；几个曲库里有完全同名的，再多给一行「全都加」，要用户明确选。
          const rows = items.map((item) => <button key={item.guid} type="button" disabled={busy} onClick={() => put([item])}>
            <i>{listIcon}</i><span><b>{item.name}</b><small>{`${locations.length > 1 ? `${item.from || local.name} · ` : ''}${item.trackCount} 首`}</small></span>
          </button>);
          if (items.length > 1) rows.push(<button key={`all:${items[0].guid}`} type="button" className="pick-all" disabled={busy} onClick={() => put(items)}>
            <i>{listIcon}</i><span><b>{items[0].name}（全部 {items.length} 张）</b><small>{items.map((item) => item.from || local.name).join('、')}都加一份</small></span>
          </button>);
          return rows;
        })}
        {groups.size === 0 && source !== 'all' && source !== 'local' && <p className="sheet-note">这个曲库还没有歌单。</p>}
      </div>}
    </Sheet>
  );
}

/** Puts a song into a playlist. */
export function AddTo({ song, title, cover }: { song: SongRef; title: string; cover?: string }) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <button type="button" className="heart" onClick={() => setOpen(true)} aria-haspopup="dialog" aria-label={`把${title}加入歌单`} title="加入歌单">
        <svg viewBox="0 0 20 20" width="19" height="19" aria-hidden="true"><path d="M2 4.5h13M2 10h9M2 15.5h7M15.5 10.5v8M11.5 14.5h8" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" /></svg>
      </button>
      {open && <AddToSheet song={song} title={title} onClose={() => setOpen(false)} cover={cover} />}
    </>
  );
}
