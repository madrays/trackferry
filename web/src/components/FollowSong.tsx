import { useEffect, useState } from 'react';
import { api, shelfList } from '../api';
import { singers } from '../copy';
import { here, hereNow, hereSong, trackHere, type HereSong, type New } from '../here';
import { folded, suggestions, type SongGroup } from '../songDiscovery';
import { playableEntry } from '../entryFilter';
import { experienceVersion } from '../experience';
import { entryHere } from './EntryMenu';
import { useToast } from './Toast';
import { Cover } from './Cover';
import { Sheet } from './Sheet';

async function discover(song: HereSong, current: () => boolean) {
  const artist = singers(song.artist)[0];
  const online = async (kind: 'album' | 'artist', q: string): Promise<New[]> => {
    const { items } = await api.onlineShelves(kind, q);
    const matches = items.filter((x) => folded(x.name) === folded(q) &&
      (kind !== 'album' || !artist || singers(x.artist).some((a) => folded(a) === folded(artist))));
    const pick = matches.find((x) => x.source === song.source) ?? matches[0];
    if (!pick || !current()) return [];
    const { entries } = await api.listDetail(shelfList(pick));
    return entries.filter(playableEntry).map((e) => entryHere(e)!);
  };
  const results = await Promise.allSettled([
    song.album_id ? api.album(song.album_id).then((r) => r.tracks.map(trackHere)) : [],
    artist ? api.artist(artist).then((r) => (r.tracks ?? []).map(trackHere)) : [],
    song.album ? online('album', song.album) : [],
    artist ? online('artist', artist) : [],
  ]);
  const get = (i: number) => results[i].status === 'fulfilled' ? results[i].value : [];
  return { groups: [
    { name: song.album || '同专辑', songs: [...get(0), ...get(2)] },
    { name: artist, songs: get(1) }, { name: '热门作品', songs: get(3) },
  ], failed: results.some((x) => x.status === 'rejected') };
}

function FollowSheet({ song, close, added }: { song: HereSong; close: () => void; added: (count: number) => void }) {
  const [groups, setGroups] = useState<SongGroup[]>();
  const [error, setError] = useState('');
  const [owner] = useState(experienceVersion);
  const [version, setVersion] = useState(here.findVersion);
  const [turn, setTurn] = useState(0);
  const current = () => owner === experienceVersion() && version === here.findVersion && hereSong(hereNow())?.key === song.key;
  useEffect(() => {
    let live = true;
    setError('');
    discover(song, () => live && current()).then(({ groups, failed }) => {
      if (!live) return;
      if (!current()) { setGroups([]); setError('播放列表已变化'); return; }
      const h = hereNow(), next = suggestions(h.songs, h.i, groups);
      if (!next.length && failed) setError('暂时读不到相关歌曲');
      setGroups(next);
    });
    return () => { live = false; };
  }, [turn]);
  const append = (group: SongGroup) => {
    if (!current()) { setGroups([]); setError('播放列表已变化'); return; }
    const h = hereNow(), [fresh] = suggestions(h.songs, h.i, [group]);
    if (fresh && here.append(fresh.songs)) added(fresh.songs.length);
    close();
  };
  return <Sheet title="顺着听" onClose={close}>
    {!groups && <p className="center"><span className="spinner" /></p>}
    {groups?.length === 0 && <p className="center">{error || '暂时没有其他相关歌曲'}</p>}
    {error && <button className="btn btn-small" onClick={() => { setVersion(here.findVersion); setGroups(undefined); setTurn(turn + 1); }}>重试</button>}
    {groups?.map((group, i) => <section className="follow-group" key={i}>
      <header><b>{group.name}</b><button className="btn btn-small" onClick={() => append(group)}>{group.songs.length} 首放到队尾</button></header>
      <ol>{group.songs.map((x) => <li key={x.key}><Cover cover={x.cover} title={x.title} artist={x.artist} /><b>{x.title}</b></li>)}</ol>
    </section>)}
  </Sheet>;
}

export function FollowSong({ song }: { song: HereSong }) {
  const [open, setOpen] = useState(false);
  const [toast, say] = useToast();
  if (!song.album_id && !song.album && !singers(song.artist).length) return null;
  return <>
    <button type="button" className="heart" aria-label="顺着听" title="顺着听" aria-haspopup="dialog" onClick={() => setOpen(true)}>
      <svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <path d="M3 7h6m-6 5h5M3 17h3m9-3V5l6 2v4l-6-2" /><ellipse cx="12" cy="16.5" rx="3.2" ry="2.7" />
      </svg>
    </button>
    {open && <FollowSheet song={song} close={() => setOpen(false)}
      added={(count) => say({ tone: 'ok', text: `已放到本机队尾 · ${count} 首` })} />}
    {toast}
  </>;
}
