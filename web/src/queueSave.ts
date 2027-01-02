import type { api, SongRef } from './api';
import type { HereSong } from './here';
import { LOCAL_LIST_LIMIT, playlistBatch, uniqueSongs } from './playlistBatch.ts';

export function queueParts(queue: HereSong[]) {
  const songs = uniqueSongs(queue.flatMap((s): SongRef[] => {
    if (s.why) return [];
    if (s.track_id && s.track_id > 0) return [{ track_id: s.track_id }];
    return s.online?.trim() ? [{ key: s.online, title: s.title, artist: s.artist, album: s.album }] : [];
  }));
  const parts: SongRef[][] = [];
  for (let i = 0; i < songs.length; i += LOCAL_LIST_LIMIT) parts.push(songs.slice(i, i + LOCAL_LIST_LIMIT));
  return { parts, count: songs.length, skipped: queue.length - songs.length };
}

export function partName(name: string, index: number, total: number) {
  const suffix = total === 1 ? '' : ' ' + String(index + 1).padStart(String(total).length, '0');
  return [...name.trim()].slice(0, 40 - suffix.length).join('').trimEnd() + suffix;
}

export function queueWriter(server: Pick<typeof api, 'playlists' | 'createList' | 'playlist' | 'addTracksToPlaylists'>,
  current: () => boolean, parts: SongRef[][], name: string, resume: (name: string) => boolean = () => false) {
  let uncertain = false;
  let done = 0, id = '', write: ReturnType<typeof playlistBatch> | undefined;
  const check = () => { if (!current()) throw new Error('播放列表已变化，请重新选择'); };
  return async (progress: (done: number) => void) => {
    while (done < parts.length) {
      check();
      const retry = !!id;
      if (!write) {
        const title = partName(name, done, parts.length);
        // 新建的回执丢失时，不能仅凭同名就接着写家人已有的歌单。
        let list;
        if (uncertain) {
          const matches = (await server.playlists('local')).playlists.filter((l) => l.name === title);
          check();
          if (matches.length) {
            if (matches.length !== 1 || matches[0].trackCount !== 0 || !resume(title)) throw new Error('请核对同名歌单');
            list = matches[0];
          }
        }
        try { list ??= await server.createList(title, 'local'); }
        catch (e) {
          const status = (e as { status?: number }).status;
          uncertain = !status || status >= 500;
          throw e;
        }
        check();
        uncertain = true;
        if (!list?.guid?.startsWith('local:') || list.read_only) throw new Error('未能确认新歌单');
        id = list.guid;
        uncertain = false;
        write = playlistBatch([id], parts[done], server, current);
      }
      const [r] = await write(retry ? id : undefined);
      check();
      if (r.status !== 'changed' && r.status !== 'unchanged') throw new Error(r.message || '未全部加入');
      write = undefined;
      id = '';
      progress(++done);
    }
  };
}
