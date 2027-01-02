import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { api, ApiError, type Coming, type Device, type ListAbout as About, type PlayMode, type Prep, type Queue as Q, type TVCommand, type TVOutput, type TVTrack } from '../api';
import { deviceTitle, length } from '../copy';
import { here, hereName, hereSong, keptLists, useHere, type HereSong } from '../here';
import { coming } from '../playlist';
import type { Kept, Matches } from '../playSession';
import { onDeck, songOf, useLive } from '../live';
import { QUEUE_PAGE, upcoming } from '../listRules';
import { Cover } from './Cover';
import { RemoveQueue } from './RemoveQueue';
import { SaveQueue } from './SaveQueue';
import { Filter } from './Filter';
import { ListAbout } from './ListAbout';
import { icons, playModes } from './Deck';
import { Sheet } from './Sheet';
import { SourceIcon } from './SourceIcon';
import { sourceTooltip } from '../route';

interface Row { key: string; title: string; artist: string; cover?: string; duration_ms?: number; automatic?: boolean; /** 放不了的原因 */ why?: string; source?: string; origin?: string; online?: string; prep?: Prep }

const prepText = { ready: '已备好', asking: '在准备', dead: '放不了' } as const;

/** 歌手那一行：在线歌前面带实际要用的那一份的图标（经 Subsonic 服务器的带角标），后面标出预载情况。 */
function Line({ r, text }: { r: Row; text: string }) {
  const p = r.prep;
  const source = p?.as?.source ?? r.source, origin = p?.as ? p.as.origin : r.origin, key = p?.as?.key ?? r.online;
  if (!source && !p?.state) return <small>{text}</small>;
  const tip = [source && sourceTooltip(source, origin, key), p?.state === 'dead' ? p.why : p?.state && prepText[p.state]].filter(Boolean).join('　');
  return <small className="q-line" title={tip}>{source && <SourceIcon name={source} origin={origin} keyHint={key} />}<span>{text}</span>{p?.state && <i className={`q-prep q-prep-${p.state}`}>{prepText[p.state]}</i>}</small>;
}

/** 在线歌的预载情况：播放列表开着时，前面几首隔几秒问一次服务器；问到的盖过列表自带的。 */
function usePrep(rows: Row[]): Row[] {
  const [got, setGot] = useState<{ asked: Set<string>; p: Record<string, Prep> }>({ asked: new Set(), p: {} });
  const ask = JSON.stringify(rows.filter((r) => r.online).slice(0, 12).map((r) => ({ key: r.online!, title: r.title, artist: r.artist })));
  useEffect(() => {
    const songs = JSON.parse(ask) as { key: string; title: string; artist: string }[];
    if (!songs.length) return;
    let gone = false, timer = 0;
    const tick = async () => {
      try { const p = await api.onlinePrepared(songs); if (!gone) setGot({ asked: new Set(songs.map((x) => x.key)), p }); } catch { /* asked again on the next tick */ }
      if (!gone) timer = window.setTimeout(tick, 4000);
    };
    void tick();
    return () => { gone = true; clearTimeout(timer); };
  }, [ask]);
  return rows.map((r) => (r.online && got.asked.has(r.online) ? { ...r, prep: got.p[r.online] } : r));
}

/** Comes near the end of what is shown: more is asked for. */
function End({ onSeen }: { onSeen: () => void }) {
  const box = useRef<HTMLLIElement>(null);
  const f = useRef(onSeen);
  f.current = onSeen;
  useEffect(() => {
    const o = new IntersectionObserver((e) => { if (e.some((x) => x.isIntersecting)) f.current(); }, { rootMargin: '300px' });
    o.observe(box.current!);
    return () => o.disconnect();
  }, []);
  return <li className="q-end" ref={box}><span className="spinner spinner-tiny" /></li>;
}

function Songs({ rows, busy, onPlay, onRemove, order }: { rows: Row[]; busy: string; onPlay: (r: Row) => void; onRemove: (r: Row) => void; order?: (row: Row) => ReactNode }) {
  return <>{rows.map((r) => (
    <li key={r.key} className={[busy === r.key && 'q-busy', (r.why || r.prep?.state === 'dead') && 'q-dead'].filter(Boolean).join(' ')}>
      <button type="button" className="q-song" disabled={!!busy} onClick={() => onPlay(r)} aria-label={`现在放${r.title}`}><Cover cover={r.cover} title={r.title} artist={r.artist} /><span><b>{r.title}</b><Line r={r} text={[r.artist, length(r.duration_ms), r.automatic && '随机接上', r.why].filter(Boolean).join('　')} /></span></button>
      {order?.(r)}
      <button type="button" className="q-x" disabled={!!busy} onClick={() => onRemove(r)} aria-label={`移出${r.title}`}>{busy === r.key ? <span className="spinner spinner-tiny" /> : <svg viewBox="0 0 16 16" width="13" height="13" aria-hidden="true"><path d="M2 2l12 12M14 2L2 14" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" /></svg>}</button>
    </li>
  ))}</>;
}

/** What is on, what comes, and the way out of either. */
function Frame({ where, list, about, mode, now, onRemoveNow, wishes, songs, total, busy, error, loading, lost, playing, onPlay, onRemove, onMore, onStop, onClose, tools, results, order }: {
  where: string; list: string; about?: About; mode: PlayMode | ''; now: Row | null; onRemoveNow?: () => void; wishes: Row[]; songs: Row[]; total: number; busy: string; error: string | null; loading: boolean; lost?: boolean; playing: boolean;
  onPlay: (r: Row) => void; onRemove: (r: Row) => void; onMore?: () => void; onStop: () => void; onClose: () => void;
  tools?: ReactNode; results?: ReactNode; order?: (row: Row) => ReactNode;
}) {
  const all = usePrep([...(now ? [now] : []), ...wishes, ...songs]);
  if (now) now = all[0];
  wishes = all.slice(now ? 1 : 0, (now ? 1 : 0) + wishes.length);
  songs = all.slice((now ? 1 : 0) + wishes.length);
  return (
    <Sheet title="播放列表" onClose={onClose} className={results ? 'q-search' : ''}>
      <div className="q">
        <p className="q-of"><span>{[where, list].filter(Boolean).join('　')}</span><span className="num">{[mode && playModes[mode].name, total ? `${total} 首` : ''].filter(Boolean).join('　')}</span></p>
        <ListAbout about={about} />
        {tools}
        {error && <p className="field-error" role="alert">{error}</p>}
        {results}
        {!results && now && <ol className="q-now"><li className={busy === 'now' ? 'q-busy' : ''}><span className="q-song"><Cover cover={now.cover} title={now.title} artist={now.artist} />{playing && <em className="eq" aria-hidden="true"><u /><u /><u /></em>}<span><b>{now.title}</b><Line r={now} text={now.artist} /></span></span>
          {onRemoveNow && <button type="button" className="q-x" disabled={!!busy} onClick={onRemoveNow} aria-label={`移出${now.title}，放下一首`}>{busy === 'now' ? <span className="spinner spinner-tiny" /> : <svg viewBox="0 0 16 16" width="13" height="13" aria-hidden="true"><path d="M2 2l12 12M14 2L2 14" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" /></svg>}</button>}</li></ol>}
        {wishes.length > 0 && <><h3>下一首放</h3><ol><Songs rows={wishes} busy={busy} onPlay={onPlay} onRemove={onRemove} /></ol></>}
        {songs.length > 0 && <><h3>接下来</h3><ol className="q-songs"><Songs rows={songs} busy={busy} onPlay={onPlay} onRemove={onRemove} order={order} />{onMore && <End key={songs.length} onSeen={onMore} />}</ol></>}
        {loading && <p className="center"><span className="spinner" /></p>}
        {!loading && !lost && !now && !wishes.length && !songs.length && <p className="q-none">没有在放的歌</p>}
        {!results && !loading && !lost && now && !wishes.length && !songs.length && <p className="q-none">后面没有歌了</p>}
        {(now || songs.length > 0) && <button type="button" className="q-stop" onClick={() => { onStop(); onClose(); }}>{icons.stop}停止播放</button>}
        {(songs.length > 0 || wishes.length > 0) && <p className="q-tip">移出只影响这次播放，不会动歌单和曲库。</p>}
      </div>
    </Sheet>
  );
}

/** 本机的播放列表是在这里点的：说出自哪、按什么顺序放。 */
function hereAbout(list: string, mode: PlayMode): About {
  const how = { order: '顺序播放：放完最后一首就停', shuffle: '随机播放', loop: '顺序循环：放完从头再来', one: '单曲循环' }[mode];
  return { summary: `在${hereName}点的`, points: [list && `出自${list}`, how && `现在是${how}，点播放方式按钮能换`, '只在这台设备上放，不影响音箱和别的设备'].filter(Boolean) as string[] };
}

const keyOf = (s: Coming) => (s.wish ? `w${s.wish}` : `${s.at}/${s.id}`);

export function SpeakerQueue({ device, onStop, onClose }: { device: Device; onStop: () => void; onClose: () => void }) {
  const id = device.device_id;
  const flow = onDeck(useLive().flows, id);
  const song = flow && songOf(flow);
  const [q, setQ] = useState<Q | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [lost, setLost] = useState<string | null>(null); // why the list cannot be read
  const turn = useRef(0), more = useRef(false), seen = useRef(0);
  /** All that was shown, as it is now. */
  const load = useCallback(async () => {
    const t = ++turn.current;
    try {
      let all = await api.queue(id);
      while (all.left && all.songs.length < seen.current) {
        const p = await api.queue(id, all.songs.length);
        if (!p.songs.length) break;
        all = { ...p, songs: [...all.songs, ...p.songs] };
      }
      if (t === turn.current) { setQ(all); setLost(null); seen.current = all.songs.length; }
    } catch (e) { if (t === turn.current) setLost((e as ApiError).message); }
  }, [id]);
  useEffect(() => { load(); }, [load, flow?.id, flow?.player?.phase]);
  useEffect(() => () => { turn.current = -1; }, []);
  const onMore = async () => {
    if (!q?.left || more.current) return;
    more.current = true;
    const t = turn.current;
    try {
      const p = await api.queue(id, q.songs.length);
      if (t === turn.current) setQ((x) => { if (!x) return x; const s = [...x.songs, ...p.songs]; seen.current = s.length; return { ...p, songs: s }; });
    } catch { /* asked again when it is next seen */ } finally { more.current = false; }
  };
  const act = async (key: string, f: () => Promise<void>, gone?: (x: Q) => Q) => {
    setBusy(key);
    setError(null);
    try { await f(); if (gone) setQ((x) => x && gone(x)); } catch (e) {
      setError((e as ApiError).code === 'moved' ? '列表刚刚变了，已经刷新' : (e as ApiError).message);
    }
    await load();
    setBusy('');
  };
  const find = (r: Row) => [...q!.wishes, ...q!.songs].find((s) => keyOf(s) === r.key)!;
  const rows = (l?: Coming[]): Row[] => (l ?? []).map((s) => ({ ...s, key: keyOf(s) }));
  return <Frame where={deviceTitle(device)} list={q?.aside ? '' : q?.list ?? ''} about={q?.about} mode={q?.mode ?? ''} total={q?.total ?? 0} busy={busy} error={error ?? lost} loading={!q && !lost} lost={!!lost && !q} playing={flow?.player?.phase === 'playing'}
    now={song ? { key: 'now', title: song.title ?? '', artist: song.artist ?? '', cover: song.cover } : null} wishes={rows(q?.wishes)} songs={rows(q?.songs)}
    onRemoveNow={() => act('now', () => api.queueRemove(id, null))} onPlay={(r) => { const s = find(r); act(r.key, () => api.queuePlay(id, s)); }}
    onRemove={(r) => { const s = find(r); act(r.key, () => api.queueRemove(id, s), (x) => ({ ...x, wishes: x.wishes.filter((y) => y !== s), songs: x.songs.filter((y) => y !== s) })); }}
    onMore={q?.left ? onMore : undefined} onStop={onStop} onClose={onClose} />;
}

/** Rows of the list of this device drawn at once. */
const STEP = QUEUE_PAGE;

/** 被新列表换下来的，留在服务端，能放回原来的歌和进度。 */
function KeptLists({ kept, onBack }: { kept: Kept[]; onBack: (x: Kept) => void }) {
  return <><h3>原来的列表</h3><ol>{kept.map((x) => (
    <li key={x.id}><button type="button" className="q-song" onClick={() => onBack(x)} aria-label={`放回${x.list || x.title}`}><Cover cover={x.cover} title={x.title} artist={x.artist} /><span><b>{x.list || x.title}</b><small>{x.total > 1 ? `第 ${x.index + 1} 首，共 ${x.total} 首　` : ''}{x.title}</small></span></button><span className="q-back">放回</span></li>
  ))}</ol></>;
}

/** 每个搜索词和列表版本各用一份结果。换词、换歌或关面板时连同正在取的窗口一起取消。 */
function QueueMatches({ query, done }: { query: string; done: (focus: boolean) => void }) {
  const [found, setFound] = useState<Matches & { signal: AbortSignal }>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState('');
  const [n, setN] = useState(STEP);
  useLayoutEffect(() => {
    const request = new AbortController();
    const { signal } = request;
    const timer = setTimeout(() => {
      here.find(query, signal)?.then((r) => {
        if (!signal.aborted) setFound({ ...r, signal });
      }, (e) => { if (!signal.aborted) setError(e.message); });
    }, 180);
    return () => { clearTimeout(timer); request.abort(); };
  }, [query]);

  const play = async (song: HereSong) => {
    if (!found) return;
    setBusy(song.key);
    try {
      if (await here.jumpFound(song, found.version, found.signal)) done(false);
    } catch (e) { if (!found.signal.aborted) setError((e as Error).message); }
    finally { setBusy(''); }
  };
  if (error) return <p className="field-error" role="alert">{error}</p>;
  if (!found) return <p className="center" role="status" aria-label="正在搜索"><span className="spinner" /></p>;
  const { songs, total, nearby } = found;
  if (!songs.length) return <p className="q-none" role="status">{nearby ? '已加载的歌曲里没有找到。' : '没有找到。'}</p>;
  return <>
    <h3 role="status">{nearby ? '已加载的歌曲中找到' : '找到'} {total} 首{total > songs.length && `，显示前 ${songs.length} 首`}</h3>
    <ol className="q-songs" onKeyDown={(e) => {
      if (e.key === 'Escape') { e.preventDefault(); done(true); }
    }}>
      {songs.slice(0, n).map((song) => (
        <li key={song.key} className={song.why ? 'q-dead' : undefined}>
          <button type="button" className="q-song" disabled={!!busy || !!song.why} onClick={() => void play(song)}
            aria-label={[`现在放${song.title}`, song.artist, song.album, `第 ${song.index + 1} 首`, song.why].filter(Boolean).join('，')}>
            <Cover cover={song.cover} title={song.title} artist={song.artist} />
            <span><b>{song.title}</b><Line r={song} text={[song.why, song.artist, song.album].filter(Boolean).join(' · ')} /></span>
            <span className="q-back num">{busy === song.key ? <span className="spinner spinner-tiny" /> : `第 ${song.index + 1} 首`}</span>
          </button>
        </li>
      ))}
      {n < songs.length && <End key={n} onSeen={() => setN((x) => x + STEP)} />}
    </ol>
  </>;
}

export function HereQueue({ onClose }: { onClose: () => void }) {
  const h = useHere();
  const [n, setN] = useState(STEP);
  const [removing, setRemoving] = useState(false);
  const [saving, setSaving] = useState(false);
  const [editing, setEditing] = useState(false);
  const [kept, setKept] = useState<Kept[]>([]);
  const [showKept, setShowKept] = useState(false);
  const [query, setQuery] = useState('');
  const input = useRef<HTMLInputElement>(null);
  const [error, setError] = useState<string | null>(null);
  const on = hereSong(h);
  useEffect(() => { keptLists().then(setKept, () => {}); }, []); // 读不到就不显示，不影响列表
  const pending = h.songs.filter((x, k) => k > h.i && x.round === on?.round);
  const rest = editing ? pending : coming(h);
  const more = rest.length > n || h.more && !editing;
  const back = async (x: Kept) => {
    setError(null);
    try { await here.back(x.id); setKept(await keptLists()); setShowKept(false); setN(STEP); } catch (e) { setError((e as ApiError).message); }
  };
  const list = kept.length > 0 && (showKept || !on);
  const filter = on && h.count > 30 && !editing && !list; // 和曲库歌单一样，短列表不占一行
  const q = filter ? query.trim() : '';
  const done = (focus: boolean) => {
    setQuery('');
    if (focus) input.current?.focus();
    else { setN(STEP); input.current?.closest('.sheet-body')?.scrollTo(0, 0); }
  };
  return <Frame where={hereName} list={h.list} about={on ? hereAbout(h.list, h.mode) : undefined} mode={h.mode} total={h.count} busy="" error={error} loading={false} playing={h.on} now={on} wishes={[]} songs={q ? [] : rest.slice(0, n)}
    results={q && <QueueMatches key={JSON.stringify([q, here.findVersion])} query={q} done={done} />}
    tools={<>
      {filter && <Filter ref={input} q={query} setQ={setQuery} label="搜索歌名、歌手、专辑" maxLength={100} enterKeyHint="search" onKeyDown={(e) => {
        if (e.nativeEvent.isComposing || !query) return;
        if (e.key === 'Escape') { e.preventDefault(); done(true); }
        if (q && (e.key === 'ArrowDown' || e.key === 'Enter')) {
          e.preventDefault();
          e.currentTarget.closest('.q')?.querySelector<HTMLButtonElement>('.q-song:enabled')?.focus();
        }
      }} />}
      {!q && <div className="q-tools">{on && <button type="button" onClick={() => setSaving(true)}>存成歌单</button>}{pending.length > 1 && <button type="button" aria-pressed={editing} onClick={() => setEditing(!editing)}>{editing ? '完成排序' : '调整顺序'}</button>}{on && h.count > 1 && <button type="button" onClick={() => setRemoving(true)}>批量移出</button>}{h.count > 1 && <button type="button" onClick={() => { here.clearUpcoming(); setEditing(false); }}>仅保留当前曲目</button>}{on && kept.length > 0 && <button type="button" aria-pressed={showKept} onClick={() => setShowKept(!showKept)}>原来的列表</button>}</div>}
      {removing && <RemoveQueue onClose={() => setRemoving(false)} />}
      {saving && <SaveQueue initial={h.list} onClose={() => setSaving(false)} />}
      {list && <KeptLists kept={kept} onBack={(x) => void back(x)} />}
    </>}
    order={editing ? (row) => {
      const at = pending.findIndex((item) => item.key === row.key);
      return <span className="q-order"><button type="button" disabled={at <= 0} aria-label={`上移${row.title}`} onClick={() => here.moveUpcoming(row.key, -1)}>↑</button><button type="button" disabled={at >= pending.length - 1} aria-label={`下移${row.title}`} onClick={() => here.moveUpcoming(row.key, 1)}>↓</button></span>;
    } : undefined}
    onRemoveNow={() => on && here.remove(on.key)} onPlay={(r) => here.jump(r.key)} onRemove={(r) => here.remove(r.key)} onMore={more ? () => { setN((x) => x + STEP); if (h.more && rest.length < n + STEP) here.more(); } : undefined} onStop={here.stop} onClose={onClose} />;
}

export function TVQueue({ device, items, need, error, busy, send, onClose }: {
  device: TVOutput; items: Record<number, TVTrack> | undefined; /** asks for the songs from a place on, when they are not all in items */ need?: (at: number) => void; error: string | null; busy: string;
  send: (command: TVCommand, key?: string) => void; onClose: () => void;
}) {
  const [n, setN] = useState(STEP);
  const p = device.playback;
  const row = (at: number): Row | undefined => items?.[at] && { ...items[at], key: String(at) };
  // What comes, up to the first song that is not here yet: that one is asked for.
  const next = upcoming(p.count, p.index, p.mode, n + 1);
  const gap = items ? next.slice(0, n).find((at) => !items[at]) : undefined;
  useEffect(() => { if (gap !== undefined) need?.(gap); }, [gap, need]);
  const songs = next.slice(0, gap === undefined ? n : next.indexOf(gap)).map((at) => row(at)!);
  const now = row(p.index) ?? (p.current.title ? { key: 'now', title: p.current.title, artist: p.current.artist ?? '' } : null);
  return <Frame where={device.name} list="" mode={p.mode} total={p.count} busy={busy} error={error}
    loading={p.count > 0 && !items && !error} lost={!items && !!error} playing={p.phase === 'playing'} now={now} wishes={[]} songs={songs}
    onPlay={(row) => send({ action: 'jump', index: Number(row.key) }, row.key)}
    onRemove={(row) => send({ action: 'remove', index: Number(row.key) }, row.key)}
    onMore={gap !== undefined ? need && (() => need(gap)) : next.length > n ? () => setN((x) => x + STEP) : undefined} onStop={() => send({ action: 'stop' })} onClose={onClose} />;
}
