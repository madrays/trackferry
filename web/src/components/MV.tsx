import { useCallback, useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore, type CSSProperties, type ReactNode } from 'react';
import { createPortal } from 'react-dom';
import { api, ApiError, type Device, type MVFolders, type MVItem } from '../api';
import { deviceTitle, length, singer } from '../copy';
import { connected, HERE } from '../ear';
import { here, hereNow, hereSong, useHere, useSleepUntil } from '../here';
import { onDeck, songOf, useLive, type Flow } from '../live';
import { choose, leave, sharpness, verdict, watchMVScan, whyNot, type Can, type Far, type Leave } from '../mv';
import { useTarget } from '../outputs';
import { useSession } from '../session';
import { coverURL } from '../stage/art';
import { activeTV, commandTV, tvID } from '../tv';
import { Cover } from './Cover';
import { icons } from './Deck';
import { lockScroll, Sheet } from './Sheet';
import { useToast } from './Toast';
import './mv.css';

export interface MVSong { id: number; title: string; artist: string; album?: string; cover?: string }

const draw = (d: string, size = 22) => <svg viewBox="0 0 24 24" width={size} height={size} fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d={d} /></svg>;
const film = 'M4 6.5h16v11H4zM10.4 9.6v4.8l4-2.4z';
const swapSign = 'M4 8h13M14 5l3 3-3 3M20 16H7M10 13l-3 3 3 3';

// ---- 哪些歌有 MV

const subs = new Set<() => void>();
const changed = () => subs.forEach((f) => f());
const watch = (f: () => void) => { subs.add(f); return () => { subs.delete(f); }; };
let owned: ReadonlySet<number> = new Set();
let rev = '';
let anyVideo = false; // 扫到过视频，管理员才看得到「指定 MV」
let isAdmin = false;
let listAsk = 0;
const infos = new Map<number, MVItem[]>();

type FolderListener = (res: MVFolders | null, error?: string) => void;
const folderSubs = new Set<FolderListener>();
const folderWatch = watchMVScan({
  fetch: () => api.mvFolders(),
  onData: (res) => folderSubs.forEach((f) => f(res)),
  onRefresh: () => { void refreshMVs(isAdmin); },
  onError: (e) => folderSubs.forEach((f) => f(null, e.message)),
});

/** 设置页打开或保存 MV 文件夹后交给这里跟踪扫描，扫完或移除后及时刷新全页 MV 清单。 */
export function trackMVFolders(res: MVFolders, opts?: { saved?: boolean }) {
  folderWatch.feed(res, opts);
}
export function onMVFolders(f: FolderListener) {
  folderSubs.add(f);
  return () => { folderSubs.delete(f); };
}

async function refreshMVs(admin: boolean) {
  isAdmin = admin;
  const ask = ++listAsk;
  try {
    const r = await api.mvList();
    const any = r.tracks.length > 0 || admin && r.rev !== '0' && (await api.mvPool('')).total > 0; // "0" 是一个视频都没有
    if (ask !== listAsk || r.rev === rev && any === anyVideo) return;
    if (r.rev !== rev) { owned = new Set(r.tracks); infos.clear(); }
    rev = r.rev;
    anyVideo = any;
    changed();
  } catch { /* 旧服务端没有这个接口，或暂时连不上：保持原样 */ }
}
function forgetMVs() {
  folderWatch.stop();
  listAsk++;
  owned = new Set();
  rev = '';
  anyVideo = false;
  infos.clear();
  changed();
}
const useHasMV = (track?: number) => useSyncExternalStore(watch, () => !!track && owned.has(track));
const useAnyVideo = () => useSyncExternalStore(watch, () => anyVideo);

/** 手指或鼠标刚碰到就先问一声，点下去时多半已经知道放不放得了。 */
function peek(track: number) {
  if (!infos.has(track)) void api.mvOf(track).then((r) => { infos.set(track, r.items); }, () => {});
}

// ---- 正在看的和正在改配的

interface Showing {
  song: MVSong;
  video: HTMLVideoElement;
  /** 点的那个按钮，关掉后焦点回到它 */
  opener: HTMLElement | null;
  /** opening：等画面；hushing：等音箱停；held：音箱没停下来；blocked：放不了；failed：中途断了 */
  phase: 'opening' | 'hushing' | 'held' | 'on' | 'blocked' | 'failed';
  why: string;
  items: MVItem[];
  item: MVItem | null;
  leave: Leave | null;
  closing: boolean;
}
let show: Showing | null = null;
let leaving: Leave | null = null; // 上一次关掉的，那边可能还没接着放
let picking: MVSong | null = null;
let farOf: (track: number) => Far | null = () => null;
let tell: (text: string) => void = () => {};
const patch = (of: Showing, x: Partial<Showing>) => { if (show?.video !== of.video) return false; show = { ...show, ...x }; changed(); return true; };
const now = (of: Showing) => show?.video === of.video && !show.closing ? show : null;

const canOf = (v: HTMLVideoElement): Can => (type) => v.canPlayType(type);
const streamOf = (track: number, id?: number) => `/api/mv/${track}/stream${id ? `?v=${id}` : ''}`;
const player = {
  song: () => { const h = hereNow(), s = hereSong(h); return s && { key: s.key, track: s.track_id, on: h.on, count: h.count }; },
  toggle: () => here.toggle(),
  next: () => here.next(),
};

function openPicker(song: MVSong | null) { picking = song; changed(); }

/** 在点击当中直接给地址并开始放，不等接口：iPhone 只认这一下，晚了就不许出声。 */
function openMV(song: MVSong) {
  if (show) return;
  const video = document.createElement('video');
  video.setAttribute('playsinline', '');
  video.preload = 'auto';
  const items = infos.get(song.id) ?? [], item = choose(items, canOf(video));
  const base: Showing = { song, video, items, item, opener: document.activeElement as HTMLElement | null, phase: 'opening', why: '', leave: null, closing: false };
  if (items.length && !item) {
    show = { ...base, phase: 'blocked', why: whyNot(items[0], canOf(video)) };
    changed();
    return;
  }
  show = base;
  run(show, item);
}

let turn = 0; // 第几次开始放；换了一个或重试以后，前一次迟到的回复不算
/** 放起来，再核对是不是该放这一个。已经知道是哪个时直接放它。 */
function run(of: Showing, item: MVItem | null, at = 0) {
  const nth = ++turn, current = () => nth === turn ? now(of) : null;
  const { video, song } = of;
  if (!show!.leave || show!.leave.over) {
    const look = () => farOf(song.id), carry = leaving?.recall() ?? null;
    leaving = null;
    show = { ...show!, leave: leave(song.id, player, look(), (text) => tell(text), look, carry) };
  }
  const lv = show!.leave!, may = () => lv.wants && !lv.over; // 睡眠定时到了，或又按了暂停，就不再响
  lv.want(true);
  const load = (id?: number) => {
    video.src = streamOf(song.id, id);
    if (at) video.addEventListener('loadedmetadata', () => { if (nth === turn) video.currentTime = at; }, { once: true });
    if (may()) video.play().catch(() => {}); // 被拦下时画面停着，按钮就是「播放」
    if (lv.far) video.pause();
  };
  load(item?.id);
  patch(of, { phase: 'opening', why: '', item });
  void (async () => {
    let items = current()?.items ?? [];
    if (!item) {
      const missed = (why: string) => { fail(of, why); lv.back(); leaving = lv; }; // 还没放出来，歌接着放
      try { items = (await api.mvOf(song.id)).items; } catch (e) { if (current()) missed((e as ApiError).message); return; }
      if (!current()) return;
      infos.set(song.id, items);
      if (!items.length) { missed('这首歌的 MV 已经不在了。'); return; }
      item = choose(items, canOf(video));
      if (!item) { patch(of, { items }); block(of, whyNot(items[0], canOf(video))); return; }
      if (item.id !== items[0].id) load(item.id);
      patch(of, { items, item });
    }
    if (lv.far) {
      patch(of, { phase: 'hushing' });
      try { await lv.hush(); } catch (e) {
        if (current()) patch(of, { phase: 'held', why: `${lv.far.name}没有停下来：${(e as Error).message.replace(/。$/, '')}。两边一起响会很乱，所以 MV 先不放。` });
        return;
      }
      if (!current()) return;
      if (!document.hidden && may()) video.play().catch(() => {});
    }
    patch(of, { phase: 'on' });
    if (video.error) void broken(of);
  })();
}

/** 放开这个视频，不再下载。 */
function unload(video: HTMLVideoElement) {
  video.pause();
  video.removeAttribute('src');
  video.load();
}
/** 放不了：说清原因，歌接着放。 */
function block(of: Showing, why: string) {
  turn++;
  unload(of.video);
  const s = now(of);
  s?.leave?.back();
  leaving = s?.leave ?? leaving;
  patch(of, { phase: 'blocked', why });
}
function fail(of: Showing, why: string) {
  if (!now(of)) return;
  of.video.pause();
  patch(of, { phase: 'failed', why });
}
async function broken(of: Showing) {
  const s = now(of), code = of.video.error?.code, nth = turn;
  if (!s || !code || s.phase !== 'on') return;
  let status = 0;
  try { status = (await fetch(streamOf(s.song.id, s.item?.id), { method: 'HEAD', credentials: 'same-origin' })).status; } catch { /* 连不上 */ }
  if (!now(of) || nth !== turn || of.video.error?.code !== code) return;
  if (status === 401) { void api.mvOf(s.song.id).catch(() => {}); return; } // 登录没了，走统一的登录页
  if (status === 404) { infos.delete(s.song.id); fail(of, '这个 MV 的文件不在了，可能被移走或删除。'); return; }
  if (!status || status >= 500) { fail(of, '连不上 TrackFerry，MV 停在这里了。'); return; }
  if (code === MediaError.MEDIA_ERR_NETWORK) { fail(of, 'MV 放到一半断开了。'); return; }
  block(of, s.item ? whyNot(s.item, canOf(of.video)) : '这个浏览器放不了这个 MV。');
}
function retry() {
  if (!show) return;
  const s = show, at = s.video.currentTime || 0;
  infos.delete(s.song.id);
  run(s, s.phase === 'held' ? s.item : null, at);
}
/** 换成另一个视频，从头放。 */
function play(item: MVItem, items = show?.items) {
  if (!show) return;
  show = { ...show, items: items ?? [] };
  run(show, item);
}

/** end：看完了；away：声音让给了别处；其余是中途关掉。 */
function close(how: 'back' | 'end' | 'away' = 'back') {
  if (!show || show.closing) return;
  const { video, leave: lv } = show;
  video.pause();
  if (how === 'end') lv?.done(); else if (how === 'away') lv?.drop(); else lv?.back();
  leaving = lv ?? leaving;
  show = { ...show, closing: true };
  changed();
}
function gone() {
  if (!show) return;
  const { video } = show;
  show = null;
  unload(video);
  changed();
}

// ---- 入口

/** 有 MV 的歌才有的小标；没有就什么都不画。 */
export function MVTag({ song, className = '' }: { song: MVSong; className?: string }) {
  if (!useHasMV(song.id)) return null;
  const ask = () => peek(song.id);
  return <button type="button" className={`mv-tag ${className}`.trim()} data-mv={song.id} aria-label={`看《${song.title}》的 MV`} title="看 MV"
    onPointerEnter={ask} onPointerDown={ask} onFocus={ask} onClick={(e) => { e.stopPropagation(); openMV(song); }}>
    <span>MV</span><svg viewBox="0 0 6 8" width="6" height="8" aria-hidden="true"><path d="M.5.6v6.8L5.6 4z" fill="currentColor" /></svg>
  </button>;
}

/** 歌曲菜单里的几行：看 MV；管理员还能改配。 */
export function MVMenu({ song, close: shut }: { song: MVSong; close: () => void }) {
  const has = useHasMV(song.id), any = useAnyVideo(), { canSettings } = useSession();
  useEffect(() => { if (has) peek(song.id); }, [has, song.id]);
  return <>
    {has && <button type="button" onClick={() => { shut(); openMV(song); }}><i>{draw(film)}</i><span><b>看 MV</b></span></button>}
    {canSettings && any && <button type="button" onClick={() => { shut(); openPicker(song); }}><i>{draw(swapSign)}</i><span><b>{has ? '更换 MV' : '指定 MV'}</b></span></button>}
  </>;
}

const facts = (v: MVItem) => [sharpness(v.width, v.height), v.container.toUpperCase(), length(v.duration_ms)].filter(Boolean).join(' · ');

/** 管理员给一首歌指定、取消或恢复自动配上的 MV。 */
function Picker({ song, onDone }: { song: MVSong; onDone: (items?: MVItem[], text?: string) => void }) {
  const [q, setQ] = useState(song.title);
  const [found, setFound] = useState<{ items: MVItem[]; total: number } | null>(null);
  const [mine, setMine] = useState<MVItem[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const probe = useRef<HTMLVideoElement>(undefined);
  const can = canOf(probe.current ??= document.createElement('video'));
  useEffect(() => { api.mvOf(song.id).then((r) => setMine(r.items), (e: Error) => setError(e.message)); }, [song.id]);
  useEffect(() => {
    const job = new AbortController();
    const t = setTimeout(() => api.mvPool(q.trim(), job.signal).then((r) => { setFound(r); setError(''); }, (e: Error) => { if (!job.signal.aborted) setError(e.message); }), found ? 220 : 0);
    return () => { clearTimeout(t); job.abort(); };
  }, [q]); // eslint-disable-line react-hooks/exhaustive-deps
  const save = async (video: number | null, text: string) => {
    setBusy(true);
    setError('');
    try { onDone((await api.setMV(song.id, video)).items, text); } catch (e) { setError((e as Error).message); setBusy(false); }
  };
  const on = new Set(mine?.map((v) => v.id));
  const row = (v: MVItem) => {
    const bad = verdict(v, can).fit === 'no';
    return <button key={v.id} type="button" disabled={busy} aria-pressed={on.has(v.id)} onClick={() => void save(v.id, `《${song.title}》的 MV 换成了「${v.name}」`)}>
      <i>{draw(film)}</i><span><b title={v.name}>{v.name}</b><small>{[facts(v), bad && '这个浏览器放不了'].filter(Boolean).join(' · ')}</small></span>
    </button>;
  };
  const others = found?.items.filter((v) => !on.has(v.id)) ?? [];
  return <Sheet title={`《${song.title}》的 MV`} className="sheet-wide mv-pick" onClose={() => { if (!busy) onDone(); }}
    footer={mine && <footer className="mv-pick-foot">
      {mine.length > 0 && <button type="button" className="btn btn-quiet" disabled={busy} onClick={() => void save(0, `《${song.title}》不再显示 MV`)}>不要 MV</button>}
      {!mine.some((v) => v.auto) && <button type="button" className="btn btn-quiet" disabled={busy} onClick={() => void save(null, `《${song.title}》恢复自动配 MV`)}>恢复自动</button>}
    </footer>}>
    {mine && mine.length > 0 && <><h3>{mine[0].auto ? '现在用的，自动配上' : '现在用的，手动指定'}</h3><div className="picks">{mine.map(row)}</div></>}
    <h3>换成别的视频</h3>
    <input className="mv-find" type="search" value={q} onChange={(e) => setQ(e.target.value)} placeholder="按文件名找" aria-label="按文件名找视频" maxLength={100} autoComplete="off" enterKeyHint="search" />
    {error && <p className="field-error" role="alert">{error}</p>}
    {!found && !error && <p className="center"><span className="spinner" /></p>}
    {others.length > 0 && <div className="picks">{others.map(row)}</div>}
    {found && !others.length && <p className="mv-pick-none">{found.total === 0 ? '还没有扫到视频。' : q.trim() ? `没有别的文件名带“${q.trim()}”的视频，换个词试试。` : '没有别的视频了。'}</p>}
    {found && others.length >= 50 && <p className="mv-pick-none">只列出前 50 个，多打几个字能更快找到。</p>}
  </Sheet>;
}

// ---- 播放页

const calm = () => matchMedia('(prefers-reduced-motion: reduce)').matches;
const side = matchMedia('(orientation: landscape) and (max-height: 560px)');
const useSide = () => useSyncExternalStore((f) => { side.addEventListener('change', f); return () => side.removeEventListener('change', f); }, () => side.matches);
/** 封面从哪里飞出来，也飞回哪里；看不见了就不飞。 */
function sourceOf(track: number): DOMRect | null {
  const tag = document.querySelector(`[data-mv="${track}"]`);
  const el = tag?.closest('.scene')?.querySelector('.raft') ?? tag?.closest('li')?.querySelector('.cover');
  const b = el?.getBoundingClientRect();
  return b && b.width > 0 && b.bottom > 0 && b.top < innerHeight ? b : null;
}
type OldVideo = HTMLVideoElement & { webkitEnterFullscreen?: () => void; webkitSupportsPresentationMode?: (m: string) => boolean; webkitSetPresentationMode?: (m: string) => void; webkitPresentationMode?: string };
type OldBox = HTMLElement & { webkitRequestFullscreen?: () => void };
type OldDocument = Document & { webkitFullscreenElement?: Element; webkitExitFullscreen?: () => void };
const filling = () => !!(document.fullscreenElement ?? (document as OldDocument).webkitFullscreenElement);
const unfill = () => { if (document.exitFullscreen) void document.exitFullscreen().catch(() => {}); else (document as OldDocument).webkitExitFullscreen?.(); };
const floating = (v: OldVideo) => document.pictureInPictureElement === v || v.webkitPresentationMode === 'picture-in-picture';

const setKey = (a: MediaSessionAction, f: MediaSessionActionHandler | null) => { try { navigator.mediaSession?.setActionHandler(a, f); } catch { /* 这个浏览器没有 */ } };
/** 播放、暂停键归歌。MV 还开着时也记下按的是哪个，关掉后照着办；还没开始放的 MV 跟着停。 */
function songKeys() {
  setKey('play', () => { show?.leave?.want(true); if (!hereNow().on) here.toggle(); });
  setKey('pause', () => { show?.leave?.want(false); show?.video.pause(); if (hereNow().on) here.toggle(); });
}
/** 耳机和键盘上的播放键、锁屏信息，MV 真能放的时候归 MV，其余都还给歌。 */
function useKeys(song: MVSong, video: HTMLVideoElement, playing: boolean, mine: boolean) {
  useEffect(songKeys, []);
  useEffect(() => {
    const ms = navigator.mediaSession;
    if (!ms || !mine) return;
    const set = setKey;
    const was = ms.metadata, art = coverURL(song.cover, 600);
    const meta = ms.metadata = new MediaMetadata({ title: song.title, artist: singer(song.artist), album: 'MV', artwork: art ? [{ src: new URL(art, location.href).href, sizes: '600x600' }] : [] });
    set('play', () => { show?.leave?.want(true); void video.play().catch(() => {}); });
    set('pause', () => { show?.leave?.want(false); video.pause(); });
    set('seekto', (d) => { if (d.seekTime !== undefined) video.currentTime = d.seekTime; });
    set('previoustrack', () => { video.currentTime = 0; });
    set('nexttrack', () => { // 关掉 MV，放下一首
      const p = player.song();
      if (show?.leave?.far) { show.leave.want(true); close('end'); return; }
      close('away');
      if (p && (p.track !== song.id || p.count > 1)) here.next();
    });
    set('stop', () => close());
    return () => {
      if (ms.metadata === meta) ms.metadata = was;
      songKeys();
      set('seekto', (d) => { if (d.seekTime !== undefined) here.seek(d.seekTime * 1000); });
      set('previoustrack', here.previous);
      set('nexttrack', here.next);
      set('stop', here.stop);
      ms.playbackState = hereNow().on ? 'playing' : hereSong(hereNow()) ? 'paused' : 'none';
    };
  }, [song, video, mine]);
  useEffect(() => { if (mine && navigator.mediaSession) navigator.mediaSession.playbackState = playing ? 'playing' : 'paused'; }, [playing, mine]);
}

function Screen({ s }: { s: Showing }) {
  const { video, song, phase, item, closing } = s;
  const { canSettings } = useSession();
  const h = useHere();
  const box = useRef<HTMLDialogElement>(null), root = useRef<HTMLDivElement>(null), slot = useRef<HTMLDivElement>(null), cover = useRef<HTMLDivElement>(null), main = useRef<HTMLButtonElement>(null), first = useRef<HTMLButtonElement>(null);
  const [t, setT] = useState({ at: 0, total: 0, loaded: 0 });
  const [playing, setPlaying] = useState(false);
  const [waiting, setWaiting] = useState(false);
  const [seen, setSeen] = useState(false); // 已经有画面了
  const [landed, setLanded] = useState(calm); // 封面飞到位了
  const [ratio, setRatio] = useState(0);
  const [aim, setAim] = useState<number | null>(null);
  const [idle, setIdle] = useState(false);
  const [full, setFull] = useState(false);
  const [more, setMore] = useState(false);
  const wide = useSide() || full;
  const held = useRef(false), touch = useRef(false), out = useRef(0);
  const on = phase === 'on' || phase === 'opening' || phase === 'hushing';
  const total = t.total || (item?.duration_ms ?? 0) / 1000;

  useLayoutEffect(() => {
    const d = box.current!;
    slot.current!.append(video);
    d.showModal();
    const unlock = lockScroll();
    return () => {
      unlock();
      d.close(); // 先关掉，底下的页面才接得住焦点
      const { opener } = s;
      (opener && opener !== document.body && opener.isConnected ? opener : document.querySelector<HTMLElement>(`[data-mv="${song.id}"]`))?.focus({ preventScroll: true });
    };
  }, [video]); // eslint-disable-line react-hooks/exhaustive-deps
  // 焦点在主按钮上：能放时是播放键，放不了时是「重试」或「回到歌曲」。
  useLayoutEffect(() => { (on ? main : first).current?.focus({ preventScroll: true, ...(on && { focusVisible: false }) }); }, [on]);

  // 从封面的位置展开，关掉时收回去。
  useLayoutEffect(() => {
    if (calm()) return;
    const c = cover.current!, from = sourceOf(song.id), to = c.getBoundingClientRect();
    const fly = from
      ? c.animate([{ transform: `translate(${from.left + from.width / 2 - to.left - to.width / 2}px, ${from.top + from.height / 2 - to.top - to.height / 2}px) scale(${from.width / to.width})` }, { transform: 'none' }], { duration: 520, easing: 'cubic-bezier(.16, 1, .3, 1)' })
      : c.animate([{ transform: 'scale(.92)', opacity: 0 }, { transform: 'none', opacity: 1 }], { duration: 360, easing: 'cubic-bezier(.16, 1, .3, 1)' });
    const done = () => setLanded(true);
    fly.finished.then(done, done);
    return () => fly.cancel();
  }, [song.id]);
  useLayoutEffect(() => {
    if (!closing) return;
    if (filling()) unfill();
    if (calm()) { gone(); return; }
    const c = cover.current!, to = full ? null : sourceOf(song.id), from = c.getBoundingClientRect();
    if (to) c.animate([{ transform: 'none' }, { transform: `translate(${to.left + to.width / 2 - from.left - from.width / 2}px, ${to.top + to.height / 2 - from.top - from.height / 2}px) scale(${to.width / from.width})` }], { duration: 380, easing: 'cubic-bezier(.3, 0, .1, 1)', fill: 'forwards' });
    const timer = setTimeout(gone, to ? 380 : 240);
    return () => clearTimeout(timer);
  }, [closing]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    const tick = () => {
      const b = video.buffered;
      let loaded = 0;
      for (let i = 0; i < b.length; i++) if (b.start(i) <= video.currentTime + .5) loaded = Math.max(loaded, b.end(i));
      setT({ at: video.currentTime, total: Number.isFinite(video.duration) ? video.duration : 0, loaded });
    };
    const size = () => { tick(); if (video.videoWidth) setRatio(video.videoWidth / video.videoHeight); };
    const state = () => setPlaying(!video.paused && !video.ended);
    const drawn = () => { setSeen(true); setWaiting(false); state(); };
    const events: [string, () => void][] = [
      ['timeupdate', tick], ['progress', tick], ['durationchange', size], ['loadedmetadata', size], ['seeked', () => { tick(); setWaiting(false); }], ['play', state], ['pause', state],
      ['playing', drawn], ['loadeddata', drawn], ['canplay', () => setWaiting(false)], ['waiting', () => setWaiting(true)], ['seeking', () => setWaiting(true)], ['emptied', () => { setSeen(false); tick(); }],
      ['ended', () => close('end')], ['error', () => { const x = show; if (x?.video === video) void broken(x); }],
    ];
    events.forEach(([e, f]) => video.addEventListener(e, f));
    size();
    state();
    if (video.readyState >= 2) setSeen(true);
    return () => events.forEach(([e, f]) => video.removeEventListener(e, f));
  }, [video]);
  useEffect(() => { video.volume = h.canVolume ? h.volume / 100 : 1; }, [video, h.canVolume, h.volume]);
  // 退到后台、锁屏就停下，不转成只放声音，按键也还给歌；开着小窗的除外。
  const [away, setAway] = useState(false);
  useEffect(() => {
    const look = () => setAway(document.hidden && !floating(video));
    const f = () => { if (document.hidden && !floating(video)) video.pause(); look(); };
    const floats = ['enterpictureinpicture', 'leavepictureinpicture', 'webkitpresentationmodechanged'];
    document.addEventListener('visibilitychange', f);
    for (const e of floats) video.addEventListener(e, look);
    return () => { document.removeEventListener('visibilitychange', f); for (const e of floats) video.removeEventListener(e, look); };
  }, [video]);
  useKeys(song, video, playing, phase === 'on' && !closing && !away);
  // 睡眠定时到了：MV 一起停，关掉以后歌也不再响。
  const until = useSleepUntil(), wasUntil = useRef(until);
  useEffect(() => {
    if (wasUntil.current && !until && Date.now() >= wasUntil.current) { video.pause(); s.leave?.drop(); }
    wasUntil.current = until;
  }, [until]); // eslint-disable-line react-hooks/exhaustive-deps
  // 歌在本机响了，或那台设备又放起来了：声音只留一边。
  const back = phase === 'blocked' || phase === 'failed' && !!s.leave?.over; // 没放出来，歌已经接回去了
  useEffect(() => { if (h.on && !back) close('away'); }, [h.on, back]);
  const farNow = s.leave && !s.leave.over && s.leave.far ? s.leave.far.state() : null, farHeld = useRef(false);
  useEffect(() => {
    const settled = phase === 'on' || phase === 'failed'; // 断流以后那边也可能又放起来
    if (!settled) farHeld.current = false; // 停稳以前报来的不算
    else if (farNow === 'held') farHeld.current = true;
    if ((on || settled) && farNow === 'other' || settled && farHeld.current && farNow === 'playing') close('away'); // 还在等的时候换了歌也让开
  }, [farNow, phase]);
  useEffect(() => {
    const f = () => close();
    addEventListener('popstate', f);
    return () => removeEventListener('popstate', f);
  }, []);
  useEffect(() => {
    const f = () => { setFull(filling()); out.current = performance.now(); };
    for (const e of ['fullscreenchange', 'webkitfullscreenchange']) document.addEventListener(e, f);
    return () => { for (const e of ['fullscreenchange', 'webkitfullscreenchange']) document.removeEventListener(e, f); };
  }, []);

  // 三秒不动，按钮淡出；手指、鼠标或键盘一动就回来。
  const rest = useRef<ReturnType<typeof setTimeout>>(undefined);
  const wake = useCallback(() => {
    setIdle(false);
    clearTimeout(rest.current);
    rest.current = setTimeout(() => { if (!held.current) setIdle(true); }, 3000);
  }, []);
  useEffect(() => { wake(); return () => clearTimeout(rest.current); }, [wake, playing, more]);
  const hidden = idle && playing && seen && !more && !picking && !closing;

  const toggle = () => { if (phase !== 'on') return; s.leave?.want(video.paused); if (video.paused) void video.play().catch(() => {}); else video.pause(); };
  const jump = (by: number) => { if (on && total) { video.currentTime = Math.max(0, Math.min(total, video.currentTime + by)); setT((x) => ({ ...x, at: video.currentTime })); } };
  const seek = (to: number) => { video.currentTime = to; setT((x) => ({ ...x, at: to })); setAim(null); };
  const fillable = document.fullscreenEnabled || 'webkitFullscreenEnabled' in document || !!(video as OldVideo).webkitEnterFullscreen;
  const fill = () => {
    if (filling()) { unfill(); return; }
    const el = root.current as OldBox, turn = () => { if (touch.current && ratio > 1) void (screen.orientation as unknown as { lock?: (o: string) => Promise<void> })?.lock?.('landscape').catch(() => {}); };
    if (el.requestFullscreen) void el.requestFullscreen().then(turn, () => {});
    else if (el.webkitRequestFullscreen) el.webkitRequestFullscreen();
    else (video as OldVideo).webkitEnterFullscreen?.(); // iPhone 只有视频自己能全屏
  };
  const canFloat = document.pictureInPictureEnabled || !!(video as OldVideo).webkitSupportsPresentationMode?.('picture-in-picture');
  const float = () => {
    const v = video as OldVideo;
    if (document.pictureInPictureEnabled) void (floating(v) ? document.exitPictureInPicture() : v.requestPictureInPicture()).catch(() => {});
    else v.webkitSetPresentationMode?.(floating(v) ? 'inline' : 'picture-in-picture');
  };
  const key = (e: React.KeyboardEvent) => {
    wake();
    if (e.target instanceof Node && !box.current!.contains(e.target) || e.ctrlKey || e.metaKey || e.altKey) return; // 上面盖着的对话框自己管
    const el = e.target as HTMLElement;
    if (e.key === ' ' && !(el instanceof HTMLButtonElement && el !== main.current)) { e.preventDefault(); if (!e.repeat) toggle(); }
    else if ((e.key === 'ArrowLeft' || e.key === 'ArrowRight') && !el.closest('.mv-vol')) { e.preventDefault(); jump(e.key === 'ArrowLeft' ? -5 : 5); }
    else if (e.key.toLowerCase() === 'f' && fillable && on) { e.preventDefault(); fill(); }
  };
  const tap = () => {
    if (touch.current && wide) { if (idle) wake(); else { clearTimeout(rest.current); setIdle(true); } } else toggle();
  };
  // Esc 先退全屏。有的浏览器退全屏的同时也会把这一下告诉页面，紧跟着的不算。
  const escape = () => { if (filling()) unfill(); else if (performance.now() - out.current > 400) close(); };

  const at = aim ?? t.at, shown = ratio || (item?.width && item.height ? item.width / item.height : 16 / 9);
  const change = s.items.length > 1 ? () => setMore(true) : canSettings ? () => openPicker(song) : null;
  const b = (label: string, icon: ReactNode, f: () => void, cls = '') => <button type="button" className={`mv-btn ${cls}`.trim()} aria-label={label} title={label} onClick={f}>{icon}</button>;
  const note = { opening: '', on: '', hushing: `正在请${s.leave?.far?.name ?? '音箱'}停下…`, held: s.why, blocked: s.why, failed: s.why }[phase];
  return createPortal(
    <dialog ref={box} className="mv-box" aria-label={`《${song.title}》的 MV`} onCancel={(e) => { if (e.target !== box.current) return; e.preventDefault(); escape(); }} onClose={(e) => { if (e.target === box.current) close(); }} onKeyDown={key}>
      <div ref={root} className={`mv${wide ? ' mv-wide' : ''}${hidden ? ' mv-idle' : ''}${closing ? ' mv-closing' : ''}`} style={{ '--ratio': shown } as CSSProperties} data-phase={phase} data-seen={seen && landed && on || undefined}
        onPointerMove={(e) => { if (e.pointerType === 'mouse') wake(); }} onPointerDown={(e) => { touch.current = e.pointerType !== 'mouse'; if (!touch.current || (e.target as Element).closest('.mv-top, .mv-deck')) wake(); }}>
        <div className="mv-back" aria-hidden="true"><Cover cover={song.cover} title={song.title} artist={song.artist} eager /></div>
        <header className="mv-top">
          {b('关闭 MV', draw('M6 6l12 12M18 6 6 18'), () => close())}
          {change && <button type="button" className="mv-swap" onClick={change}>{draw(swapSign, 18)}{s.items.length > 1 ? '换一个' : '更换 MV'}</button>}
        </header>
        <div className="mv-stage" onClick={(e) => { if (!(e.target as Element).closest('button')) tap(); }} onDoubleClick={(e) => { if (!touch.current && fillable && on && !(e.target as Element).closest('button')) fill(); }}>
          <div className="mv-frame">
            <div ref={cover} className="mv-cover"><Cover cover={song.cover} title={song.title} artist={song.artist} size={600} eager /></div>
            <div ref={slot} className="mv-video" />
            {on && (waiting && !video.paused || !seen && playing || phase === 'hushing') && <span className="mv-wait" role="status" aria-label={note || '正在加载 MV'}><span className="spinner" />{note}</span>}
            {phase === 'on' && !playing && !waiting && !closing && <span className="mv-play" aria-hidden="true">{icons.play}</span>}
            {!on && <div className="mv-said" role="alert">
              <b>{phase === 'blocked' ? '这里放不了这个 MV' : phase === 'held' ? 'MV 还没开始放' : 'MV 停下了'}</b>
              <p>{note}{back && (h.on ? '歌接着放，不受影响。' : '')}</p>
              <div>{phase !== 'blocked' && <button ref={first} type="button" className="btn btn-primary" onClick={retry}>重试</button>}
                <button ref={phase === 'blocked' ? first : undefined} type="button" className={`btn${phase === 'blocked' ? ' btn-primary' : ''}`} onClick={() => close()}>回到歌曲</button></div>
            </div>}
          </div>
        </div>
        <footer className="mv-deck">
          <div className="mv-name"><h2>{song.title}</h2><p>{[singer(song.artist), ['MV', item && sharpness(item.width, item.height)].filter(Boolean).join(' ')].filter(Boolean).join(' · ')}</p></div>
          {on && <>
            <input className="mv-seek" type="range" min={0} max={total || 1} step="any" value={Math.min(at, total || 1)} disabled={!total} aria-label="MV 进度" aria-valuetext={`${length(at * 1000) || '0:00'}，共 ${length(total * 1000)}`}
              style={{ '--v': `${total ? at / total * 100 : 0}%`, '--b': `${total ? t.loaded / total * 100 : 0}%` } as CSSProperties}
              onPointerDown={() => { held.current = true; }} onChange={(e) => { const v = Number(e.target.value); if (held.current) setAim(v); else seek(v); }}
              onPointerUp={() => { held.current = false; if (aim !== null) seek(aim); wake(); }} onPointerCancel={() => { held.current = false; setAim(null); wake(); }} />
            <div className="mv-hands">
              <span className="mv-time num">{length(at * 1000) || '0:00'} / {length(total * 1000) || '–:––'}</span>
              <span className="mv-main">
                {b('后退 10 秒', <>{draw('M4.4 4.8v3.9h3.9M4.8 8.7A8.3 8.3 0 1 1 3.7 13')}<small>10</small></>, () => jump(-10), 'mv-ten')}
                <button ref={main} type="button" className="mv-btn mv-go" aria-label={playing ? '暂停' : '播放'} title={playing ? '暂停' : '播放'} onClick={toggle}>{playing ? icons.pause : icons.play}</button>
                {b('前进 10 秒', <>{draw('M19.6 4.8v3.9h-3.9M19.2 8.7A8.3 8.3 0 1 0 20.3 13')}<small>10</small></>, () => jump(10), 'mv-ten')}
              </span>
              <span className="mv-side">
                {h.canVolume && <label className="mv-vol">{h.volume ? icons.volume : icons.mute}<input type="range" min={0} max={100} value={h.volume} style={{ '--v': `${h.volume}%` } as CSSProperties} aria-label="音量" onChange={(e) => here.volume(Number(e.target.value))} /></label>}
                {canFloat && b('小窗播放', draw('M4 5.5h16v13H4zM12 12h5.5v4H12z'), float)}
                {fillable && b(full ? '退出全屏' : '全屏', draw(full ? 'M9 4v5H4M15 20v-5h5M20 9h-5V4M4 15h5v5' : 'M4 9V4h5M20 15v5h-5M15 4h5v5M9 20H4v-5'), fill)}
              </span>
            </div>
          </>}
        </footer>
      </div>
      {more && <Sheet title="换一个 MV" className="mv-pick" onClose={() => setMore(false)}>
        <div className="picks">{s.items.map((v) => {
          const bad = verdict(v, canOf(video)).fit === 'no';
          return <button key={v.id} type="button" disabled={bad} aria-pressed={v.id === item?.id} onClick={() => { setMore(false); if (v.id !== item?.id) play(v); }}><i>{draw(film)}</i><span><b title={v.name}>{v.name}</b><small>{[facts(v), bad && '这个浏览器放不了'].filter(Boolean).join(' · ')}</small></span></button>;
        })}
          {canSettings && <button type="button" onClick={() => { setMore(false); openPicker(song); }}><i>{draw(swapSign)}</i><span><b>指定或取消</b><small>改过以后，大家看到的都是新的</small></span></button>}
        </div>
      </Sheet>}
    </dialog>, document.body);
}

/** 停一台设备上的歌、再接着放。只管选中的那台，而且它放的就是这首。 */
function farFrom(track: number, target: string, devices: Device[], flows: () => Flow[]): Far | null {
  const tv = activeTV(target);
  if (tv) {
    const p = tv.playback, busy = (x: string) => x === 'playing' || x === 'buffering';
    if (p.current.id !== track || !busy(p.phase)) return null;
    const send = (action: 'play' | 'pause' | 'next') => { const q = activeTV(target)?.playback ?? p; return commandTV(tv.id, { action, revision: q.revision, entry: q.entry }); };
    return { name: tv.name, stop: () => send('pause'), resume: () => send('play'), next: async () => { if ((activeTV(target)?.playback ?? p).count > 1) await send('next'); }, state: () => {
      const q = activeTV(target)?.playback;
      return !q || q.phase === 'idle' || q.phase === 'ended' || q.phase === 'error' ? 'gone' : q.entry !== p.entry ? 'other' : busy(q.phase) ? 'playing' : 'held';
    } };
  }
  const d = tvID(target) || target === HERE ? undefined : connected(devices).find((x) => x.device_id === target);
  const f = d && onDeck(flows(), target), run = f?.run?.id;
  if (!d || !f || !run || songOf(f)?.track_id !== track || f.player?.phase === 'paused') return null;
  return { name: deviceTitle(d), stop: () => api.speakerHandoffPause(target, run), resume: () => api.press(target, 'play'), next: () => api.press(target, 'next').catch((e) => { if ((e as ApiError).code !== 'no_song') throw e; }), state: () => {
    const x = onDeck(flows(), target);
    return !x ? 'gone' : x.run?.id !== run ? 'other' : x.player?.phase === 'playing' ? 'playing' : x.player?.phase === 'paused' ? 'held' : 'busy';
  } };
}

/** 整个页面只放一个：清单、播放页、改配对话框和它们要说的话都在这里。 */
export function MVHost({ devices }: { devices: Device[] }) {
  const s = useSyncExternalStore(watch, () => show), pick = useSyncExternalStore(watch, () => picking);
  const { canSettings } = useSession();
  const { flows } = useLive(), [target] = useTarget(devices);
  const latest = useRef({ flows, target, devices });
  latest.current = { flows, target, devices };
  const [toast, say] = useToast();
  useEffect(() => {
    farOf = (track) => farFrom(track, latest.current.target, latest.current.devices, () => latest.current.flows);
    tell = (text) => say({ tone: 'bad', text });
    return () => { show?.leave?.drop(); leaving?.recall(); leaving = null; gone(); picking = null; farOf = () => null; tell = () => {}; forgetMVs(); };
  }, []); // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => {
    isAdmin = canSettings;
    let last = 0;
    const ask = () => { if (document.hidden || Date.now() - last < 30_000) return; last = Date.now(); void refreshMVs(canSettings); };
    const onVis = () => { folderWatch.visible(!document.hidden); ask(); };
    ask();
    const timer = setInterval(ask, 5 * 60_000);
    document.addEventListener('visibilitychange', onVis);
    window.addEventListener('online', ask);
    return () => { clearInterval(timer); document.removeEventListener('visibilitychange', onVis); window.removeEventListener('online', ask); };
  }, [canSettings]);
  return <>
    {s && <Screen key={`screen-${s.song.id}`} s={s} />}
    {pick && <Picker key={`picker-${pick.id}`} song={pick} onDone={(items, text) => {
      openPicker(null);
      if (!items) return;
      infos.set(pick.id, items);
      void refreshMVs(canSettings);
      if (show?.song.id !== pick.id) { say({ tone: 'ok', text: text! }); return; }
      const next = choose(items, canOf(show.video));
      if (next) { if (next.id !== show.item?.id || show.phase !== 'on') play(next, items); else patch(show, { items }); }
      else if (items.length) { patch(show, { items, item: null }); block(show, whyNot(items[0], canOf(show.video))); }
      else { close(); say({ tone: 'ok', text: text! }); }
    }} />}
    {toast}
  </>;
}
