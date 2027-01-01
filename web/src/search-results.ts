import type { OnlineSong } from './api.ts';

/** 在手里的歌里找，保留原顺序和每一首的位置。 */
export function within<T extends { title: string; artist: string; album?: string }>(songs: T[], q: string) {
  const k = q.trim().toLowerCase();
  return k ? songs.filter((t) => `${t.title} ${t.artist} ${t.album ?? ''}`.toLowerCase().includes(k)) : songs;
}

export function searchMembersKey(serverId?: string, userId?: number, localScope?: string) {
  const scope = localScope ? 'local:' + localScope : (serverId ?? 'legacy') + ':' + (userId ?? 'guest');
  return 'trackferry.search.show-members.' + scope;
}

export function readSearchMembers(key: string, storage?: Pick<Storage, 'getItem'>) {
  try { return (storage ?? localStorage).getItem(key) === '1'; } catch { return false; }
}

export function currentSearchMembers(preference: { key: string; value: boolean }, key: string, storage?: Pick<Storage, 'getItem'>) {
  return preference.key === key ? preference.value : readSearchMembers(key, storage);
}

export function visibleOnlineSongs(songs: OnlineSong[], showMembers: boolean) {
  return showMembers ? songs : songs.filter((song) => song.restricted !== true);
}

export const canPrepareAlarmOnlineSong = (song: OnlineSong) => song.restricted !== true && !song.dead;

export const onlineSongCategoryEnabled = (visibleCount: number, more: boolean) => visibleCount > 0 || more;

export type OnlineSongPage = { songs: OnlineSong[]; page?: number; more?: boolean };

/** Keep raw server pagination advancing even when a page adds no new visible rows. */
export function appendOnlineSongPage<T extends OnlineSongPage>(current: T, incoming: OnlineSongPage, requestedPage: number) {
  const seen = new Set(current.songs.map((song) => song.key));
  const songs = [...current.songs];
  for (const song of incoming.songs) {
    if (seen.has(song.key)) continue;
    seen.add(song.key);
    songs.push(song);
  }
  return { ...current, songs, page: incoming.page ?? requestedPage, more: incoming.more === true };
}
